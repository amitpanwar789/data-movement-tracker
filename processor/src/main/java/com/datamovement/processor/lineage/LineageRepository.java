package com.datamovement.processor.lineage;

import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.lineage.LineageGraph.Edge;
import com.datamovement.processor.lineage.LineageGraph.Node;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * SQL for lineage. Finding a file version always works the same way (HLD 7.1): an exact version if
 * we know it, otherwise the newest version that existed at the time of the read or copy.
 */
@Repository
class LineageRepository {

    private static final int MAX_DEPTH = 20;

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final int windowHours;

    LineageRepository(JdbcClient jdbc, JsonMapper json, TrackerProperties properties) {
        this.jdbc = jdbc;
        this.json = json;
        this.windowHours = properties.lineage().windowHours();
    }

    Child getChild(UUID id) {
        return jdbc.sql("""
                SELECT id, copy_source_bucket, copy_source_key,
                       (SELECT count(*) FROM fingerprints f WHERE f.artifact_id = a.id) AS fingerprint_count
                FROM artifacts a
                WHERE id = :id
                """)
                .param("id", id)
                .query(Child.class)
                .single();
    }

    /**
     * The file version named by the child's copy source. The child itself is excluded because a file
     * can be copied onto its own key, and the source is then the version before it.
     */
    Optional<UUID> findCopySource(UUID childId) {
        return jdbc.sql("""
                SELECT v.id
                FROM artifacts c
                JOIN artifacts v ON v.bucket = c.copy_source_bucket AND v.object_key = c.copy_source_key
                WHERE c.id = :childId
                  AND v.id <> c.id
                  AND (v.version_id = c.copy_source_version
                       OR (c.copy_source_version IS NULL AND v.created_at <= c.created_at))
                ORDER BY v.created_at DESC, v.event_id DESC
                LIMIT 1
                """)
                .param("childId", childId)
                .query(UUID.class)
                .optional();
    }

    /**
     * The files that the child's creator read in the window before creating it, one row per file
     * version. The LATERAL subquery runs once per read and finds the version that was read; reads
     * whose file is not stored yet give no row. Only the latest read of each version is kept before
     * counting shared values, because counting is the slow part.
     */
    List<Candidate> findCandidates(UUID childId) {
        return jdbc.sql("""
                WITH candidates AS (
                    SELECT DISTINCT ON (parent.id)
                           parent.id AS artifact_id, r.event_id AS read_event_id, r.read_at,
                           coalesce(parent.sha256 = c.sha256, false) AS same_content
                    FROM artifacts c
                    JOIN object_reads r ON r.person_id = c.person_id
                                       AND r.read_at BETWEEN c.created_at - make_interval(hours => :windowHours)
                                                         AND c.created_at
                    JOIN LATERAL (
                        SELECT v.*
                        FROM artifacts v
                        WHERE v.bucket = r.bucket AND v.object_key = r.object_key
                          AND v.id <> c.id
                          AND (v.version_id = r.version_id
                               OR (r.version_id IS NULL AND v.created_at <= r.read_at))
                        ORDER BY v.created_at DESC, v.event_id DESC
                        LIMIT 1) parent ON true
                    WHERE c.id = :childId
                      AND parent.scan_status = 'SCANNED'
                      AND parent.created_at < c.created_at
                    ORDER BY parent.id, r.read_at DESC, r.event_id DESC
                )
                SELECT candidates.*,
                       (SELECT count(*)
                        FROM fingerprints cf
                        JOIN fingerprints pf USING (data_type, fingerprint)
                        WHERE cf.artifact_id = :childId AND pf.artifact_id = candidates.artifact_id) AS shared_values
                FROM candidates
                """)
                .param("childId", childId)
                .param("windowHours", windowHours)
                .query(Candidate.class)
                .list();
    }

    /**
     * Artifacts whose parent may change because this file version now exists: copies of the file, and
     * anything created by a person within the window after they read the file. Empty for a prompt.
     */
    List<UUID> findPossibleChildren(UUID artifactId) {
        return jdbc.sql("""
                SELECT c.id
                FROM artifacts new
                JOIN artifacts c ON c.copy_source_bucket = new.bucket AND c.copy_source_key = new.object_key
                WHERE new.id = :artifactId
                UNION
                SELECT c.id
                FROM artifacts new
                JOIN object_reads r ON r.bucket = new.bucket AND r.object_key = new.object_key
                JOIN artifacts c ON c.person_id = r.person_id
                                AND c.created_at BETWEEN r.read_at
                                                     AND r.read_at + make_interval(hours => :windowHours)
                WHERE new.id = :artifactId
                """)
                .param("artifactId", artifactId)
                .param("windowHours", windowHours)
                .query(UUID.class)
                .list();
    }

    List<UUID> findArtifactsCreatedAfterRead(String readEventId) {
        return jdbc.sql("""
                SELECT c.id
                FROM object_reads r
                JOIN artifacts c ON c.person_id = r.person_id
                                AND c.created_at BETWEEN r.read_at
                                                     AND r.read_at + make_interval(hours => :windowHours)
                WHERE r.event_id = :readEventId
                """)
                .param("readEventId", readEventId)
                .param("windowHours", windowHours)
                .query(UUID.class)
                .list();
    }

    void replaceLink(UUID childId, Optional<ParentLink> newLink) {
        jdbc.sql("DELETE FROM lineage_edges WHERE child_id = :childId").param("childId", childId).update();
        newLink.ifPresent(link -> jdbc.sql("""
                INSERT INTO lineage_edges (child_id, parent_id, method, confidence, evidence)
                VALUES (:childId, :parentId, :method, :confidence, CAST(:evidence AS jsonb))
                """)
                .param("childId", childId)
                .param("parentId", link.parentId())
                .param("method", link.method().name())
                .param("confidence", link.method().confidence)
                .param("evidence", json.writeValueAsString(link.evidence()))
                .update());
    }

    /**
     * Walks up to the ancestors and down to the descendants. The two walks are separate, so siblings
     * are not included. The depth limit also stops the walk if the links ever form a cycle.
     * Oldest first; ancestors get a negative depth so that they sort first within the same second.
     */
    LineageGraph findGraph(UUID artifactId) {
        List<Node> nodes = jdbc.sql("""
                WITH RECURSIVE
                up (id, depth) AS (
                    SELECT CAST(:artifactId AS uuid), 0
                    UNION
                    SELECT e.parent_id, up.depth + 1
                    FROM up JOIN lineage_edges e ON e.child_id = up.id
                    WHERE up.depth < :maxDepth
                ),
                down (id, depth) AS (
                    SELECT CAST(:artifactId AS uuid), 0
                    UNION
                    SELECT e.child_id, down.depth + 1
                    FROM down JOIN lineage_edges e ON e.parent_id = down.id
                    WHERE down.depth < :maxDepth
                )
                SELECT a.id, a.kind, a.person_id, a.created_at,
                       CASE a.kind WHEN 'PROMPT' THEN 'AI prompt' ELSE a.bucket || '/' || a.object_key END AS label
                FROM (SELECT id, -depth AS depth FROM up UNION SELECT id, depth FROM down) reached
                JOIN artifacts a ON a.id = reached.id
                GROUP BY a.id
                ORDER BY a.created_at, min(reached.depth), a.id
                """)
                .param("artifactId", artifactId)
                .param("maxDepth", MAX_DEPTH)
                .query(Node.class)
                .list();
        List<UUID> ids = nodes.stream().map(Node::id).toList();
        List<Edge> edges = ids.isEmpty() ? List.of() : jdbc.sql("""
                SELECT e.parent_id, e.child_id, e.method, e.confidence, e.evidence
                FROM lineage_edges e
                JOIN artifacts c ON c.id = e.child_id
                WHERE e.parent_id IN (:ids) AND e.child_id IN (:ids)
                ORDER BY c.created_at, c.id
                """)
                .param("ids", ids)
                .query(Edge.class)
                .list();
        return new LineageGraph(artifactId, nodes, edges);
    }
}
