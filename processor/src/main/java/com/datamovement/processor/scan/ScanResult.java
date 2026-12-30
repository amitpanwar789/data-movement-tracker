package com.datamovement.processor.scan;

import com.datamovement.processor.scan.reader.Reason;
import java.util.List;

/**
 * What is known about the content of a file or prompt. The reason is null unless only the hash is known. The hash
 * is null for prompts, for files that were not fetched, and for empty files, which would all look like copies.
 * A failed scan with a hash means that the file was fetched, but could not be read yet.
 */
public record ScanResult(ScanStatus status, Reason reason, String sha256, String mediaType, List<Finding> findings,
                         List<ContentCodes> codes) {

    public static final ScanResult PENDING = without(ScanStatus.PENDING, null);
    static final ScanResult NOT_FETCHED = without(ScanStatus.FAILED, null);

    static ScanResult notRead(String sha256) {
        return without(ScanStatus.FAILED, sha256);
    }

    public static ScanResult ofPrompt(List<Finding> findings) {
        return new ScanResult(ScanStatus.SCANNED, null, null, null, findings, List.of());
    }

    static ScanResult hashOnly(Reason reason, String sha256, String mediaType) {
        return new ScanResult(ScanStatus.HASH_ONLY, reason, sha256, mediaType, List.of(), List.of());
    }

    private static ScanResult without(ScanStatus status, String sha256) {
        return new ScanResult(status, null, sha256, null, List.of(), List.of());
    }
}
