package com.datamovement.processor.lineage;

import com.datamovement.processor.scan.ContentCodes;

/** How many pieces of content two files have in common. For large files these are a sample of all pieces. */
record Overlap(ContentCodes.Kind kind, int shared, int newPieces, int oldPieces) {

    /** How much of the new file is known. */
    double shareOfNew() {
        return newPieces == 0 ? 0 : (double) shared / newPieces;
    }

    /** How much of the old file was taken. */
    double shareOfOld() {
        return oldPieces == 0 ? 0 : (double) shared / oldPieces;
    }

    static boolean isComparable(ContentCodes a, ContentCodes b) {
        return a.kind() == b.kind() && a.keyId().equals(b.keyId());
    }

    /**
     * Walks through both sorted lists side by side. If the two files kept different samples, only the codes that
     * belong to both samples count.
     */
    static Overlap between(ContentCodes newer, ContentCodes older) {
        long sample = Math.max(newer.divisor(), older.divisor()) - 1L; // a power of two, minus one
        long[] a = newer.codes();
        long[] b = older.codes();
        int shared = 0;
        for (int i = 0, j = 0; i < a.length && j < b.length; ) {
            if (a[i] < b[j]) {
                i++;
            } else if (a[i] > b[j]) {
                j++;
            } else {
                if ((a[i] & sample) == 0) {
                    shared++;
                }
                i++;
                j++;
            }
        }
        return new Overlap(newer.kind(), shared, count(a, sample), count(b, sample));
    }

    private static int count(long[] codes, long sample) {
        int count = 0;
        for (long code : codes) {
            if ((code & sample) == 0) {
                count++;
            }
        }
        return count;
    }
}
