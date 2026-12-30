package com.datamovement.processor.scan.reader;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

/** Finds the rows in a plain text whose lines have fields separated by the same character. The first line holds the names. */
final class DelimitedTables {

    private static final char[] DELIMITERS = {',', ';', '\t', '|'};
    private static final int SAMPLE = 100;
    /** The part of the sampled lines that must have the same number of fields. */
    private static final double REGULAR = 0.9;

    private DelimitedTables() {}

    static void findRows(String text, PartSink sink) {
        int columns = 1;
        CSVFormat best = null;
        for (char delimiter : DELIMITERS) {
            CSVFormat format = CSVFormat.DEFAULT.builder().setDelimiter(delimiter).setLenientEof(true).setTrailingData(true).get();
            int found = columns(text, format);
            if (found > columns) {
                columns = found;
                best = format;
            }
        }
        if (best != null) {
            boolean[] isFirst = {true};
            forEachRow(text, best, Integer.MAX_VALUE, row -> {
                if (!isFirst[0]) {
                    sink.row(row);
                }
                isFirst[0] = false;
            });
        }
    }

    /** The number of columns that nearly all of the first lines have. 0 if they differ. */
    private static int columns(String text, CSVFormat format) {
        Map<Integer, Integer> linesBySize = new HashMap<>();
        int lines = forEachRow(text, format, SAMPLE, row -> linesBySize.merge(row.size(), 1, Integer::sum));
        return linesBySize.entrySet().stream()
                .filter(e -> lines >= 2 && e.getValue() >= lines * REGULAR)
                .mapToInt(Map.Entry::getKey).findFirst().orElse(0);
    }

    private interface Row {
        void accept(List<String> cells);
    }

    /** Stops without an error where the text no longer follows the format. */
    private static int forEachRow(String text, CSVFormat format, int limit, Row action) {
        int lines = 0;
        try (CSVParser parser = CSVParser.parse(new StringReader(text), format)) {
            for (CSVRecord row : parser) {
                action.accept(row.toList());
                if (++lines == limit) {
                    break;
                }
            }
        } catch (IOException | UncheckedIOException e) {
            // Keep the rows found so far.
        }
        return lines;
    }
}
