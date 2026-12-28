package com.datamovement.processor.lineage;

import java.util.UUID;

/** Works out which artifact each artifact came from (HLD section 7). */
public interface LineageService {

    void onArtifactCreated(UUID artifactId);

    void onObjectRead(String readEventId);

    LineageGraph getLineage(UUID artifactId);
}
