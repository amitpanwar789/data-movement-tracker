package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.ActivityEvent.ObjectRef;
import com.datamovement.processor.ingest.EventRepository.FailedScan;
import com.datamovement.processor.lineage.LineageService;
import com.datamovement.processor.policy.AlertService;
import com.datamovement.processor.scan.FileScanner;
import com.datamovement.processor.scan.ScanResult;
import com.datamovement.processor.scan.ScanStatus;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Saves one event. Its links are added shortly afterwards, by the linking workers. */
@Service
public class EventProcessor {

    private static final Logger log = LoggerFactory.getLogger(EventProcessor.class);

    private final EventRepository repository;
    private final Identities identities;
    private final FileScanner scanner;
    private final LineageService lineage;
    private final AlertService alerts;

    public EventProcessor(EventRepository repository, Identities identities, FileScanner scanner,
                          LineageService lineage, AlertService alerts) {
        this.repository = repository;
        this.identities = identities;
        this.scanner = scanner;
        this.lineage = lineage;
        this.alerts = alerts;
    }

    /**
     * All changes for one event, and the note for the linking workers, commit together or not at all.
     * Returns false for a duplicate, which changes nothing.
     */
    @Transactional
    public boolean process(ActivityEvent event, String payload) {
        String personId = identities.personFor(event.actor().rawId());
        if (!repository.insertEvent(event, personId, payload)) {
            log.info("Ignored duplicate event {}", event.eventId());
            return false;
        }
        switch (event.action()) {
            case OBJECT_UPLOADED, OBJECT_COPIED -> storeFile(event, personId);
            case OBJECT_READ -> {
                repository.insertRead(event, personId);
                lineage.onObjectRead(event.eventId());
            }
            case OBJECT_DELETED -> {
                repository.lockFile(event.resource());
                repository.updateDeletedAt(event.resource(), event.occurredAt());
            }
            case PROMPT_SUBMITTED -> storePrompt(event, personId);
        }
        log.info("Processed event {} ({})", event.eventId(), event.action());
        return true;
    }

    /** Adds the result of a late scan, then does what a successful scan would have done at first. */
    @Transactional
    void completeScan(FailedScan file, ScanResult scan) {
        if (!repository.updateScan(file.id(), scan)) {
            return; // another instance was faster
        }
        lineage.onArtifactCreated(file.eventId());
        alerts.onS3Artifact(file.eventId(), file.id(), file.bucket(), scan.findings());
        log.info("Scanned the file of event {} on retry ({})", file.eventId(), scan.status());
    }

    private void storeFile(ActivityEvent event, String personId) {
        ObjectRef file = event.resource();
        ScanResult scan = scanner.scan(event.eventId(), file.bucket(), file.key(), file.versionId());
        repository.lockFile(file); // after the scan, which can be slow
        Optional<UUID> artifactId = repository.insertArtifact(event, personId, scan);
        if (artifactId.isEmpty()) {
            log.warn("Event {} describes a file version that is already stored", event.eventId());
            return;
        }
        repository.updateDeletedAt(file, event.occurredAt());
        lineage.onArtifactCreated(event.eventId());
        alerts.onS3Artifact(event.eventId(), artifactId.get(), file.bucket(), scan.findings());
    }

    private void storePrompt(ActivityEvent event, String personId) {
        ActivityEvent.Prompt prompt = event.prompt();
        ScanResult scan = new ScanResult(ScanStatus.SCANNED, null, prompt.findings());
        // The event is new and a prompt has no file version, so this insert cannot conflict.
        UUID artifactId = repository.insertArtifact(event, personId, scan).orElseThrow();
        lineage.onArtifactCreated(event.eventId());
        alerts.onPrompt(event.eventId(), artifactId, prompt.decision(), prompt.policyId());
    }
}
