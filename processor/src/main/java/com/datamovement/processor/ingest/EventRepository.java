package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.ActivityEvent.ObjectRef;
import com.datamovement.processor.scan.Finding;
import com.datamovement.processor.scan.ScanResult;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Writes events, artifacts and reads. */
@Repository
public class EventRepository {

    private static final ObjectRef NONE = new ObjectRef(null, null, null);

    private final JdbcClient jdbc;

    public EventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Returns false if the event was already stored. */
    boolean insertEvent(ActivityEvent event, String personId, String payload) {
        return jdbc.sql("""
                INSERT INTO events (event_id, source, action, person_id, occurred_at, payload)
                VALUES (:eventId, :source, :action, :personId, :occurredAt, CAST(:payload AS jsonb))
                ON CONFLICT DO NOTHING
                """)
                .param("eventId", event.eventId())
                .param("source", event.source())
                .param("action", event.action().name())
                .param("personId", personId)
                .param("occurredAt", event.occurredAt())
                .param("payload", payload)
                .update() == 1;
    }

    void insertRead(ActivityEvent event, String personId) {
        jdbc.sql("""
                INSERT INTO object_reads (event_id, person_id, bucket, object_key, version_id, read_at)
                VALUES (:eventId, :personId, :bucket, :key, :versionId, :readAt)
                """)
                .param("eventId", event.eventId())
                .param("personId", personId)
                .param("bucket", event.resource().bucket())
                .param("key", event.resource().key())
                .param("versionId", event.resource().versionId())
                .param("readAt", event.occurredAt())
                .update();
    }

    /** Stores the artifact with its findings. Empty if another event already created this file version. */
    Optional<UUID> insertArtifact(ActivityEvent event, String personId, ScanResult scan) {
        UUID id = UUID.randomUUID();
        ObjectRef file = event.resource() == null ? NONE : event.resource();
        ObjectRef source = event.copySource() == null ? NONE : event.copySource();
        int inserted = jdbc.sql("""
                INSERT INTO artifacts (id, kind, event_id, person_id, created_at, bucket, object_key, version_id,
                                       copy_source_bucket, copy_source_key, copy_source_version, sha256, scan_status)
                VALUES (:id, :kind, :eventId, :personId, :createdAt, :bucket, :key, :versionId,
                        :sourceBucket, :sourceKey, :sourceVersion, :sha256, :scanStatus)
                ON CONFLICT (bucket, object_key, version_id) DO NOTHING
                """)
                .param("id", id)
                .param("kind", event.resource() == null ? "PROMPT" : "S3_OBJECT")
                .param("eventId", event.eventId())
                .param("personId", personId)
                .param("createdAt", event.occurredAt())
                .param("bucket", file.bucket())
                .param("key", file.key())
                .param("versionId", file.versionId())
                .param("sourceBucket", source.bucket())
                .param("sourceKey", source.key())
                .param("sourceVersion", source.versionId())
                .param("sha256", scan.sha256())
                .param("scanStatus", scan.status().name())
                .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        scan.findings().forEach(finding -> insertFinding(id, finding));
        return Optional.of(id);
    }

    private void insertFinding(UUID artifactId, Finding finding) {
        jdbc.sql("""
                INSERT INTO findings (artifact_id, data_type, distinct_count)
                VALUES (:artifactId, :dataType, :count)
                ON CONFLICT DO NOTHING
                """)
                .param("artifactId", artifactId)
                .param("dataType", finding.dataType().name())
                .param("count", finding.distinctCount())
                .update();
        // One statement for the whole list: unnest turns the array into rows.
        jdbc.sql("""
                INSERT INTO fingerprints (artifact_id, data_type, fingerprint)
                SELECT :artifactId, :dataType, unnest(CAST(:fingerprints AS text[]))
                ON CONFLICT DO NOTHING
                """)
                .param("artifactId", artifactId)
                .param("dataType", finding.dataType().name())
                .param("fingerprints", finding.fingerprints().toArray(String[]::new))
                .update();
    }

    /**
     * Recalculates deleted_at for every version of a file from the stored delete events, so the result
     * is the same whether the upload or the delete arrives first. A delete without a version applies
     * to the newest version at that time.
     */
    void updateDeletedAt(ObjectRef file) {
        jdbc.sql("""
                UPDATE artifacts a
                SET deleted_at = (
                    SELECT min(d.occurred_at)
                    FROM events d
                    WHERE d.action = 'OBJECT_DELETED'
                      AND d.payload -> 'resource' ->> 'bucket' = a.bucket
                      AND d.payload -> 'resource' ->> 'key' = a.object_key
                      AND CASE WHEN d.payload -> 'resource' ->> 'version_id' IS NOT NULL
                          THEN d.payload -> 'resource' ->> 'version_id' = a.version_id
                          ELSE a.id = (
                              SELECT v.id
                              FROM artifacts v
                              WHERE v.bucket = a.bucket AND v.object_key = a.object_key
                                AND v.created_at <= d.occurred_at
                              ORDER BY v.created_at DESC, v.event_id DESC
                              LIMIT 1)
                          END)
                WHERE a.bucket = :bucket AND a.object_key = :key
                """)
                .param("bucket", file.bucket())
                .param("key", file.key())
                .update();
    }
}
