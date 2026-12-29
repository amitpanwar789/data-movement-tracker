-- A file that is written and read all day has thousands of versions and reads. These indexes find the
-- neighbours of one version, and the reads between two versions, without looking at all of them.
CREATE INDEX artifacts_versions ON artifacts (bucket, object_key, created_at, event_id);
CREATE INDEX object_reads_file_time ON object_reads (bucket, object_key, read_at);
DROP INDEX object_reads_object;

-- Taking the next note passes over the notes deleted since the last cleaning. By default Postgres cleans
-- a table only after a fifth of it has changed.
ALTER TABLE link_todo SET (autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 1000,
                           autovacuum_vacuum_cost_delay = 0);
