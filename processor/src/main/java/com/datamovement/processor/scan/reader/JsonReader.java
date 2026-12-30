package com.datamovement.processor.scan.reader;

import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

/**
 * Reads JSON, also with one record per line. The simple values of one object, or of one list, are one row. The text is
 * all values, and then each field name once. Between the values, the repeated names would hide the text of the same
 * table in a CSV file. They cannot be left out, because a name can be data, as in {@code {"ABCPE1234F": "Asha"}}.
 */
final class JsonReader {

    private JsonReader() {}

    /** Returns false if this is not JSON. */
    static boolean read(String json, PartSink sink) {
        Deque<List<String>> open = new ArrayDeque<>();
        Set<String> names = new LinkedHashSet<>();
        try (JsonParser parser = new JsonFactory().createParser(new StringReader(json))) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token.isStructStart()) {
                    open.push(new ArrayList<>());
                } else if (token.isStructEnd()) {
                    List<String> row = open.pop();
                    if (row.size() > 1) {
                        sink.row(row);
                    }
                } else if (token == JsonToken.PROPERTY_NAME) {
                    names.add(parser.currentName());
                } else if (token != JsonToken.VALUE_NULL) {
                    String value = parser.getString();
                    sink.compared(value + "\n");
                    if (!open.isEmpty()) {
                        open.peek().add(value);
                    }
                }
            }
        } catch (JacksonException e) {
            return false;
        }
        sink.compared(String.join("\n", names));
        return true;
    }
}
