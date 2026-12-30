package com.datamovement.processor.scan.reader;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import org.xml.sax.Attributes;
import org.xml.sax.helpers.DefaultHandler;

/** Tika describes every document as a simple web page. This collects its text, and the rows of its tables. */
final class DocumentHandler extends DefaultHandler {

    /** Text inside one paragraph can arrive in many parts, and is passed on in larger ones. */
    private static final int CHUNK = 100_000;
    private static final Set<String> INLINE = Set.of("a", "b", "i", "u", "s", "em", "strong", "span", "sup", "sub", "font", "code");

    private final PartSink sink;
    private final StringBuilder text = new StringBuilder();
    // A table can stand inside a cell of another one. The innermost is on top.
    private final Deque<List<String>> rows = new ArrayDeque<>();
    private final Deque<StringBuilder> cells = new ArrayDeque<>();
    /** Before the body come the title and other properties of the document, which nobody sees in it. */
    private boolean inBody;
    /** The column names of a table are the same in every table of that kind, so they are not a row. */
    private boolean isFirstRow;

    DocumentHandler(PartSink sink) {
        this.sink = sink;
    }

    @Override
    public void startElement(String uri, String name, String qName, Attributes attributes) {
        switch (name) {
            case "body" -> inBody = true;
            case "table" -> isFirstRow = true;
            case "tr" -> rows.push(new ArrayList<>());
            case "td", "th" -> cells.push(new StringBuilder());
            default -> { }
        }
    }

    @Override
    public void endElement(String uri, String name, String qName) {
        if ((name.equals("td") || name.equals("th")) && !cells.isEmpty()) {
            String cell = cells.pop().toString();
            if (!rows.isEmpty()) {
                rows.peek().add(cell);
            }
        } else if (name.equals("tr") && !rows.isEmpty()) {
            List<String> row = rows.pop();
            if (!isFirstRow) {
                sink.row(row);
            }
            isFirstRow = false;
        }
        if (!INLINE.contains(name)) {
            append("\n");
        }
    }

    @Override
    public void characters(char[] chars, int start, int length) {
        append(new String(chars, start, length));
    }

    @Override
    public void ignorableWhitespace(char[] chars, int start, int length) {
        append(" ");
    }

    @Override
    public void endDocument() {
        flush();
    }

    private void append(String part) {
        if (!inBody) {
            return;
        }
        text.append(part);
        if (!cells.isEmpty()) {
            cells.peek().append(part);
        }
        if (text.length() > CHUNK) {
            flush();
        }
    }

    private void flush() {
        sink.text(text.toString());
        text.setLength(0);
    }
}
