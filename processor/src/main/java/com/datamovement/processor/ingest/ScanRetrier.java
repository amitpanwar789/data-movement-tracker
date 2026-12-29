package com.datamovement.processor.ingest;

import com.datamovement.processor.Failures;
import com.datamovement.processor.ingest.EventRepository.FailedScan;
import com.datamovement.processor.scan.FileScanner;
import com.datamovement.processor.scan.ScanResult;
import com.datamovement.processor.scan.ScanStatus;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scans files again whose content could not be fetched. The event itself is stored at once, so one
 * unreachable file never holds up the topic.
 */
@Component
@EnableScheduling
public class ScanRetrier {

    private static final Logger log = LoggerFactory.getLogger(ScanRetrier.class);

    private final EventRepository repository;
    private final FileScanner scanner;
    private final EventProcessor processor;

    ScanRetrier(EventRepository repository, FileScanner scanner, EventProcessor processor) {
        this.repository = repository;
        this.scanner = scanner;
        this.processor = processor;
    }

    @Scheduled(fixedDelay = 1000)
    public void retryDueScans() {
        try {
            // Claiming a file also sets its next attempt, so a crash here only delays it.
            for (Optional<FailedScan> due = repository.claimFailedScan(); due.isPresent();
                    due = repository.claimFailedScan()) {
                retry(due.get());
            }
        } catch (RuntimeException e) {
            log.warn("Scan retry failed, will try again: {}", Failures.describe(e));
        }
    }

    private void retry(FailedScan file) {
        ScanResult scan = scanner.scan(file.eventId(), file.bucket(), file.objectKey(), file.versionId());
        if (scan.status() != ScanStatus.FAILED) {
            processor.completeScan(file, scan);
        }
    }
}
