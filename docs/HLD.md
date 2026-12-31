# High-Level Design

This document explains how Data Movement Tracker works and why it was built this way. [README](../README.md) shows how to run it, [scope.md](scope.md) sets the boundary of the project, and [contracts/runtime.md](../contracts/runtime.md) lists all ports and settings.

**Status:** everything described here is built and tested with generated data on one machine, except the AWS mode, which is marked as planned.

**Contents**

1. [Goal](#1-goal)
2. [Architecture](#2-architecture)
3. [Main flows](#3-main-flows)
4. [Contracts](#4-contracts): events, detection rules, configuration, database, APIs
5. [Basic decisions](#5-basic-decisions)
6. [S3 connector](#6-s3-connector)
7. [Lineage](#7-lineage)
8. [Processor details](#8-processor-details)
9. [Repository layout](#9-repository-layout)
10. [Milestones](#10-milestones)
11. [Acceptance scenarios](#11-acceptance-scenarios)
12. [Failure handling](#12-failure-handling)
13. [Next steps](#13-next-steps)
14. [AWS setup (planned)](#14-aws-setup-planned)
15. [Web UI](#15-web-ui)
16. [Monitoring](#16-monitoring)
17. [Capacity and bottlenecks](#17-capacity-and-bottlenecks)

## 1. Goal

Follow files as they move through AWS S3 and into AI prompts, and explain each alert with the path that the data took.

**The main story:**

> Xena uploads `customers.csv`. Yash downloads it, edits it on a laptop and pastes 40 rows into an AI prompt. The gateway blocks the prompt, and the alert says that the data probably came from `prod-data/customers.csv`, which Yash downloaded earlier.

We never see the laptop. We see the download, and then compare what comes back with what was downloaded.

**What it covers**
- S3 uploads, downloads, copies and deletes, taken from CloudTrail records
- Where a file came from: direct copies, unchanged uploads, and edited files in the same or another format
- An AI gateway that allows, redacts or blocks prompts
- Detection of Indian PAN, Aadhaar and card numbers, in prompts and in every file whose text can be read
- Two policies: PANs in a prompt, and a sensitive file in a public bucket
- A REST API and a web UI for events, files, lineage and alerts

**What it does not cover:** login for the API and the UI, streaming AI answers, detecting that a bucket was made public, and an agent on laptops. [scope.md](scope.md#out-of-scope-for-now) and [section 13](#13-next-steps) say what may come later.

## 2. Architecture

```
                        +--------------------+
CloudTrail records ---> | 1. s3-connector    |--+
(local folder, later    |    Go              |  |
 SQS + S3)              +--------------------+  |   +---------+   +------------------+   +----------+
                                                +-->|  Kafka  |-->| 3. processor     |-->| Postgres |
                        +--------------------+  |   | 1 topic |   |    Java, Spring  |   +----------+
User (gateway key) ---> | 2. ai-gateway      |--+   +---------+   |    Boot          |
                        |    Go              |                    |    REST API      |
                        +---------+----------+                    +--------+---------+
                                  | allowed or redacted                    | reads file content
                                  v                                        v
                        AI provider (or fake-ai)                  Object store (local folder,
                                                                  later S3)
```

| Component | Does | Does not |
|---|---|---|
| **s3-connector** (Go) | Reads CloudTrail records, converts them to the common event, publishes to Kafka | Read file content, detect PII, touch Postgres |
| **ai-gateway** (Go) | Identifies the user, scans the prompt, applies policy, publishes an event, forwards the request | Compute lineage, touch Postgres, call the processor |
| **processor** (Java) | Stores events, fetches and reads files, stores codes of their content, builds lineage, applies S3 policies, raises alerts, serves the API | Call the AI provider |
| **fake-ai** (Go, tiny) | Returns a fixed chat reply for local tests | Anything else |
| **frontend** (React) | Shows alerts, activity, files and lineage; the Playground runs demo stories | Decide anything about lineage or alerts |
| **simulator** (Go, demo only) | Stands in for AWS: writes generated files and CloudTrail logs | Talk to Kafka, Postgres or the processor |

The processor is one deployable service with separate packages: `ingest`, `scan`, `lineage`, `policy`, `api`.

**Stack:** Go 1.27; Java 21 with Spring Boot 4.2; Apache Tika for reading documents; Postgres 16 with Flyway; one Kafka 4.4 broker in KRaft mode; React 19 with TypeScript; Prometheus and Grafana; Docker Compose.

## 3. Main flows

### 3.1 S3 file
1. The connector reads a CloudTrail record and publishes an event.
2. The processor stores the event. If the event ID already exists, it stops.
3. For an upload or copy, it creates an artifact with the status `PENDING`. The event is now safe, and the next one can be stored.
4. A scan worker fetches that exact file version, calculates its hash, and takes out its text and tables (section 8).
5. It stores finding counts, fingerprints and content codes, never raw values or text. In the same transaction it evaluates S3 policies and leaves a note.
6. A linking worker then updates lineage (section 7.4).

For a download, it stores a read record and leaves a note. For a delete, it marks the current artifact as deleted but keeps its history and fingerprints.

### 3.2 AI prompt
1. The user calls the gateway with their own gateway key.
2. The gateway scans all message text and evaluates policy **locally**.
3. It publishes an event holding the decision, redacted text and fingerprints.
4. It then forwards the request, forwards a redacted version, or returns 403.
5. The processor stores the prompt as an artifact, raises an alert if the decision was not `ALLOW`, and leaves a note for the linking workers. It does not re-evaluate the policy.

**Timing:** a prompt event arrives in under a second, but CloudTrail records usually arrive minutes later. The download can therefore reach us **after** the prompt it explains. Lineage must be recalculated when the late event arrives (section 7.4).

## 4. Contracts

Every service depends on these, so a change here means changing all services that use it. They are in `contracts/`.

### 4.1 Kafka
- Topic: `activity.v1`. Dead letters: `activity.v1.dlq`. Four partitions each, read by four threads. The order of events does not matter (section 7.4), so partitions can be added at any time
- Key: `resource.bucket + "/" + resource.key` for S3, `actor.raw_id` for prompts
- Value: JSON, UTF-8, as below. Consumers ignore unknown fields.

### 4.2 Event: S3

```json
{
  "schema_version": 1,
  "event_id": "s3:7f1c2f0e-1111-4a4a-9b9b-000000000001",
  "source": "aws_s3",
  "action": "OBJECT_COPIED",
  "occurred_at": "2027-01-04T10:05:00Z",
  "actor": { "raw_id": "arn:aws:iam::111122223333:user/rahul" },
  "resource": { "bucket": "team-data", "key": "temp.csv", "version_id": "v1" },
  "copy_source": { "bucket": "prod-data", "key": "customers.csv", "version_id": null },
  "prompt": null
}
```

- `action`: `OBJECT_UPLOADED`, `OBJECT_READ`, `OBJECT_COPIED`, `OBJECT_DELETED`, `PROMPT_SUBMITTED`
- `event_id`: `s3:` plus the CloudTrail `eventID`. It must be the same each time a record is processed.
- `copy_source` is set only for `OBJECT_COPIED`.
- `version_id` may be null for reads and copy sources. It means "the version current at `occurred_at`".
- `version_id` is required for uploads and copies, so versioning must be enabled on tracked buckets.

### 4.3 Event: prompt

```json
{
  "schema_version": 1,
  "event_id": "ai:0b6f8c52-2222-4c4c-8d8d-000000000002",
  "source": "ai_gateway",
  "action": "PROMPT_SUBMITTED",
  "occurred_at": "2027-01-04T10:17:00Z",
  "actor": { "raw_id": "gwkey:yash-laptop" },
  "resource": null,
  "copy_source": null,
  "prompt": {
    "model": "example-model",
    "redacted_text": "Summarise these customers: [IN_PAN], ...",
    "decision": "BLOCK",
    "policy_id": "pan-in-prompt",
    "findings": [
      {
        "data_type": "IN_PAN",
        "distinct_count": 1,
        "fingerprints": ["f6756243ba3d4ebd8f472f4f26448660c1cfba64e7caaf0fe2b169d68be081e9"]
      }
    ]
  }
}
```

- `decision`: `ALLOW`, `ALERT`, `REDACT`, `BLOCK`
- `policy_id` is null when the decision is `ALLOW`.
- The example is shortened. A real blocked prompt would list at least five fingerprints.
- `raw_id` uses the key's **name**, never the secret key.
- `redacted_text` is cut to 2,000 characters, after redaction.

### 4.4 Detection rules

Both Go and Java implement these and must pass the same `contracts/pii-test-cases.json`. Regexes must work in Go's RE2 engine, so lookaheads are not allowed. All matching is ASCII-only.

| Type | Match | Extra check | Normalised form |
|---|---|---|---|
| `CARD` | `\b(?:\d{13,19}|\d{4}[ -]\d{4}[ -]\d{4}[ -]\d{4}|\d{4}[ -]\d{6}[ -]\d{5})\b` | Luhn checksum | Digits only |
| `AADHAAR` | `\b[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}\b` | Verhoeff checksum | Digits only |
| `IN_PAN` | `\b[A-Za-z]{3}[ABCFGHJLPTabcfghjlpt][A-Za-z]\d{4}[A-Za-z]\b` | None | Uppercase |

- Run in the order shown. Replace a valid match with its placeholder before the next detector runs, so part of a card is never reported as an Aadhaar number.
- If a match fails its checksum, skip only its first group of digits and search again. In `2024 9999 9999 0019` the valid number overlaps the failed match.
- Counts are of **distinct normalised values**.
- Redaction replaces each match with `[CARD]`, `[AADHAAR]` or `[IN_PAN]`.
- `IN_PAN` is the Indian tax ID. It is named this way because "PAN" also means a card number.

### 4.5 Fingerprints

```
fingerprint = lowercase_hex( HMAC-SHA256( key = FINGERPRINT_KEY, message = data_type + ":" + normalised_value ) )
```

A plain hash is not enough: these values have few combinations and could be guessed. The gateway and processor share `FINGERPRINT_KEY` through environment variables.

The content of files uses other codes, with a key of its own (`CONTENT_KEY`) that only the processor has. [scope.md](scope.md#how-content-is-compared) explains them.

Test vectors, using the key `poc-test-key`:

| Type | Value | Fingerprint |
|---|---|---|
| `IN_PAN` | `ABCPE1234F` | `f6756243ba3d4ebd8f472f4f26448660c1cfba64e7caaf0fe2b169d68be081e9` |
| `AADHAAR` | `999999990019` | `b43027bfdefbf5d7d5b95cb8e38bb1dd8eb94d1325d4518174fa153e27220a7e` |
| `CARD` | `4111111111111111` | `df60a9d2ffa59152153a8d35a5d9d29117c5156e09e9ddc22701c8c2fe246a03` |

Must **not** match: `999999990010` (bad Verhoeff), `4111111111111112` (bad Luhn), `ABCDE1234F` (invalid fourth letter).

### 4.6 Configuration

`config/identities.yaml` joins the same person across both sources. Without it, Y in AWS and Y in the gateway look like two people and the main story fails.

```yaml
people:
  - id: xena
    raw_ids: ["arn:aws:iam::111122223333:user/xena"]
  - id: yash
    raw_ids: ["arn:aws:iam::111122223333:user/yash", "gwkey:yash-laptop"]
```

The processor does this mapping. An unknown `raw_id` is used as the person ID unchanged.

`config/buckets.yaml` labels buckets. "Public" is only a **label**, so no real bucket has to be exposed.

```yaml
buckets:
  prod-data: private
  team-data: private
  public-site: public
```

`config/policies.yaml`:

```yaml
policies:
  - id: pan-in-prompt
    source: ai_gateway
    when:
      data_types: [IN_PAN]
      min_count: 5
    action: BLOCK
    severity: HIGH
  - id: sensitive-file-in-public-bucket
    source: aws_s3
    when:
      data_types: [IN_PAN, AADHAAR, CARD]
      min_count: 1
      bucket_label: public
    action: ALERT
    severity: CRITICAL
```

- `min_count` is the total distinct count across the listed types.
- All conditions under `when` must be true.
- For prompts, the strongest matching action wins: `BLOCK`, `REDACT`, `ALERT`, then `ALLOW`. S3 policies support only `ALERT`, because the action has already happened.
- Invalid policy files stop the service at startup.

### 4.7 Database

Only the processor uses the database. Flyway creates it from the files in `processor/src/main/resources/db/migration`. The result is:

```sql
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
  sha256              TEXT, -- of the whole file; empty for a prompt, an empty file, and until the file was read
  media_type          TEXT, -- found from the content
  scan_status         TEXT NOT NULL CHECK (scan_status IN ('PENDING', 'SCANNED', 'HASH_ONLY', 'FAILED')),
  scan_reason         TEXT, -- why the text is not known, for HASH_ONLY
  scan_attempts       INT NOT NULL DEFAULT 0,
  failed_fetches      INT NOT NULL DEFAULT 0, -- of these attempts, those where the download failed
  -- The scan workers' list of work. Empty when the file is done.
  next_scan_at        TIMESTAMPTZ,
  deleted_at          TIMESTAMPTZ,
  UNIQUE (bucket, object_key, version_id)
);
CREATE INDEX artifacts_next_scan ON artifacts ((scan_status = 'FAILED'), next_scan_at) WHERE next_scan_at IS NOT NULL;
CREATE INDEX artifacts_person_time ON artifacts (person_id, created_at);
CREATE INDEX artifacts_copy_source ON artifacts (copy_source_bucket, copy_source_key);
-- Finds the versions of a file next to a given one.
CREATE INDEX artifacts_versions ON artifacts (bucket, object_key, created_at, event_id);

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

-- The content of a file as sorted 8-byte codes in one row, because one row per code would make large files very slow.
-- Only codes made with the same key can be compared.
CREATE TABLE content_codes (
  artifact_id UUID NOT NULL REFERENCES artifacts(id),
  kind        TEXT NOT NULL CHECK (kind IN ('TEXT', 'TABLE')),
  key_id      TEXT NOT NULL,
  divisor     INT NOT NULL, -- large files keep only the codes that are multiples of this
  codes       BYTEA STORAGE EXTERNAL NOT NULL, -- not compressed, because codes look like random bytes
  PRIMARY KEY (artifact_id, kind, key_id)
);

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
-- A busy file has thousands of versions and reads. This finds the reads between two versions without looking at all of them.
CREATE INDEX object_reads_file_time ON object_reads (bucket, object_key, read_at);

-- One parent for each child.
CREATE TABLE lineage_edges (
  child_id   UUID PRIMARY KEY REFERENCES artifacts(id),
  parent_id  UUID NOT NULL REFERENCES artifacts(id),
  method     TEXT NOT NULL CHECK (method IN ('DIRECT_COPY', 'SAME_CONTENT', 'SIMILAR_CONTENT', 'PII_OVERLAP')),
  confidence TEXT NOT NULL CHECK (confidence IN ('CERTAIN', 'HIGH', 'PROBABLE', 'POSSIBLE')),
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

-- Finds the deletes of one file. Without it, every upload would read the whole events table.
CREATE INDEX events_deletes ON events ((payload -> 'resource' ->> 'bucket'), (payload -> 'resource' ->> 'key'))
  WHERE action = 'OBJECT_DELETED';

-- Notes for the linking workers. A note is saved in the same transaction as its event, and deleted in
-- the same transaction as the link it leads to, so neither a crash nor a race can lose a link.
CREATE TABLE link_todo (
  id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  note_type  TEXT NOT NULL CHECK (note_type IN ('ARTIFACT_CREATED', 'FILE_READ')),
  event_id   TEXT NOT NULL REFERENCES events(event_id),
  -- Empty at first. A note that affects several items is replaced by one note for each of them.
  item_id    UUID REFERENCES artifacts(id),
  attempts   INT NOT NULL DEFAULT 0,
  run_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  -- When the event was stored. run_at cannot tell how long a note has waited, because it moves on after a failure.
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
) WITH (
  -- Taking the next note passes over the notes deleted since the last cleaning. By default, Postgres cleans
  -- a table only after a fifth of it has changed.
  autovacuum_vacuum_scale_factor = 0, autovacuum_vacuum_threshold = 1000, autovacuum_vacuum_cost_delay = 0
);
CREATE INDEX link_todo_next ON link_todo ((item_id IS NOT NULL), run_at, id);
CREATE INDEX link_todo_event ON link_todo (event_id);
CREATE INDEX link_todo_item ON link_todo (item_id) WHERE item_id IS NOT NULL;
```

### 4.8 Processor API

| Method and path | Returns |
|---|---|
| `GET /api/events?limit=50&person=&action=` | Latest events |
| `GET /api/events/{event_id}` | One event, or 404 if it is not processed yet |
| `GET /api/people` | Everyone seen in an event |
| `GET /api/files?q=&sensitive=` | The newest version of each S3 file |
| `GET /api/artifacts?bucket=&key=` | All versions of a file |
| `GET /api/artifacts/{id}` | One artifact with finding counts |
| `GET /api/artifacts/{id}/lineage` | Ancestors and descendants |
| `GET /api/alerts?severity=&person=&event_id=` | Latest alerts |
| `GET /api/alerts/{id}` | One alert with its lineage |
| `GET /api/policies` | The active rules |

Lineage is read when requested, so an existing alert shows its path as soon as a late event supplies the link. `pending` is true while a link may still be added (section 7.4). `contracts/openapi.yaml` describes every field.

```json
{
  "artifact_id": "33333333-3333-4333-8333-333333333333",
  "pending": false,
  "nodes": [
    { "id": "11111111-1111-4111-8111-111111111111", "kind": "S3_OBJECT", "label": "prod-data/customers.csv", "person_id": "xena", "created_at": "2027-01-04T10:00:00Z" },
    { "id": "33333333-3333-4333-8333-333333333333", "kind": "PROMPT", "label": "AI prompt", "person_id": "yash", "created_at": "2027-01-04T10:17:00Z" }
  ],
  "edges": [
    {
      "parent_id": "11111111-1111-4111-8111-111111111111",
      "child_id": "33333333-3333-4333-8333-333333333333",
      "method": "PII_OVERLAP",
      "confidence": "PROBABLE",
      "evidence": { "read_event_id": "s3:7f1c2f0e-1111-4a4a-9b9b-000000000003", "read_at": "2027-01-04T10:05:00Z", "shared_values": 40, "child_values": 40, "containment": 1.0 }
    }
  ]
}
```

### 4.9 Gateway API

`POST /v1/chat/completions`, using the OpenAI-style request format, with `Authorization: Bearer <gateway key>`.

| Case | Response |
|---|---|
| Unknown gateway key | 401 |
| `stream: true`, or content that is not text | 400, not supported |
| Blocked by policy | 403 with `{"error":{"type":"policy_violation","policy_id":"pan-in-prompt","message":"..."}}` |
| Scan error, or Kafka publish fails | 503, **and the prompt is not forwarded** |
| Allowed or redacted | The provider's response, unchanged |

- Once a prompt is recorded, the response has its event ID in the `X-Event-Id` header, so a caller can find it in the processor API.
- Every message in the request is scanned, including system messages.
- Only fields that are scanned or harmless are accepted. Any other field leads to 400, so text cannot bypass the scan. The gateway forwards the request as it has understood it, never the original bytes.
- The gateway key is replaced with the provider key before forwarding.
- Set the provider with `UPSTREAM_BASE_URL` and `UPSTREAM_API_KEY`. The default is `fake-ai`. A provider without an OpenAI-compatible endpoint needs a small adapter.

## 5. Basic decisions

These would be costly to change later, so they were made first.

1. **Duplicates are harmless.** An event is inserted with `ON CONFLICT DO NOTHING`. If nothing was inserted, the processor stops there. All database changes for one event share one transaction.
2. **The order of arrival does not matter.** All logic uses `occurred_at`, never `received_at`.
3. **No raw PII** in Kafka, Postgres, logs or error messages.
4. **Fail closed.** If the gateway cannot scan or record a prompt, it does not send it.
5. **Confirm last.** A Kafka offset is committed after the database commit. In AWS mode, an SQS message will be deleted after Kafka has confirmed its events.
6. **Inputs can be exchanged.** `RecordSource` in the connector and `ObjectStore` in the processor are interfaces. Today both use a local folder. SQS and S3 will be the second implementation.

## 6. S3 connector

**Record mapping**

| CloudTrail `eventName` | Action |
|---|---|
| `PutObject` | `OBJECT_UPLOADED` |
| `GetObject` | `OBJECT_READ` |
| `CopyObject` | `OBJECT_COPIED` |
| `DeleteObject` | `OBJECT_DELETED` |
| Anything else | Ignored, and its name is logged at debug level |

- Records with an `errorCode` are skipped, because the action failed.
- Records of the principals in `IGNORED_PRINCIPALS` are skipped. **In AWS mode, the processor's own role must be listed**, or each file that it reads creates a new read event.
- The copy source may be URL-encoded and may include a version ID.
- Large files that are uploaded in parts produce other event names, and are not supported yet.

**Local mode (built):** the connector reads JSON files in the format of CloudTrail (`{"Records": [...]}`) from `INBOX_DIR`, in the order of their names, and publishes them.

**AWS mode (planned):** CloudTrail writes its logs to a separate bucket. That bucket notifies SQS. The connector reads the message, downloads the gzipped log and publishes its records. The first step will be to capture one real record of each type, and to check the field names against them.

## 7. Lineage

```java
public interface LineageService {
    void onArtifactCreated(String eventId);   // leaves a note, in the caller's transaction
    void onObjectRead(String eventId);        // leaves a note, in the caller's transaction
    LineageGraph getLineage(UUID artifactId);
}
```

Events are **saved first, then read, then linked**. Saving an upload leaves work for the scan workers. When a file was read, or a download or prompt was saved, a note goes into the table `link_todo`. Linking workers handle the notes, normally well under a second later.

### 7.1 Finding a file version
If the version ID is known, it is used. Otherwise it is the newest version of that bucket and key with `created_at <= occurred_at` of the read or copy. If there is none yet, no link is made, and a later event leads to another attempt.

### 7.2 Choosing the parent
**Direct copy:** if the child has a copy source, it is linked to it as `DIRECT_COPY`, `CERTAIN`. The other methods are not tried.

**Otherwise**, the candidates are the files that this person read in the 24 hours before the child was created. The parent must have been created before the child. Each one is compared with the child:

| Strength | Condition | Link |
|---|---|---|
| 1 | Same SHA-256 | `SAME_CONTENT`, `HIGH` |
| 2 | The same content, and not much more | `SIMILAR_CONTENT`, `HIGH` |
| 3 | Most of the content | `SIMILAR_CONTENT`, `PROBABLE` |
| 4 | At least 10 shared PAN, Aadhaar or card numbers, and at least half of those in the child | `PII_OVERLAP`, `PROBABLE` |
| 5 | Some of the content | `SIMILAR_CONTENT`, `POSSIBLE` |

[scope.md](scope.md#how-content-is-compared) defines "the same", "most" and "some". For prompts only row 4 applies, because the gateway passes on nothing but fingerprints.

The strongest match wins. Within the same strength: the larger share of the child, then the larger share of the parent, then the most recent read.

The codes of two files are compared in Java (`Overlap.java`), by walking through both sorted lists once. Only a few candidates are in memory at a time, because a busy account can have read thousands of files.

### 7.3 Evidence
Each link stores why it was made: the read event and its time, what was compared (text, table or personal data), the counts, and the shares.

### 7.4 Notes and linking workers
Recalculating a child replaces its existing edge, so repeating it is safe.

| Note | Left when | What is calculated again |
|---|---|---|
| `ARTIFACT_CREATED` | A file was read, or that failed, or a prompt is stored | That artifact. For a file, also the copies of exactly this version, and what people created within 24 hours after they read exactly this version |
| `FILE_READ` | A download is stored | What this person created within 24 hours after it, if the file that was read alone would be enough for a link |

A worker (`Linker.java`) handles one note in **one transaction**:

1. Take a note with `FOR UPDATE SKIP LOCKED`, so that other workers take the next one.
2. Find the items that the event affects. If there are several, replace the note by one note for each item, and stop here. An item that already has a waiting note gets no second one, because its calculation will see this event too. A note that a worker is handling right now does not count as waiting: that calculation may have started too early.
3. Lock the item.
4. Only then search for its parent, replace its link, and delete the note.

So a transaction never links more than one item. This matters for a busy account: one download can affect thousands of items, and together they would be locked for minutes. New events are taken before the notes for single items, so they do not wait for a busy account. And because one calculation sees every event stored so far, it answers all notes that wait for the same item at once.

**Why no link can be lost.** A link needs a file, a read and a later item. One of them is committed last. A note becomes visible together with its event, so when the note of the last one is handled, all three are visible. If two workers handle the same item, the second waits for the lock and searches after it has it, so the last result is based on all the data. For the same reason, the other notes for an item are deleted **before** the search and never after it: the search then sees all their events.

**Why a crash is harmless.** A note disappears only together with the new link, or with the notes that replace it. After a crash both are undone, and the note is handled again. A note that fails is postponed by 1 second, then 2, 4 and so on, up to 5 minutes, so it never blocks the others and is never given up.

The lineage answer has a field `pending`. It is true while one of the shown files, or a file that this person downloaded, is not read yet, while a note waits for one of the shown items, or a download by the same person has not been looked at yet. The UI then says "Looking for the source" instead of "No source is known".

### 7.5 Reading the graph
A recursive SQL query goes upwards and downwards from the artifact, up to 20 steps each.

### 7.6 Known limits
- [What the comparison of content cannot recognise](scope.md#what-it-cannot-recognise)
- A file made from two sources shows only one parent, the strongest match.
- A person who gets the file outside S3, such as by email, has no read record and is not linked.
- Files uploaded before tracking started are unknown.
- Values split across two prompt messages or two text parts of one message, joined to other text by an underscore, or written with unusual separators are not detected.
- In a run of several numbers separated only by spaces, digits from two neighbours can pass the card checksum by chance, so the reported type or value can be wrong.
- Bucket and key names are stored as they are, so a file **named** after a PAN would put that value in the database.
- A prompt with more than roughly 15,000 distinct sensitive values makes an event too large for Kafka. The gateway refuses it with 503, but no alert is recorded.

## 8. Processor details

- **Local object store:** `OBJECTS_DIR/{bucket}/{key}/{version_id}`. Paths that lead out of the root folder are rejected.
- **Scan workers** (`ScanQueue.java`) take the next file with `FOR UPDATE SKIP LOCKED`, and read it without an open transaction. A worker claims a file for 30 seconds and keeps extending that, so after a crash another worker takes over soon. Files that failed before come last.
- **Reading a file:** `FileScanner` downloads it to a temporary file and calculates the hash on the way, however large it is. Up to 50 MB go to a **reader process** (`ReaderProcess`, one for each worker), a second Java process that runs Tika. Not only reading but also cleaning the text happens there, because both can take forever for a malicious file. The process is stopped after 30 seconds and has 256 MB of its own. It gets no environment variables, so no password or key. It runs as the same user, though: this protects against broken files and simple attacks, not against somebody who can run code through a mistake in a parser.
- **Three attempts:** a file that was too slow, or whose reader or service died, is tried again, because a busy machine or a restart can be the reason. After three times, only its hash is used. A failed download does not count.
- **Temporary files** are in one folder, which is emptied at the next start in case of a crash.
- **Files whose text cannot be read** get the status `HASH_ONLY` with a reason. They are still linked while they stay unchanged.
- **Confirming to Kafka** happens after every 10 events. After a crash, up to 10 are delivered again, which changes nothing.
- **Settings:** `KAFKA_CONSUMERS`, `SCAN_WORKERS` and `LINK_WORKERS` are the numbers of threads, 4 each. The database pool (`DB_POOL_SIZE`, 20) must be larger than all of them together.
- **Failed fetch:** the status is `FAILED`, and the file is tried again later (section 12).
- **Unreadable Kafka message:** it moves to the dead-letter topic. Its offset is logged, but not its content.
- **Prompts** are not scanned again. Their findings and fingerprints come with the event.

## 9. Repository layout

```
s3-connector/        Go
ai-gateway/          Go
processor/           Java, with the database migrations
frontend/            React, with its browser tests in frontend/e2e
simulator/, fake-ai/ Go, stand-ins for AWS and the AI provider, only for demos and tests
contracts/           event.schema.json, openapi.yaml, simulator.yaml, runtime.md, pii-test-cases.json
config/              identities.yaml, buckets.yaml, policies.yaml, gateway-keys.yaml
monitoring/          Prometheus settings, alert rules with their tests, and the Grafana dashboard
e2e/                 the demo, and the tests against the running system
runtime/             local folders that stand in for S3 and for the CloudTrail log bucket
docs/                this document, scope.md, resilience-and-load-testing.md
docker-compose.yml
Makefile             make up, demo, test, e2e, browser, failures, monitoring, load, dlq, replay-dlq, logs, down
```

## 10. Milestones

| Step | Work | Status |
|---|---|---|
| **M0** | Contracts, configuration, Docker Compose | Done |
| **M1** | A thin path from one CloudTrail record to the API | Done |
| **M2** | S3 connector, AI gateway, and the processor with scan, policies, alerts and API | Done |
| **M3** | Lineage | Done |
| **After M3** | Failure handling (section 12), web UI (15), monitoring (16), load tests (17) | Done |
| **Content** | Every file type is followed, and files are compared by their content ([scope.md](scope.md)) | Done |
| **M4** | AWS mode: the main story on a real AWS account | Planned |

**How it is tested**
- Logic has unit tests. The connector and the gateway are also tested as a whole against an in-memory Kafka, and the processor against real Kafka and Postgres containers.
- The running system is tested from outside: whole stories, the UI in a browser, crashes and outages, and the alerts of the monitoring.
- GitHub runs all of these tests after every push.
- Only generated personal data is used. Keys and real AWS account IDs are never committed.

## 11. Acceptance scenarios

These are the end-to-end tests in `e2e/test_e2e.py`. X, Y and Rahul are three people.

| # | Scenario | Expected |
|---|---|---|
| 1 | X uploads a file with 500 PANs; Rahul copies it to `team-data`, then to `public-site` | Three-node chain, both links `CERTAIN`; critical alert |
| 2 | Y reads the file and uploads it unchanged under a new name | `SAME_CONTENT`, `HIGH` |
| 3 | Y reads the file, then uploads 300 PANs, 290 of them from it | `SIMILAR_CONTENT`, `PROBABLE`, about 97% of the new file is known |
| 3b | Y reads a Word file, table or presentation, and uploads it edited, in another format, or inside a zip | `SIMILAR_CONTENT`, `HIGH` or `PROBABLE`; no link for unrelated files |
| 3c | Y reads a recording, a scanned PDF or a locked PDF, and uploads it unchanged | `SAME_CONTENT`, `HIGH`; the reason why its text is not known |
| 4 | **Y reads the file, then submits 40 of its PANs in a prompt** | 403; nothing reaches fake-ai; alert shows the link to the file |
| 5 | Same as 4, but the read event arrives **after** the prompt event | Same final result as 4 |
| 6 | Y reads the file, then uploads a file with 300 unrelated PANs | No link |
| 7 | The same CloudTrail file is processed twice | No duplicate events, artifacts or alerts |
| 8 | A prompt has no sensitive data | Forwarded; no alert |
| 8b | A prompt has card and Aadhaar numbers, but breaks no policy | Forwarded; the stored text is redacted |
| 9 | After all of these | No raw personal data in Kafka, Postgres or the logs |

## 12. Failure handling

**The guarantee:** events are delivered at least once and applied exactly once. Each step confirms its input only after its output is safe, so a crash causes a repeat and never a loss. Repeats are ignored by event ID.

| Failure | What happens |
|---|---|
| A service crashes | Docker restarts it. The connector sends its files again; the processor continues from its last committed offset. |
| Postgres is down | The processor retries the same event, waiting 1 to 10 seconds, until it works. Later events wait in Kafka. |
| Kafka is down | The connector retries the same file. The gateway answers 503 and sends nothing to the AI provider. |
| A message is invalid | It goes to `activity.v1.dlq` at once. |
| A message fails for another reason that is not an outage | It is tried 4 times, then goes to `activity.v1.dlq`. |
| The dead-letter topic is unavailable | The message stays on the main topic and is tried again. |
| A file cannot be fetched, or nothing arrives for 60 seconds | The status is `FAILED`. It is tried again after 5 seconds, then less and less often, at most hourly, until it works. When it works, the missing alert and links are added. |
| A file makes the reader process hang or use too much memory | Only that process is stopped, and the next file gets a new one. A file that was too slow is tried three times. Then it is tracked by its hash alone. |
| The processor stops while it reads a file | Another worker reads the file again after about 30 seconds. |
| The Kafka consumer stops forever | The processor exits, so that Docker starts a new one. |

**Outage or bad message?** This decision matters most. If an outage counted as a bad message, a short database problem would empty the topic into the dead-letter topic. If a bad message counted as an outage, it would block the topic forever. So only database errors caused by the data itself (SQLState classes 22, 23 and 54) count as the message's fault, and every other database error counts as an outage.

**Working in parallel.** Four threads save events, four workers read files and four workers add links, in every instance of the processor. An earlier version took one global lock forevery write. These rules replaced it:

| What could go wrong | What prevents it |
|---|---|
| A file and the read of it, saved at the same moment, do not see each other, so their link is never made | Linking happens after the commit, from notes (section 7.4) |
| Two workers calculate the link of one item, and the older answer wins | The row lock on that item, taken before the search |
| An upload and the delete of the same file do not see each other, so `deleted_at` stays empty | A lock per file (`pg_advisory_xact_lock` on bucket and key) for uploads, copies and deletes |
| The same event is saved twice | The primary key of `events`. The second transaction waits, then stops |
| Two workers finish the same scan | The update applies only while the scan status is still `PENDING` or `FAILED` |
| Two transactions wait for each other forever | A worker locks only one item, and changes to one file wait for the lock of that file. If it happens anyway, Postgres stops one and it is tried again |

**What this does not cover**
- Kafka and Postgres each run as one copy on one machine. If its disk is lost, the data is lost. In production, use three Kafka brokers (`min.insync.replicas=2`; producers already wait for all replicas) and a replicated Postgres.
- Kafka keeps events for 7 days, so the processor must not be down for longer.
- If Postgres accepts a query and then never answers, the processor waits 5 minutes before it retries.
- While Postgres is down, later events wait.
- After an upgrade from a version that did not compare content, all stored files are read again before new ones. Until that is done, alerts for new files are late.
- Very large files need memory. Eight files of 9 to 45 MB, two of them with 880,000 PANs, were read four at a time in a container with 2 GB: it took about 75 seconds and at most 1.8 GB. With 1.5 GB, the processor crashed once and then went on by itself. With less than 2 GB, set `SCAN_WORKERS` lower.
- Old versions of the processor leave no notes for the workers. Never run one next to this version; stop it first, as Docker Compose does.
- During a burst, events are saved faster than they are linked. Alerts are not affected, but links appear later. The dashboard shows how many notes wait, and the oldest one's age.
- After a gateway timeout, the prompt may be recorded although it was not sent. The caller gets a 503.
- Docker does not restart a service that is only unhealthy. Kubernetes would.

## 13. Next steps

First comes the rest of the [order of work](scope.md#order-of-work): real S3 events. These wait until it is complete:

1. Read stored files again after a change of the content key
2. Smaller list answers, so that opening a page cannot slow down the processing
3. Bulk-download policy, and detecting when a bucket becomes public
4. Multipart uploads, multiple parents and streaming AI responses
5. Kubernetes

## 14. AWS setup (planned)

For the first test with a real account:

- Create a **billing alert first**. CloudTrail S3 data events and S3 storage can cost money, so check current pricing.
- Enable CloudTrail S3 data events, read and write, for the demo buckets only.
- Turn on versioning for the demo buckets.
- Use a separate bucket for CloudTrail logs, and do not track it.
- Keep every bucket private. "Public" is only a label in `buckets.yaml`.
- Give the connector access only to its queue and the log bucket. Give the processor read access only to the demo buckets.
- Upload generated data only, and delete everything after recording the demo.

## 15. Web UI

**For whom:** a security team that asks "what needs attention, how did the data get there, can I trust that link, and who did it?"

| Screen | Answers |
|---|---|
| Alerts | What needs attention, filtered by severity or person |
| Alert details | How the data got there: the lineage graph, and the evidence behind each link |
| Activity | What each person did, and which events arrived late |
| Files | Where the sensitive data is, and where each file went |
| Playground | How the components work together, in five stories with generated data |

**Choices**
- **React with Vite, not Next.js.** This is an internal tool, so it needs no server-side rendering or SEO, and Spring Boot is already the backend. The build is plain static files.
- **One address.** nginx serves the UI and forwards `/api`, `/sim` and `/gateway`, so the backend needs no CORS rules.
- **Polling every 2 seconds.** It is simple, and the UI recovers by itself after an outage. Server-sent events would be the next step with many users.
- **Types come from the contracts.** `npm run types` generates them from `openapi.yaml`, and the Java tests check the API against the same file. A contract change that the UI does not handle fails the build.
- **The UI decides nothing about lineage or alerts.** The Playground predicts the result of an edit to teach the rule, then shows what the backend really did.
- **The simulator is a separate service**, so no demo code is in the real components. It only writes to the folders that stand in for AWS. Remove it, and the Playground, for real use.

**Limits:** no login, lists show the newest 200 rows, and an alert cannot be marked as resolved yet.

## 16. Monitoring

```
processor (every instance) --+
ai-gateway ------------------+--> Prometheus --> alert rules
s3-connector ----------------+         |
kafka-exporter --------------+         +-------> Grafana dashboard
```

| Service | Reports |
|---|---|
| processor | Events saved and the time until they were, files read and files that wait, linking notes, database connections, threads, memory, API times |
| ai-gateway | Every request with exactly one outcome, the time for recording and for the AI provider |
| s3-connector | Records and files by result, and files that wait |
| kafka-exporter | The queue length and the processor's position in each partition |

**Choices**
- **Progress, not only health.** A service can be up while nothing moves, for example when one event is tried again and again. So the most important alert, `ProcessingStopped`, looks at the position in Kafka.
- **The queue is measured from outside.** The processor cannot report its own queue while it is down. Kafka's own number is -1 for a partition where nothing was ever processed, so the rules calculate it from the positions.
- **Unknown is not zero.** If the database fails or hangs, the processor reports "unknown" instead of its last number.
- **A loss stays visible.** After Kafka deleted unprocessed events, the processor goes on without an error. `EventsLost` therefore stays for a day.
- **Quiet when all is well.** Alerts wait a while, so that a restart, a short burst or one very large file raises nothing. Each alert says what to do. One case can still look like a stop: ten files with close to a million values each, one after the other in the same partition, because the position moves only after every 10 events.
- **The metrics of the gateway have their own port**, because its callers have no business reading them.
- **Logs** are JSON in every service, and Docker keeps 30 MB for each. There is no central log search and no tracing, which would be too heavy for this project.

**Tests:** `monitoring/alerts.test.yml` tests every rule on made-up numbers, also that it does not fire too early. `e2e/test_monitoring.py` causes the real failures on the running system, and checks that every chart gets data.

## 17. Capacity and bottlenecks

Measured on one machine with 4 cores that also ran the load generator, with generated events: 40% uploads, 10% copies and 50% downloads of small files. **The numbers compare variants. They do not predict a real server.**

### How it scales

Measured on 29 December 2026, before the improvements at the end of this section and before files were compared by their content.

| Changed | Events saved per second | Meaning |
|---|---|---|
| 1, 2, 4 threads | 309, 467, 705 | More threads help up to about 4 |
| 8, 16 threads | 671, 757 | They wait for Postgres to write to disk |
| 1, 2, 3 processors with half a core each | 146, 299, 428 | Processors scale almost perfectly while the CPU is the limit |
| Postgres with 0.5, 1, 2 cores | 207, 467, 637 | A small Postgres limits everything, however many processors there are |

To run several processors: `PARTITIONS=12 PROCESSOR_MEMORY=2g docker compose up -d --scale processor=3`. Each processor has 4 threads, so there should be 4 partitions for each. Without `PROCESSOR_MEMORY`, each may use 40% of Docker's memory, and more for its reader processes. Postgres allows 100 connections and each processor opens 20, so for more than 4 processors lower `DB_POOL_SIZE`.

**Overload with failures:** two processors got 1,500 events per second for 4 minutes, about 1.5 times what they could do. In between, one of them and then Postgres were killed. All 360,000 events were stored, none became a dead letter, and the queue was empty 142 seconds after the load ended. The last link came 6 minutes later.

### Which part is the bottleneck, and when

| Condition | Bottleneck | Why | What reduces it |
|---|---|---|---|
| Many small files | Postgres, writing to disk | Every event is one transaction, and each commit waits for the disk | **Save 50 events in one transaction: 1,217 per second in a prototype, instead of about 790** |
| Files with many values | Postgres, storing fingerprints | 1,000 values take 144 ms, nearly all of the time | Store them as 32 bytes instead of 64 characters, and in larger groups |
| Files with much text, slow or few processors | Processor CPU | Taking out the text and hashing its pieces | More processors, or more scan workers on a machine with more cores |
| Most events concern one file or one person | One partition, so one thread | The Kafka key is the file or the person | **Spread events evenly, because their order does not matter: in a prototype, the prompts of one account went from 641 to 927 per second, and one busy file from 297 to 400** |
| Events arrive faster than links are made | Linking, searching for the source | The later a note is handled, the more items it affects | It catches up by itself. Fewer values to compare for very active people |
| Many open UI pages and a large database | Postgres, list queries | With 1 million events a page takes 1 to 3 seconds, every 2 seconds. With 12 open pages, saving an event took 7.7 seconds instead of 0.5 | Smaller lists, better indexes, a separate connection pool or a read replica |
| 3,000 prompts per second | Nothing yet | The gateway used 0.7 cores | More gateways |

### What this review changed

| Problem | Before | After |
|---|---|---|
| Finding what a new version of a very busy file affects | 679 ms for each version, never caught up | 13 ms |
| Marking versions as deleted, for a file with 3,000 versions and 300 deletes | More than 100 seconds for each upload | Less than 0.05 seconds |
| Linking notes during the overload | 6.6 million, 46 for each item | At most one waiting for each item |
| Every event was confirmed to Kafka alone | About 700 events per second | About 790, confirming every 10 events |
| The gateway opened a new connection for nearly every prompt | At 3,000 per second 10% failed | None fail, and the bundled fake AI's answer takes less than 38 ms for 95% of them |

**What reading files afterwards costs.** Since then, an event is stored before its file is read, and files are compared by their content. Both versions were measured one after the other on the same machine, until every file was read and every link made:

| Files | Before | Now |
|---|---|---|
| Tiny, with 4 PANs | 436 events per second | 292 |
| About one page of text | 455, without comparing the text | 235, with the comparison |

The results differ by up to a fifth from one run to the next. Each upload needs one more transaction, and a second Java process reads the file. In return, a slow or broken file no longer stops the events behind it. Claiming a file does not wait for the disk (`synchronous_commit = off`), because a lost claim only means that the file is read again. Without that, tiny files came to 195 per second instead of 293 on a busier machine. The codes of one page take about 19 KB.

Two ideas brought nothing when measured, and were dropped: confirming to Kafka without waiting for the answer, and letting Postgres delay commits to write several at once.

Try it: `docker compose exec simulator simulator load s3 -rate 500 -seconds 60`, and `-h` for more, such as `-hot-file 90`.
