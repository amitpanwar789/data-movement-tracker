-- Finds the deletes of one file. Without it, every upload would read the whole events table.
CREATE INDEX events_deletes ON events ((payload -> 'resource' ->> 'bucket'), (payload -> 'resource' ->> 'key'))
  WHERE action = 'OBJECT_DELETED';

-- Notes for the linking workers. A note is saved in the same transaction as its event, and deleted in
-- the same transaction as the link it leads to, so neither a crash nor a race can lose a link.
CREATE TABLE link_todo (
  id        BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  note_type TEXT NOT NULL CHECK (note_type IN ('ARTIFACT_CREATED', 'FILE_READ')),
  event_id  TEXT NOT NULL REFERENCES events(event_id),
  -- Empty at first. A note that affects several items is replaced by one note for each of them.
  item_id   UUID REFERENCES artifacts(id),
  attempts  INT NOT NULL DEFAULT 0,
  run_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX link_todo_next ON link_todo ((item_id IS NOT NULL), run_at, id);
CREATE INDEX link_todo_event ON link_todo (event_id);
CREATE INDEX link_todo_item ON link_todo (item_id) WHERE item_id IS NOT NULL;
