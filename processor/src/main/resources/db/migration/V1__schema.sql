CREATE TABLE events (
  event_id     TEXT PRIMARY KEY,
  source       TEXT NOT NULL,
  action       TEXT NOT NULL,
  person_id    TEXT NOT NULL,
  occurred_at  TIMESTAMPTZ NOT NULL,
  received_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  payload      JSONB NOT NULL
);

-- One row per S3 file version, or per prompt. These are the lineage nodes.
CREATE TABLE artifacts (
  id                  UUID PRIMARY KEY,
  kind                TEXT NOT NULL CHECK (kind IN ('S3_OBJECT', 'PROMPT')),
  event_id            TEXT NOT NULL UNIQUE REFERENCES events(event_id),
  person_id           TEXT NOT NULL,
  created_at          TIMESTAMPTZ NOT NULL,
  bucket              TEXT,
  object_key          TEXT,
  version_id          TEXT,
  copy_source_bucket  TEXT,
  copy_source_key     TEXT,
  copy_source_version TEXT,
  sha256              TEXT,
  scan_status         TEXT NOT NULL CHECK (scan_status IN ('SCANNED', 'SKIPPED', 'FAILED')),
  deleted_at          TIMESTAMPTZ,
  UNIQUE (bucket, object_key, version_id)
);
CREATE INDEX artifacts_person_time ON artifacts (person_id, created_at);
CREATE INDEX artifacts_copy_source ON artifacts (copy_source_bucket, copy_source_key);

CREATE TABLE findings (
  artifact_id    UUID NOT NULL REFERENCES artifacts(id),
  data_type      TEXT NOT NULL,
  distinct_count INT  NOT NULL,
  PRIMARY KEY (artifact_id, data_type)
);

CREATE TABLE fingerprints (
  artifact_id UUID NOT NULL REFERENCES artifacts(id),
  data_type   TEXT NOT NULL,
  fingerprint TEXT NOT NULL,
  PRIMARY KEY (artifact_id, data_type, fingerprint)
);
CREATE INDEX fingerprints_value ON fingerprints (fingerprint);

-- Stores the location, not an artifact ID, because the upload may arrive later.
CREATE TABLE object_reads (
  event_id   TEXT PRIMARY KEY REFERENCES events(event_id),
  person_id  TEXT NOT NULL,
  bucket     TEXT NOT NULL,
  object_key TEXT NOT NULL,
  version_id TEXT,
  read_at    TIMESTAMPTZ NOT NULL
);
CREATE INDEX object_reads_person_time ON object_reads (person_id, read_at);
CREATE INDEX object_reads_object ON object_reads (bucket, object_key);

-- One parent per child in the POC.
CREATE TABLE lineage_edges (
  child_id   UUID PRIMARY KEY REFERENCES artifacts(id),
  parent_id  UUID NOT NULL REFERENCES artifacts(id),
  method     TEXT NOT NULL CHECK (method IN ('DIRECT_COPY', 'SAME_CONTENT', 'PII_OVERLAP')),
  confidence TEXT NOT NULL CHECK (confidence IN ('CERTAIN', 'HIGH', 'PROBABLE')),
  evidence   JSONB NOT NULL,
  CHECK (child_id <> parent_id)
);
CREATE INDEX lineage_edges_parent ON lineage_edges (parent_id);

CREATE TABLE alerts (
  id           UUID PRIMARY KEY,
  policy_id    TEXT NOT NULL,
  event_id     TEXT NOT NULL REFERENCES events(event_id),
  artifact_id  UUID NOT NULL REFERENCES artifacts(id),
  severity     TEXT NOT NULL,
  action_taken TEXT NOT NULL,
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (policy_id, event_id)
);
