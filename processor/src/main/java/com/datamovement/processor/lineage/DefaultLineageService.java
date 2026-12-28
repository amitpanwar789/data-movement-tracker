package com.datamovement.processor.lineage;

import com.datamovement.processor.lineage.ParentLink.Method;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Events can arrive in any order. So instead of building links step by step, every arrival looks up
 * the artifacts it could affect and calculates their parent again from everything stored so far.
 */
@Service
class DefaultLineageService implements LineageService {

    private final LineageRepository repository;
    private final ParentSelector selector;

    DefaultLineageService(LineageRepository repository, ParentSelector selector) {
        this.repository = repository;
        this.selector = selector;
    }

    @Override
    public void onArtifactCreated(UUID artifactId) {
        recalculate(artifactId);
        // If this file arrived late, its copies and its readers' later artifacts are already stored.
        repository.findPossibleChildren(artifactId).forEach(this::recalculate);
    }

    @Override
    public void onObjectRead(String readEventId) {
        repository.findArtifactsCreatedAfterRead(readEventId).forEach(this::recalculate);
    }

    @Override
    public LineageGraph getLineage(UUID artifactId) {
        return repository.findGraph(artifactId);
    }

    /** Replaces the child's link. If no parent is found now, any older link is removed. */
    private void recalculate(UUID childId) {
        Child child = repository.getChild(childId);
        // A copy names its source, so we never guess for copies, even if the source is not stored yet.
        Optional<ParentLink> link = child.isCopy() ? findCopySource(child) : inferParent(child);
        repository.replaceLink(childId, link);
    }

    private Optional<ParentLink> findCopySource(Child child) {
        String source = child.copySourceBucket() + "/" + child.copySourceKey();
        return repository.findCopySource(child.id())
                .map(parentId -> new ParentLink(parentId, Method.DIRECT_COPY, Map.of("copy_source", source)));
    }

    private Optional<ParentLink> inferParent(Child child) {
        return selector.select(repository.findCandidates(child.id()), child.fingerprintCount());
    }
}
