package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.ActivityEvent.ObjectRef;
import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.scan.Finding;
import com.datamovement.processor.scan.ScanResult;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Writes events, artifacts and reads. */
@Repository
public class EventRepository {

    private static final ObjectRef NONE = new ObjectRef(null, null, null);

    /** A file whose content could not be fetched yet. */
    record FailedScan(UUID id, String eventId, String bucket, String objectKey, String versionId) {}

    private final JdbcClient jdbc;
    private final int scanRetrySeconds;

    public EventRepository(JdbcClient jdbc, TrackerProperties properties) {
        this.jdbc = jdbc;
        this.scanRetrySeconds = properties.scanRetrySeconds();
    }

    /**
     * Lets one transaction at a time change this file. An upload and a delete stored at the same moment
     * would otherwise not see each other, and the file would never be marked as deleted.
     */
    void lockFile(ObjectRef file) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:file, 0))")
                .param("file", file.bucket() + "/" + file.key())
                .query(row -> {});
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
                                       copy_source_bucket, copy_source_key, copy_source_version, sha256, scan_status,
                                       next_scan_at)
                VALUES (:id, :kind, :eventId, :personId, :createdAt, :bucket, :key, :versionId,
                        :sourceBucket, :sourceKey, :sourceVersion, :sha256, :scanStatus,
                        CASE WHEN :scanStatus = 'FAILED' THEN now() + make_interval(secs => :retrySeconds) END)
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
                .param("retrySeconds", scanRetrySeconds)
                .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        scan.findings().forEach(finding -> insertFinding(id, finding));
        return Optional.of(id);
    }

    /**
     * Picks a failed scan that is due and schedules its next attempt: the wait doubles each time, up to
     * an hour, and it never gives up. SKIP LOCKED lets several instances work without picking the same file.
     */
    Optional<FailedScan> claimFailedScan() {
        return jdbc.sql("""
                UPDATE artifacts
                SET scan_retries = scan_retries + 1,
                    next_scan_at = now() + make_interval(
                        secs => least(3600, :retrySeconds * power(2, least(scan_retries + 1, 20))))
                WHERE id = (SELECT id FROM artifacts
                            WHERE scan_status = 'FAILED' AND next_scan_at <= now()
                            ORDER BY next_scan_at LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                RETURNING id, event_id, bucket, object_key, version_id
                """)
                .param("retrySeconds", scanRetrySeconds)
                .query(FailedScan.class)
                .optional();
    }

    /** Returns false if the file is no longer waiting for a scan. */
    boolean updateScan(UUID id, ScanResult scan) {
        int updated = jdbc.sql("""
                UPDATE artifacts SET sha256 = :sha256, scan_status = :scanStatus, next_scan_at = NULL
                WHERE id = :id AND scan_status = 'FAILED'
                """)
                .param("id", id)
                .param("sha256", scan.sha256())
                .param("scanStatus", scan.status().name())
                .update();
        if (updated == 1) {
            scan.findings().forEach(finding -> insertFinding(id, finding));
        }
        return updated == 1;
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
     * Recalculates deleted_at from the stored delete events, after a version was created or deleted at the
     * given time. The result is the same whether the upload or the delete arrives first. A delete without
     * a version applies to the newest version at that time. So this can only concern the named version, the
     * newest one at that time, and the one before it. The caller must hold {@link #lockFile}.
     */
    void updateDeletedAt(ObjectRef file, OffsetDateTime at) {
        jdbc.sql("""
                WITH affected AS (
                    SELECT id FROM artifacts
                    WHERE bucket = :bucket AND object_key = :key AND version_id = :version
                    UNION
                    (SELECT id FROM artifacts
                     WHERE bucket = :bucket AND object_key = :key AND created_at <= :at
                     ORDER BY created_at DESC, event_id DESC
                     LIMIT 2))
                UPDATE artifacts a
                SET deleted_at = (
                    SELECT min(d.occurred_at)
                    FROM events d
                    WHERE d.action = 'OBJECT_DELETED'
                      AND d.payload -> 'resource' ->> 'bucket' = :bucket
                      AND d.payload -> 'resource' ->> 'key' = :key
                      AND CASE WHEN d.payload -> 'resource' ->> 'version_id' IS NOT NULL
                          THEN d.payload -> 'resource' ->> 'version_id' = a.version_id
                          ELSE d.occurred_at >= a.created_at
                               AND d.occurred_at < coalesce((
                                   SELECT later.created_at
                                   FROM artifacts later
                                   WHERE later.bucket = :bucket AND later.object_key = :key
                                     AND (later.created_at, later.event_id) > (a.created_at, a.event_id)
                                   ORDER BY later.created_at, later.event_id
                                   LIMIT 1), 'infinity')
                          END)
                WHERE a.id IN (SELECT id FROM affected)
                  -- Most files have no delete, and then no row is locked or changed.
                  AND EXISTS (SELECT 1 FROM events d
                              WHERE d.action = 'OBJECT_DELETED'
                                AND d.payload -> 'resource' ->> 'bucket' = :bucket
                                AND d.payload -> 'resource' ->> 'key' = :key)
                """)
                .param("bucket", file.bucket())
                .param("key", file.key())
                .param("version", file.versionId(), Types.VARCHAR)
                .param("at", at)
                .update();
    }
}
