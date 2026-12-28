package com.datamovement.processor.ingest;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.datamovement.processor.IntegrationTest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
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

    @Autowired
    private KafkaTemplate<String, String> kafka;
    @Autowired
    private KafkaAdmin kafkaAdmin;

    /** Returns the offset of the message. */
    private long send(String message) {
        return kafka.send(TOPIC, "key", message).join().getRecordMetadata().offset();
    }

    /** The offset the processor would continue from after a restart. */
    private long committedOffset() {
        try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
            Map<TopicPartition, OffsetAndMetadata> offsets =
                    admin.listConsumerGroupOffsets("processor").partitionsToOffsetAndMetadata().get();
            OffsetAndMetadata offset = offsets.get(new TopicPartition(TOPIC, 0));
            return offset == null ? 0 : offset.offset();
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitDone(long offset) {
        await().atMost(Duration.ofSeconds(30)).until(() -> committedOffset() == offset + 1);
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

        assertThat(count("events")).isEqualTo(3);
        assertThat(count("artifacts")).isEqualTo(2);
        assertThat(count("object_reads")).isEqualTo(1);
        assertThat(count("alerts")).isEqualTo(2);
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
    }

    @Test
    void skipsUnreadableMessages(CapturedOutput output) {
        long bad = send("{\"text\": \"ABCPE0042F\", oops");
        long invalid = send("{\"event_id\": \"ABCPE0043F\"}");
        kafka.send(TOPIC, "key", null).join();
        awaitDone(send(cleanPrompt("ai:good")));

        assertThat(eventIds()).containsExactly("ai:good");
        assertThat(output).contains("Skipped invalid message at offset " + bad)
                .contains("Skipped invalid message at offset " + invalid)
                .doesNotContain("ABCPE0042F").doesNotContain("ABCPE0043F");
    }

    /** All of these are valid JSON that match the schema, but Postgres cannot store them. */
    @Test
    void skipsMessagesThatPostgresCannotStore(CapturedOutput output) {
        String nul = "\\u0000";
        long first = send(cleanPrompt("ai:nul").replace("Summarise [IN_PAN]", "ABCPE0044F" + nul));
        send(cleanPrompt("ai:unknown").replace("\"schema_version\"", "\"extra\":\"ABCPE0044F" + nul + "\",\"schema_version\""));
        send(cleanPrompt("ai:surrogate").replace("Summarise [IN_PAN]", "ABCPE0044F\\ud800"));
        send(cleanPrompt("ai:idx").replace("ai:idx", "ai:ABCPE0044F" + nul));
        send(read("s3:long", "xena", 1, "prod-data/" + "\u20b9".repeat(1000), null));
        send(read("s3:nul", "xena", 1, "prod-data/KEY", null).replace("KEY", "ABCPE0044F" + nul));
        awaitDone(send(cleanPrompt("ai:good")));

        assertThat(eventIds()).containsExactly("ai:good");
        assertThat(output).contains("Skipped message that the database cannot store at offset " + first)
                .doesNotContain("ABCPE0044F");
    }

    @Test
    void scansFileContentThatContainsNul() {
        String upload = upload("s3:up", "xena", 0, "prod-data/nul.txt", "v1", List.of("\0", "ABCPE1234F", "\0"));
        awaitDone(send(upload));

        assertThat(jdbc.sql("SELECT distinct_count FROM findings").query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void retriesUntilTheDatabaseWorksAndBlocksLaterMessages(CapturedOutput output) throws InterruptedException {
        awaitDone(send(cleanPrompt("ai:before")));
        long committed = committedOffset();

        // The last insert for a prompt fails, so this also shows that nothing is half stored.
        jdbc.sql("ALTER TABLE alerts RENAME TO alerts_away").update();
        long last;
        long blocked;
        try {
            blocked = send(prompt("ai:1", 2, "BLOCK", "pan-in-prompt", pans(0, 5)));
            last = send(cleanPrompt("ai:2"));
            Thread.sleep(3000);
            assertThat(committedOffset()).isEqualTo(committed);
            assertThat(eventIds()).containsExactly("ai:before");
        } finally {
            jdbc.sql("ALTER TABLE alerts_away RENAME TO alerts").update();
        }
        awaitDone(last);

        assertThat(output).contains("Retrying offset " + blocked).contains("SQLState 42P01");
        assertThat(eventIds()).containsExactly("ai:1", "ai:2", "ai:before");
        assertThat(count("alerts")).isEqualTo(1);
    }

    @Test
    void storesAndLogsNoRawPii(CapturedOutput output) {
        List<String> values = List.of("ABCPE1234F", "999999990019", "4111111111111111");
        send(upload("s3:up", "xena", 0, "public-site/a.csv", "v1", values));
        send(read("s3:read", YASH_AWS, 5, "public-site/a.csv", null));
        send(upload("s3:again", YASH_AWS, 6, "team-data/a.csv", "v1", values));
        awaitDone(send(prompt("ai:p", 10, "REDACT", "pan-in-prompt", values.subList(0, 1))));

        assertThat(count("fingerprints")).isEqualTo(7);
        assertThat(links()).hasSize(1);
        StringBuilder database = new StringBuilder();
        for (String table : List.of("events", "artifacts", "findings", "fingerprints", "object_reads",
                "lineage_edges", "alerts")) {
            assertThat(count(table)).as(table).isPositive();
            jdbc.sql("SELECT t::text FROM " + table + " t").query(String.class).list().forEach(database::append);
        }
        assertThat(output).contains("Processed event s3:up");
        for (String value : values) {
            assertThat(database).doesNotContainIgnoringCase(value);
            assertThat(output.getAll()).doesNotContainIgnoringCase(value);
        }
    }
}
