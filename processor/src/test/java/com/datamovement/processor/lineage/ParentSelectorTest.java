package com.datamovement.processor.lineage;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import com.datamovement.processor.lineage.ParentLink.Confidence;
import com.datamovement.processor.lineage.ParentLink.Method;
import com.datamovement.processor.scan.ContentCodes.Kind;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ParentSelectorTest {

    private static final OffsetDateTime TEN = OffsetDateTime.parse("2027-01-04T10:00:00Z");

    private final ParentSelector selector = new ParentSelector(TestData.properties(Path.of("."), Path.of(".")));

    private static Candidate candidate(String readId, int hour, boolean sameContent, int sharedValues, Overlap... overlaps) {
        return new Candidate(UUID.randomUUID(), readId, TEN.plusHours(hour), sameContent, sharedValues, List.of(overlaps));
    }

    private static Candidate similar(String readId, int hour, int shared, int newPieces, int oldPieces) {
        return candidate(readId, hour, false, 0, new Overlap(Kind.TEXT, shared, newPieces, oldPieces));
    }

    private UUID chosen(Candidate... candidates) {
        return selector.select(List.of(candidates), 20).orElseThrow().parentId();
    }

    // ---- Content

    @ParameterizedTest
    @CsvSource({
        "950, 1000, 1000, HIGH",
        "949, 1000, 1000, PROBABLE",
        "1000, 1000, 1100, PROBABLE",   // all of it is known, but a part of the old file is missing
        "600, 1000, 1000, PROBABLE",
        "599, 1000, 1000, POSSIBLE",
        "200, 1000, 1000, POSSIBLE",
        "199, 1000, 1000, ",
        "100, 9000, 100, PROBABLE",     // the new file contains all of the old one, and much more
        "94, 9000, 100, POSSIBLE",
        "60, 9000, 100, POSSIBLE",
        "59, 9000, 100, ",
        "49, 9000, 49, POSSIBLE",
        "30, 50, 1000, PROBABLE",
        "49, 49, 1000, POSSIBLE",       // too few pieces for an exact share
        "49, 49, 49, POSSIBLE",
        "8, 8, 8, POSSIBLE",
        "7, 7, 7, ",                    // could be an accident
        "0, 0, 0, ",
    })
    void theLargerShareDecides(int shared, int newPieces, int oldPieces, Confidence expected) {
        assertThat(selector.select(List.of(similar("r", 0, shared, newPieces, oldPieces)), 0).map(ParentLink::confidence).orElse(null))
                .isEqualTo(expected);
    }

    @Test
    void textOrTableIsEnough() {
        Candidate table = candidate("r", 0, false, 0, new Overlap(Kind.TEXT, 10, 1000, 1000), new Overlap(Kind.TABLE, 900, 1000, 1000));
        ParentLink link = selector.select(List.of(table), 0).orElseThrow();
        assertThat(link.confidence()).isEqualTo(Confidence.PROBABLE);
        assertThat(link.evidence()).containsEntry("compared", Kind.TABLE);
    }

    @Test
    void sameContentNeedsTheSameTableAndNotMuchMoreText() {
        Overlap text = new Overlap(Kind.TEXT, 1000, 1000, 1000);
        Overlap sortedText = new Overlap(Kind.TEXT, 100, 900, 1000);
        Overlap otherText = new Overlap(Kind.TEXT, 1000, 1500, 1000);
        Overlap table = new Overlap(Kind.TABLE, 600, 600, 600);
        assertThat(selector.select(List.of(candidate("r", 0, false, 0, text, table)), 0).orElseThrow().confidence()).isEqualTo(Confidence.HIGH);
        assertThat(selector.select(List.of(candidate("r", 0, false, 0, sortedText, table)), 0).orElseThrow().confidence()).isEqualTo(Confidence.HIGH);
        Overlap smallTable = new Overlap(Kind.TABLE, 12, 12, 12);
        assertThat(selector.select(List.of(candidate("r", 0, false, 0, text, smallTable)), 0).orElseThrow().confidence()).isEqualTo(Confidence.HIGH);
        assertThat(selector.select(List.of(candidate("r", 0, false, 0, otherText, table)), 0).orElseThrow().confidence()).isEqualTo(Confidence.PROBABLE);
    }

    @Test
    void prefersTheLargerShareThenTheMoreCompleteFileThenTheLatestRead() {
        Candidate more = similar("more", 0, 900, 1000, 5000);
        Candidate later = similar("later", 3, 800, 1000, 1000);
        Candidate earlier = similar("earlier", 2, 800, 1000, 1000);
        Candidate larger = similar("larger", 5, 800, 1000, 9000);

        assertThat(chosen(earlier, later, larger, more)).isEqualTo(more.artifactId());
        assertThat(chosen(larger, later, earlier)).isEqualTo(later.artifactId());
        assertThat(chosen(earlier, larger)).isEqualTo(earlier.artifactId());
    }

    // ---- Personal data

    @ParameterizedTest
    @CsvSource({
        "9,  9,  false", // too few shared values, although containment is 1.0
        "10, 10, true",
        "10, 20, true",  // containment exactly 0.5
        "10, 21, false",
        "99, 200, false",
        "0,  0,  false",
    })
    void personalDataNeedsBothThresholds(int shared, int childValues, boolean linked) {
        assertThat(selector.select(List.of(candidate("r", 0, false, shared)), childValues).isPresent()).isEqualTo(linked);
    }

    // ---- Everything together

    @Test
    void sameContentNeedsNothingElse() {
        assertThat(selector.select(List.of(candidate("r", 0, true, 0)), 0))
                .hasValueSatisfying(link -> assertThat(link.method()).isEqualTo(Method.SAME_CONTENT));
    }

    @Test
    void prefersTheStrongerEvidence() {
        Candidate sameFile = candidate("same", 0, true, 0);
        Candidate sameText = similar("text", 1, 1000, 1000, 1000);
        Candidate probable = similar("probable", 2, 700, 1000, 1000);
        Candidate personalData = candidate("data", 3, false, 20);
        Candidate possible = similar("possible", 4, 500, 1000, 1000);

        assertThat(chosen(possible, personalData, probable, sameText, sameFile)).isEqualTo(sameFile.artifactId());
        assertThat(chosen(possible, personalData, probable, sameText)).isEqualTo(sameText.artifactId());
        assertThat(chosen(possible, personalData, probable)).isEqualTo(probable.artifactId());
        assertThat(chosen(possible, personalData)).isEqualTo(personalData.artifactId());
    }

    @Test
    void explainsTheLink() {
        assertThat(selector.select(List.of(similar("r1", 0, 700, 1000, 1400)), 300).orElseThrow().evidence())
                .isEqualTo(Map.of("read_event_id", "r1", "read_at", TEN, "compared", Kind.TEXT, "shared_pieces", 700,
                        "new_pieces", 1000, "old_pieces", 1400, "share_of_new", 0.7, "share_of_old", 0.5));
        assertThat(selector.select(List.of(candidate("r1", 0, false, 290)), 300).orElseThrow().evidence())
                .isEqualTo(Map.of("read_event_id", "r1", "read_at", TEN,
                        "shared_values", 290, "child_values", 300, "containment", 290.0 / 300));
        assertThat(selector.select(List.of(candidate("r1", 0, true, 290)), 300).orElseThrow().evidence())
                .isEqualTo(Map.of("read_event_id", "r1", "read_at", TEN));
    }
}
