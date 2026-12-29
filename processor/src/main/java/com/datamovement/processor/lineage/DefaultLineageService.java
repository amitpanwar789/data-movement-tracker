package com.datamovement.processor.lineage;

import com.datamovement.processor.lineage.LinkTodo.NoteType;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
class DefaultLineageService implements LineageService {

    private final LineageRepository repository;
    private final LinkTodo todo;

    DefaultLineageService(LineageRepository repository, LinkTodo todo) {
        this.repository = repository;
        this.todo = todo;
    }

    // MANDATORY: a note saved outside the event's transaction could be lost, or be seen too early.
    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void onArtifactCreated(String eventId) {
        todo.add(NoteType.ARTIFACT_CREATED, eventId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void onObjectRead(String eventId) {
        todo.add(NoteType.FILE_READ, eventId);
    }

    // One snapshot for all queries. Otherwise a link saved between them could be missing from an answer
    // that already says that nothing is pending.
    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LineageGraph getLineage(UUID artifactId) {
        return repository.findGraph(artifactId);
    }
}
