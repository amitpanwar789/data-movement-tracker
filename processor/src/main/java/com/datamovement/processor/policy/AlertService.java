package com.datamovement.processor.policy;

import com.datamovement.processor.policy.Policy.Action;
import com.datamovement.processor.policy.Policy.Severity;
import com.datamovement.processor.scan.Finding;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class AlertService {

    private final JdbcClient jdbc;
    private final Policies policies;

    public AlertService(JdbcClient jdbc, Policies policies) {
        this.jdbc = jdbc;
        this.policies = policies;
    }

    public void onS3Artifact(String eventId, UUID artifactId, String bucket, List<Finding> findings) {
        for (Policy policy : policies.matchingS3Policies(bucket, findings)) {
            save(policy.id(), eventId, artifactId, policy.severity(), policy.action());
        }
    }

    /** The gateway has already decided, so this records its decision and does not evaluate the policy again. */
    public void onPrompt(String eventId, UUID artifactId, Action decision, String policyId) {
        if (decision != Action.ALLOW) {
            save(policyId, eventId, artifactId, policies.severityOf(policyId), decision);
        }
    }

    private void save(String policyId, String eventId, UUID artifactId, Severity severity, Action action) {
        jdbc.sql("""
                INSERT INTO alerts (id, policy_id, event_id, artifact_id, severity, action_taken)
                VALUES (:id, :policyId, :eventId, :artifactId, :severity, :action)
                ON CONFLICT (policy_id, event_id) DO NOTHING -- a file can be scanned again, for example after an upgrade
                """)
                .param("id", UUID.randomUUID())
                .param("policyId", policyId)
                .param("eventId", eventId)
                .param("artifactId", artifactId)
                .param("severity", severity.name())
                .param("action", action.name())
                .update();
    }
}
