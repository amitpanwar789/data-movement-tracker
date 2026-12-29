package com.datamovement.processor.lineage;

import com.fasterxml.jackson.annotation.JsonRawValue;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** The ancestors and descendants of one artifact, as returned by the API. Pending: links may still be added. */
public record LineageGraph(UUID artifactId, boolean pending, List<Node> nodes, List<Edge> edges) {

    public record Node(UUID id, String kind, String label, String personId, OffsetDateTime createdAt) {}

    /** Evidence is already JSON in the database, so it is written to the response as it is. */
    public record Edge(UUID parentId, UUID childId, String method, String confidence, @JsonRawValue String evidence) {}
}
