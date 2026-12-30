package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.ActivityEvent.ObjectRef;
import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.scan.ContentCodes;
import com.datamovement.processor.scan.Finding;
import com.datamovement.processor.scan.ScanResult;
import com.datamovement.processor.scan.ScanStatus;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Writes events, artifacts and reads. */
@Repository
public class EventRepository {

    private static final ObjectRef NONE = new ObjectRef(null, null, null);
    private static final int CLAIM_SECONDS = 30;

    /** A file that is not read yet. The reads are the attempts that did not end with a failed download, with this one. */
    record DueScan(UUID id, String eventId, String bucket, String objectKey, String versionId, int reads) {}

    private final JdbcClient jdbc;
    private final int scanRetrySeconds;

    public EventRepository(JdbcClient jdbc, TrackerProperties properties) {
        this.jdbc = jdbc;
        this.scanRetrySeconds = properties.scan().retrySeconds();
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

    /**
     * Stores a prompt with its findings, or a file that still has to be scanned. Empty if another event already
     * created this file version.
     */
    Optional<UUID> insertArtifact(ActivityEvent event, String personId, ScanResult scan) {
        UUID id = UUID.randomUUID();
        ObjectRef file = event.resource() == null ? NONE : event.resource();
        ObjectRef source = event.copySource() == null ? NONE : event.copySource();
        int inserted = jdbc.sql("""
                INSERT INTO artifacts (id, kind, event_id, person_id, created_at, bucket, object_key, version_id,
                                       copy_source_bucket, copy_source_key, copy_source_version, scan_status, next_scan_at)
                VALUES (:id, :kind, :eventId, :personId, :createdAt, :bucket, :key, :versionId,
                        :sourceBucket, :sourceKey, :sourceVersion, :scanStatus,
                        CASE WHEN :scanStatus = 'PENDING' THEN now() END)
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
                .param("scanStatus", scan.status().name())
                .update();
        if (inserted == 0) {
            return Optional.empty();
        }
        scan.findings().forEach(finding -> insertFinding(id, finding));
        return Optional.of(id);
    }

    /**
     * Picks a file that nobody has read yet, or whose next attempt is due. Those that failed before come last, because
     * they may take long to fail again. SKIP LOCKED lets several workers pick different files. The
     * claim is short, and must be extended while the work goes on. So if the worker dies, another one takes over soon.
     */
    @Transactional
    Optional<DueScan> claimScan() {
        // Do not wait until the claim is on the disk. If Postgres crashes and forgets it, the file is just read again.
        jdbc.sql("SET LOCAL synchronous_commit = off").update();
        return jdbc.sql("""
                UPDATE artifacts
                SET scan_attempts = scan_attempts + 1, next_scan_at = now() + make_interval(secs => :claim)
                WHERE id = (SELECT id FROM artifacts
                            WHERE next_scan_at <= now()
                            ORDER BY (scan_status = 'FAILED'), next_scan_at LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                RETURNING id, event_id, bucket, object_key, version_id, scan_attempts - failed_fetches AS reads
                """)
                .param("claim", CLAIM_SECONDS)
                .query(DueScan.class)
                .optional();
    }

    void extendClaims(Collection<UUID> ids) {
        jdbc.sql("""
                UPDATE artifacts SET next_scan_at = now() + make_interval(secs => :claim)
                WHERE id IN (:ids) AND next_scan_at IS NOT NULL
                """)
                .param("claim", CLAIM_SECONDS)
                .param("ids", ids)
                .update();
    }

    /**
     * Stores the result. Returns false if it tells nothing new: another worker was faster, or the file failed once
     * more. Then the wait before the next attempt doubles, up to an hour, but it never gives up.
     */
    boolean updateScan(UUID id, ScanResult scan) {
        if (scan.status() == ScanStatus.FAILED) {
            return jdbc.sql("""
                    UPDATE artifacts a
                    SET scan_status = 'FAILED',
                        sha256 = coalesce(:sha256, a.sha256),
                        failed_fetches = a.failed_fetches + CASE WHEN CAST(:sha256 AS text) IS NULL THEN 1 ELSE 0 END,
                        next_scan_at = now() + make_interval(
                            secs => least(3600, :retrySeconds * power(2, least(a.scan_attempts - 1, 20))))
                    FROM (SELECT id, scan_status, sha256 FROM artifacts WHERE id = :id FOR UPDATE) before
                    WHERE a.id = before.id AND before.scan_status IN ('PENDING', 'FAILED')
                    RETURNING before.scan_status = 'PENDING' OR a.sha256 IS DISTINCT FROM before.sha256
                    """)
                    .param("sha256", scan.sha256(), Types.VARCHAR)
                    .param("id", id)
                    .param("retrySeconds", scanRetrySeconds)
                    .query(Boolean.class).optional().orElse(false);
        }
        int updated = jdbc.sql("""
                UPDATE artifacts
                SET scan_status = :scanStatus, scan_reason = :reason, sha256 = :sha256, media_type = :mediaType,
                    next_scan_at = NULL
                WHERE id = :id AND scan_status IN ('PENDING', 'FAILED')
                """)
                .param("id", id)
                .param("scanStatus", scan.status().name())
                .param("reason", scan.reason() == null ? null : scan.reason().name())
                .param("sha256", scan.sha256())
                .param("mediaType", scan.mediaType())
                .update();
        if (updated == 1) {
            scan.findings().forEach(finding -> insertFinding(id, finding));
            scan.codes().forEach(codes -> insertCodes(id, codes));
        }
        return updated == 1;
    }

    private void insertCodes(UUID artifactId, ContentCodes codes) {
        jdbc.sql("""
                INSERT INTO content_codes (artifact_id, kind, key_id, divisor, codes)
                VALUES (:artifactId, :kind, :keyId, :divisor, :codes)
                ON CONFLICT DO NOTHING
                """)
                .param("artifactId", artifactId)
                .param("kind", codes.kind().name())
                .param("keyId", codes.keyId())
                .param("divisor", codes.divisor())
                .param("codes", codes.toBytes())
                .update();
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
