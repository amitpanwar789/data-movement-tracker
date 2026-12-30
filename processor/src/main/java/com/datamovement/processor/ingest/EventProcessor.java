package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.ActivityEvent.ObjectRef;
import com.datamovement.processor.ingest.EventRepository.DueScan;
import com.datamovement.processor.lineage.LineageService;
import com.datamovement.processor.policy.AlertService;
import com.datamovement.processor.scan.ScanResult;
import com.datamovement.processor.scan.ScanStatus;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Saves one event. A file is only read shortly afterwards, by the scan workers, and the links are added by the
 * linking workers. So a slow or broken file never holds up the topic.
 */
@Service
public class EventProcessor {

    private static final Logger log = LoggerFactory.getLogger(EventProcessor.class);

    private final EventRepository repository;
    private final Identities identities;
    private final LineageService lineage;
    private final AlertService alerts;

    public EventProcessor(EventRepository repository, Identities identities, LineageService lineage,
                          AlertService alerts) {
        this.repository = repository;
        this.identities = identities;
        this.lineage = lineage;
        this.alerts = alerts;
    }

    /**
     * All changes for one event, and the work it leaves for the workers, commit together or not at all.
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

    /** Adds what was found in a file, or that it could not be fetched, and passes it on. */
    @Transactional
    void completeScan(DueScan file, ScanResult scan) {
        if (!repository.updateScan(file.id(), scan)) {
            return;
        }
        // Also if it could not be fetched: a copy names its source, so its link needs no content.
        lineage.onArtifactCreated(file.eventId());
        if (scan.status() != ScanStatus.FAILED) {
            alerts.onS3Artifact(file.eventId(), file.id(), file.bucket(), scan.findings());
        }
        log.info("Scanned the file of event {} ({})", file.eventId(), scan.status());
    }

    private void storeFile(ActivityEvent event, String personId) {
        ObjectRef file = event.resource();
        repository.lockFile(file);
        if (repository.insertArtifact(event, personId, ScanResult.PENDING).isEmpty()) {
            log.warn("Event {} describes a file version that is already stored", event.eventId());
            return;
        }
        repository.updateDeletedAt(file, event.occurredAt());
    }

    private void storePrompt(ActivityEvent event, String personId) {
        ActivityEvent.Prompt prompt = event.prompt();
        ScanResult scan = ScanResult.ofPrompt(prompt.findings());
        // The event is new and a prompt has no file version, so this insert cannot conflict.
        UUID artifactId = repository.insertArtifact(event, personId, scan).orElseThrow();
        lineage.onArtifactCreated(event.eventId());
        alerts.onPrompt(event.eventId(), artifactId, prompt.decision(), prompt.policyId());
    }
}
