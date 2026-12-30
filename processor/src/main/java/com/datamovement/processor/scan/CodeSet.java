package com.datamovement.processor.scan;

import java.util.Arrays;

/**
 * Collects different codes, at most a fixed number. If there are more, only the multiples of 2 stay, then of 4, 8
 * and so on. The rule depends on the codes alone, so two files that share a passage keep the same codes of it.
 */
final class CodeSet {

    private final int limit;
    private final int maxRepeats;
    private final long[] codes;
    private int size;
    private int divisor = 1;

    /** However often a code is added, it is part of the result. */
    CodeSet(int limit) {
        this(limit, 0);
    }

    /** A code that is added more often than maxRepeats is not part of the result. 0 means that repeats do not matter. */
    CodeSet(int limit, int maxRepeats) {
        this.limit = limit;
        this.maxRepeats = maxRepeats;
        this.codes = new long[limit * (maxRepeats + 3)];
    }

    void add(long code) {
        if (!isKept(code)) {
            return;
        }
        if (size == codes.length) {
            reduce();
            if (!isKept(code)) {
                return;
            }
        }
        codes[size++] = code;
    }

    /** The other set may have kept only a sample. Then this one can hold no more than that sample either. */
    void addAll(ContentCodes other) {
        divisor = Math.max(divisor, other.divisor());
        for (long code : other.codes()) {
            add(code);
        }
    }

    /** About how many different codes were added. Exact if all of them are kept. */
    long countDifferent() {
        return (long) reduce() * divisor;
    }

    ContentCodes finish(ContentCodes.Kind kind, String keyId) {
        reduce();
        long[] result = new long[size];
        int count = 0;
        for (int i = 0, next; i < size; i = next) {
            next = endOfRun(i);
            if (maxRepeats == 0 || next - i <= maxRepeats) {
                result[count++] = codes[i];
            }
        }
        return new ContentCodes(kind, keyId, divisor, Arrays.copyOf(result, count));
    }

    private boolean isKept(long code) {
        return (code & (divisor - 1)) == 0; // the divisor is a power of two
    }

    /**
     * Sorts, and drops what is not needed. Of a repeated code just enough copies stay to know that it is repeated
     * too often. Returns the number of different codes.
     */
    private int reduce() {
        keepMultiples(); // the divisor can have changed since they were added
        Arrays.sort(codes, 0, size);
        int different = 0;
        int kept = 0;
        for (int i = 0, next; i < size; i = next) {
            next = endOfRun(i);
            int copies = Math.min(next - i, maxRepeats + 1);
            Arrays.fill(codes, kept, kept + copies, codes[i]);
            kept += copies;
            different++;
        }
        size = kept;
        while (different > limit) {
            divisor *= 2;
            different = keepMultiples();
        }
        return different;
    }

    private int keepMultiples() {
        int different = 0;
        int kept = 0;
        for (int i = 0; i < size; i++) {
            if (isKept(codes[i])) {
                if (kept == 0 || codes[i] != codes[kept - 1]) {
                    different++;
                }
                codes[kept++] = codes[i];
            }
        }
        size = kept;
        return different;
    }

    /** The codes are sorted, so equal ones are neighbours. */
    private int endOfRun(int start) {
        int end = start + 1;
        while (end < size && codes[end] == codes[start]) {
            end++;
        }
        return end;
    }
}
