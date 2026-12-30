package com.datamovement.processor.scan.reader;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Removes what differs between two copies of the same text: layout, punctuation, capital letters and formats. */
public final class Cleaner {

    private static final Pattern MIDNIGHT = Pattern.compile("(?<=\\d)[ T]00:00(:00(\\.0{1,9})?)?Z?$");
    private static final Pattern DECIMAL = Pattern.compile("[-+]?\\p{Sc}?\\s?\\d[\\d,]*+\\.\\d++");
    /** Longer cells are ordinary text. */
    private static final int MAX_NUMBER = 40;

    private Cleaner() {}

    /** Only letters and digits, in lower case. */
    public static String clean(String text) {
        String plain = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder result = new StringBuilder();
        plain.codePoints().filter(Cleaner::isText).forEach(result::appendCodePoint);
        return result.toString();
    }

    /** In Hindi and many other languages, vowels are marks on a letter. The signs that only change how an emoji looks are not. */
    private static boolean isText(int character) {
        int type = Character.getType(character);
        return Character.isLetterOrDigit(character)
                || (type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK) && (character < 0xFE00 || character > 0xFE0F);
    }

    /**
     * Programs write the same value in different ways. A CSV file with 12.80 or 2024-01-31 becomes 12.8 and
     * 2024-01-31 00:00:00 when it is saved as Excel. The order of day and month is not guessed.
     */
    public static String cleanCell(String cell) {
        String value = cell.strip();
        if (value.length() <= MAX_NUMBER) {
            Matcher midnight = MIDNIGHT.matcher(value);
            if (midnight.find()) {
                value = value.substring(0, midnight.start());
            }
            if (DECIMAL.matcher(value).matches()) {
                int end = value.length();
                while (value.charAt(end - 1) == '0') {
                    end--;
                }
                value = value.substring(0, end);
            }
        }
        return clean(value);
    }
}
