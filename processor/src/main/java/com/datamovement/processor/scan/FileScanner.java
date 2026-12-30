package com.datamovement.processor.scan;

import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.scan.reader.FileReader;
import com.datamovement.processor.scan.reader.Reason;
import com.datamovement.processor.scan.reader.WorkFolder;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Fetches one file version, and turns it into a hash, counts of personal data, and codes. */
@Component
public class FileScanner {

    /** A larger file only gets its hash. */
    static final int MAX_READ_BYTES = 50 * 1024 * 1024;
    static final int MAX_READS = 3;
    private static final Logger log = LoggerFactory.getLogger(FileScanner.class);

    /** The reason is null if the file can be read. The hash is null if it is empty. */
    private record Fetched(Reason reason, String sha256) {}

    private final ObjectStore store;
    private final FileReader reader;
    private final WorkFolder folder;
    private final Fingerprinter fingerprinter;
    private final ContentCoder coder;
    private final Duration timeLimit;
    private final Map<ScanStatus, Timer> timers = new EnumMap<>(ScanStatus.class);

    public FileScanner(ObjectStore store, FileReader reader, WorkFolder folder, Fingerprinter fingerprinter, ContentCoder coder,
                       TrackerProperties properties, MeterRegistry registry) {
        this.store = store;
        this.reader = reader;
        this.folder = folder;
        this.fingerprinter = fingerprinter;
        this.coder = coder;
        this.timeLimit = Duration.ofSeconds(properties.scan().fetchSeconds());
        for (ScanStatus status : List.of(ScanStatus.SCANNED, ScanStatus.HASH_ONLY, ScanStatus.FAILED)) {
            timers.put(status, Timer.builder("tracker.scan").description("Fetching and scanning one file, by result")
                    .tag("status", status.name()).register(registry));
        }
    }

    /**
     * The reads are how often this file was given to a reader, with this time. A file that was too slow, or whose
     * reader or service died, is tried again, because that can also be the fault of a busy machine or a restart. But
     * not for ever, because the file itself can be the reason.
     */
    public ScanResult scan(String eventId, String bucket, String key, String versionId, int reads) {
        long start = System.nanoTime();
        ScanResult result = fetchAndRead(eventId, bucket, key, versionId, reads);
        timers.get(result.status()).record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        return result;
    }

    private ScanResult fetchAndRead(String eventId, String bucket, String key, String versionId, int reads) {
        Path file = null;
        try {
            file = folder.newFile();
            Fetched fetched = fetchInTime(bucket, key, versionId, file);
            if (fetched.reason() != null) {
                return ScanResult.hashOnly(fetched.reason(), fetched.sha256(), null);
            }
            if (reads > MAX_READS) { // the service died each time
                return ScanResult.hashOnly(Reason.TOO_LARGE, fetched.sha256(), null);
            }
            return read(eventId, file, fetched.sha256(), reads == MAX_READS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | ExecutionException | TimeoutException e) {
            Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
            log.warn("Could not fetch the file for event {}: {}", eventId, cause.getClass().getSimpleName());
        } finally {
            delete(file);
        }
        return ScanResult.NOT_FETCHED;
    }

    /**
     * Uses a thread of its own, which can be left behind if the storage hangs. A large file can take long. Only when
     * nothing arrives for a while, it counts as hanging.
     */
    private Fetched fetchInTime(String bucket, String key, String versionId, Path file)
            throws InterruptedException, ExecutionException, TimeoutException {
        AtomicLong progress = new AtomicLong(System.nanoTime());
        FutureTask<Fetched> task = new FutureTask<>(() -> fetch(bucket, key, versionId, file, progress));
        Thread.ofPlatform().daemon().name("fetch").start(task);
        try {
            while (true) {
                long left = timeLimit.toNanos() - (System.nanoTime() - progress.get());
                try {
                    return task.get(left, TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    if (System.nanoTime() - progress.get() >= timeLimit.toNanos()) {
                        throw e;
                    }
                }
            }
        } finally {
            task.cancel(true);
        }
    }

    /** Hashes the whole file, however large, but keeps only as much as can be read. */
    private Fetched fetch(String bucket, String key, String versionId, Path file, AtomicLong progress) throws IOException {
        MessageDigest hash = sha256();
        long size = 0;
        try (InputStream in = store.open(bucket, key, versionId); OutputStream out = Files.newOutputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                progress.set(System.nanoTime());
                hash.update(buffer, 0, n);
                size += n;
                if (size <= MAX_READ_BYTES) {
                    out.write(buffer, 0, n);
                }
            }
        }
        if (size == 0) {
            return new Fetched(Reason.EMPTY, null);
        }
        return new Fetched(size > MAX_READ_BYTES ? Reason.TOO_LARGE : null, HexFormat.of().formatHex(hash.digest()));
    }

    private ScanResult read(String eventId, Path file, String sha256, boolean isLast) throws InterruptedException {
        ContentCoder.Content content = coder.newContent();
        FileReader.Result read;
        try {
            read = reader.read(file, content);
        } catch (IOException e) {
            log.warn("Could not read the file for event {}: {}", eventId, e.getMessage());
            read = new FileReader.Result(Reason.TOO_SLOW, null);
        }
        if (read.reason() == Reason.TOO_SLOW && !isLast) {
            return ScanResult.notRead(sha256);
        }
        if (read.reason() != null) {
            return ScanResult.hashOnly(read.reason(), sha256, read.mediaType());
        }
        return new ScanResult(ScanStatus.SCANNED, null, sha256, read.mediaType(), findings(content.raw()), content.codes());
    }

    private static void delete(Path file) {
        try {
            if (file != null) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            log.warn("Could not delete a temporary file: {}", e.getClass().getSimpleName());
        }
    }

    private List<Finding> findings(String text) {
        return PiiDetector.detect(text).values().entrySet().stream()
                .map(e -> new Finding(e.getKey(), e.getValue().size(),
                        fingerprinter.fingerprints(e.getKey(), e.getValue())))
                .toList();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
