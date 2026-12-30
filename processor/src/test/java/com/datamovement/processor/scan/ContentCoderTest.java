package com.datamovement.processor.scan;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.TestData;
import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.scan.ContentCodes.Kind;
import com.datamovement.processor.scan.reader.Cleaner;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class ContentCoderTest {

    private static final TrackerProperties PROPERTIES = TestData.properties(Path.of("."), Path.of("."));
    private static final String LONG_TEXT = IntStream.range(0, 100).mapToObj(i -> "sentence number " + i).collect(Collectors.joining(". "));

    private final ContentCoder coder = new ContentCoder(PROPERTIES);

    private long[] textCodes(String text) {
        ContentCoder.Content content = coder.newContent();
        content.text(1, Cleaner.clean(text));
        return content.codes().stream().filter(c -> c.kind() == Kind.TEXT).map(ContentCodes::codes).findFirst().orElse(new long[0]);
    }

    /** Worked out here again in the simplest way. */
    @Test
    void makesOneCodeForEachGroupOf20Characters() throws Exception {
        String clean = LONG_TEXT.replaceAll("[^a-z0-9]", "");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TestData.CONTENT_KEY.getBytes(UTF_8), "HmacSHA256"));
        TreeSet<Long> expected = new TreeSet<>();
        for (int i = 0; i + 20 <= clean.length(); i++) {
            expected.add(ByteBuffer.wrap(mac.doFinal(clean.substring(i, i + 20).getBytes(UTF_8))).getLong());
        }
        assertThat(textCodes(LONG_TEXT)).containsExactly(expected.stream().mapToLong(Long::longValue).toArray());
    }

    @Test
    void countsCharactersAndNotBytes() {
        String text = IntStream.range(0, 300).mapToObj(i -> new String(Character.toChars(0x20000 + i))).collect(Collectors.joining());
        assertThat(textCodes(text)).as("300 rare Chinese characters of 4 bytes each").hasSize(281);
    }

    @Test
    void aShortTextHasNoCodes() {
        String text = LONG_TEXT.replaceAll("[^a-z0-9]", "");
        assertThat(textCodes(text.substring(0, 300))).isNotEmpty();
        ContentCoder.Content content = coder.newContent();
        content.text(1, text.substring(0, 299));
        content.row(1, List.of("asha", "pune", "7"));
        assertThat(content.codes()).isEmpty();
    }

    private long[] pairs(List<List<String>> rows) {
        ContentCoder.Content content = coder.newContent();
        content.text(1, Cleaner.clean(LONG_TEXT));
        rows.forEach(row -> content.row(1, row.stream().map(Cleaner::cleanCell).toList()));
        return content.codes().stream().filter(c -> c.kind() == Kind.TABLE).map(ContentCodes::codes).findFirst().orElse(new long[0]);
    }

    @Test
    void theOrderOfRowsAndColumnsMakesNoDifference() {
        long[] pairs = pairs(List.of(List.of("Asha", "Pune", "100"), List.of("Ravi", "Delhi", "200")));
        assertThat(pairs).hasSize(6);
        assertThat(pairs(List.of(List.of("200", "delhi", "RAVI"), List.of(" Pune", "100", "", "asha")))).containsExactly(pairs);
    }

    @Test
    void theSameValuesInOtherRowsAreNotTheSameTable() {
        assertThat(pairs(List.of(List.of("Asha", "Pune"), List.of("Ravi", "Delhi"))))
                .doesNotContain(pairs(List.of(List.of("Asha", "Delhi"), List.of("Ravi", "Pune"))));
    }

    @Test
    void emptyCellsAndSingleValuesMakeNoPairs() {
        assertThat(pairs(List.of(List.of("Asha", "", " - "), List.of(), List.of("x", "X")))).isEmpty();
    }

    private static List<List<String>> survey(int seed, int rows) {
        Random random = new Random(seed);
        return IntStream.range(0, rows).mapToObj(i -> random.ints(8, 0, 3).mapToObj(answer -> List.of("yes", "no", "maybe").get(answer)).toList()).toList();
    }

    /** Every survey has the same pairs of answers. They must not look like the same file. */
    @Test
    void pairsOfCommonValuesDoNotCount() {
        assertThat(pairs(survey(1, 100))).isEmpty();
        // With a name in each row, only the pairs with the name count.
        List<List<String>> named = IntStream.range(0, 100).mapToObj(i -> List.of("name" + i, i % 2 == 0 ? "yes" : "no", "India")).toList();
        assertThat(pairs(named)).hasSize(200);
        // In 3 rows, a value is still rare.
        assertThat(pairs(List.of(List.of("Pune", "yes"), List.of("Pune", "yes"), List.of("Pune", "yes")))).hasSize(1);
        assertThat(pairs(List.of(List.of("Pune", "yes"), List.of("Pune", "yes"), List.of("Pune", "yes"), List.of("Pune", "yes")))).isEmpty();
    }

    /** The same for text: it consists of the same few groups again and again. */
    @Test
    void aVeryRepetitiveTextHasNoCodes() {
        String answers = survey(1, 3000).stream().map(row -> String.join(" ", row.subList(0, 5))).collect(Collectors.joining(" done\n"));
        assertThat(textCodes(answers)).isEmpty();
        assertThat(textCodes("all work and no play makes a dull boy. ".repeat(200))).isEmpty();
        // In an ordinary text, only the repeated phrase does not count.
        String footer = " This document is confidential and belongs to Example Ltd. ";
        assertThat(textCodes(LONG_TEXT + (footer + "x").repeat(2)).length).isGreaterThan(textCodes(LONG_TEXT + (footer + "x").repeat(5)).length);
        assertThat(textCodes(LONG_TEXT)).isNotEmpty();
    }

    /** The same report as Word file, PDF and text in one zip. Each part alone has nothing that is repeated. */
    @Test
    void theSameTextInSeveralPartsStillCounts() {
        ContentCoder.Content content = coder.newContent();
        for (int part = 1; part <= 5; part++) {
            content.text(part, Cleaner.clean(LONG_TEXT));
            content.row(part, List.of("asha", "pune"));
        }
        assertThat(content.codes().getFirst().codes()).containsExactly(textCodes(LONG_TEXT));
        assertThat(content.codes().getLast().codes()).hasSize(1);
    }

    /** 200 columns would give 19,900 pairs for each row. */
    @Test
    void aWideRowKeepsTheSamePartOfItsValuesInAnyOrder() {
        List<String> wide = IntStream.range(0, 200).mapToObj(i -> "value" + i).toList();
        long[] pairs = pairs(List.of(wide));
        assertThat(pairs).hasSize(32 * 31 / 2);
        assertThat(pairs(List.of(wide.reversed()))).containsExactly(pairs);
    }

    @Test
    void aLargeTextKeepsAFixedShare() {
        String large = IntStream.range(0, 40_000).mapToObj(i -> "line " + i * 7919L).collect(Collectors.joining("\n"));
        ContentCoder.Content content = coder.newContent();
        content.text(1, Cleaner.clean(large));
        ContentCodes codes = content.codes().getFirst();
        assertThat(codes.divisor()).isGreaterThan(1);
        assertThat(codes.codes().length).isBetween(ContentCoder.MAX_CODES / 3, ContentCoder.MAX_CODES);
        assertThat(Arrays.stream(codes.codes()).allMatch(c -> c % codes.divisor() == 0)).isTrue();
    }

    @Test
    void anotherKeyGivesOtherCodesAndAnotherId() {
        TrackerProperties p = PROPERTIES;
        ContentCoder other = new ContentCoder(new TrackerProperties(p.kafkaTopic(), p.objectsDir(), p.configDir(), p.fingerprintKey(),
                "another-content-key-for-the-tests", false, 0, p.scan(), p.lineage()));
        ContentCoder.Content content = other.newContent();
        content.text(1, Cleaner.clean(LONG_TEXT));
        ContentCodes codes = content.codes().getFirst();
        assertThat(codes.codes()).doesNotContain(textCodes(LONG_TEXT));
        content = coder.newContent();
        content.text(1, Cleaner.clean(LONG_TEXT));
        assertThat(codes.keyId()).hasSize(8).isNotEqualTo(content.codes().getFirst().keyId());
    }
}
