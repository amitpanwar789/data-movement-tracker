package com.datamovement.processor.lineage;

import java.util.UUID;

/** The artifact we want a parent for. The copy source is null unless it was made by a copy. */
record Child(UUID id, String copySourceBucket, String copySourceKey, int fingerprintCount) {

    boolean isCopy() {
        return copySourceBucket != null;
    }
}
