package com.datamovement.processor.lineage;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.scan.ContentCoder;
import com.datamovement.processor.scan.ContentCodes;
import com.datamovement.processor.scan.ContentCodes.Kind;
import com.datamovement.processor.scan.reader.FileReader;
import com.datamovement.processor.scan.reader.Reason;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.assertj.core.api.SoftAssertions;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pairs of files with a known relation. They come from somebody who tried to break the method, and some are cases
 * where it is wrong. Those are here too: a change that repairs one must be noticed. The shares were calculated by an
 * independent program, written in Python from the description only.
 */
class KnownCasesTest {

    private static final Path FOLDER = Path.of("src/test/resources/cases");
    private static final TrackerProperties PROPERTIES = TestData.properties(Path.of("."), Path.of("."));
    private static final Map<String, List<ContentCodes>> CODES = new HashMap<>();
    private static FileReader reader;

    /** The shares are of the new file and of the old file. They are missing if the files cannot be compared. */
    record Case(String old, String newer, String truth, String expected, String note, List<Double> textShares, List<Double> tableShares) {

        @Override
        public String toString() {
            return old + " -> " + newer + ": " + note;
        }
    }

    @BeforeAll
    static void start() throws IOException {
        reader = TestData.reader();
    }

    @SuppressWarnings("unchecked")
    static Stream<Case> cases() throws IOException {
        List<Map<String, Object>> cases = new JsonMapper().readValue(Files.readString(FOLDER.resolve("cases.json")), new TypeReference<>() {});
        return cases.stream().map(c -> new Case((String) c.get("old"), (String) c.get("new"), (String) c.get("truth"), (String) c.get("expected"),
                (String) c.get("note"), (List<Double>) c.get("text_shares"), (List<Double>) c.get("table_shares")));
    }

    private static List<ContentCodes> codesOf(String file) {
        return CODES.computeIfAbsent(file, name -> {
            ContentCoder.Content content = new ContentCoder(PROPERTIES).newContent();
            try {
                Reason reason = reader.read(FOLDER.resolve(name), content).reason();
                return reason == null ? content.codes() : List.of();
            } catch (IOException | InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void decidesAsExpected(Case known) {
        List<Overlap> overlaps = codesOf(known.newer()).stream().flatMap(newer -> codesOf(known.old()).stream()
                .filter(older -> Overlap.isComparable(newer, older)).map(older -> Overlap.between(newer, older))).toList();
        Candidate candidate = new Candidate(UUID.randomUUID(), "read", OffsetDateTime.parse("2027-01-04T10:00:00Z"), false, 0, overlaps);
        String confidence = new ParentSelector(PROPERTIES).select(List.of(candidate), 0).map(link -> link.confidence().name()).orElse("NONE");

        SoftAssertions all = new SoftAssertions();
        all.assertThat(confidence).isEqualTo(known.expected());
        check(all, overlaps, Kind.TEXT, known.textShares());
        check(all, overlaps, Kind.TABLE, known.tableShares());
        all.assertAll();
    }

    private static void check(SoftAssertions all, List<Overlap> overlaps, Kind kind, List<Double> shares) {
        List<Overlap> found = overlaps.stream().filter(overlap -> overlap.kind() == kind).toList();
        if (shares == null) {
            all.assertThat(found).as("%s", kind).isEmpty();
            return;
        }
        all.assertThat(found).as("%s", kind).singleElement().satisfies(overlap -> {
            assertThat(overlap.shareOfNew()).as("share of the new file, %s", kind).isCloseTo(shares.getFirst(), Offset.offset(0.02));
            assertThat(overlap.shareOfOld()).as("share of the old file, %s", kind).isCloseTo(shares.getLast(), Offset.offset(0.02));
        });
    }
}
