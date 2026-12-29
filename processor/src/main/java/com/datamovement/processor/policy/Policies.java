package com.datamovement.processor.policy;

import com.datamovement.processor.ConfigFiles;
import com.datamovement.processor.policy.Policy.BucketLabel;
import com.datamovement.processor.policy.Policy.Severity;
import com.datamovement.processor.policy.Policy.Source;
import com.datamovement.processor.scan.Finding;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The rules in policies.yaml and the labels in buckets.yaml. */
@Component
public class Policies {

    record PoliciesFile(List<Policy> policies) {}

    record BucketsFile(Map<String, BucketLabel> buckets) {}

    private final Map<String, Policy> byId = new LinkedHashMap<>();
    private final Map<String, BucketLabel> bucketLabels;

    public Policies(ConfigFiles files) {
        List<Policy> policies = files.read("policies.yaml", PoliciesFile.class).policies();
        bucketLabels = files.read("buckets.yaml", BucketsFile.class).buckets();
        if (policies == null || policies.isEmpty() || policies.contains(null) || bucketLabels == null || bucketLabels.containsValue(null)) {
            throw new IllegalStateException("policies.yaml or buckets.yaml is empty or has a missing value");
        }
        for (Policy policy : policies) {
            policy.validate();
            if (byId.put(policy.id(), policy) != null) {
                throw new IllegalStateException("Duplicate policy id " + policy.id());
            }
        }
    }

    /** In file order. */
    public List<Policy> all() {
        return List.copyOf(byId.values());
    }

    public BucketLabel labelOf(String bucket) {
        return bucketLabels.getOrDefault(bucket, BucketLabel.PRIVATE);
    }

    public List<Policy> matchingS3Policies(String bucket, List<Finding> findings) {
        BucketLabel label = labelOf(bucket);
        return byId.values().stream()
                .filter(policy -> policy.source() == Source.AWS_S3 && policy.matches(findings, label))
                .toList();
    }

    /** The gateway may run a newer policy file than we do, so an unknown policy is treated as serious. */
    public Severity severityOf(String policyId) {
        Policy policy = byId.get(policyId);
        return policy == null ? Severity.HIGH : policy.severity();
    }
}
