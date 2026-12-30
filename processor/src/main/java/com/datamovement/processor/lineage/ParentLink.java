package com.datamovement.processor.lineage;

import java.util.Map;
import java.util.UUID;

/** The parent chosen for a child, and why. */
record ParentLink(UUID parentId, Method method, Confidence confidence, Map<String, Object> evidence) {

    enum Method { DIRECT_COPY, SAME_CONTENT, SIMILAR_CONTENT, PII_OVERLAP }

    enum Confidence { CERTAIN, HIGH, PROBABLE, POSSIBLE }
}
