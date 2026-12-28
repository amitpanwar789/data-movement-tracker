package com.datamovement.processor.api;

import com.datamovement.processor.api.ApiModels.Alert;
import com.datamovement.processor.api.ApiModels.Artifact;
import com.datamovement.processor.api.ApiModels.Event;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Read-only queries for the API. */
@Repository
class ApiRepository {

    private static final String LABEL =
            "CASE a.kind WHEN 'PROMPT' THEN 'AI prompt' ELSE a.bucket || '/' || a.object_key END";

    private static final String SELECT_ARTIFACT = """
            SELECT a.id, a.kind, %s AS label, a.event_id, a.person_id, a.created_at, a.bucket,
                   a.object_key AS key, a.version_id, a.scan_status, a.deleted_at,
                   (SELECT coalesce(jsonb_agg(jsonb_build_object('data_type', f.data_type,
                                                                 'distinct_count', f.distinct_count)
                                              ORDER BY f.data_type), '[]')
                    FROM findings f WHERE f.artifact_id = a.id) AS findings
            FROM artifacts a
            """.formatted(LABEL);

    private static final String SELECT_ALERT = """
            SELECT al.id, al.policy_id, al.event_id, al.artifact_id, %s AS artifact_label,
                   a.person_id, al.severity, al.action_taken, al.created_at
            FROM alerts al
            JOIN artifacts a ON a.id = al.artifact_id
            """.formatted(LABEL);

    private final JdbcClient jdbc;

    ApiRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Event> latestEvents(int limit) {
        return jdbc.sql("""
                SELECT event_id, source, action, person_id, occurred_at, received_at, payload
                FROM events
                ORDER BY occurred_at DESC, event_id DESC
                LIMIT :limit
                """)
                .param("limit", limit).query(Event.class).list();
    }

    List<Artifact> versionsOf(String bucket, String key) {
        return jdbc.sql(SELECT_ARTIFACT + """
                WHERE a.bucket = :bucket AND a.object_key = :key
                ORDER BY a.created_at DESC, a.event_id DESC
                """)
                .param("bucket", bucket).param("key", key).query(Artifact.class).list();
    }

    Optional<Artifact> artifact(UUID id) {
        return jdbc.sql(SELECT_ARTIFACT + "WHERE a.id = :id").param("id", id).query(Artifact.class).optional();
    }

    List<Alert> latestAlerts(int limit) {
        return jdbc.sql(SELECT_ALERT + "ORDER BY al.created_at DESC, al.id LIMIT :limit")
                .param("limit", limit).query(Alert.class).list();
    }

    Optional<Alert> alert(UUID id) {
        return jdbc.sql(SELECT_ALERT + "WHERE al.id = :id").param("id", id).query(Alert.class).optional();
    }
}
