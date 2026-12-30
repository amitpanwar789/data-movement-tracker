package com.datamovement.processor.scan;

import java.nio.ByteBuffer;

/**
 * The content of one file as a sorted set of keyed codes: one for each group of characters of a text, or for
 * each pair of values in a table row. Only codes that are multiples of the divisor are kept.
 */
public record ContentCodes(Kind kind, String keyId, int divisor, long[] codes) {

    public enum Kind { TEXT, TABLE }

    public byte[] toBytes() {
        ByteBuffer bytes = ByteBuffer.allocate(codes.length * Long.BYTES);
        bytes.asLongBuffer().put(codes);
        return bytes.array();
    }

    public static long[] fromBytes(byte[] bytes) {
        long[] codes = new long[bytes.length / Long.BYTES];
        ByteBuffer.wrap(bytes).asLongBuffer().get(codes);
        return codes;
    }
}
