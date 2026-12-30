package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.EventRepository.DueScan;
import com.datamovement.processor.scan.FileScanner;
import com.datamovement.processor.scan.ScanResult;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** The files that still have to be read. Their events are stored already. */
@Component
public class ScanQueue {

    private final EventRepository repository;
    private final FileScanner scanner;
    private final EventProcessor processor;
    private final Set<UUID> beingRead = ConcurrentHashMap.newKeySet();

    ScanQueue(EventRepository repository, FileScanner scanner, EventProcessor processor) {
        this.repository = repository;
        this.scanner = scanner;
        this.processor = processor;
    }

    /** Reads the next file, without holding a transaction open. Returns false if none is due. */
    public boolean scanNext() {
        Optional<DueScan> due = repository.claimScan();
        due.ifPresent(file -> processor.completeScan(file, scan(file)));
        return due.isPresent();
    }

    private ScanResult scan(DueScan file) {
        beingRead.add(file.id());
        try {
            return scanner.scan(file.eventId(), file.bucket(), file.objectKey(), file.versionId(), file.reads());
        } finally {
            beingRead.remove(file.id());
        }
    }

    /** A large file can take longer than a claim lasts. */
    @Scheduled(fixedDelay = 5000)
    void extendClaims() {
        Set<UUID> files = Set.copyOf(beingRead);
        if (!files.isEmpty()) {
            repository.extendClaims(files);
        }
    }
}
