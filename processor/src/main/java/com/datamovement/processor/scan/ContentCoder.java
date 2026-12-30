package com.datamovement.processor.scan;

import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.scan.ContentCodes.Kind;
import com.datamovement.processor.scan.reader.ContentSink;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Turns the content of a file into codes that can be compared, but not read (docs/scope.md). The content is already
 * cleaned and limited in size by the reader process. The key matters:
 * with it, somebody who has the codes could guess the text letter by letter.
 */
@Component
public class ContentCoder {

    /** Characters in one group. Shorter groups also appear in unrelated files by accident. */
    static final int GROUP = 20;
    /** Shorter texts get no codes: a few common sentences would already look like the same file. */
    static final int MIN_CHARS = 300;
    /** Codes for one file and kind: 256 KB. */
    static final int MAX_CODES = 32_768;
    /** In a wider table row, only this many values are paired, because the number of pairs grows with the square. */
    static final int MAX_VALUES_IN_ROW = 32;
    /**
     * A value in more rows than this is common, such as "yes" or a country. A pair of two common values says nothing
     * about where a table comes from, because every other table of that kind has it too.
     */
    static final int MAX_ROWS_OF_RARE_VALUE = 3;
    /** The same for text: a group that occurs more often in one file is a phrase that every similar file has. */
    static final int MAX_REPEATS_OF_GROUP = 2;
    /** If fewer of the groups are different, the whole text is something like a list of yes and no. */
    static final double MIN_DIFFERENT = 0.2;

    private final SecretKeySpec key;
    private final String keyId;

    public ContentCoder(TrackerProperties properties) {
        this.key = new SecretKeySpec(properties.contentKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        // Codes of different keys cannot be compared. This tells them apart, without saying anything about the key.
        this.keyId = HexFormat.of().formatHex(new Codes().mac.doFinal("key id".getBytes(StandardCharsets.UTF_8)), 0, 4);
    }

    /** For one file. Not for several threads. */
    public Content newContent() {
        return new Content();
    }

    public final class Content implements ContentSink {

        private final StringBuilder raw = new StringBuilder();
        private final Codes codes = new Codes();
        private final CodeSet groups = new CodeSet(MAX_CODES);
        /** For each part of the file, the codes of the values in each row. */
        private final Map<Integer, List<long[]>> tables = new TreeMap<>();
        private long chars;

        @Override
        public void raw(String text) {
            raw.append(text);
        }

        /** The text as it is, in which personal data can be searched. */
        public String raw() {
            return raw.toString();
        }

        @Override
        public void text(int part, String cleanText) {
            byte[] text = cleanText.getBytes(StandardCharsets.UTF_8);
            int length = cleanText.codePointCount(0, cleanText.length());
            chars += length;
            groups.addAll(groupsOf(text, length));
        }

        @Override
        public void row(int part, List<String> cleanCells) {
            // Sorted, so the order of the columns does not matter.
            long[] values = cleanCells.stream().filter(cell -> !cell.isEmpty()).map(cell -> cell.getBytes(StandardCharsets.UTF_8))
                    .mapToLong(cell -> codes.code(cell, 0, cell.length)).sorted().distinct().limit(MAX_VALUES_IN_ROW).toArray();
            if (values.length > 1) {
                tables.computeIfAbsent(part, key -> new ArrayList<>()).add(values);
            }
        }

        /** Empty if there is too little to compare. */
        public List<ContentCodes> codes() {
            if (chars < MIN_CHARS) {
                return List.of();
            }
            CodeSet pairs = new CodeSet(MAX_CODES);
            tables.values().forEach(rows -> addPairs(rows, pairs));
            return Stream.of(groups.finish(Kind.TEXT, keyId), pairs.finish(Kind.TABLE, keyId)).filter(set -> set.codes().length > 0).toList();
        }

        /** Repeats count only within one part. A zip can hold the same report as Word file, PDF and text. */
        private ContentCodes groupsOf(byte[] text, int length) {
            CodeSet groups = new CodeSet(MAX_CODES, MAX_REPEATS_OF_GROUP);
            int start = 0;
            int end = 0;
            for (int i = 0; i < GROUP; i++) {
                end = next(text, end);
            }
            int count = Math.max(0, length - GROUP + 1);
            for (int i = 0; i < count; i++) {
                groups.add(codes.code(text, start, end - start));
                start = next(text, start);
                end = next(text, end);
            }
            boolean isRepetitive = groups.countDifferent() < count * MIN_DIFFERENT;
            return isRepetitive ? new ContentCodes(Kind.TEXT, keyId, 1, new long[0]) : groups.finish(Kind.TEXT, keyId);
        }

        /** The position after this character. Outside English, one character needs several bytes. */
        private static int next(byte[] utf8, int position) {
            int next = Math.min(position + 1, utf8.length);
            while (next < utf8.length && (utf8[next] & 0xC0) == 0x80) {
                next++;
            }
            return next;
        }

        private void addPairs(List<long[]> rows, CodeSet pairs) {
            Set<Long> common = commonValues(rows);
            ByteBuffer pair = ByteBuffer.allocate(2 * Long.BYTES);
            for (long[] values : rows) {
                for (int i = 0; i < values.length; i++) {
                    boolean isCommon = common.contains(values[i]);
                    for (int j = i + 1; j < values.length; j++) {
                        if (!isCommon || !common.contains(values[j])) {
                            pair.putLong(0, values[i]).putLong(Long.BYTES, values[j]);
                            pairs.add(codes.code(pair.array(), 0, pair.capacity()));
                        }
                    }
                }
            }
        }

        private static Set<Long> commonValues(List<long[]> rows) {
            long[] all = rows.stream().flatMapToLong(Arrays::stream).sorted().toArray();
            Set<Long> common = new HashSet<>();
            for (int i = MAX_ROWS_OF_RARE_VALUE; i < all.length; i++) {
                if (all[i] == all[i - MAX_ROWS_OF_RARE_VALUE]) { // each row has a value only once
                    common.add(all[i]);
                }
            }
            return common;
        }
    }

    private final class Codes {

        private final Mac mac;
        private final byte[] hash;

        Codes() {
            try {
                mac = Mac.getInstance("HmacSHA256");
                mac.init(key);
                hash = new byte[mac.getMacLength()];
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("HmacSHA256 is unavailable", e);
            }
        }

        long code(byte[] bytes, int offset, int length) {
            try {
                mac.update(bytes, offset, length);
                mac.doFinal(hash, 0);
                return ByteBuffer.wrap(hash).getLong();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
