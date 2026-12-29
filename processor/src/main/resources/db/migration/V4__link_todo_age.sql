-- When the event was stored. run_at cannot tell how long a note has waited, because it moves on after a failure.
ALTER TABLE link_todo ADD COLUMN created_at TIMESTAMPTZ NOT NULL DEFAULT now();
