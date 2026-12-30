package com.datamovement.processor.scan;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.scan.ContentCodes.Kind;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class CodeSetTest {

    private static ContentCodes collect(int limit, LongStream codes) {
        CodeSet set = new CodeSet(limit);
        codes.forEach(set::add);
        return set.finish(Kind.TEXT, "key");
    }

    @Test
    void sortsAndRemovesRepeats() {
        ContentCodes result = collect(4, LongStream.of(9, -3, 9, 0, 9, -3, 7));
        assertThat(result.codes()).containsExactly(-3, 0, 7, 9);
        assertThat(result.divisor()).isEqualTo(1);
    }

    @Test
    void keepsMultiplesOfTheSmallestPowerOfTwoThatFits() {
        assertThat(collect(8, LongStream.range(0, 8)).divisor()).isEqualTo(1);
        ContentCodes nine = collect(8, LongStream.range(0, 9));
        assertThat(nine.divisor()).isEqualTo(2);
        assertThat(nine.codes()).containsExactly(0, 2, 4, 6, 8);
        assertThat(collect(8, LongStream.range(0, 1000)).codes()).containsExactly(0, 128, 256, 384, 512, 640, 768, 896);
    }

    @Test
    void dropsWhatIsRepeatedTooOften() {
        CodeSet set = new CodeSet(4, 2);
        LongStream.of(5, 7, 5, 9, 7, 5, 1).forEach(set::add);
        assertThat(set.countDifferent()).isEqualTo(4);
        assertThat(set.finish(Kind.TEXT, "key").codes()).containsExactly(1, 7, 9);
    }

    /** Also if the copies arrive far apart, and if only a sample is kept. Worked out here again in the simplest way. */
    @Test
    void countsRepeatsOverAnyDistance() {
        Random random = new Random(7);
        for (int round = 0; round < 50; round++) {
            int limit = 1 + random.nextInt(60);
            long[] codes = random.longs(random.nextInt(3000), 0, 1 + random.nextInt(900)).toArray();
            Map<Long, Long> counts = Arrays.stream(codes).boxed().collect(Collectors.groupingBy(c -> c, Collectors.counting()));
            int divisor = 1;
            while (sample(counts, divisor).size() > limit) {
                divisor *= 2;
            }
            CodeSet set = new CodeSet(limit, 2);
            Arrays.stream(codes).forEach(set::add);
            ContentCodes result = set.finish(Kind.TEXT, "key");
            assertThat(result.divisor()).isEqualTo(divisor);
            assertThat(Arrays.stream(result.codes()).boxed()).isEqualTo(sample(counts, divisor).stream().filter(c -> counts.get(c) <= 2).toList());
        }
    }

    /** The parts of a zip can have kept different samples. Together they must give what one set would have given. */
    @Test
    void joinsPartsWithDifferentSamples() {
        Random random = new Random(11);
        for (int round = 0; round < 50; round++) {
            int limit = 10 + random.nextInt(50);
            CodeSet joined = new CodeSet(limit);
            TreeSet<Long> all = new TreeSet<>();
            int divisor = 1;
            for (int part = 0; part < 4; part++) {
                CodeSet set = new CodeSet(limit);
                random.longs(random.nextInt(400), 0, 2000).forEach(code -> {
                    set.add(code);
                    all.add(code);
                });
                ContentCodes codes = set.finish(Kind.TEXT, "key");
                divisor = Math.max(divisor, codes.divisor());
                joined.addAll(codes);
            }
            while (multiples(all, divisor).size() > limit) {
                divisor *= 2;
            }
            ContentCodes result = joined.finish(Kind.TEXT, "key");
            assertThat(result.divisor()).isEqualTo(divisor);
            assertThat(Arrays.stream(result.codes()).boxed()).isEqualTo(multiples(all, divisor));
        }
    }

    private static List<Long> multiples(Set<Long> codes, int divisor) {
        return codes.stream().filter(code -> code % divisor == 0).toList();
    }

    private static List<Long> sample(Map<Long, Long> counts, int divisor) {
        return counts.keySet().stream().filter(code -> code % divisor == 0).sorted().toList();
    }

    /** Whatever the order and however often a code repeats, the same content gives the same codes. */
    @Test
    void theOrderMakesNoDifference() {
        Random random = new Random(5);
        long[] codes = random.longs(5_000).toArray();
        ContentCodes expected = collect(100, Arrays.stream(codes));
        long[] distinct = Arrays.stream(codes).filter(c -> Math.floorMod(c, expected.divisor()) == 0).sorted().toArray();
        assertThat(expected.codes()).containsExactly(distinct).hasSizeBetween(30, 100);

        long[] shuffled = random.ints(20_000, 0, codes.length).mapToLong(i -> codes[i]).toArray();
        ContentCodes again = collect(100, LongStream.concat(Arrays.stream(shuffled), Arrays.stream(codes)));
        assertThat(again.codes()).containsExactly(expected.codes());
        assertThat(again.divisor()).isEqualTo(expected.divisor());
    }

    @Test
    void survivesTheDatabase() {
        long[] codes = {Long.MIN_VALUE, -1, 0, 1, Long.MAX_VALUE};
        assertThat(ContentCodes.fromBytes(new ContentCodes(Kind.TEXT, "key", 1, codes).toBytes())).containsExactly(codes);
    }
}
