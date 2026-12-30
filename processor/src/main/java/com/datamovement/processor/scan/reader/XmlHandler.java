package com.datamovement.processor.scan.reader;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.xml.sax.Attributes;
import org.xml.sax.helpers.DefaultHandler;

/**
 * The values in an XML file, without its tags. The attributes of an element and the simple elements in it are
 * one row, like the fields of {@code <customer id="7"><name>Asha</name><city>Pune</city></customer>}.
 */
final class XmlHandler extends DefaultHandler {

    private static final class Element {
        final List<String> row = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
        boolean hasElements;
    }

    private final PartSink sink;
    private final Deque<Element> open = new ArrayDeque<>();

    XmlHandler(PartSink sink) {
        this.sink = sink;
    }

    @Override
    public void startElement(String uri, String name, String qName, Attributes attributes) {
        if (!open.isEmpty()) {
            open.peek().hasElements = true;
        }
        Element element = new Element();
        for (int i = 0; i < attributes.getLength(); i++) {
            element.row.add(attributes.getValue(i));
            sink.compared(attributes.getValue(i) + "\n");
        }
        open.push(element);
    }

    @Override
    public void characters(char[] chars, int start, int length) {
        open.peek().text.append(chars, start, length);
    }

    @Override
    public void endElement(String uri, String name, String qName) {
        Element element = open.pop();
        String value = element.text.toString();
        sink.compared(value + "\n");
        if (!element.hasElements) {
            element.row.add(value);
            if (!open.isEmpty()) {
                open.peek().row.add(value);
            }
        }
        if (element.row.size() > 1) {
            sink.row(element.row);
        }
    }
}
