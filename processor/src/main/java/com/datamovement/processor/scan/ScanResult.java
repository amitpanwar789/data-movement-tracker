package com.datamovement.processor.scan;

import java.util.List;

/** The sha256 is null when there is no file content: prompts, and skipped or failed files. */
public record ScanResult(ScanStatus status, String sha256, List<Finding> findings) {

    static ScanResult notScanned(ScanStatus status) {
        return new ScanResult(status, null, List.of());
    }
}
