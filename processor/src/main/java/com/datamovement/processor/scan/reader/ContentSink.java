package com.datamovement.processor.scan.reader;

import java.util.List;

/**
 * Receives what a file contains. Everything is limited in size, and the text and cells are cleaned already, because
 * cleaning the text of a malicious file can take for ever too.
 *
 * <p>A file can have several parts: a zip has one for each file in it. They are numbered, and their rows can be mixed.
 */
public interface ContentSink {

    /** A piece of the text as it is, in which personal data is searched. */
    void raw(String text);

    /** The whole text of one part, cleaned for the comparison. */
    void text(int part, String cleanText);

    /** One row of a table in this part, without the first one. */
    void row(int part, List<String> cleanCells);
}
