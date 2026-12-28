-- next_scan_at is set only while the last scan failed.
ALTER TABLE artifacts
  ADD COLUMN scan_retries INT NOT NULL DEFAULT 0,
  ADD COLUMN next_scan_at TIMESTAMPTZ;
UPDATE artifacts SET next_scan_at = now() WHERE scan_status = 'FAILED';
CREATE INDEX artifacts_next_scan ON artifacts (next_scan_at) WHERE next_scan_at IS NOT NULL;
