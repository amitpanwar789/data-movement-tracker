# Runtime contract

Ports, environment variables and files shared by the services. `docs/HLD.md` section 4 defines the data formats.

| Service | Port | Health | Environment variables (default) |
|---|---|---|---|
| processor | 8080, not published, so that several can run; use http://localhost:3000/api | `GET /actuator/health`, metrics `GET /actuator/prometheus` | `KAFKA_BROKERS` (localhost:9092), `KAFKA_TOPIC` (activity.v1), `KAFKA_GROUP` (processor), `DB_URL` (jdbc:postgresql://localhost:15432/tracker), `DB_USER` (tracker), `DB_PASSWORD` (tracker), `OBJECTS_DIR` (../runtime/objects), `CONFIG_DIR` (../config), `FINGERPRINT_KEY` (required), `CONTENT_KEY` (required, at least 32 characters), `ALLOW_DEMO_KEYS` (false; the public demo keys stop the service unless this is true), `KAFKA_CONSUMERS`, `SCAN_WORKERS` and `LINK_WORKERS` (4 threads each), `SCAN_FETCH_SECONDS` (60, how long a download may stand still), `SCAN_READ_SECONDS` (30, for taking out the text), `SCAN_MEMORY_MB` (256, for each scan worker, in addition to its own memory), `SCAN_RETRY_SECONDS` (5, doubles after each failed download), `DB_POOL_SIZE` (20), `LINEAGE_WINDOW_HOURS` (24), `LINEAGE_MIN_SHARED` (10), `LINEAGE_MIN_CONTAINMENT` (0.5) |
| ai-gateway | 8081; metrics on 9100, not published | `GET /healthz` | `LISTEN_ADDR` (:8081), `METRICS_ADDR` (:9100), `KAFKA_BROKERS`, `KAFKA_TOPIC`, `CONFIG_DIR`, `FINGERPRINT_KEY` (required), `UPSTREAM_BASE_URL` (http://localhost:8082), `UPSTREAM_API_KEY` (empty) |
| fake-ai | 8082 | `GET /healthz` | `LISTEN_ADDR` (:8082) |
| simulator (demo only) | 8083, not published | `GET /healthz` | `LISTEN_ADDR` (:8083), `INBOX_DIR` (../runtime/inbox), `OBJECTS_DIR` (../runtime/objects) |
| frontend | 3000 | `GET /` | none; nginx forwards `/api`, `/sim` and `/gateway` |
| s3-connector | 9100, not published | `GET /healthz`, `GET /metrics` | `METRICS_ADDR` (:9100), `KAFKA_BROKERS`, `KAFKA_TOPIC`, `INBOX_DIR` (../runtime/inbox), `POLL_INTERVAL` (500ms), `IGNORED_PRINCIPALS` (comma-separated ARNs, empty) |
| prometheus, grafana | 9090, 3001 | | configured by `monitoring/` |
| kafka-exporter | 9308, not published | | |

- The gateway sends requests to `UPSTREAM_BASE_URL + "/v1/chat/completions"`.
- `fake-ai` also serves `GET /requests`: `{"count": N, "bodies": ["..."]}` with the raw bodies it received, oldest first, last 200 kept. Tests use it to prove what did and did not leave the gateway.
- Config files: `identities.yaml`, `buckets.yaml` and `policies.yaml` (processor); `policies.yaml` and `gateway-keys.yaml` (gateway). Unknown keys or values in a policy, or a missing required variable, stop the service at startup.
- Inbox: the connector processes `*.json` directly inside `INBOX_DIR` in filename order, each filename once per process. Writers must create a temporary name and rename it. A malformed file is logged (name only) and skipped; a Kafka failure is retried on the next poll, never skipped.
- `PROCESSOR_MEMORY` limits the container of each processor in Docker Compose. Java takes 40% of it, and the reader processes need `SCAN_WORKERS` times `SCAN_MEMORY_MB` in addition.
- Docker Compose creates `activity.v1` and `activity.v1.dlq` with four partitions each. `PARTITIONS` sets another number; existing topics only grow. Services do not create topics.
- A dead letter is the original key and value, plus the headers `dlq-reason` (error type, never its text) and `dlq-source` (`topic-partition@offset`).
- Object content is at `OBJECTS_DIR/{bucket}/{key}/{version_id}`, written before its event.
- Logs never contain raw prompt text, object content, matched values or secret keys.
