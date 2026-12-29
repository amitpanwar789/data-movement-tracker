package com.datamovement.processor.scan;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Fetches one file version and turns it into a hash, counts and fingerprints. */
@Component
public class FileScanner {

    static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final Set<String> EXTENSIONS = Set.of("csv", "json", "txt");
    private static final Logger log = LoggerFactory.getLogger(FileScanner.class);

    private final ObjectStore store;
    private final Fingerprinter fingerprinter;
    private final Map<ScanStatus, Timer> timers = new EnumMap<>(ScanStatus.class);

    public FileScanner(ObjectStore store, Fingerprinter fingerprinter, MeterRegistry registry) {
        this.store = store;
        this.fingerprinter = fingerprinter;
        for (ScanStatus status : ScanStatus.values()) {
            timers.put(status, Timer.builder("tracker.scan").description("Fetching and scanning one file, by result")
                    .tag("status", status.name()).register(registry));
        }
    }

    public ScanResult scan(String eventId, String bucket, String key, String versionId) {
        long start = System.nanoTime();
        ScanResult result = fetchAndScan(eventId, bucket, key, versionId);
        timers.get(result.status()).record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        return result;
    }

    private ScanResult fetchAndScan(String eventId, String bucket, String key, String versionId) {
        String extension = key.substring(key.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!EXTENSIONS.contains(extension)) {
            return ScanResult.notScanned(ScanStatus.SKIPPED);
        }
        byte[] content;
        try (InputStream in = store.open(bucket, key, versionId)) {
            // One byte over the limit is enough to know the file is too big, without loading all of it.
            content = in.readNBytes(MAX_BYTES + 1);
        } catch (IOException e) {
            log.warn("Could not fetch the file for event {}: {}", eventId, e.getClass().getSimpleName());
            return ScanResult.notScanned(ScanStatus.FAILED);
        }
        if (content.length > MAX_BYTES) {
            return ScanResult.notScanned(ScanStatus.SKIPPED);
        }
        return new ScanResult(ScanStatus.SCANNED, sha256(content), findings(content));
    }

    private List<Finding> findings(byte[] content) {
        return PiiDetector.detect(new String(content, StandardCharsets.UTF_8)).values().entrySet().stream()
                .map(e -> new Finding(e.getKey(), e.getValue().size(),
                        fingerprinter.fingerprints(e.getKey(), e.getValue())))
                .toList();
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
