package com.datamovement.processor.ingest;

import com.datamovement.processor.policy.Policy;
import com.datamovement.processor.scan.Finding;
import java.time.OffsetDateTime;
import java.util.List;

/** A message on the activity.v1 topic (contracts/event.schema.json). */
public record ActivityEvent(
        String eventId,
        String source,
        Action action,
        OffsetDateTime occurredAt,
        Actor actor,
        ObjectRef resource,
        ObjectRef copySource,
        Prompt prompt) {

    public enum Action { OBJECT_UPLOADED, OBJECT_READ, OBJECT_COPIED, OBJECT_DELETED, PROMPT_SUBMITTED }

    public record Actor(String rawId) {}

    /** A null versionId means "the version current at occurredAt". */
    public record ObjectRef(String bucket, String key, String versionId) {}

    public record Prompt(Policy.Action decision, String policyId, List<Finding> findings) {}
}
