# Data Movement Tracker

Tracks sensitive data as it moves through S3 and into AI prompts, and explains **how it got there**.

A plain scanner says "this prompt contains 40 PAN numbers". This one adds "they probably came from `prod-data/customers.csv`, which Yash downloaded 12 minutes earlier", even though the file was edited on a laptop we cannot see.

```
CloudTrail records -> s3-connector (Go) --+
                                          +-> Kafka -> processor (Java) -> Postgres -> REST API
User -> ai-gateway (Go) -> AI provider ---+            scan, lineage, policies, alerts
```

**[Scope](docs/scope.md):** the core of this project is the history of a file in S3: where it came from, who moved it, and how sure we are, even after an edit outside S3. The document says what works today and what is planned.

This is a proof of concept. It reads CloudTrail-format files from a local folder. **It has not been connected to a real AWS account.**

## Run it

You need Docker with Compose v2 and Python 3. Give Docker at least 4 GB of memory.

```bash
docker compose up -d --build --wait
```

Then open **http://localhost:3000**. The Playground screen lets you run each scenario step by step and watch it pass through the components.

The same story also runs in the terminal:

```bash
python3 e2e/demo.py
```

The first build downloads images and libraries, so it takes a few minutes. On Windows, use `python` instead of `python3`.

## Try it yourself

Send a harmless prompt. The bundled fake AI answers it:

```bash
curl -s http://localhost:8081/v1/chat/completions -H "Authorization: Bearer demo-key-yash" -d '{"model":"demo","messages":[{"role":"user","content":"Hello"}]}'
```

Send five generated PANs. The gateway blocks it with a 403:

```bash
curl -s http://localhost:8081/v1/chat/completions -H "Authorization: Bearer demo-key-yash" -d '{"model":"demo","messages":[{"role":"user","content":"ABCPE1234F ABCPE1235F ABCPE1236F ABCPE1237F ABCPE1238F"}]}'
```

See the alerts:

```bash
curl -s http://localhost:3000/api/alerts
```

| Endpoint | Shows |
|---|---|
| `/api/events` | Everything that happened |
| `/api/artifacts?bucket=prod-data&key=...` | Versions of a file and what was found in it |
| `/api/artifacts/{id}/lineage` | Where it came from and where it went |
| `/api/alerts`, `/api/alerts/{id}` | Alerts; the second includes lineage |

Policies are in `config/policies.yaml`. After changing them, run `docker compose restart processor ai-gateway`.

To use a real AI provider with an OpenAI-compatible API, set `UPSTREAM_BASE_URL` (without `/v1`) and `UPSTREAM_API_KEY` in a `.env` file, then run `docker compose up -d` again. Never commit that file.

## How lineage works

| What happened | Evidence | Confidence |
|---|---|---|
| S3 copy | The event names the source file | Certain |
| Downloaded and re-uploaded unchanged, any file type | Same person read it within 24 hours, same SHA-256 | High |
| Downloaded and saved in another format, such as Word to PDF | Same person read it within 24 hours, same content | High |
| Downloaded, edited, then uploaded | Same person read it within 24 hours, most of the same content | Probable |
| Only a part of it was used | Same person read it within 24 hours, some of the same content | Possible |
| Downloaded, then pasted into a prompt | Same person read it within 24 hours; at least 10 matching PAN, Aadhaar or card numbers, at least half of those in the prompt | Probable |

**Files are compared by their content**, so the name, the format and the order of table columns make no difference. The text is cut into overlapping groups of 20 characters, a table into pairs of values from the same row, and each piece becomes a keyed number (HMAC-SHA256). Raw values and text are never stored in Kafka, Postgres or logs. [How content is compared](docs/scope.md#how-content-is-compared) explains it with an example, the measurements, and what it cannot recognise.

**Events arrive late.** A prompt is recorded at once, but CloudTrail usually reports a download minutes later. So every new event recalculates the links it could affect, and the final graph does not depend on arrival order. A test runs each of three scenarios in all 120 orders.

**Save first, read and link afterwards.** An event is stored at once. Then one group of workers reads the files, and another one adds the links from notes that are saved together with the data. A note is deleted only together with the link it led to, so neither a crash nor two events at the same moment can lose a link. [Section 7.4 of the design](docs/HLD.md#74-notes-and-linking-workers) explains why.

## When something breaks

Events are delivered at least once and applied exactly once. Each step confirms its input only after its output is safe, so a crash causes a repeat, never a loss, and repeats are ignored by event ID.

| Failure | What happens |
|---|---|
| A service crashes, even while it adds links | Docker restarts it and it continues where it stopped |
| Postgres is down | Events wait in Kafka and are retried until it is back |
| Kafka is down | The connector retries; the gateway answers 503 and sends nothing to the AI provider |
| A message can never be processed | It moves to a dead-letter topic, so it does not block the others |
| A file cannot be fetched | It is tried again until it works; the missing alert and links are then added |
| A broken or malicious file hangs or eats all memory | It is read in a separate process, which is stopped. Everything else goes on |

See it happen. This kills and stops the real containers, and takes about five minutes:

```bash
make failures
```

List dead letters, and process them again after fixing the cause:

```bash
make dlq
```

```bash
make replay-dlq
```

Kafka and Postgres run as single copies on your machine, so this protects against crashes but not against losing the disk. [Section 12 of the design](docs/HLD.md#12-failure-handling) has the details.

[Resilience and load testing](docs/resilience-and-load-testing.md) describes 17 failures one by one: what was stopped, killed or frozen, for how long, and what the monitoring showed. It also has the load tests.

## Monitoring

| Address | Shows |
|---|---|
| **http://localhost:3001** | Grafana: one dashboard, from "is everything all right?" to "what is the limit?" |
| http://localhost:9090/alerts | Prometheus: every alert rule, and what to do when it fires |

Every service reports numbers, and Prometheus collects them every 5 seconds. The alerts are in `monitoring/alerts.yml`. These matter most:

| Alert | Means |
|---|---|
| `ProcessingStopped` | Events wait in a partition, and none was processed for 2 minutes. It also fires when every service looks healthy |
| `ProcessingTooSlow` | More events arrive than are processed |
| `EventsLost` | Kafka deleted events before they were processed |
| `ScanningBehind`, `LinkingBehind` | New files are not read yet, or alerts may not show their source yet |
| `ProcessorDown`, `ServiceDown`, `DatabaseDown`, `ServiceKeepsRestarting` | Something is broken |

Alerts are only shown here. Sending them by e-mail or Slack needs Prometheus Alertmanager and an address of yours.

See it work: stop the processor, put some load on the system, watch the queue grow, and start the processor again.

```bash
docker compose stop processor
```

```bash
docker compose exec simulator simulator load s3 -rate 200 -seconds 60
```

```bash
docker compose start processor
```

This causes ten kinds of failures and checks that the right alerts fire and go away. It takes about 25 minutes:

```bash
make monitoring
```

[Section 16 of the design](docs/HLD.md#16-monitoring) explains the choices.

## Under load

Kafka divides the events among all processors. Start three of them, with enough partitions:

```bash
PARTITIONS=12 PROCESSOR_MEMORY=2g docker compose up -d --scale processor=3
```

Then put load on the system, and watch it on the dashboard:

```bash
docker compose exec simulator simulator load s3 -rate 500 -seconds 60
```

Usually the limit is Postgres, not the processors. [Section 17 of the design](docs/HLD.md#17-capacity-and-bottlenecks) shows what was measured, which part is the bottleneck under which condition, and what would help.

## Design choices

- **Fail closed:** if a prompt cannot be scanned or recorded, it is not sent.
- **Duplicates are harmless:** event IDs are unique and each event is one database transaction.
- **Unknown request fields are rejected**, because text in them would skip the scan.
- **S3 policies only alert, the gateway can block:** by the time CloudTrail reports an action, it has already happened.
- **Go and Java share one set of detection test cases** in `contracts/`, so they cannot drift apart.

## Tests

```bash
make test
```

```bash
make e2e
```

```bash
make browser
```

`make browser` runs the UI in a real browser against the running system, and stops services to see how the UI reacts. It needs a recent Node 22.

`make test` needs Go 1.27, Java 21, Maven, Node 22, a C compiler (for Go's race detector) and Docker. `make e2e` and `make failures` need only Docker and Python. Without `make`, copy the commands from the `Makefile`.

Stop everything and delete the stored data:

```bash
make down
```

Without `make`, run `docker compose down -v` and delete everything inside `runtime/inbox` and `runtime/objects`. If you keep those files, the next start reads them again and the old events return.

## Limits

- Edited files are recognised only by their text. Encrypted files, images and scans are followed only while they stay unchanged. [More limits](docs/scope.md#what-it-cannot-recognise).
- Only prompts sent through the gateway are seen, not the ChatGPT website.
- Personal data: only Indian PAN, Aadhaar and card numbers are detected.
- No login on the API or the UI.

The full design, more limits and next steps are in [docs/HLD.md](docs/HLD.md).
