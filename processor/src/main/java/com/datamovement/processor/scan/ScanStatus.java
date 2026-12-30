package com.datamovement.processor.scan;

public enum ScanStatus {
    /** Not looked at yet. */
    PENDING,
    /** The text was read, so the file can be compared and is checked for personal data. */
    SCANNED,
    /** Only the hash of the whole file is known. The reason tells why. */
    HASH_ONLY,
    /** The file could not be fetched or read. It will be tried again. */
    FAILED
}
