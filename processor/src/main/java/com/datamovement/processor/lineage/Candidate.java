package com.datamovement.processor.lineage;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A file version the child's creator read shortly before creating the child, compared with the child. */
record Candidate(UUID artifactId, String readEventId, OffsetDateTime readAt, boolean sameContent, int sharedValues) {}
