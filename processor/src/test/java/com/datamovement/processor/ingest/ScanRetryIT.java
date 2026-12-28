package com.datamovement.processor.ingest;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class ScanRetryIT extends IntegrationTest {

    @Autowired
    private ScanRetrier retrier;
    @Autowired
    private TransactionTemplate transaction;

    /** An upload whose content cannot be fetched yet. */
    private String uploadWithoutContent(String id, String path) {
        return upload(id, "xena", 0, path, "v1", List.of()).replace("\"v1\"", "\"v2\"");
    }

    private void makeDue() {
        jdbc.sql("UPDATE artifacts SET next_scan_at = now() WHERE next_scan_at IS NOT NULL").update();
    }

    private Map<String, Object> scanOf(String eventId) {
        return jdbc.sql("SELECT scan_status, scan_retries, next_scan_at > now() AS waiting FROM artifacts WHERE event_id = :id")
                .param("id", eventId).query().singleRow();
    }

    @Test
    void aLateScanCreatesTheAlertAndTheLinkThatWereMissing() {
        process(uploadWithoutContent("s3:up", "public-site/late.csv"),
                read("s3:read", YASH_AWS, 5, "public-site/late.csv", null),
                prompt("ai:p", 10, "BLOCK", "pan-in-prompt", pans(0, 40)));
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "FAILED").containsEntry("waiting", true);
        assertThat(links()).isEmpty();
        assertThat(count("alerts")).isEqualTo(1);

        putFile("public-site/late.csv", "v2", pans(0, 50));
        retrier.retryDueScans();
        assertThat(scanOf("s3:up")).as("not due yet").containsEntry("scan_retries", 0);

        makeDue();
        retrier.retryDueScans();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "SCANNED").containsEntry("waiting", null);
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
        assertThat(count("alerts")).isEqualTo(2);

        makeDue();
        retrier.retryDueScans();
        assertThat(count("alerts")).isEqualTo(2);
    }

    @Test
    void aMissingFileIsTriedLessOftenButNeverGivenUp() {
        process(uploadWithoutContent("s3:up", "prod-data/never.csv"));
        makeDue();
        retrier.retryDueScans();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "FAILED").containsEntry("scan_retries", 1)
                .containsEntry("waiting", true);

        jdbc.sql("UPDATE artifacts SET scan_retries = 100000").update();
        makeDue();
        retrier.retryDueScans();
        assertThat(scanOf("s3:up")).containsEntry("scan_retries", 100001).containsEntry("waiting", true);
        assertThat(jdbc.sql("SELECT next_scan_at <= now() + interval '1 hour' FROM artifacts").query(Boolean.class).single()).isTrue();
    }

    /** The read is stored but not committed when the prompt arrives on another thread. */
    @Test
    void eventsStoredAtTheSameMomentAreStillLinked() throws Exception {
        process(upload("s3:up", "xena", 0, "prod-data/race.csv", "v1", pans(0, 50)));
        CompletableFuture<Void> other = transaction.execute(status -> {
            process(read("s3:read", YASH_AWS, 5, "prod-data/race.csv", null));
            CompletableFuture<Void> started = CompletableFuture.runAsync(
                    () -> process(prompt("ai:p", 10, "BLOCK", "pan-in-prompt", pans(0, 40))));
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return started;
        });
        other.get(30, TimeUnit.SECONDS);
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
    }
}
