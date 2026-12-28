package com.datamovement.processor.policy;

import com.datamovement.processor.scan.DataType;
import com.datamovement.processor.scan.Finding;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Set;

/** One entry of policies.yaml. */
public record Policy(String id, Source source, When when, Action action, Severity severity) {

    public enum Source { @JsonProperty("aws_s3") AWS_S3, @JsonProperty("ai_gateway") AI_GATEWAY }
    public enum BucketLabel { @JsonProperty("private") PRIVATE, @JsonProperty("public") PUBLIC }
    public enum Action { ALLOW, ALERT, REDACT, BLOCK }
    public enum Severity { LOW, MEDIUM, HIGH, CRITICAL }

    /** All conditions must hold. bucketLabel is optional. */
    public record When(Set<DataType> dataTypes, int minCount, BucketLabel bucketLabel) {}

    boolean matches(List<Finding> findings, BucketLabel label) {
        int total = findings.stream()
                .filter(finding -> when.dataTypes().contains(finding.dataType()))
                .mapToInt(Finding::distinctCount)
                .sum();
        return total >= when.minCount() && (when.bucketLabel() == null || when.bucketLabel() == label);
    }

    void validate() {
        require(id != null && !id.isBlank(), "a policy has no id");
        require(source != null && when != null && action != null && severity != null,
                id + ": source, when, action and severity are required");
        require(when.dataTypes() != null && !when.dataTypes().isEmpty() && !when.dataTypes().contains(null),
                id + ": data_types is required");
        require(when.minCount() >= 1, id + ": min_count must be at least 1");
        if (source == Source.AWS_S3) {
            require(action == Action.ALERT, id + ": aws_s3 policies support only ALERT");
        } else {
            require(when.bucketLabel() == null, id + ": bucket_label applies only to aws_s3");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException("Invalid policy: " + message);
        }
    }
}
