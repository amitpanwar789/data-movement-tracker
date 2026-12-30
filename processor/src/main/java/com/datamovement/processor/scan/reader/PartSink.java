package com.datamovement.processor.scan.reader;

import java.util.List;

/** Receives the content of one part, piece by piece and not cleaned. A table arrives twice: as text, and row by row. */
interface PartSink {

    /** Text that is both compared and searched for personal data. */
    default void text(String text) {
        raw(text);
        compared(text);
    }

    /** Text that is only searched, such as the source of an XML file with its tags and comments. */
    void raw(String text);

    /** Text that is only compared, such as the values in an XML file. */
    void compared(String text);

    void row(List<String> cells);
}
