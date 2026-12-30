package com.datamovement.processor.lineage;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

/** Real files of many types, from the event to the link. */
class FileTypesIT extends IntegrationTest {

    @Autowired
    private LineageService lineage;

    private Map<String, Object> scanOf(String eventId) {
        return jdbc.sql("SELECT scan_status, scan_reason, media_type, sha256 IS NOT NULL AS hashed FROM artifacts WHERE event_id = :id")
                .param("id", eventId).query().singleRow();
    }

    @Test
    void aWordFileThatComesBackAsAnEditedPdf() {
        process(uploadSample("s3:up", "xena", 0, "prod-data/policy.docx", "report.docx"),
                uploadSample("s3:trip", "xena", 0, "prod-data/trip.docx", "other.docx"),
                read("s3:r1", YASH_AWS, 5, "prod-data/policy.docx", null),
                read("s3:r2", YASH_AWS, 6, "prod-data/trip.docx", null),
                uploadSample("s3:final", YASH_AWS, 30, "public-site/final.pdf", "report-edited.pdf"));

        assertThat(links()).isEqualTo(Map.of("s3:final", "s3:up SIMILAR_CONTENT PROBABLE"));
        assertThat(evidenceFor("s3:final")).containsEntry("read_event_id", "s3:r1").containsEntry("compared", "TEXT")
                .hasEntrySatisfying("share_of_new", share -> assertThat((double) share).isBetween(0.85, 0.92));
    }

    /** Files whose content cannot be compared are still recognised when they come back unchanged. */
    @ParameterizedTest
    @CsvSource({"scan.png, NO_TEXT, image/png", "tone.mp3, NO_TEXT, audio/mpeg", "scan.pdf, NO_TEXT, application/pdf",
        "locked.pdf, LOCKED, application/pdf", "damaged.pdf, DAMAGED, application/pdf"})
    void anUnchangedFileOfAnyTypeIsLinked(String sample, String reason, String type) {
        process(uploadSample("s3:up", "xena", 0, "prod-data/a", sample), read("s3:read", YASH_AWS, 5, "prod-data/a", null),
                uploadSample("s3:same", YASH_AWS, 10, "team-data/holiday.jpg", sample),
                uploadSample("s3:other", YASH_AWS, 11, "team-data/b", sample.equals("scan.png") ? "tone.mp3" : "scan.png"));

        assertThat(scanOf("s3:up")).isEqualTo(Map.of("scan_status", "HASH_ONLY", "scan_reason", reason, "media_type", type, "hashed", true));
        assertThat(links()).isEqualTo(Map.of("s3:same", "s3:up SAME_CONTENT HIGH"));
    }

    /** Data lakes are full of empty marker files. They all have the same content, and nothing to do with each other. */
    @Test
    void emptyFilesAreNotCopiesOfEachOther() {
        process(upload("s3:up", "xena", 0, "prod-data/_SUCCESS", "v1", new byte[0]), read("s3:read", YASH_AWS, 5, "prod-data/_SUCCESS", null),
                upload("s3:child", YASH_AWS, 10, "team-data/_SUCCESS", "v1", new byte[0]));
        assertThat(scanOf("s3:up")).containsEntry("scan_reason", "EMPTY").containsEntry("hashed", false);
        assertThat(links()).isEmpty();
    }

    /** Codes of two keys say nothing about each other, so there must be no link, and also no error. */
    @Test
    void codesMadeWithAnotherKeyAreNotCompared() {
        process(uploadSample("s3:up", "xena", 0, "prod-data/a", "report.docx"));
        jdbc.sql("UPDATE content_codes SET key_id = 'old key'").update();
        process(read("s3:read", YASH_AWS, 5, "prod-data/a", null), uploadSample("s3:child", YASH_AWS, 10, "team-data/b", "report-edited.pdf"));
        assertThat(links()).isEmpty();
    }

    @Test
    void findsPersonalDataInsideACompressedFile() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(String.join("\n", pans(0, 12)).getBytes());
        }
        process(upload("s3:up", "xena", 0, "public-site/backup.gz", "v1", bytes.toByteArray()));
        assertThat(jdbc.sql("SELECT distinct_count FROM findings").query(Integer.class).single()).isEqualTo(12);
        assertThat(count("alerts")).isOne();
    }

    @Test
    void theApiSaysThatAFileIsNotReadYet() {
        saveUnread(uploadSample("s3:up", "xena", 0, "prod-data/a", "report.docx"));
        UUID id = UUID.fromString(artifactId("s3:up"));
        assertThat(lineage.getLineage(id).pending()).isTrue();
        assertThat(count("link_todo")).isZero();
        linkAll();
        assertThat(lineage.getLineage(id).pending()).isFalse();
    }

    /** The new file is ready, but the one it came from is not. "No known source" would be wrong for a moment. */
    @Test
    void theApiSaysThatAPossibleSourceIsNotHandledYet() {
        process(read("s3:read", YASH_AWS, 5, "prod-data/a", null), uploadSample("s3:child", YASH_AWS, 10, "team-data/b", "report.pdf"));
        UUID child = UUID.fromString(artifactId("s3:child"));
        assertThat(lineage.getLineage(child).pending()).isFalse();
        saveUnread(uploadSample("s3:other", "xena", 0, "prod-data/not-downloaded", "report.docx"));
        assertThat(lineage.getLineage(child).pending()).isFalse();
        saveUnread(uploadSample("s3:up", "xena", 0, "prod-data/a", "report.docx"));
        assertThat(lineage.getLineage(child).pending()).as("not read").isTrue();
        scanAll();
        assertThat(lineage.getLineage(child).pending()).as("read, but not linked").isTrue();
        linkAll();
        LineageGraph graph = lineage.getLineage(child);
        assertThat(graph.pending()).isFalse();
        assertThat(graph.edges()).hasSize(1);
    }

    @Test
    void theApiSaysThatTheSourceOfACopyIsNotHandledYet() {
        putFile("team-data/copy", "v1", pans(0, 5));
        process(copy("s3:copy", 5, "prod-data/a", null, "team-data/copy", "v1"));
        UUID copy = UUID.fromString(artifactId("s3:copy"));
        assertThat(lineage.getLineage(copy).pending()).isFalse();
        saveUnread(uploadSample("s3:up", "xena", 0, "prod-data/a", "report.docx"));
        assertThat(lineage.getLineage(copy).pending()).isTrue();
        linkAll();
        assertThat(lineage.getLineage(copy)).satisfies(graph -> assertThat(graph.pending()).isFalse(), graph -> assertThat(graph.edges()).hasSize(1));
    }

    /** The graph of the last file also shows the one before it, and that one may still get a source. */
    @Test
    void theApiLooksAtEveryShownFile() {
        process(read("s3:r1", "rahul", 5, "prod-data/a", null), uploadSample("s3:middle", "rahul", 10, "team-data/b", "report.pdf"),
                read("s3:r2", YASH_AWS, 15, "team-data/b", null), uploadSample("s3:last", YASH_AWS, 20, "team-data/c", "report-edited.pdf"));
        UUID last = UUID.fromString(artifactId("s3:last"));
        assertThat(lineage.getLineage(last)).satisfies(graph -> assertThat(graph.pending()).isFalse(), graph -> assertThat(graph.edges()).hasSize(1));
        saveUnread(uploadSample("s3:up", "xena", 0, "prod-data/a", "report.docx"));
        assertThat(lineage.getLineage(last).pending()).isTrue();
        linkAll();
        assertThat(lineage.getLineage(last)).satisfies(graph -> assertThat(graph.pending()).isFalse(), graph -> assertThat(graph.edges()).hasSize(2));
    }

    @Test
    void aReadOnlyConcernsFilesThatCouldComeFromIt() {
        process(uploadSample("s3:up", "xena", 0, "prod-data/a", "report.docx"),
                uploadSample("s3:pdf", YASH_AWS, 10, "team-data/pdf", "report-edited.pdf"),
                uploadSample("s3:trip", YASH_AWS, 11, "team-data/trip", "other.docx"),
                uploadSample("s3:slides", YASH_AWS, 12, "team-data/slides", "slides.pptx"),
                uploadSample("s3:image", YASH_AWS, 13, "team-data/image", "scan.png"));
        save(read("s3:read", YASH_AWS, 5, "prod-data/a", null));
        linker.linkNext();
        assertThat(jdbc.sql("SELECT a.event_id FROM link_todo t JOIN artifacts a ON a.id = t.item_id ORDER BY 1").query(String.class).list())
                .isEqualTo(List.of("s3:pdf", "s3:slides"));
        assertThat(links()).containsOnlyKeys("s3:pdf", "s3:slides");
    }
}
