package com.datamovement.processor.lineage;

import com.datamovement.processor.TrackerProperties;
import com.datamovement.processor.lineage.ParentLink.Confidence;
import com.datamovement.processor.lineage.ParentLink.Method;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/** Chooses the most likely parent among the files a person read (docs/scope.md). Pure logic, no database. */
@Component
class ParentSelector {

    /** From here on, a share counts as "all of it": saving a Word file as PDF adds and loses a few characters. */
    static final double ALL = 0.95;
    static final double MOST = 0.60;
    static final double SOME = 0.20;
    static final double SAME_SIZE = 0.80;
    /** Fewer shared pieces can be an accident. */
    static final int MIN_SHARED_PIECES = 8;
    /** With fewer pieces, a share is too inexact to be more than possible. */
    static final int MIN_PIECES = 50;

    /** The best first. */
    private enum Strength { SAME_FILE, SAME_CONTENT, PROBABLE_CONTENT, PERSONAL_DATA, POSSIBLE_CONTENT }

    private record Match(Candidate candidate, Strength strength, double shareOfNew, double shareOfOld, Overlap overlap) {}

    // The event id only makes exact ties repeatable.
    private static final Comparator<Match> BEST_LAST = Comparator
            .comparing(Match::strength).reversed()
            .thenComparing(Match::shareOfNew)
            .thenComparing(Match::shareOfOld)
            .thenComparing(match -> match.candidate().readAt())
            .thenComparing(match -> match.candidate().readEventId());

    private final int minShared;
    private final double minContainment;

    ParentSelector(TrackerProperties properties) {
        this.minShared = properties.lineage().minShared();
        this.minContainment = properties.lineage().minContainment();
    }

    /** The child values are the distinct personal data in the child. */
    Optional<ParentLink> select(List<Candidate> candidates, int childValues) {
        return candidates.stream()
                .flatMap(candidate -> matches(candidate, childValues))
                .max(BEST_LAST)
                .map(match -> toLink(match, childValues));
    }

    /**
     * Whether this overlap alone would be enough for a link. A zip or a report can contain all of a downloaded file
     * and much more. Then only a small part of the new file is known, but most of the old one is in it.
     */
    static boolean isEnough(Overlap overlap) {
        return overlap.shared() >= MIN_SHARED_PIECES && (overlap.shareOfNew() >= SOME || overlap.shareOfOld() >= MOST);
    }

    private Stream<Match> matches(Candidate candidate, int childValues) {
        if (candidate.sameContent()) {
            return Stream.of(new Match(candidate, Strength.SAME_FILE, 1, 1, null));
        }
        // The only table in a zip can be the same, while the rest of the zip is something else. So the amount of text
        // must be similar too. The text itself can differ: Excel writes dates and numbers in its own way.
        boolean same = candidate.overlaps().stream().anyMatch(ParentSelector::isAll)
                && candidate.overlaps().stream().allMatch(ParentSelector::isSameSize);
        Stream<Match> content = candidate.overlaps().stream().filter(ParentSelector::isEnough).map(overlap -> new Match(
                candidate, same ? Strength.SAME_CONTENT : strength(overlap), overlap.shareOfNew(), overlap.shareOfOld(), overlap));
        if (childValues == 0 || candidate.sharedValues() < minShared || containment(candidate, childValues) < minContainment) {
            return content;
        }
        return Stream.concat(content,
                Stream.of(new Match(candidate, Strength.PERSONAL_DATA, containment(candidate, childValues), 0, null)));
    }

    private static boolean isAll(Overlap overlap) {
        return overlap.newPieces() >= MIN_PIECES && overlap.shareOfNew() >= ALL && overlap.shareOfOld() >= ALL;
    }

    private static boolean isSameSize(Overlap overlap) {
        return Math.min(overlap.newPieces(), overlap.oldPieces()) >= SAME_SIZE * Math.max(overlap.newPieces(), overlap.oldPieces());
    }

    private static Strength strength(Overlap overlap) {
        boolean mostIsKnown = overlap.newPieces() >= MIN_PIECES && overlap.shareOfNew() >= MOST;
        boolean allIsTaken = overlap.oldPieces() >= MIN_PIECES && overlap.shareOfOld() >= ALL;
        return mostIsKnown || allIsTaken ? Strength.PROBABLE_CONTENT : Strength.POSSIBLE_CONTENT;
    }

    /** The share of the child's personal data that also appears in the parent. */
    private static double containment(Candidate candidate, int childValues) {
        return (double) candidate.sharedValues() / childValues;
    }

    private static ParentLink toLink(Match match, int childValues) {
        Candidate parent = match.candidate();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("read_event_id", parent.readEventId());
        evidence.put("read_at", parent.readAt());
        Overlap overlap = match.overlap();
        if (overlap != null) {
            evidence.put("compared", overlap.kind());
            evidence.put("shared_pieces", overlap.shared());
            evidence.put("new_pieces", overlap.newPieces());
            evidence.put("old_pieces", overlap.oldPieces());
            evidence.put("share_of_new", overlap.shareOfNew());
            evidence.put("share_of_old", overlap.shareOfOld());
        } else if (match.strength() == Strength.PERSONAL_DATA) {
            evidence.put("shared_values", parent.sharedValues());
            evidence.put("child_values", childValues);
            evidence.put("containment", containment(parent, childValues));
        }
        return switch (match.strength()) {
            case SAME_FILE -> new ParentLink(parent.artifactId(), Method.SAME_CONTENT, Confidence.HIGH, evidence);
            case SAME_CONTENT -> new ParentLink(parent.artifactId(), Method.SIMILAR_CONTENT, Confidence.HIGH, evidence);
            case PROBABLE_CONTENT -> new ParentLink(parent.artifactId(), Method.SIMILAR_CONTENT, Confidence.PROBABLE, evidence);
            case PERSONAL_DATA -> new ParentLink(parent.artifactId(), Method.PII_OVERLAP, Confidence.PROBABLE, evidence);
            case POSSIBLE_CONTENT -> new ParentLink(parent.artifactId(), Method.SIMILAR_CONTENT, Confidence.POSSIBLE, evidence);
        };
    }
}
