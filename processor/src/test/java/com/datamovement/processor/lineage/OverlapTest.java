package com.datamovement.processor.lineage;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.scan.ContentCodes;
import com.datamovement.processor.scan.ContentCodes.Kind;
import java.util.Arrays;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;

class OverlapTest {

    private static ContentCodes codes(int divisor, long... codes) {
        return new ContentCodes(Kind.TEXT, "key", divisor, codes);
    }

    @Test
    void countsWhatBothHave() {
        Overlap overlap = Overlap.between(codes(1, 8, 12, 15, 31), codes(1, 3, 8, 12, 20, 31));
        assertThat(overlap).isEqualTo(new Overlap(Kind.TEXT, 3, 4, 5));
        assertThat(overlap.shareOfNew()).isEqualTo(0.75);
        assertThat(overlap.shareOfOld()).isEqualTo(0.6);
    }

    /** The large file kept only multiples of 4. The other codes of the small file say nothing about it. */
    @Test
    void comparesOnlyWhatBothWouldHaveKept() {
        ContentCodes small = codes(1, -4, 1, 2, 3, 4, 8);
        ContentCodes large = codes(4, -4, 4, 12, 16);
        assertThat(Overlap.between(small, large)).isEqualTo(new Overlap(Kind.TEXT, 2, 3, 4));
        assertThat(Overlap.between(large, small)).isEqualTo(new Overlap(Kind.TEXT, 2, 4, 3));
    }

    @Test
    void emptyFilesShareNothing() {
        assertThat(Overlap.between(codes(1), codes(1)).shareOfNew()).isZero();
        assertThat(Overlap.between(codes(1), codes(1)).shareOfOld()).isZero();
    }

    @Test
    void givesTheSameAsASimpleCount() {
        Random random = new Random(3);
        for (int round = 0; round < 200; round++) {
            int divisorA = 1 << random.nextInt(4);
            int divisorB = 1 << random.nextInt(4);
            int sample = Math.max(divisorA, divisorB);
            long[] a = random.longs(random.nextInt(200), -300, 300).map(c -> c * divisorA).sorted().distinct().toArray();
            long[] b = random.longs(random.nextInt(200), -300, 300).map(c -> c * divisorB).sorted().distinct().toArray();
            Set<Long> inA = inSample(a, sample);
            Set<Long> inB = inSample(b, sample);
            long shared = inA.stream().filter(inB::contains).count();
            assertThat(Overlap.between(codes(divisorA, a), codes(divisorB, b)))
                    .isEqualTo(new Overlap(Kind.TEXT, (int) shared, inA.size(), inB.size()));
        }
    }

    private static Set<Long> inSample(long[] codes, int sample) {
        return Arrays.stream(codes).filter(c -> c % sample == 0).boxed().collect(Collectors.toSet());
    }

    @Test
    void onlyTheSameKindAndKeyCanBeCompared() {
        ContentCodes text = codes(1, 1);
        assertThat(Overlap.isComparable(text, codes(2, LongStream.range(0, 3).toArray()))).isTrue();
        assertThat(Overlap.isComparable(text, new ContentCodes(Kind.TABLE, "key", 1, new long[] {1}))).isFalse();
        assertThat(Overlap.isComparable(text, new ContentCodes(Kind.TEXT, "other key", 1, new long[] {1}))).isFalse();
    }
}
