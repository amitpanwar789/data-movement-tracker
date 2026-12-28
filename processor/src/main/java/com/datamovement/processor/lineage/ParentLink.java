package com.datamovement.processor.lineage;

import java.util.Map;
import java.util.UUID;

/** The parent chosen for a child, and why. */
record ParentLink(UUID parentId, Method method, Map<String, Object> evidence) {

    /** How the link was found, and how sure that makes us. */
    enum Method {
        DIRECT_COPY("CERTAIN"), SAME_CONTENT("HIGH"), PII_OVERLAP("PROBABLE");

        final String confidence;

        Method(String confidence) {
            this.confidence = confidence;
        }
    }
}
