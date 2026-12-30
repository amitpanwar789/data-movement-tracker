package com.datamovement.processor.lineage;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A file version the child's creator read shortly before creating the child, compared with the child. Text and
 * tables are compared separately, so there can be two overlaps. The shared values are personal data.
 */
record Candidate(UUID artifactId, String readEventId, OffsetDateTime readAt, boolean sameContent, int sharedValues,
                 List<Overlap> overlaps) {}
