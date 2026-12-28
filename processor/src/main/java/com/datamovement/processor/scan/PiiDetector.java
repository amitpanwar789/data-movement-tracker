package com.datamovement.processor.scan;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Detection rules from HLD 4.4. Must agree with contracts/pii-test-cases.json. */
public final class PiiDetector {

    /** Raw values stay in memory only; callers must fingerprint them before storing anything. */
    public record Detection(Map<DataType, SortedSet<String>> values, String redacted) {}

    private record Rule(DataType type, Pattern pattern, UnaryOperator<String> normalise, Predicate<String> valid) {}

    private static final UnaryOperator<String> DIGITS_ONLY = s -> s.replaceAll("[ -]", "");

    // The order matters: a card is replaced first, so part of it is never read as an Aadhaar number.
    private static final List<Rule> RULES = List.of(
            new Rule(DataType.CARD,
                    Pattern.compile("\\b(?:\\d{13,19}|\\d{4}[ -]\\d{4}[ -]\\d{4}[ -]\\d{4}|\\d{4}[ -]\\d{6}[ -]\\d{5})\\b"),
                    DIGITS_ONLY, PiiDetector::luhnValid),
            new Rule(DataType.AADHAAR,
                    Pattern.compile("\\b[2-9]\\d{3}[ -]?\\d{4}[ -]?\\d{4}\\b"),
                    DIGITS_ONLY, PiiDetector::verhoeffValid),
            new Rule(DataType.IN_PAN,
                    Pattern.compile("\\b[A-Za-z]{3}[ABCFGHJLPTabcfghjlpt][A-Za-z]\\d{4}[A-Za-z]\\b"),
                    s -> s.toUpperCase(Locale.ROOT), s -> true));

    private PiiDetector() {}

    public static Detection detect(String text) {
        Map<DataType, SortedSet<String>> found = new EnumMap<>(DataType.class);
        for (Rule rule : RULES) {
            text = replace(rule, text, found);
        }
        return new Detection(found, text);
    }

    private static String replace(Rule rule, String text, Map<DataType, SortedSet<String>> found) {
        StringBuilder out = new StringBuilder();
        Matcher matcher = rule.pattern().matcher(text);
        int position = 0;
        while (matcher.find(position)) {
            String value = rule.normalise().apply(matcher.group());
            if (rule.valid().test(value)) {
                found.computeIfAbsent(rule.type(), type -> new TreeSet<>()).add(value);
                out.append(text, position, matcher.start()).append('[').append(rule.type()).append(']');
                position = matcher.end();
            } else {
                // Skip only the first group of digits: in "2024 9999 9999 0019" the real number
                // overlaps the match that failed.
                int end = matcher.start();
                while (end < matcher.end() && Character.isLetterOrDigit(text.charAt(end))) {
                    end++;
                }
                out.append(text, position, end);
                position = end;
            }
        }
        return out.append(text, position, text.length()).toString();
    }

    /** From the right, double every second digit (9 is subtracted if that exceeds 9). The sum must divide by 10. */
    static boolean luhnValid(String digits) {
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            if (i % 2 == 1) {
                digit *= 2;
                if (digit > 9) {
                    digit -= 9;
                }
            }
            sum += digit;
        }
        return sum % 10 == 0;
    }

    // Standard Verhoeff tables: D combines two digits, P permutes a digit by its position.
    private static final int[][] D = {
        {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, {1, 2, 3, 4, 0, 6, 7, 8, 9, 5}, {2, 3, 4, 0, 1, 7, 8, 9, 5, 6},
        {3, 4, 0, 1, 2, 8, 9, 5, 6, 7}, {4, 0, 1, 2, 3, 9, 5, 6, 7, 8}, {5, 9, 8, 7, 6, 0, 4, 3, 2, 1},
        {6, 5, 9, 8, 7, 1, 0, 4, 3, 2}, {7, 6, 5, 9, 8, 2, 1, 0, 4, 3}, {8, 7, 6, 5, 9, 3, 2, 1, 0, 4},
        {9, 8, 7, 6, 5, 4, 3, 2, 1, 0}};
    private static final int[][] P = {
        {0, 1, 2, 3, 4, 5, 6, 7, 8, 9}, {1, 5, 7, 6, 2, 8, 3, 0, 9, 4}, {5, 8, 0, 3, 7, 9, 6, 1, 4, 2},
        {8, 9, 1, 6, 0, 4, 3, 5, 2, 7}, {9, 4, 5, 3, 1, 2, 6, 8, 7, 0}, {4, 2, 8, 6, 5, 7, 3, 9, 0, 1},
        {2, 7, 9, 3, 8, 0, 6, 4, 1, 5}, {7, 0, 4, 6, 9, 1, 3, 2, 5, 8}};

    static boolean verhoeffValid(String digits) {
        int check = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            check = D[check][P[i % 8][digit]];
        }
        return check == 0;
    }
}
