package com.datamovement.processor.lineage;

import static com.datamovement.processor.TestData.pans;
import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.datamovement.processor.BackgroundWorkers;
import com.datamovement.processor.IntegrationTest;
import com.datamovement.processor.TrackerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** Saving and linking at the same time, on many threads. No link may ever be missing. */
class LinkWorkersIT extends IntegrationTest {

    private static final int THREADS = 8;
    private static final String FILE = "prod-data/race.csv";

    @Autowired
    private TransactionTemplate transaction;
    @Autowired
    private TrackerProperties properties;
    @Autowired
    private LinkTodo todo;
    @Autowired
    private LineageRepository repository;
    @Autowired
    private LineageService lineage;

    /** Runs the work in a transaction on another thread. */
    private CompletableFuture<Void> inBackground(Runnable work) {
        return CompletableFuture.runAsync(() -> transaction.executeWithoutResult(status -> work.run()));
    }

    /** True once a database session waits for a lock that another one holds. */
    private boolean someoneWaits() {
        return jdbc.sql("SELECT count(*) > 0 FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                .query(Boolean.class).single();
    }

    // ---- The races, one by one

    /** The case that needed a global lock before: neither transaction can see the other's row. */
    @Test
    void aReadThatCommitsAfterThePromptWasLinkedStillAddsTheLink() {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 50)));
        transaction.executeWithoutResult(status -> {
            save(read("s3:read", YASH_AWS, 5, FILE, null)); // not committed yet
            CompletableFuture.runAsync(() -> process(prompt("ai:p", 10, "BLOCK", "pan-in-prompt", pans(0, 40)))).join();
            assertThat(count("lineage_edges")).isZero();
        });
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
    }

    @Test
    void anUploadThatCommitsAfterItsCopyWasLinkedStillAddsTheLink() {
        putFile("team-data/copy.csv", "v1", pans(0, 50));
        transaction.executeWithoutResult(status -> {
            save(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 50)));
            CompletableFuture.runAsync(() -> process(copy("s3:copy", 5, FILE, null, "team-data/copy.csv", "v1"))).join();
        });
        assertThat(links()).isEqualTo(Map.of("s3:copy", "s3:up DIRECT_COPY CERTAIN"));
    }

    /**
     * Two workers calculate the link of one prompt. The first searches before the read is stored, and is
     * slow to save its answer "no source". It must not overwrite the newer answer of the second. If the
     * read affects two items, the second only leaves a note for each. The first must not delete it, and its
     * own note for the prompt must not be taken for one that still waits.
     */
    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "true, true"})
    void aSlowWorkerDoesNotOverwriteANewerResult(boolean readAffectsTwoItems, boolean firstHasANoteForTheItem) throws Exception {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 50)));
        if (readAffectsTwoItems) {
            process(upload("s3:second", YASH_AWS, 10, "team-data/second.csv", "v1", pans(0, 30)));
        }
        save(prompt("ai:p", 10, "BLOCK", "pan-in-prompt", pans(0, 40)));
        if (firstHasANoteForTheItem) {
            jdbc.sql("UPDATE link_todo SET item_id = (SELECT id FROM artifacts WHERE event_id = 'ai:p')").update();
        }

        CountDownLatch searched = new CountDownLatch(1);
        CountDownLatch mayContinue = new CountDownLatch(1);
        ParentSelector slowSelector = new ParentSelector(properties) {
            @Override
            Optional<ParentLink> select(List<Candidate> candidates, int childValues) {
                searched.countDown();
                try {
                    mayContinue.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return super.select(candidates, childValues);
            }
        };
        Linker slow = new Linker(todo, repository, slowSelector, transaction, new SimpleMeterRegistry());
        CompletableFuture<Boolean> first = CompletableFuture.supplyAsync(slow::linkNext);
        assertThat(searched.await(10, TimeUnit.SECONDS)).isTrue();

        save(read("s3:read", YASH_AWS, 5, FILE, null));
        CompletableFuture<Boolean> second = CompletableFuture.supplyAsync(linker::linkNext);
        await().atMost(Duration.ofSeconds(10)).until(() -> second.isDone() || someoneWaits());
        mayContinue.countDown();
        CompletableFuture.allOf(first, second).get(20, TimeUnit.SECONDS);

        assertThat(links()).hasSize(readAffectsTwoItems ? 2 : 1).containsEntry("ai:p", "s3:up PII_OVERLAP PROBABLE");
    }

    /** Neither the upload nor the delete may miss the other, whichever is first. */
    @Test
    void anUploadAndItsDeleteAtTheSameMomentAreBothSeen() {
        String upload = upload("s3:up", "xena", 0, FILE, "v1", pans(0, 5));
        String delete = delete("s3:del", 5, FILE, null);
        for (List<String> order : List.of(List.of(upload, delete), List.of(delete, upload))) {
            clearTables();
            CompletableFuture<Void> second = transaction.execute(status -> {
                save(order.getFirst());
                CompletableFuture<Void> other = inBackground(() -> save(order.getLast()));
                await().atMost(Duration.ofSeconds(10)).until(this::someoneWaits);
                return other;
            });
            second.join();
            assertThat(jdbc.sql("SELECT deleted_at IS NOT NULL FROM artifacts").query(Boolean.class).single())
                    .as("order %s", order).isTrue();
        }
    }

    // ---- Failures in the middle of linking

    /** The worker's connection is cut while it links, as if the service had died. */
    @Test
    void aCrashWhileLinkingLosesNothing() {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 50)));
        save(read("s3:read", YASH_AWS, 5, FILE, null), prompt("ai:p", 10, "BLOCK", "pan-in-prompt", pans(0, 40)));

        CompletableFuture<Boolean> worker = transaction.execute(status -> {
            // Holding the prompt makes the worker stop half way: it has a note, and waits for the item.
            jdbc.sql("SELECT id FROM artifacts WHERE event_id = 'ai:p' FOR UPDATE").query(String.class).single();
            CompletableFuture<Boolean> started = CompletableFuture.supplyAsync(linker::linkNext);
            await().atMost(Duration.ofSeconds(10)).until(this::someoneWaits);
            jdbc.sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE wait_event_type = 'Lock'")
                    .query(Boolean.class).single();
            started.handle((result, error) -> null).join();
            return started;
        });
        assertThat(worker).isDone();
        assertThat(count("link_todo")).as("both notes are still there").isEqualTo(2);

        jdbc.sql("UPDATE link_todo SET run_at = now()").update(); // do not wait for the second attempt
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
        assertThat(count("link_todo")).isZero();
    }

    @Test
    void aNoteThatAlwaysFailsDoesNotBlockTheOthersAndIsNotForgotten() {
        jdbc.sql("""
                CREATE FUNCTION refuse() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF NEW.evidence ->> 'copy_source' = 'prod-data/bad.csv' THEN RAISE EXCEPTION 'refused'; END IF;
                  RETURN NEW;
                END $$
                """).update();
        jdbc.sql("CREATE TRIGGER refuse BEFORE INSERT ON lineage_edges FOR EACH ROW EXECUTE FUNCTION refuse()").update();
        try {
            for (String name : List.of("bad", "good")) {
                putFile("team-data/" + name + ".csv", "v1", pans(0, 5));
                save(upload("s3:" + name, "xena", 0, "prod-data/" + name + ".csv", "v1", pans(0, 5)),
                        copy("s3:copy-" + name, 5, "prod-data/" + name + ".csv", null, "team-data/" + name + ".csv", "v1"));
            }
            assertThat(links()).isEqualTo(Map.of("s3:copy-good", "s3:good DIRECT_COPY CERTAIN"));
            assertThat(count("link_todo WHERE attempts > 0 AND run_at > now()")).isEqualTo(2);
        } finally {
            jdbc.sql("DROP FUNCTION refuse() CASCADE").update();
        }
        jdbc.sql("UPDATE link_todo SET run_at = now()").update();
        assertThat(links()).containsEntry("s3:copy-bad", "s3:bad DIRECT_COPY CERTAIN");
    }

    // ---- One busy account

    /** A download that affects many items becomes one short piece of work for each, and others go first. */
    @Test
    void aBusyAccountDoesNotHoldUpOthers() {
        save(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 20)));
        for (int i = 0; i < 30; i++) {
            save(upload("s3:out" + i, YASH_AWS, 10, "team-data/out" + i + ".csv", "v1", pans(0, 20)));
        }
        linkAll();
        save(read("s3:busy", YASH_AWS, 5, FILE, null));
        linker.linkNext();
        assertThat(count("link_todo")).as("one note for each item").isEqualTo(30);
        assertThat(count("lineage_edges")).isZero();

        save(copy("s3:other", 20, FILE, null, "team-data/other.csv", "v1"));
        linker.linkNext();
        assertThat(jdbc.sql("SELECT event_id FROM artifacts JOIN lineage_edges ON child_id = id").query(String.class).list())
                .containsExactly("s3:other");
        assertThat(links()).hasSize(31);
    }

    /** The calculation will see all the events, so one note for each item is enough. */
    @Test
    void anItemHasOnlyOneWaitingNote() {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 20)),
                upload("s3:a", YASH_AWS, 10, "team-data/a.csv", "v1", pans(0, 20)),
                upload("s3:b", YASH_AWS, 10, "team-data/b.csv", "v1", pans(0, 20)));
        for (int i = 0; i < 5; i++) {
            save(read("s3:read" + i, YASH_AWS, i, FILE, null));
            linker.linkNext();
        }
        assertThat(count("link_todo")).isEqualTo(2);
        linkAll();
        assertThat(evidenceFor("s3:a")).containsEntry("read_event_id", "s3:read4");
        assertThat(evidenceFor("s3:b")).containsEntry("read_event_id", "s3:read4");
    }

    /**
     * A file that is written, read and deleted all day. Each step may only look at the neighbours of one
     * version. An earlier design looked at all of them, and one upload took minutes.
     */
    @Test
    void aBusyFileStaysFast() {
        int versions = 3000;
        jdbc.sql("""
                INSERT INTO events (event_id, source, action, person_id, occurred_at, payload)
                SELECT 's3:' || kind || i, 'aws_s3', action, 'p' || i % 50, :start + i * interval '20 seconds' + after,
                       jsonb_build_object('resource', jsonb_build_object('bucket', 'prod-data', 'key', 'busy.csv', 'version_id', NULL))
                FROM generate_series(1, :versions) i,
                     (VALUES ('v', 'OBJECT_UPLOADED', interval '0'), ('r', 'OBJECT_READ', interval '5 seconds'),
                             ('d', 'OBJECT_DELETED', interval '10 seconds')) AS steps (kind, action, after)
                """).param("start", START).param("versions", versions).update();
        jdbc.sql("""
                INSERT INTO artifacts (id, kind, event_id, person_id, created_at, bucket, object_key, version_id, sha256, scan_status)
                SELECT gen_random_uuid(), 'S3_OBJECT', event_id, person_id, occurred_at, 'prod-data', 'busy.csv', event_id, event_id, 'SCANNED'
                FROM events WHERE action = 'OBJECT_UPLOADED'
                """).update();
        jdbc.sql("""
                INSERT INTO object_reads (event_id, person_id, bucket, object_key, read_at)
                SELECT event_id, person_id, 'prod-data', 'busy.csv', occurred_at FROM events WHERE action = 'OBJECT_READ'
                """).update();
        jdbc.sql("ANALYZE").update();

        // In the middle of the day, each with a neighbour on both sides.
        String[] events = new String[20];
        for (int i = 0; i < events.length; i += 2) {
            events[i] = upload("s3:new" + i, YASH_AWS, 400 + i, "prod-data/busy.csv", "new" + i, pans(0, 20));
            events[i + 1] = delete("s3:gone" + i, 401 + i, "prod-data/busy.csv", null);
        }
        long start = System.nanoTime();
        save(events);
        linkAll();
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertThat(count("artifacts WHERE deleted_at IS NOT NULL")).isPositive();
    }

    // ---- What the API says in the meantime

    /** "Nothing is pending" and "no link" must never come together while the link is only just being saved. */
    @Test
    void theApiNeverSaysNoLinkTooEarly() {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 20)), read("s3:read", YASH_AWS, 5, FILE, null));
        BackgroundWorkers workers = new BackgroundWorkers("linker", 1, linker::linkNext);
        workers.afterPropertiesSet();
        try {
            for (int i = 0; i < 200; i++) {
                save(prompt("ai:" + i, 10, "BLOCK", "pan-in-prompt", pans(0, 20)));
                UUID id = UUID.fromString(artifactId("ai:" + i));
                LineageGraph graph = lineage.getLineage(id);
                while (graph.pending()) {
                    graph = lineage.getLineage(id);
                }
                assertThat(graph.edges()).as("prompt %d", i).hasSize(1);
            }
        } finally {
            workers.destroy();
        }
    }

    /** The same for files, where the new file, the download and the source arrive in any order, and are read in between. */
    @Test
    void theApiNeverSaysNoLinkTooEarlyForFiles() {
        List<BackgroundWorkers> workers = List.of(new BackgroundWorkers("scanner", 2, scans::scanNext),
                new BackgroundWorkers("linker", 2, linker::linkNext));
        workers.forEach(BackgroundWorkers::afterPropertiesSet);
        try {
            for (int i = 0; i < 100; i++) {
                String source = "prod-data/" + i;
                List<String> events = new ArrayList<>(List.of(
                        uploadSample("s3:source" + i, "xena", 0, source, "customers.csv"),
                        read("s3:read" + i, YASH_AWS + i, 5, source, null),
                        uploadSample("s3:child" + i, YASH_AWS + i, 10, "team-data/" + i, "customers.json")));
                Collections.shuffle(events);
                events.forEach(this::saveUnread);
                UUID id = UUID.fromString(artifactId("s3:child" + i));
                LineageGraph graph = lineage.getLineage(id);
                while (graph.pending()) {
                    graph = lineage.getLineage(id);
                }
                assertThat(graph.edges()).as("round %d", i).hasSize(1);
            }
        } finally {
            workers.forEach(BackgroundWorkers::destroy);
        }
    }

    @Test
    void theApiSaysWhetherLinksMayStillBeAdded() {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 50)), prompt("ai:p", 10, "BLOCK", "pan-in-prompt", pans(0, 40)));
        assertThat(pending("ai:p")).isFalse();
        save(read("s3:other", "xena", 5, FILE, null));
        assertThat(pending("ai:p")).as("somebody else's download").isFalse();
        save(read("s3:read", YASH_AWS, 5, FILE, null));
        assertThat(pending("ai:p")).isTrue();
        save(upload("s3:up2", YASH_AWS, 10, "team-data/b.csv", "v1", pans(0, 50)));
        linker.linkNext(); // the read affects both items, so now there is a note for each
        assertThat(pending("ai:p")).isTrue();
        linkAll();
        assertThat(pending("ai:p")).isFalse();
    }

    private boolean pending(String eventId) {
        return lineage.getLineage(UUID.fromString(artifactId(eventId))).pending();
    }

    // ---- Everything at once, on random data

    /**
     * The old design saved one event and linked it before it looked at the next. Doing exactly that gives
     * the expected result. Then the same events are saved in another order by several threads, while
     * several workers link. Links with their evidence, alerts and deletions must be identical.
     */
    @RepeatedTest(10)
    void manyThreadsGiveTheSameResultAsOneEventAtATime(RepetitionInfo repetition) throws Exception {
        long seed = System.nanoTime() + repetition.getCurrentRepetition();
        List<String> events = randomEvents(new Random(seed));
        events.forEach(this::process);
        assertThat(count("artifacts WHERE scan_status = 'FAILED'")).isPositive();
        makeLateFilesAvailable();
        linkAll();
        List<String> expected = everything();
        assertThat(expected).filteredOn(row -> row.startsWith("link")).hasSizeGreaterThan(20);
        assertThat(expected).filteredOn(row -> row.contains("SIMILAR_CONTENT")).isNotEmpty();

        clearTables();
        late.forEach(LinkWorkersIT::removeFile);
        Collections.shuffle(events, new Random(seed));
        List<BackgroundWorkers> workers = List.of(new BackgroundWorkers("scanner", 4, scans::scanNext),
                new BackgroundWorkers("linker", THREADS, linker::linkNext));
        workers.forEach(BackgroundWorkers::afterPropertiesSet);
        try (ExecutorService savers = Executors.newFixedThreadPool(THREADS)) {
            List<CompletableFuture<Void>> saved = events.stream()
                    .map(event -> CompletableFuture.runAsync(() -> saveUnread(event), savers)).toList();
            makeLateFilesAvailable(); // some are read at once now, others on retry, while the rest goes on
            CompletableFuture.allOf(saved.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(60)).until(() -> {
                jdbc.sql("UPDATE artifacts SET next_scan_at = now() WHERE scan_status = 'FAILED'").update();
                return count("artifacts WHERE scan_status IN ('PENDING', 'FAILED')") == 0 && count("link_todo") == 0;
            });
        } finally {
            workers.forEach(BackgroundWorkers::destroy);
        }
        assertThat(everything()).as("seed %d", seed).isEqualTo(expected);
    }

    private record LateFile(String path, String version, List<String> values) {}

    /** Files that cannot be fetched at first. */
    private final List<LateFile> late = new ArrayList<>();

    private void makeLateFilesAvailable() {
        late.forEach(file -> putFile(file.path(), file.version(), file.values()));
        jdbc.sql("UPDATE artifacts SET next_scan_at = now() WHERE scan_status = 'FAILED'").update();
    }

    private static void removeFile(LateFile file) {
        removeFile(file.path(), file.version());
    }

    /** Few people, files and minutes, so that nearly every event affects others. */
    private List<String> randomEvents(Random random) {
        List<String> people = List.of("xena", YASH_AWS, "arn:aws:iam::111122223333:user/rahul");
        List<String> files = List.of("prod-data/a.csv", "prod-data/b.csv", "team-data/a.csv", "team-data/b.csv", "public-site/a.csv");
        List<String> events = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            String id = "s3:" + i;
            String person = people.get(random.nextInt(people.size()));
            String file = files.get(random.nextInt(files.size()));
            String version = random.nextInt(3) == 0 ? "v" + random.nextInt(120) : null;
            int minute = random.nextInt(40) * (random.nextInt(10) == 0 ? 60 : 1);
            int from = random.nextInt(4) * 10;
            List<String> values = pans(from, from + random.nextInt(4) * 10);
            List<String> lines = values.stream().map(LinkWorkersIT::withText).toList();
            switch (random.nextInt(10)) {
                case 0, 1, 2 -> {
                    events.add(upload(id, person, minute, file, "v" + i, lines));
                    if (random.nextInt(5) == 0 || late.isEmpty()) { // at least one in every round
                        removeFile(file, "v" + i);
                        late.add(new LateFile(file, "v" + i, lines));
                    }
                }
                case 3, 4 -> {
                    putFile(file, "v" + i, lines);
                    events.add(copy(id, minute, files.get(random.nextInt(files.size())), version, file, "v" + i));
                }
                case 5, 6, 7 -> events.add(read(id, person, minute, file, version));
                case 8 -> events.add(delete(id, minute, file, version));
                default -> events.add(prompt("ai:" + i, minute, values.size() < 5 ? "ALLOW" : "BLOCK",
                        values.size() < 5 ? null : "pan-in-prompt", values));
            }
        }
        return events;
    }

    /** A table row with enough text to be compared by its content, and not only by the PAN. */
    private static String withText(String pan) {
        Random words = new Random(pan.hashCode());
        return pan + "," + words.ints(4, 0, 1 << 30).mapToObj(Integer::toHexString).collect(joining(" ")) + "," + words.nextInt(3);
    }

    private List<String> everything() {
        return jdbc.sql("""
                SELECT concat_ws(' ', 'link', c.event_id, '<-', p.event_id, e.method, e.confidence, e.evidence) AS row
                FROM lineage_edges e
                JOIN artifacts c ON c.id = e.child_id
                JOIN artifacts p ON p.id = e.parent_id
                UNION ALL
                SELECT concat_ws(' ', 'alert', event_id, policy_id, severity, action_taken) FROM alerts
                UNION ALL
                SELECT concat_ws(' ', 'deleted', event_id, deleted_at) FROM artifacts WHERE deleted_at IS NOT NULL
                ORDER BY 1
                """).query(String.class).list();
    }
}
