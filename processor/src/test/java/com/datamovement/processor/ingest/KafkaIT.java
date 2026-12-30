package com.datamovement.processor.ingest;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.datamovement.processor.IntegrationTest;
import com.datamovement.processor.ReplayDeadLetters;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.utils.Utils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;

/** Sends messages through the real topic. */
@ExtendWith(OutputCaptureExtension.class)
class KafkaIT extends IntegrationTest {

    private static final String TOPIC = "activity.v1";
    /** Offsets are easy to compare within one partition. Not the first, so a partition that nobody reads is noticed. */
    private static final int PARTITION = 2;

    /** The dead-letter topic chooses its partition by key, and this key gives the same one. */
    private static final byte[] KEY = keyFor(PARTITION);

    private static byte[] keyFor(int partition) {
        for (int i = 0;; i++) {
            byte[] key = ("key" + i).getBytes(StandardCharsets.UTF_8);
            if (Utils.toPositive(Utils.murmur2(key)) % 4 == partition) {
                return key;
            }
        }
    }

    @Autowired
    private KafkaTemplate<byte[], byte[]> kafka;
    @Autowired
    private KafkaAdmin kafkaAdmin;

    /** Returns the offset of the message. */
    private long send(String message) {
        return send(TOPIC, message == null ? null : message.getBytes(StandardCharsets.UTF_8));
    }

    private long send(String topic, byte[] value) {
        return kafka.send(topic, PARTITION, KEY, value).join().getRecordMetadata().offset();
    }

    /** The offset the processor would continue from after a restart. */
    private long committedOffset() {
        try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
            Map<TopicPartition, OffsetAndMetadata> offsets =
                    admin.listConsumerGroupOffsets("processor").partitionsToOffsetAndMetadata().get();
            OffsetAndMetadata offset = offsets.get(new TopicPartition(TOPIC, PARTITION));
            return offset == null ? 0 : offset.offset();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitDone(long offset) {
        await().atMost(Duration.ofSeconds(60)).until(() -> committedOffset() == offset + 1);
    }

    private List<String> eventIds() {
        return jdbc.sql("SELECT event_id FROM events ORDER BY 1").query(String.class).list();
    }

    private String cleanPrompt(String id) {
        return prompt(id, 1, "ALLOW", null, List.of());
    }

    @Test
    void redeliveredEventsChangeNothing() {
        List<String> events = List.of(
                upload("s3:up", "xena", 0, "public-site/a.csv", "v1", pans(0, 50)),
                read("s3:read", YASH_AWS, 5, "public-site/a.csv", null),
                prompt("ai:p", 10, "BLOCK", "pan-in-prompt", pans(0, 40)));
        events.forEach(this::send);
        long last = 0;
        for (String event : events) {
            last = send(event);
        }
        awaitDone(last);
        scanAll();

        assertThat(count("events")).isEqualTo(3);
        assertThat(count("artifacts")).isEqualTo(2);
        assertThat(count("object_reads")).isEqualTo(1);
        assertThat(count("alerts")).isEqualTo(2);
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
    }

    /** Dead letters whose source is one of these offsets on the main topic: source offset to "reason value". */
    private Map<Long, String> deadLetters(Long... offsets) {
        Map<String, Object> config = new HashMap<>(kafkaAdmin.getConfigurationProperties());
        config.put("group.id", "test-" + UUID.randomUUID());
        config.put("auto.offset.reset", "earliest");
        Map<Long, String> found = new TreeMap<>();
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of(TOPIC + ".dlq"));
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                consumer.poll(Duration.ofMillis(200)).forEach(message -> {
                    if (message.headers().lastHeader("dlq-source") == null) {
                        return; // written by the replay test
                    }
                    String source = header(message, "dlq-source");
                    long offset = Long.parseLong(source.substring(source.indexOf('@') + 1));
                    if (List.of(offsets).contains(offset)) {
                        assertThat(found.put(offset, header(message, "dlq-reason") + " " + message.value())).isNull();
                    }
                });
                return found.size() == offsets.length;
            });
        }
        return found;
    }

    private static String header(ConsumerRecord<String, String> message, String name) {
        return new String(message.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }

    @Test
    void movesUnreadableMessagesToTheDeadLetterTopic(CapturedOutput output) {
        String broken = "{\"text\": \"ABCPE0042F\", oops";
        String incomplete = "{\"event_id\": \"ABCPE0043F\"}";
        long first = send(broken);
        long second = send(incomplete);
        long empty = send(null);
        awaitDone(send(cleanPrompt("ai:good")));

        assertThat(eventIds()).containsExactly("ai:good");
        assertThat(deadLetters(first, second, empty)).isEqualTo(Map.of(
                first, "InvalidEventException " + broken,
                second, "InvalidEventException " + incomplete,
                empty, "InvalidEventException null"));
        assertThat(output).contains("Moved message at offset " + first)
                .doesNotContain("ABCPE0042F").doesNotContain("ABCPE0043F");
    }

    /** All of these are valid JSON that match the schema, but Postgres cannot store them. */
    @Test
    void movesMessagesThatPostgresCannotStoreToTheDeadLetterTopic(CapturedOutput output) {
        String nul = "\\u0000";
        List<Long> bad = List.of(
                send(cleanPrompt("ai:nul").replace("Summarise [IN_PAN]", "ABCPE0044F" + nul)),
                send(cleanPrompt("ai:unknown").replace("\"schema_version\"", "\"extra\":\"ABCPE0044F" + nul + "\",\"schema_version\"")),
                send(cleanPrompt("ai:surrogate").replace("Summarise [IN_PAN]", "ABCPE0044F\\ud800")),
                send(cleanPrompt("ai:idx").replace("ai:idx", "ai:ABCPE0044F" + nul)),
                send(read("s3:long", "xena", 1, "prod-data/" + "\u20b9".repeat(1000), null)),
                send(read("s3:nul", "xena", 1, "prod-data/KEY", null).replace("KEY", "ABCPE0044F" + nul)));
        awaitDone(send(cleanPrompt("ai:good")));

        assertThat(eventIds()).containsExactly("ai:good");
        assertThat(deadLetters(bad.toArray(Long[]::new))).hasSize(bad.size());
        // Moving a message must never put its content in the logs.
        assertThat(output).contains("SQLState 22P05").doesNotContain("ABCPE0044F");
    }

    /** If the dead-letter topic is unavailable too, the message must stay on the main topic. */
    @Test
    void keepsTheMessageWhileTheDeadLetterTopicRefusesIt(CapturedOutput output) throws Exception {
        awaitDone(send(cleanPrompt("ai:before")));
        long committed = committedOffset();
        long bad;
        long last;
        setDeadLetterMaxBytes("10");
        try {
            bad = send("not json: ABCPE0045F");
            last = send(cleanPrompt("ai:after"));
            Thread.sleep(4000);
            assertThat(committedOffset()).isEqualTo(committed);
        } finally {
            setDeadLetterMaxBytes("1048588");
        }
        awaitDone(last);

        assertThat(deadLetters(bad)).hasSize(1);
        assertThat(eventIds()).containsExactly("ai:after", "ai:before");
        assertThat(output).contains("RecordTooLargeException").doesNotContain("ABCPE0045F");
    }

    private long deadLetterCount() {
        TopicPartition letters = new TopicPartition(TOPIC + ".dlq", PARTITION);
        try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
            return admin.listOffsets(Map.of(letters, OffsetSpec.latest())).partitionResult(letters).get().offset();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Read as text, each of these bytes would become three, and the copy would be too large to move. */
    @Test
    void movesALargeBinaryMessageUnchanged() {
        byte[] binary = new byte[900_000];
        Arrays.fill(binary, (byte) 0xff);
        long before = deadLetterCount();
        send(TOPIC, binary);
        awaitDone(send(cleanPrompt("ai:good")));

        assertThat(eventIds()).containsExactly("ai:good");
        assertThat(deadLetterCount()).isEqualTo(before + 1);
        Map<String, Object> config = new HashMap<>(kafkaAdmin.getConfigurationProperties());
        try (var consumer = new KafkaConsumer<>(config, new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            TopicPartition letters = new TopicPartition(TOPIC + ".dlq", PARTITION);
            consumer.assign(List.of(letters));
            consumer.seek(letters, before);
            assertThat(consumer.poll(Duration.ofSeconds(20)).iterator().next().value()).isEqualTo(binary);
        }
    }

    @Test
    void replaysEachDeadLetterOnceEvenIfSomeWereDeleted() throws Exception {
        String brokers = String.valueOf(kafkaAdmin.getConfigurationProperties().get("bootstrap.servers"))
                .replaceAll("[\\[\\]]", "");
        ReplayDeadLetters.replay(brokers, TOPIC); // whatever other tests left behind
        awaitIdle();
        ReplayDeadLetters.replay(brokers, TOPIC);
        awaitIdle();
        jdbc.sql("TRUNCATE events CASCADE").update();

        long deleted = sendDeadLetter(cleanPrompt("ai:deleted"));
        // Written over several lines, as a person might after editing it by hand.
        sendDeadLetter(cleanPrompt("ai:one").replace(",", ",\n"));
        sendDeadLetter("still bad");
        sendDeadLetter(cleanPrompt("ai:two"));
        try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
            admin.deleteRecords(Map.of(new TopicPartition(TOPIC + ".dlq", PARTITION), RecordsToDelete.beforeOffset(deleted + 1)))
                    .all().get();
        }

        assertThat(ReplayDeadLetters.replay(brokers, TOPIC)).isEqualTo(new ReplayDeadLetters.Result(3, 0));
        awaitIdle();
        assertThat(eventIds()).containsExactly("ai:idle", "ai:one", "ai:two");
        assertThat(ReplayDeadLetters.replay(brokers, TOPIC)).as("only the one that came back").isEqualTo(new ReplayDeadLetters.Result(1, 0));
        awaitIdle();
    }

    @Test
    void readsAndReplaysEveryPartition() throws Exception {
        String brokers = String.valueOf(kafkaAdmin.getConfigurationProperties().get("bootstrap.servers"))
                .replaceAll("[\\[\\]]", "");
        for (int partition = 0; partition < 4; partition++) {
            kafka.send(TOPIC, partition, null, cleanPrompt("ai:main" + partition).getBytes(StandardCharsets.UTF_8)).join();
            kafka.send(TOPIC + ".dlq", partition, null, cleanPrompt("ai:letter" + partition).getBytes(StandardCharsets.UTF_8)).join();
        }
        ReplayDeadLetters.replay(brokers, TOPIC);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(eventIds()).contains(
                "ai:main0", "ai:main1", "ai:main2", "ai:main3", "ai:letter0", "ai:letter1", "ai:letter2", "ai:letter3"));
        ReplayDeadLetters.replay(brokers, TOPIC); // whatever other tests left behind
        awaitIdle();
    }

    @Test
    void countsStoredAndDuplicateEventsAndTheirDelay() {
        awaitIdle();
        double reads = metric("tracker_events_stored_total{action=\"OBJECT_READ\"}");
        double duplicates = metric("tracker_events_duplicate_total");
        double delays = metric("tracker_event_delay_seconds_count");
        String read = read("s3:counted", YASH_AWS, 5, "prod-data/a.csv", null);
        send(read);
        send("not an event"); // becomes a dead letter, which Kafka itself counts
        send(read);
        awaitDone(send(read("s3:counted2", YASH_AWS, 5, "prod-data/a.csv", null)));

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(metric("tracker_events_stored_total{action=\"OBJECT_READ\"}")).isEqualTo(reads + 2);
            assertThat(metric("tracker_events_duplicate_total")).isEqualTo(duplicates + 1);
            assertThat(metric("tracker_event_delay_seconds_count")).isEqualTo(delays + 3);
        });
        assertThat(metric("tracker_events_stored_total{action=\"OBJECT_DELETED\"}")).as("known from the start").isNotNaN();
    }

    @Test
    void replayFailsIfThereIsNoDeadLetterTopic() {
        String brokers = String.valueOf(kafkaAdmin.getConfigurationProperties().get("bootstrap.servers"))
                .replaceAll("[\\[\\]]", "");
        assertThatThrownBy(() -> ReplayDeadLetters.replay(brokers, "wrong")).hasMessageContaining("wrong.dlq");
    }

    private long sendDeadLetter(String message) {
        return send(TOPIC + ".dlq", message.getBytes(StandardCharsets.UTF_8));
    }

    /** Waits until everything sent so far has been handled. */
    private void awaitIdle() {
        awaitDone(send(cleanPrompt("ai:idle")));
    }

    private void setDeadLetterMaxBytes(String bytes) throws Exception {
        try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
            admin.incrementalAlterConfigs(Map.of(new ConfigResource(ConfigResource.Type.TOPIC, TOPIC + ".dlq"),
                    List.of(new AlterConfigOp(new ConfigEntry("max.message.bytes", bytes), AlterConfigOp.OpType.SET))))
                    .all().get();
        }
    }

    @Test
    void scansFileContentThatContainsNul() {
        String upload = upload("s3:up", "xena", 0, "prod-data/nul.txt", "v1", List.of("\0", "ABCPE1234F", "\0"));
        awaitDone(send(upload));
        scanAll();

        assertThat(jdbc.sql("SELECT distinct_count FROM findings").query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void retriesUntilTheDatabaseWorksAndBlocksLaterMessages(CapturedOutput output) throws InterruptedException {
        awaitDone(send(cleanPrompt("ai:before")));
        long committed = committedOffset();
        long letters = deadLetterCount();

        // The last insert for a prompt fails, so this also shows that nothing is half stored.
        jdbc.sql("ALTER TABLE alerts RENAME TO alerts_away").update();
        long last;
        long blocked;
        try {
            blocked = send(prompt("ai:1", 2, "BLOCK", "pan-in-prompt", pans(0, 5)));
            last = send(cleanPrompt("ai:2"));
            // Longer than the few attempts a bad message gets, so an outage treated as one is noticed.
            Thread.sleep(8000);
            assertThat(committedOffset()).isEqualTo(committed);
            assertThat(deadLetterCount()).isEqualTo(letters);
            assertThat(eventIds()).containsExactly("ai:before");
        } finally {
            jdbc.sql("ALTER TABLE alerts_away RENAME TO alerts").update();
        }
        awaitDone(last);

        assertThat(output).contains("failed at offset " + blocked).contains("SQLState 42P01");
        assertThat(eventIds()).containsExactly("ai:1", "ai:2", "ai:before");
        assertThat(count("alerts")).isEqualTo(1);
    }

    @Test
    void storesAndLogsNoPersonalDataAndNoText(CapturedOutput output) {
        String sentence = "The merger with Example Ltd is planned for the third quarter. ";
        List<String> values = List.of("ABCPE1234F", "999999990019", "4111111111111111", sentence.repeat(3), "Nobody may know this. ".repeat(20));
        send(upload("s3:up", "xena", 0, "public-site/a.csv", "v1", values));
        send(read("s3:read", YASH_AWS, 5, "public-site/a.csv", null));
        send(upload("s3:again", YASH_AWS, 6, "team-data/a.csv", "v1", values));
        awaitDone(send(prompt("ai:p", 10, "REDACT", "pan-in-prompt", values.subList(0, 1))));
        scanAll();

        assertThat(count("fingerprints")).isEqualTo(7);
        assertThat(links()).hasSize(1);
        StringBuilder database = new StringBuilder();
        for (String table : List.of("events", "artifacts", "findings", "fingerprints", "content_codes",
                "object_reads", "lineage_edges", "alerts")) {
            assertThat(count(table)).as(table).isPositive();
            jdbc.sql("SELECT t::text FROM " + table + " t").query(String.class).list().forEach(database::append);
        }
        assertThat(output).contains("Processed event s3:up");
        for (String secret : List.of(values.get(0), values.get(1), values.get(2), "merger", "Nobody may know")) {
            assertThat(database).doesNotContainIgnoringCase(secret);
            assertThat(output.getAll()).doesNotContainIgnoringCase(secret);
        }
    }
}
