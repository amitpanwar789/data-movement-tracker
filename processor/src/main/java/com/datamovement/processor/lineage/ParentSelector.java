package com.datamovement.processor.lineage;

import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.lineage.ParentLink.Method;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Chooses the most likely parent among the files a person read (HLD 7.2). Pure logic, no database. */
@Component
class ParentSelector {

    // Containment is sharedValues / child values. The child is the same for every candidate, so
    // comparing sharedValues gives the same order. The event id only makes exact ties repeatable.
    private static final Comparator<Candidate> BEST_LAST = Comparator
            .comparing(Candidate::sameContent)
            .thenComparing(Candidate::sharedValues)
            .thenComparing(Candidate::readAt)
            .thenComparing(Candidate::readEventId);

    private final int minShared;
    private final double minContainment;

    ParentSelector(TrackerProperties properties) {
        this.minShared = properties.lineage().minShared();
        this.minContainment = properties.lineage().minContainment();
    }

    Optional<ParentLink> select(List<Candidate> candidates, int childValues) {
        return candidates.stream()
                .filter(candidate -> candidate.sameContent() || overlaps(candidate, childValues))
                .max(BEST_LAST)
                .map(candidate -> toLink(candidate, childValues));
    }

    private boolean overlaps(Candidate candidate, int childValues) {
        return childValues > 0
                && candidate.sharedValues() >= minShared
                && containment(candidate, childValues) >= minContainment;
    }

    /** The share of the child's values that also appear in the parent. */
    private static double containment(Candidate candidate, int childValues) {
        return (double) candidate.sharedValues() / childValues;
    }

    private static ParentLink toLink(Candidate parent, int childValues) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("read_event_id", parent.readEventId());
        evidence.put("read_at", parent.readAt());
        if (parent.sameContent()) {
            return new ParentLink(parent.artifactId(), Method.SAME_CONTENT, evidence);
        }
        evidence.put("shared_values", parent.sharedValues());
        evidence.put("child_values", childValues);
        evidence.put("containment", containment(parent, childValues));
        return new ParentLink(parent.artifactId(), Method.PII_OVERLAP, evidence);
    }
}
