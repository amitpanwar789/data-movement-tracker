package com.datamovement.processor.api;

import com.datamovement.processor.api.ApiModels.Alert;
import com.datamovement.processor.api.ApiModels.Artifact;
import com.datamovement.processor.api.ApiModels.Event;
import com.datamovement.processor.api.ApiModels.File;
import com.datamovement.processor.ingest.ActivityEvent.Action;
import com.datamovement.processor.policy.Policy.Severity;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Read-only queries for the API. A filter that was not given is null. "x = coalesce(:x, x)" then
 * compares the column with itself, which is true for every row because these columns are never null.
 */
@Repository
class ApiRepository {

    private static final String LABEL =
            "CASE a.kind WHEN 'PROMPT' THEN 'AI prompt' ELSE a.bucket || '/' || a.object_key END";

    private static final String ARTIFACT_COLUMNS = """
            a.id, a.kind, %s AS label, a.event_id, a.person_id, a.created_at, a.bucket,
            a.object_key AS key, a.version_id, a.scan_status, a.scan_reason, a.media_type, a.deleted_at,
            (SELECT coalesce(jsonb_agg(jsonb_build_object('data_type', f.data_type,
                                                          'distinct_count', f.distinct_count)
                                       ORDER BY f.data_type), '[]')
             FROM findings f WHERE f.artifact_id = a.id) AS findings
            """.formatted(LABEL);

    private static final String SELECT_ARTIFACT = "SELECT " + ARTIFACT_COLUMNS + " FROM artifacts a ";

    private static final String SELECT_EVENT = """
            SELECT e.event_id, e.source, e.action, e.person_id, e.occurred_at, e.received_at,
                   a.id AS artifact_id, e.payload
            FROM events e
            LEFT JOIN artifacts a ON a.event_id = e.event_id
            """;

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

    List<Event> latestEvents(int limit, String person, Action action) {
        return jdbc.sql(SELECT_EVENT + """
                WHERE e.person_id = coalesce(:person, e.person_id)
                  AND e.action = coalesce(:action, e.action)
                ORDER BY e.occurred_at DESC, e.event_id DESC
                LIMIT :limit
                """)
                .param("person", person)
                .param("action", action == null ? null : action.name())
                .param("limit", limit)
                .query(Event.class).list();
    }

    Optional<Event> event(String eventId) {
        return jdbc.sql(SELECT_EVENT + "WHERE e.event_id = :eventId")
                .param("eventId", eventId).query(Event.class).optional();
    }

    List<String> people() {
        return jdbc.sql("SELECT DISTINCT person_id FROM events ORDER BY person_id").query(String.class).list();
    }

    /**
     * DISTINCT ON keeps the first row of each file, which is the newest version because of the ORDER
     * BY. The filters run after that, so they see only the newest version. count(*) OVER counts the
     * versions before DISTINCT ON removes them. strpos finds plain text, so unlike in LIKE, % and _
     * have no special meaning. moved_to counts over all versions, so a new upload cannot hide an
     * earlier leak.
     */
    List<File> files(int limit, String text, boolean sensitive) {
        return jdbc.sql("""
                WITH newest AS (
                    SELECT DISTINCT ON (bucket, object_key)
                           *, count(*) OVER (PARTITION BY bucket, object_key) AS versions
                    FROM artifacts
                    WHERE kind = 'S3_OBJECT'
                    ORDER BY bucket, object_key, created_at DESC, event_id DESC
                )
                SELECT %s, a.versions,
                       (SELECT count(*)
                        FROM artifacts version
                        JOIN lineage_edges e ON e.parent_id = version.id
                        JOIN artifacts child ON child.id = e.child_id
                        WHERE version.bucket = a.bucket AND version.object_key = a.object_key
                          AND (child.bucket, child.object_key) IS DISTINCT FROM (a.bucket, a.object_key)) AS moved_to
                FROM newest a
                WHERE strpos(lower(a.bucket || '/' || a.object_key), lower(:text)) > 0
                  AND (NOT :sensitive OR EXISTS (SELECT 1 FROM findings f WHERE f.artifact_id = a.id))
                ORDER BY a.created_at DESC, a.event_id DESC
                LIMIT :limit
                """.formatted(ARTIFACT_COLUMNS))
                .param("text", text)
                .param("sensitive", sensitive)
                .param("limit", limit)
                .query(File.class).list();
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

    List<Alert> latestAlerts(int limit, Severity severity, String person, String eventId) {
        return jdbc.sql(SELECT_ALERT + """
                WHERE al.severity = coalesce(:severity, al.severity)
                  AND a.person_id = coalesce(:person, a.person_id)
                  AND al.event_id = coalesce(:eventId, al.event_id)
                ORDER BY al.created_at DESC, al.id
                LIMIT :limit
                """)
                .param("severity", severity == null ? null : severity.name())
                .param("person", person)
                .param("eventId", eventId)
                .param("limit", limit)
                .query(Alert.class).list();
    }

    Optional<Alert> alert(UUID id) {
        return jdbc.sql(SELECT_ALERT + "WHERE al.id = :id").param("id", id).query(Alert.class).optional();
    }
}
