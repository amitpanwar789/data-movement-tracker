package com.datamovement.processor.ingest;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class ScanRetryIT extends IntegrationTest {

    @Autowired
    private EventRepository repository;

    /** An upload whose content cannot be fetched yet. */
    private String uploadWithoutContent(String id, String path) {
        return upload(id, "xena", 0, path, "v1", List.of()).replace("\"v1\"", "\"v2\"");
    }

    private void makeDue() {
        jdbc.sql("UPDATE artifacts SET next_scan_at = now() WHERE next_scan_at IS NOT NULL").update();
    }

    private Map<String, Object> scanOf(String eventId) {
        return jdbc.sql("SELECT scan_status, scan_attempts, next_scan_at > now() AS waiting FROM artifacts WHERE event_id = :id")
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
        scanAll();
        assertThat(scanOf("s3:up")).as("not due yet").containsEntry("scan_attempts", 1);

        makeDue();
        scanAll();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "SCANNED").containsEntry("waiting", null);
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
        assertThat(count("alerts")).isEqualTo(2);

        makeDue();
        scanAll();
        assertThat(count("alerts")).isEqualTo(2);
    }

    /** An upgrade can make it necessary to read all files again (V6__file_content.sql). */
    @Test
    void aFileThatIsReadAgainKeepsItsAlertAndItsLink() {
        process(upload("s3:up", "xena", 0, "public-site/a.csv", "v1", pans(0, 50)), read("s3:read", YASH_AWS, 5, "public-site/a.csv", null),
                upload("s3:copy", YASH_AWS, 10, "public-site/b.csv", "v1", pans(0, 50)));
        jdbc.sql("DELETE FROM content_codes").update();
        jdbc.sql("UPDATE artifacts SET scan_status = 'PENDING', scan_attempts = 0, next_scan_at = now()").update();
        scanAll();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "SCANNED").containsEntry("scan_attempts", 1);
        assertThat(count("content_codes")).isPositive();
        assertThat(count("alerts")).isEqualTo(2);
        assertThat(links()).isEqualTo(Map.of("s3:copy", "s3:up SAME_CONTENT HIGH"));
    }

    /** The service died three times while it was at work on this file, so maybe because of it. */
    @Test
    void aFileThatNeverCameToAnEndGetsOnlyItsHash() {
        saveUnread(upload("s3:up", "xena", 0, "prod-data/a.csv", "v1", pans(0, 50)));
        jdbc.sql("UPDATE artifacts SET scan_attempts = 3").update();
        scanAll();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "HASH_ONLY").containsEntry("scan_attempts", 4);
    }

    /** Failed downloads say nothing about the content, however many there were. */
    @Test
    void aFileThatCouldNotBeFetchedForLongIsStillRead() {
        save(uploadWithoutContent("s3:up", "prod-data/late.csv"));
        for (int i = 0; i < 5; i++) {
            makeDue();
            scanAll();
        }
        putFile("prod-data/late.csv", "v2", pans(0, 50));
        makeDue();
        scanAll();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "SCANNED").containsEntry("scan_attempts", 7);
    }

    /** The first attempt was 5 minutes ago, and nobody ever heard of it again. */
    @Test
    void aFileWhoseWorkerDiedIsReadByAnother() {
        saveUnread(upload("s3:up", "xena", 0, "public-site/a.csv", "v1", pans(0, 50)));
        jdbc.sql("UPDATE artifacts SET scan_attempts = 1, next_scan_at = now() + interval '1 minute'").update();
        scanAll();
        assertThat(scanOf("s3:up")).as("may still be at work").containsEntry("scan_status", "PENDING");

        jdbc.sql("UPDATE artifacts SET next_scan_at = now()").update();
        scanAll();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "SCANNED").containsEntry("scan_attempts", 2);
        assertThat(count("alerts")).isEqualTo(1);
    }

    @Test
    void aClaimIsExtendedOnlyWhileTheFileIsNotDone() {
        saveUnread(upload("s3:up", "xena", 0, "prod-data/a.csv", "v1", pans(0, 5)));
        List<UUID> files = List.of(UUID.fromString(artifactId("s3:up")));
        repository.extendClaims(files);
        assertThat(scans.scanNext()).as("another worker is at work").isFalse();
        makeDue();
        scanAll();
        repository.extendClaims(files);
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "SCANNED").containsEntry("waiting", null);
    }

    @Test
    void newFilesComeBeforeThoseThatFailed() {
        save(uploadWithoutContent("s3:broken", "prod-data/never.csv"));
        makeDue();
        saveUnread(upload("s3:new", "xena", 1, "prod-data/new.csv", "v1", pans(0, 5)));
        assertThat(scans.scanNext()).isTrue();
        assertThat(scanOf("s3:new")).containsEntry("scan_status", "SCANNED");
        assertThat(scanOf("s3:broken")).containsEntry("scan_attempts", 1);
    }

    @Test
    void aMissingFileIsTriedLessOftenButNeverGivenUp() {
        process(uploadWithoutContent("s3:up", "prod-data/never.csv"));
        makeDue();
        scanAll();
        assertThat(scanOf("s3:up")).containsEntry("scan_status", "FAILED").containsEntry("scan_attempts", 2)
                .containsEntry("waiting", true);

        jdbc.sql("UPDATE artifacts SET scan_attempts = 100000").update();
        makeDue();
        scanAll();
        assertThat(scanOf("s3:up")).containsEntry("scan_attempts", 100001).containsEntry("waiting", true);
        assertThat(jdbc.sql("SELECT next_scan_at <= now() + interval '1 hour' FROM artifacts").query(Boolean.class).single()).isTrue();
    }
}
