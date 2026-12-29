package com.datamovement.processor.lineage;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The notes that tell the linking workers what changed (table link_todo). */
@Repository
class LinkTodo {

    enum NoteType { ARTIFACT_CREATED, FILE_READ }

    /** itemId is null until it is known which items the event affects. */
    record Note(long id, NoteType noteType, String eventId, UUID itemId, int attempts) {}

    private final JdbcClient jdbc;

    LinkTodo(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void add(NoteType type, String eventId) {
        jdbc.sql("INSERT INTO link_todo (note_type, event_id) VALUES (:type, :eventId)")
                .param("type", type.name())
                .param("eventId", eventId)
                .update();
    }

    /**
     * Takes the next note and keeps it locked until the transaction ends. SKIP LOCKED makes other workers
     * take another one instead of waiting. New events come first: they are quick, and a busy account
     * that affects thousands of items must not hold up everybody else.
     */
    Optional<Note> take() {
        return jdbc.sql("""
                SELECT id, note_type, event_id, item_id, attempts
                FROM link_todo
                WHERE run_at <= now()
                ORDER BY (item_id IS NOT NULL), run_at, id
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """)
                .query(Note.class)
                .optional();
    }

    /**
     * Replaces the note by one note for each item, with the same age. An item needs only one waiting note,
     * because its calculation will see all events. Without this, a busy hour would leave millions. But a
     * note that a worker has already taken does not count: that calculation may have started too early to
     * see this event. SKIP LOCKED leaves such notes out.
     */
    void split(Note note, List<UUID> items) {
        jdbc.sql("""
                WITH waiting AS (
                    SELECT item_id FROM link_todo WHERE item_id = ANY(CAST(:items AS uuid[]))
                    FOR KEY SHARE SKIP LOCKED)
                INSERT INTO link_todo (note_type, event_id, item_id, created_at)
                SELECT note.note_type, note.event_id, item.id, note.created_at
                FROM link_todo note, unnest(CAST(:items AS uuid[])) AS item (id)
                WHERE note.id = :id AND item.id NOT IN (SELECT item_id FROM waiting)
                """)
                .param("id", note.id())
                .param("items", items.stream().map(UUID::toString).toArray(String[]::new))
                .update();
        delete(note);
    }

    /**
     * One calculation answers every note that waits for this item, because it sees all their events. Notes
     * that another worker has already taken are left to that worker.
     */
    void deleteAllFor(UUID itemId) {
        jdbc.sql("""
                DELETE FROM link_todo
                WHERE id IN (SELECT id FROM link_todo WHERE item_id = :itemId FOR UPDATE SKIP LOCKED)
                """)
                .param("itemId", itemId)
                .update();
    }

    void delete(Note note) {
        jdbc.sql("DELETE FROM link_todo WHERE id = :id").param("id", note.id()).update();
    }

    /** Tries a failed note again after 1 second, then 2, 4 and so on up to 5 minutes. It never gives up. */
    void postpone(Note note) {
        jdbc.sql("""
                UPDATE link_todo
                SET attempts = attempts + 1,
                    run_at = now() + make_interval(secs => least(300, power(2, least(attempts, 20))))
                WHERE id = :id
                """)
                .param("id", note.id())
                .update();
    }
}
