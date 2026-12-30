package com.datamovement.processor.api;

import com.datamovement.processor.lineage.LineageGraph;
import com.datamovement.processor.policy.Policy;
import com.datamovement.processor.policy.Policy.BucketLabel;
import com.datamovement.processor.scan.DataType;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Response bodies, matching contracts/openapi.yaml. Raw values are JSON built by Postgres. */
final class ApiModels {

    private ApiModels() {}

    record Event(String eventId, String source, String action, String personId,
                 OffsetDateTime occurredAt, OffsetDateTime receivedAt, UUID artifactId, @JsonRawValue String payload) {}

    record Artifact(UUID id, String kind, String label, String eventId, String personId,
                    OffsetDateTime createdAt, String bucket, String key, String versionId,
                    String scanStatus, String scanReason, String mediaType, OffsetDateTime deletedAt,
                    @JsonRawValue String findings) {}

    /** The newest version of an S3 file. */
    record File(UUID id, String label, String eventId, String personId, OffsetDateTime createdAt,
                String bucket, String key, String versionId, String scanStatus, String scanReason, String mediaType,
                OffsetDateTime deletedAt, @JsonRawValue String findings, int versions, int movedTo) {}

    /** Adds bucket_label to an Artifact or File. The label is in buckets.yaml, not in the database. */
    record Labelled<T>(@JsonUnwrapped T item, BucketLabel bucketLabel) {}

    record Alert(UUID id, String policyId, String eventId, UUID artifactId, String artifactLabel,
                 String personId, String severity, String actionTaken, OffsetDateTime createdAt) {}

    record AlertDetail(@JsonUnwrapped Alert alert, LineageGraph lineage) {}

    /** A policy without the nested "when" of policies.yaml. */
    record PolicyRule(String id, Policy.Source source, List<DataType> dataTypes, int minCount,
                      BucketLabel bucketLabel, Policy.Action action, Policy.Severity severity) {

        static PolicyRule of(Policy policy) {
            // A set has no fixed order, so sort to give the same answer every time.
            List<DataType> dataTypes = policy.when().dataTypes().stream()
                    .sorted(Comparator.comparing(DataType::name)).toList();
            return new PolicyRule(policy.id(), policy.source(), dataTypes, policy.when().minCount(),
                    policy.when().bucketLabel(), policy.action(), policy.severity());
        }
    }
}
