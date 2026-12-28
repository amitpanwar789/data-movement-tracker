package com.datamovement.processor.api;

import com.datamovement.processor.lineage.LineageGraph;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.OffsetDateTime;
import java.util.UUID;

/** Response bodies, matching contracts/openapi.yaml. Raw values are JSON built by Postgres. */
final class ApiModels {

    private ApiModels() {}

    record Event(String eventId, String source, String action, String personId,
                 OffsetDateTime occurredAt, OffsetDateTime receivedAt, @JsonRawValue String payload) {}

    record Artifact(UUID id, String kind, String label, String eventId, String personId,
                    OffsetDateTime createdAt, String bucket, String key, String versionId,
                    String scanStatus, OffsetDateTime deletedAt, @JsonRawValue String findings) {}

    record Alert(UUID id, String policyId, String eventId, UUID artifactId, String artifactLabel,
                 String personId, String severity, String actionTaken, OffsetDateTime createdAt) {}

    record AlertDetail(@JsonUnwrapped Alert alert, LineageGraph lineage) {}
}
