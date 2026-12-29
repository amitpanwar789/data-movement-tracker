package com.datamovement.processor.lineage;

import java.util.UUID;

/**
 * Works out which artifact each artifact came from (HLD section 7). The two "on" methods only leave a
 * note in the caller's transaction; a {@link LinkWorkers worker} does the linking shortly after it commits.
 */
public interface LineageService {

    /** A file or prompt was stored, or its content became known. */
    void onArtifactCreated(String eventId);

    void onObjectRead(String eventId);

    LineageGraph getLineage(UUID artifactId);
}
