package com.datamovement.processor.lineage;

import com.datamovement.processor.Failures;
import com.datamovement.processor.lineage.LinkTodo.Note;
import com.datamovement.processor.lineage.ParentLink.Confidence;
import com.datamovement.processor.lineage.ParentLink.Method;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Handles one note: finds the items whose link may change, or calculates the link of one item again
 * from everything stored so far. That makes the order of arrival irrelevant, and a repeat harmless.
 *
 * <p>Why no link is lost: a link needs a file, a read and a later item. Whichever is committed last, its
 * note is handled when all three are visible.
 */
@Component
public class Linker {

    private static final Logger log = LoggerFactory.getLogger(Linker.class);

    private final LinkTodo todo;
    private final LineageRepository repository;
    private final ParentSelector selector;
    private final TransactionTemplate transaction;
    private final Timer handled;
    private final Counter failures;

    Linker(LinkTodo todo, LineageRepository repository, ParentSelector selector, TransactionTemplate transaction,
            MeterRegistry registry) {
        this.todo = todo;
        this.repository = repository;
        this.selector = selector;
        this.transaction = transaction;
        this.handled = Timer.builder("tracker.link.note").description("Handling one linking note").register(registry);
        this.failures = Counter.builder("tracker.link.failures").description("Notes that failed and will be tried again").register(registry);
    }

    /** Returns false if no note is due. If this fails or the service dies, the note is still there. */
    public boolean linkNext() {
        AtomicReference<Note> taken = new AtomicReference<>();
        long start = System.nanoTime();
        try {
            transaction.executeWithoutResult(status -> todo.take().ifPresent(note -> {
                taken.set(note);
                handle(note);
            }));
        } catch (RuntimeException e) {
            Note note = taken.get();
            if (note == null) {
                throw e; // the database is unavailable
            }
            // Otherwise a note that always fails would be taken first each time, and block the others.
            log.warn("Linking for event {} failed at attempt {}, will try again: {}",
                    note.eventId(), note.attempts() + 1, Failures.describe(e));
            failures.increment();
            todo.postpone(note);
            return true;
        }
        if (taken.get() == null) {
            return false;
        }
        handled.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        return true;
    }

    /** Links at most one item, so that a transaction is short and holds only one item, whatever the event. */
    private void handle(Note note) {
        if (note.itemId() != null) {
            link(note.itemId());
            return;
        }
        List<UUID> items = switch (note.noteType()) {
            case ARTIFACT_CREATED -> repository.findAffectedByArtifact(note.eventId());
            case FILE_READ -> repository.findAffectedByRead(note.eventId());
        };
        if (items.size() == 1) {
            link(items.getFirst());
            todo.delete(note);
        } else {
            todo.split(note, items);
        }
    }

    private void link(UUID itemId) {
        // Two workers may handle the same item. The second waits here, and only then searches, so the
        // last result is always based on all the data.
        repository.lock(itemId);
        todo.deleteAllFor(itemId);
        recalculate(itemId);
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
                .map(parentId -> new ParentLink(parentId, Method.DIRECT_COPY, Confidence.CERTAIN, Map.of("copy_source", source)));
    }

    private Optional<ParentLink> inferParent(Child child) {
        List<Candidate> candidates = repository.findCandidates(child.id());
        if (candidates.stream().noneMatch(Candidate::sameContent)) { // otherwise that one wins anyway
            candidates = repository.compareContent(child.id(), candidates);
        }
        return selector.select(candidates, child.fingerprintCount());
    }
}
