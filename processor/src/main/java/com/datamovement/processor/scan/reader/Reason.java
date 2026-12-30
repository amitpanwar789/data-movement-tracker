package com.datamovement.processor.scan.reader;

/** Why only the whole-file hash of a file is known, and not its text. */
public enum Reason {
    /** Zero bytes. */
    EMPTY,
    /** A type without text, such as an image or a video, or a document without any, such as a scan. */
    NO_TEXT,
    /** Protected with a password. */
    LOCKED,
    DAMAGED,
    TOO_LARGE,
    TOO_SLOW
}
