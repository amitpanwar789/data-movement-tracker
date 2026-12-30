package com.datamovement.processor.lineage;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

/** Each rule of HLD section 7 and each row of the recalculation table in 7.4. */
class LineageIT extends IntegrationTest {

    private static final String FILE = "prod-data/customers.csv";

    @Autowired
    private LineageService lineage;

    private String uploadCustomers() {
        return upload("s3:up", "xena", 0, FILE, "v1", pans(0, 100));
    }

    private String yashReads(int minute) {
        return read("s3:read", YASH_AWS, minute, FILE, "v1");
    }

    private String yashUploads(int minute, List<String> values) {
        return upload("s3:child", YASH_AWS, minute, "team-data/mine.csv", "v1", values);
    }

    private static List<String> join(List<String> first, List<String> second) {
        return Stream.concat(first.stream(), second.stream()).toList();
    }

    // ---- Choosing the parent (7.2)

    @Test
    void linksCopiesInAChain() {
        process(uploadCustomers(),
                copy("s3:c1", 1, FILE, null, "team-data/temp.csv", "v1"),
                copy("s3:c2", 2, "team-data/temp.csv", "v1", "public-site/out.csv", "v1"));

        assertThat(links()).isEqualTo(Map.of(
                "s3:c1", "s3:up DIRECT_COPY CERTAIN",
                "s3:c2", "s3:c1 DIRECT_COPY CERTAIN"));
        assertThat(evidenceFor("s3:c1")).isEqualTo(Map.of("copy_source", FILE));
    }

    @Test
    void linksAnIdenticalReupload() {
        process(uploadCustomers(), yashReads(5), yashUploads(10, pans(0, 100)));

        assertThat(links()).isEqualTo(Map.of("s3:child", "s3:up SAME_CONTENT HIGH"));
        assertThat(evidenceFor("s3:child"))
                .isEqualTo(Map.of("read_event_id", "s3:read", "read_at", "2027-01-04T10:05:00Z"));
    }

    @Test
    void linksAModifiedReupload() {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 500)), yashReads(5),
                yashUploads(10, join(pans(0, 290), pans(1000, 1010))));

        assertThat(links()).isEqualTo(Map.of("s3:child", "s3:up SIMILAR_CONTENT PROBABLE"));
        assertThat(evidenceFor("s3:child"))
                .containsEntry("read_event_id", "s3:read").containsEntry("read_at", "2027-01-04T10:05:00Z")
                .containsEntry("compared", "TEXT").containsKeys("shared_pieces", "new_pieces", "old_pieces")
                .hasEntrySatisfying("share_of_new", share -> assertThat((double) share).isBetween(0.94, 0.98))
                .hasEntrySatisfying("share_of_old", share -> assertThat((double) share).isBetween(0.56, 0.60));
    }

    /** The values are in another order, so the text is different. */
    @Test
    void personalDataStillLinksWhatTheTextCannot() {
        process(upload("s3:up", "xena", 0, FILE, "v1", pans(0, 500)), yashReads(5),
                yashUploads(10, join(pans(0, 290).reversed(), pans(1000, 1010))));

        assertThat(links()).isEqualTo(Map.of("s3:child", "s3:up PII_OVERLAP PROBABLE"));
        assertThat(evidenceFor("s3:child")).isEqualTo(Map.of(
                "read_event_id", "s3:read", "read_at", "2027-01-04T10:05:00Z",
                "shared_values", 290, "child_values", 300, "containment", 290.0 / 300));
    }

    @Test
    void linksAPromptAcrossTheTwoIdentitiesOfOnePerson() {
        process(uploadCustomers(), yashReads(5), prompt("ai:p", 17, "BLOCK", "pan-in-prompt", pans(0, 40)));

        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
        assertThat(evidenceFor("ai:p")).containsEntry("containment", 1.0);
    }

    @ParameterizedTest
    @CsvSource({
        "9,  0,  false", // 9 shared values
        "10, 0,  true",
        "10, 10, true",  // containment exactly 0.5
        "10, 11, false", // just under 0.5
    })
    void appliesBothThresholds(int shared, int others, boolean linked) {
        process(uploadCustomers(), yashReads(5), yashUploads(10, join(pans(0, shared), pans(1000, 1000 + others))));
        assertThat(links().containsKey("s3:child")).isEqualTo(linked);
    }

    @Test
    void doesNotLinkUnrelatedOrEmptyData() {
        process(uploadCustomers(), yashReads(5), yashUploads(10, pans(1000, 1300)),
                prompt("ai:clean", 11, "ALLOW", null, List.of()),
                upload("s3:nopii", YASH_AWS, 12, "team-data/notes.txt", "v1", List.of("hello")));
        assertThat(links()).isEmpty();
    }

    @Test
    void doesNotLinkWithoutARead() {
        process(uploadCustomers(), read("s3:r", "rahul", 5, FILE, "v1"), yashUploads(10, pans(0, 100)));
        assertThat(links()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"0, true", "1, true", "1440, true", "1441, false", "-1, false"})
    void looksAtReadsInThe24HoursBeforeTheChild(int minutesFromReadToChild, boolean linked) {
        process(uploadCustomers(), yashReads(5), yashUploads(5 + minutesFromReadToChild, pans(0, 50)));
        assertThat(links().containsKey("s3:child")).isEqualTo(linked);
    }

    @Test
    void parentMustBeCreatedStrictlyBeforeTheChild() {
        process(uploadCustomers(), read("s3:read", YASH_AWS, 0, FILE, "v1"), yashUploads(0, pans(0, 100)));
        assertThat(links()).isEmpty();
    }

    @Test
    void prefersSameContentThenContainmentThenTheLatestRead() {
        process(upload("s3:same", "xena", 0, "prod-data/same.csv", "v1", pans(0, 20)),
                upload("s3:most", "xena", 0, "prod-data/most.csv", "v1", pans(0, 19)),
                upload("s3:old", "xena", 0, "prod-data/old.csv", "v1", pans(0, 15)),
                upload("s3:new", "xena", 0, "prod-data/new.csv", "v1", pans(0, 15)),
                read("s3:r2", YASH_AWS, 6, "prod-data/old.csv", "v1"),
                read("s3:r1", YASH_AWS, 7, "prod-data/new.csv", "v1"),
                yashUploads(10, pans(0, 20)));
        assertThat(links()).containsEntry("s3:child", "s3:new PII_OVERLAP PROBABLE");

        process(read("s3:r3", YASH_AWS, 5, "prod-data/most.csv", "v1"));
        assertThat(links()).containsEntry("s3:child", "s3:most PII_OVERLAP PROBABLE");

        process(read("s3:r4", YASH_AWS, 4, "prod-data/same.csv", "v1"));
        assertThat(links()).containsEntry("s3:child", "s3:same SAME_CONTENT HIGH");
    }

    @Test
    void evidenceNamesTheLatestReadOfTheParent() {
        process(uploadCustomers(), yashReads(5), read("s3:read2", YASH_AWS, 8, FILE, null), yashUploads(10, pans(0, 50)));
        assertThat(evidenceFor("s3:child")).containsEntry("read_event_id", "s3:read2");
    }

    // ---- Copies never fall back to guessing

    @Test
    void copyDoesNotFallBackToInference() {
        putFile("team-data/copy.csv", "v1", pans(0, 100));
        process(uploadCustomers(), read("s3:read", "rahul", 5, FILE, "v1"),
                copy("s3:copy", 10, "prod-data/unknown.csv", null, "team-data/copy.csv", "v1"));
        assertThat(links()).isEmpty();
    }

    @Test
    void aFileThatCannotBeFetchedCountsForCopiesOnly() {
        process(copy("s3:failed", 2, "prod-data/none.csv", null, "team-data/none.csv", "v1"), // no file was written
                copy("s3:copy", 3, "team-data/none.csv", "v1", "team-data/none2.csv", "v1"),
                read("s3:read", YASH_AWS, 5, "team-data/none.csv", "v1"),
                yashUploads(10, pans(0, 50)));

        assertThat(jdbc.sql("SELECT scan_status FROM artifacts WHERE event_id = 's3:failed'").query(String.class).single()).isEqualTo("FAILED");
        assertThat(links()).isEqualTo(Map.of("s3:copy", "s3:failed DIRECT_COPY CERTAIN"));
    }

    // ---- Finding a file version (7.1)

    @ParameterizedTest
    @CsvSource({"9, s3:v1", "10, s3:v2", "15, s3:v2", "20, s3:v3"})
    void copyWithoutAVersionUsesTheNewestVersionAtThatTime(int minute, String parent) {
        process(upload("s3:v1", "xena", 0, FILE, "v1", pans(0, 10)),
                upload("s3:v2", "xena", 10, FILE, "v2", pans(0, 10)),
                upload("s3:v3", "xena", 20, FILE, "v3", pans(0, 10)),
                copy("s3:copy", minute, FILE, null, "team-data/copy.csv", "v1"));
        assertThat(links()).isEqualTo(Map.of("s3:copy", parent + " DIRECT_COPY CERTAIN"));
    }

    @Test
    void readWithoutAVersionUsesTheNewestVersionAtThatTime() {
        process(upload("s3:v1", "xena", 0, FILE, "v1", pans(0, 50)),
                upload("s3:v2", "xena", 8, FILE, "v2", pans(0, 50)),
                read("s3:read", YASH_AWS, 5, FILE, null),
                yashUploads(10, pans(0, 40)));
        assertThat(links()).isEqualTo(Map.of("s3:child", "s3:v1 SIMILAR_CONTENT PROBABLE"));
    }

    @Test
    void explicitVersionThatIsNotStoredMakesNoLink() {
        process(uploadCustomers(),
                copy("s3:copy", 5, FILE, "v0", "team-data/copy.csv", "v1"),
                read("s3:read", YASH_AWS, 5, FILE, "v0"),
                yashUploads(10, pans(0, 100)));
        assertThat(links()).isEmpty();
    }

    @Test
    void overwritingAFileLinksTheNewVersionToTheOldOne() {
        process(uploadCustomers(), read("s3:read", YASH_AWS, 5, FILE, null),
                upload("s3:v2", YASH_AWS, 10, FILE, "v2", pans(0, 90)));
        assertThat(links()).isEqualTo(Map.of("s3:v2", "s3:up SIMILAR_CONTENT PROBABLE"));
    }

    @Test
    void readAndOverwriteInTheSameSecondStillFindTheOldVersion() {
        process(uploadCustomers(), read("s3:read", YASH_AWS, 5, FILE, null),
                upload("s3:v2", YASH_AWS, 5, FILE, "v2", pans(0, 90)));
        assertThat(links()).isEqualTo(Map.of("s3:v2", "s3:up SIMILAR_CONTENT PROBABLE"));
    }

    /** Somebody's own new version must not be taken for the one that they read, whichever event is last. */
    @ParameterizedTest
    @CsvSource({"0,1,2", "0,2,1", "1,0,2", "1,2,0", "2,0,1", "2,1,0"})
    void readAndOverwriteInTheSameSecondInAnyOrder(int first, int second, int third) {
        List<String> events = List.of(
                upload("s3:v1", "xena", 0, "prod-data/a.csv", "v1", pans(0, 20)),
                read("s3:read", YASH_AWS, 5, "prod-data/a.csv", null),
                upload("s3:v2", YASH_AWS, 5, "prod-data/a.csv", "v2", pans(0, 20)));
        for (int next : List.of(first, second, third)) {
            process(events.get(next));
        }
        assertThat(links()).isEqualTo(Map.of("s3:v2", "s3:v1 SAME_CONTENT HIGH"));
    }

    @Test
    void copyingAFileOntoItselfLinksToThePreviousVersion() {
        process(uploadCustomers(), copy("s3:copy", 5, FILE, null, FILE, "v2"));
        assertThat(links()).isEqualTo(Map.of("s3:copy", "s3:up DIRECT_COPY CERTAIN"));
    }

    // ---- Recalculation when something arrives late (7.4)

    @Test
    void lateReadLinksLaterArtifacts() {
        process(uploadCustomers(), prompt("ai:p", 17, "BLOCK", "pan-in-prompt", pans(0, 40)));
        assertThat(links()).isEmpty();

        process(yashReads(5));
        assertThat(links()).isEqualTo(Map.of("ai:p", "s3:up PII_OVERLAP PROBABLE"));
    }

    @ParameterizedTest
    @CsvSource({"1440, true", "1441, false"})
    void lateReadReaches24HoursAhead(int minutesFromReadToChild, boolean linked) {
        process(uploadCustomers(), yashUploads(5 + minutesFromReadToChild, pans(0, 50)), yashReads(5));
        assertThat(links().containsKey("s3:child")).isEqualTo(linked);
    }

    @ParameterizedTest
    @CsvSource({"1440, true", "1441, false"})
    void lateUploadReachesArtifacts24HoursAfterARead(int minutesFromReadToChild, boolean linked) {
        process(yashReads(5), yashUploads(5 + minutesFromReadToChild, pans(0, 50)));
        assertThat(links()).isEmpty();

        process(uploadCustomers());
        assertThat(links().containsKey("s3:child")).isEqualTo(linked);
    }

    @Test
    void lateUploadLinksEarlierCopies() {
        process(copy("s3:copy", 5, FILE, "v1", "team-data/copy.csv", "v1"));
        assertThat(links()).isEmpty();

        process(uploadCustomers());
        assertThat(links()).isEqualTo(Map.of("s3:copy", "s3:up DIRECT_COPY CERTAIN"));
    }

    @Test
    void lateCopyIsAlsoAParentForItsReaders() {
        putFile("team-data/copy.csv", "v1", pans(0, 100));
        process(read("s3:read", YASH_AWS, 6, "team-data/copy.csv", null), yashUploads(10, pans(0, 50)),
                copy("s3:copy", 5, FILE, null, "team-data/copy.csv", "v1"), uploadCustomers());
        assertThat(links()).isEqualTo(Map.of(
                "s3:child", "s3:copy SIMILAR_CONTENT PROBABLE",
                "s3:copy", "s3:up DIRECT_COPY CERTAIN"));
    }

    @Test
    void lateVersionReplacesTheParent() {
        process(uploadCustomers(), read("s3:read", YASH_AWS, 5, FILE, null), yashUploads(10, pans(0, 50)));
        assertThat(links()).containsEntry("s3:child", "s3:up SIMILAR_CONTENT PROBABLE");

        process(upload("s3:v2", "xena", 4, FILE, "v2", pans(0, 60)));
        assertThat(links()).isEqualTo(Map.of("s3:child", "s3:v2 SIMILAR_CONTENT PROBABLE"));
    }

    @Test
    void lateVersionRemovesALinkThatIsNoLongerTrue() {
        process(uploadCustomers(), read("s3:read", YASH_AWS, 5, FILE, null), yashUploads(10, pans(0, 50)));
        assertThat(links()).hasSize(1);

        // It turns out that the version Yash read held unrelated data.
        process(upload("s3:v2", "xena", 4, FILE, "v2", pans(1000, 1100)));
        assertThat(links()).isEmpty();
    }

    // ---- Reading the graph (7.5)

    private LineageGraph graph(String eventId) {
        return lineage.getLineage(UUID.fromString(artifactId(eventId)));
    }

    private static List<String> labels(LineageGraph graph) {
        return graph.nodes().stream().map(LineageGraph.Node::label).toList();
    }

    @Test
    void returnsAncestorsAndDescendantsButNotSiblings() {
        process(uploadCustomers(),
                copy("s3:left", 1, FILE, "v1", "team-data/left.csv", "v1"),
                copy("s3:right", 1, FILE, "v1", "team-data/right.csv", "v1"),
                copy("s3:leaf", 2, "team-data/left.csv", "v1", "team-data/leaf.csv", "v1"));

        assertThat(labels(graph("s3:left"))).containsExactly(FILE, "team-data/left.csv", "team-data/leaf.csv");
        assertThat(graph("s3:left").edges()).hasSize(2);
        assertThat(labels(graph("s3:leaf"))).containsExactly(FILE, "team-data/left.csv", "team-data/leaf.csv");
        assertThat(labels(graph("s3:up"))).hasSize(4);
        assertThat(graph("s3:up").edges()).hasSize(3);
    }

    @Test
    void returnsASingleNodeWhenThereAreNoLinks() {
        process(uploadCustomers());
        assertThat(labels(graph("s3:up"))).containsExactly(FILE);
        assertThat(graph("s3:up").edges()).isEmpty();
    }

    @Test
    void listsParentsFirstWithinTheSameSecond() {
        process(uploadCustomers(),
                copy("s3:b", 0, FILE, "v1", "team-data/b.csv", "v1"),
                copy("s3:c", 0, "team-data/b.csv", "v1", "team-data/c.csv", "v1"));
        assertThat(labels(graph("s3:c"))).containsExactly(FILE, "team-data/b.csv", "team-data/c.csv");
    }

    @Test
    void stopsAtTwentyLevelsEachWay() {
        process(upload("s3:0", "xena", 0, "team-data/0.csv", "v1", List.of("x")));
        for (int i = 1; i <= 25; i++) {
            process(copy("s3:" + i, i, "team-data/" + (i - 1) + ".csv", "v1", "team-data/" + i + ".csv", "v1"));
        }
        assertThat(graph("s3:0").nodes()).hasSize(21);
        assertThat(graph("s3:25").nodes()).hasSize(21);
        assertThat(graph("s3:25").edges()).hasSize(20);
        assertThat(graph("s3:12").nodes()).hasSize(26);
    }

    /** Real events should not do this, but S3 times have one-second precision, so two copies can point at each other. */
    @Test
    void survivesACycle() {
        process(copy("s3:a", 5, "team-data/b.csv", null, "team-data/a.csv", "v1"),
                copy("s3:b", 5, "team-data/a.csv", null, "team-data/b.csv", "v1"));
        assertThat(links()).hasSize(2);
        assertThat(graph("s3:a").nodes()).hasSize(2);
        assertThat(graph("s3:a").edges()).hasSize(2);
    }
}
