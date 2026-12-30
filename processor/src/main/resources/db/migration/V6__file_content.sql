-- The content of a file as sorted 8-byte codes in one row, because one row per code would make large files very slow.
-- Only codes made with the same key can be compared.
CREATE TABLE content_codes (
  artifact_id UUID NOT NULL REFERENCES artifacts(id),
  kind        TEXT NOT NULL CHECK (kind IN ('TEXT', 'TABLE')),
  key_id      TEXT NOT NULL,
  -- Large files keep only the codes that are multiples of this.
  divisor     INT NOT NULL,
  codes       BYTEA NOT NULL,
  PRIMARY KEY (artifact_id, kind, key_id)
);
-- The codes are random numbers, so trying to compress them only costs time.
ALTER TABLE content_codes ALTER COLUMN codes SET STORAGE EXTERNAL;

ALTER TABLE lineage_edges
  DROP CONSTRAINT lineage_edges_method_check,
  DROP CONSTRAINT lineage_edges_confidence_check,
  ADD CHECK (method IN ('DIRECT_COPY', 'SAME_CONTENT', 'SIMILAR_CONTENT', 'PII_OVERLAP')),
  ADD CHECK (confidence IN ('CERTAIN', 'HIGH', 'PROBABLE', 'POSSIBLE'));

-- Files are now read after their event is stored, by workers that use next_scan_at as their list of work.
-- While a worker reads a file, it keeps moving next_scan_at into the future. After a crash, another one takes over.
ALTER TABLE artifacts
  DROP CONSTRAINT artifacts_scan_status_check,
  ADD COLUMN scan_reason TEXT,
  ADD COLUMN media_type TEXT,
  -- Of the attempts, those where the file could not be downloaded. In the others, it was given to a reader.
  ADD COLUMN failed_fetches INT NOT NULL DEFAULT 0;
ALTER TABLE artifacts RENAME COLUMN scan_retries TO scan_attempts;
-- Read every known file again, because until now only some types were read, and none has codes.
UPDATE artifacts SET scan_status = 'PENDING', scan_attempts = 0, next_scan_at = now() WHERE kind = 'S3_OBJECT';
ALTER TABLE artifacts ADD CHECK (scan_status IN ('PENDING', 'SCANNED', 'HASH_ONLY', 'FAILED'));

DROP INDEX artifacts_next_scan;
CREATE INDEX artifacts_next_scan ON artifacts ((scan_status = 'FAILED'), next_scan_at) WHERE next_scan_at IS NOT NULL;
