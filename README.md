# Data Movement Tracker

[![CI](https://github.com/amitpanwar789/data-movement-tracker/actions/workflows/ci.yml/badge.svg)](https://github.com/amitpanwar789/data-movement-tracker/actions/workflows/ci.yml)

Follows files as they move through AWS S3 and into AI prompts, and explains **where the data came from**, even if a file was edited on a laptop that we cannot see.

A plain scanner says "this prompt contains 40 PAN numbers" (Indian tax IDs). This one adds "they probably came from `prod-data/customers.csv`, which Yash downloaded 12 minutes earlier".

![An alert: a blocked AI prompt, and the path from the file prod-data/customers.csv to it](docs/images/alert.png)

> **Status:** a proof of concept that runs on one machine with generated data. It reads log files in the format of AWS CloudTrail from a local folder. **It has not been connected to a real AWS account yet.**

**Contents:** [What it does](#what-it-does) · [Getting started](#getting-started) · [Architecture](#architecture) · [How lineage works](#how-lineage-works) · [Configuration](#configuration) · [When something breaks](#when-something-breaks) · [Monitoring](#monitoring) · [Under load](#under-load) · [Development](#development) · [Limits](#limits) · [Documentation](#documentation)

## What it does

- **Follows every file in S3:** who uploaded, copied, downloaded or deleted it, and which files came from it.
- **Recognises edited files by their content**, also under another name or in another format. A Word file that comes back as an edited PDF is linked to its source.
- **Says how sure it is, and why:** each link has a confidence and its evidence.
- **Checks AI prompts before they are sent**, and blocks those with too much personal data.
- **Raises alerts that show the whole path**, for example when a sensitive file reaches a public bucket through a harmless-looking copy.
- **Keeps working when something fails:** no event is lost or counted twice when a service, the database or the queue crashes.

## Getting started

### What you need

- **Docker with Compose v2.** Give it at least 4 GB of memory and about 8 GB of disk space.
- **Python 3**, only for the demo in the terminal and the end-to-end tests.
- These ports must be free: 3000, 3001, 8081, 8082, 9090, 9092 and 15432. They can be reached only from your own machine.

It was tested on Linux. macOS and Windows with Docker Desktop should work too, but nobody has tried that yet. On Windows, run the commands in Git Bash or WSL.

### Start

```bash
git clone https://github.com/amitpanwar789/data-movement-tracker.git
```

```bash
cd data-movement-tracker
```

```bash
docker compose up -d --build --wait
```

The first start downloads images and libraries, so it takes several minutes. When the command returns, everything is ready:

| Address | What it is |
|---|---|
| **http://localhost:3000** | The web UI |
| http://localhost:3001 | Grafana, the monitoring dashboard |
| http://localhost:9090/alerts | Prometheus, with every monitoring rule |
| http://localhost:8081 | The AI gateway |

### See it work

Open **http://localhost:3000/playground**. It has five stories that you run step by step, with generated data. For each step it shows what the components really did. A good first one is **"Word file, edited and saved as PDF"**.

The main story also runs in the terminal:

```bash
python3 e2e/demo.py
```

### Send prompts yourself

A harmless prompt is answered by the bundled fake AI:

```bash
curl -s http://localhost:8081/v1/chat/completions \
  -H "Authorization: Bearer demo-key-yash" \
  -d '{"model":"demo","messages":[{"role":"user","content":"Hello"}]}'
```

A prompt with five generated PANs is blocked with the status 403:

```bash
curl -s http://localhost:8081/v1/chat/completions \
  -H "Authorization: Bearer demo-key-yash" \
  -d '{"model":"demo","messages":[{"role":"user","content":"ABCPE1234F ABCPE1235F ABCPE1236F ABCPE1237F ABCPE1238F"}]}'
```

About a second later, the alert is in the UI, and in the API:

```bash
curl -s http://localhost:3000/api/alerts
```

| Endpoint | Shows |
|---|---|
| `/api/events` | Everything that happened |
| `/api/files` | The newest version of each file |
| `/api/artifacts?bucket=prod-data&key=...` | All versions of one file, and what was found in them |
| `/api/artifacts/{id}/lineage` | Where it came from and where it went |
| `/api/alerts`, `/api/alerts/{id}` | Alerts. The second one includes the lineage |

The whole API is described in [`contracts/openapi.yaml`](contracts/openapi.yaml).

### Stop

This stops everything and keeps the data for the next start:

```bash
docker compose down
```

This stops everything and deletes all stored data:

```bash
make down
```

Without `make`, run `docker compose down -v`, and delete everything inside `runtime/inbox` and `runtime/objects` except the `.gitkeep` files. If you keep the other files, the next start reads them again and the old events return.

### If something does not work

| Problem | What to do |
|---|---|
| "port is already allocated" | Another program uses one of the ports above. Stop it, or change the port in `docker-compose.yml` |
| A service is not healthy | `docker compose ps` shows which one, and `docker compose logs processor` shows its log |
| The processor restarts again and again | `docker compose logs processor` says why. Usually Docker has too little memory: give it 4 GB, or put `SCAN_WORKERS=1` into the file `.env`. It also refuses to start if a key in `.env` is missing or too short |
| A file or alert is missing | Look at http://localhost:3001. It shows whether events, files or links are waiting, and what to do |

## Architecture

```
CloudTrail records -> s3-connector (Go) --+
                                          +-> Kafka -> processor (Java) -> Postgres -> API -> web UI
User -> ai-gateway (Go) -> AI provider ---+            read files, find sources, raise alerts
```

| Component | What it does |
|---|---|
| **s3-connector** (Go) | Reads CloudTrail records and turns them into events |
| **ai-gateway** (Go) | Checks each prompt, records it, and only then sends it to the AI provider |
| **Kafka** | The queue between them and the processor |
| **processor** (Java, Spring Boot) | Stores events, reads files, finds where they came from, raises alerts, and serves the API |
| **Postgres** | The database |
| **frontend** (React, TypeScript) | The web UI, with the Playground |
| **simulator**, **fake-ai** (Go) | Stand in for AWS and for the AI provider. Only for demos and tests |
| **Prometheus, Grafana** | The monitoring |

Some choices behind it:

- **Fail closed:** if a prompt cannot be checked or recorded, it is not sent.
- **Repeats are harmless:** event IDs are unique, and each event is one database transaction.
- **Unknown fields in a prompt request are rejected**, because text in them would skip the check.
- **For S3 there are only alerts, but the gateway can block.** When CloudTrail reports an action, it has already happened.
- **Go and Java share one set of test cases** for finding personal data, in `contracts/`, so they cannot drift apart.

[The design document](docs/HLD.md) explains all of it.

## How lineage works

| What happened | Evidence | Confidence |
|---|---|---|
| Copied inside S3 | The event names the source file | Certain |
| Downloaded and uploaded again unchanged, any file type | Same person read it within 24 hours, same SHA-256 | High |
| Downloaded and saved in another format, such as Word to PDF | Same person read it within 24 hours, same content | High |
| Downloaded, edited, then uploaded | Same person read it within 24 hours, most of the same content | Probable |
| Only a part of it was used | Same person read it within 24 hours, some of the same content | Possible |
| Downloaded, then pasted into a prompt | Same person read it within 24 hours; at least 10 matching PAN, Aadhaar or card numbers, and at least half of those in the prompt | Probable |

**Files are compared by their content.** The text is cut into overlapping groups of 20 characters, and a table also into pairs of values from the same row. Each piece becomes a number, made with a secret key (HMAC-SHA256). Two files that share many of these numbers share whole passages. The name, the format and the order of a table's columns make no difference. Raw values and the text of files are never stored in Kafka, Postgres or logs. [How content is compared](docs/scope.md#how-content-is-compared) explains it with an example, with measurements on real files, and with [what it cannot recognise](docs/scope.md#what-it-cannot-recognise).

**Events arrive late.** A prompt is recorded at once, but CloudTrail usually reports a download minutes later. So every new event calculates the links again that it could affect, and the result does not depend on the order. A test runs five scenarios in every possible order of their events, up to 720 for each.

**Save first, read and link afterwards.** An event is stored at once. Then one group of workers reads the files, and another one adds the links, from notes that are saved together with the data. A note is deleted only together with the link it led to, so neither a crash nor two events at the same moment can lose a link. [Section 7.4 of the design](docs/HLD.md#74-notes-and-linking-workers) explains why.

## Configuration

It runs without any settings. To change something, create a file named `.env` next to `docker-compose.yml`, and run `docker compose up -d` again. Git ignores this file. Never commit it.

| Setting | Default | Meaning |
|---|---|---|
| `FINGERPRINT_KEY` | a public demo key | Secret for the codes of PAN, Aadhaar and card numbers |
| `CONTENT_KEY` | a public demo key | Secret for the codes of file content, at least 32 characters |
| `ALLOW_DEMO_KEYS` | `true` | With `false`, the processor refuses to start with the demo keys |
| `UPSTREAM_BASE_URL`, `UPSTREAM_API_KEY` | the fake AI | A real AI provider with an OpenAI-compatible API. The address without `/v1` |
| `PROCESSOR_MEMORY` | no limit | Memory for each processor, such as `2g` |
| `SCAN_WORKERS` | `4` | How many files one processor reads at the same time |
| `PARTITIONS` | `4` | Lanes of the queue. For several processors, use 4 for each |

**For real data, set your own keys before the first start.** This prints a good one, and each of the two needs its own:

```bash
openssl rand -hex 32
```

Codes made with an old key cannot be compared with new ones, so do not change the keys later without a reason.

| File | Contains |
|---|---|
| `config/policies.yaml` | When to alert or to block |
| `config/buckets.yaml` | Which buckets count as public |
| `config/identities.yaml` | Which S3 user and which gateway key are the same person |
| `config/gateway-keys.yaml` | The keys for the gateway. The ones in there are for the demo only |

After a change in one of these files:

```bash
docker compose restart processor ai-gateway
```

Every setting of every service is in [`contracts/runtime.md`](contracts/runtime.md).

## When something breaks

Events are delivered at least once and applied exactly once. Each step confirms its input only after its output is safe, so a crash causes a repeat, never a loss, and repeats are ignored by event ID.

| Failure | What happens |
|---|---|
| A service crashes, even while it adds links | Docker restarts it, and it continues where it stopped |
| Postgres is down | Events wait in Kafka and are tried again until it is back |
| Kafka is down | The connector tries again. The gateway answers 503 and sends nothing to the AI provider |
| A message can never be processed | It moves to a list of dead letters, so it does not block the others |
| A file cannot be fetched | It is tried again until it works. Then the missing alert and links are added |
| A broken or malicious file hangs or eats all memory | It is read in a separate process, which is stopped. Everything else goes on |

See it happen. This kills and stops the real containers, and takes about 9 minutes:

```bash
make failures
```

List the dead letters. If the last lines say `TimeoutException`, that only means that there are no more:

```bash
make dlq
```

Process them again after fixing the cause:

```bash
make replay-dlq
```

Kafka and Postgres run as single copies on your machine. So this protects against crashes, but not against losing the disk. [Section 12 of the design](docs/HLD.md#12-failure-handling) has the details, and [Resilience and load testing](docs/resilience-and-load-testing.md) describes 19 failures one by one: what was stopped, killed or frozen, for how long, and what the monitoring showed.

## Monitoring

![Three charts: events per second, events waiting, and the time until an event is saved](docs/images/monitoring.png)

*Part of the dashboard. The processor was stopped for a minute while 200 events per second arrived. The queue grew to 12,000 events, and was empty again half a minute after the restart.*

Every service reports numbers, and Prometheus collects them every 5 seconds. The dashboard at **http://localhost:3001** goes from "is everything all right?" to "what is the limit?". There are 17 rules for alerts in `monitoring/alerts.yml`, and each one says what to do. These matter most:

| Alert | Means |
|---|---|
| `ProcessingStopped` | Events wait, and none was processed for 2 minutes. It also fires when every service looks healthy |
| `ProcessingTooSlow` | More events arrive than are processed |
| `EventsLost` | Kafka deleted events before they were processed |
| `ScanningBehind`, `LinkingBehind` | New files are not read yet, or alerts may not show their source yet |
| `ProcessorDown`, `ServiceDown`, `DatabaseDown`, `ServiceKeepsRestarting` | Something is broken |

These alerts are only shown on the page. Sending them by e-mail or Slack needs Prometheus Alertmanager and an address of yours.

Make the picture above yourself: stop the processor, put load on the system for a minute, and start the processor again.

```bash
docker compose stop processor
```

```bash
docker compose exec simulator simulator load s3 -rate 200 -seconds 60
```

```bash
docker compose start processor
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

One processor handles about 290 small files, downloads and copies per second on a machine with 4 cores that also runs everything else, including reading the files and finding their sources. Usually the limit is Postgres, not the processor. [Section 17 of the design](docs/HLD.md#17-capacity-and-bottlenecks) shows the measurements, which part is the bottleneck in which situation, and what would help.

## Development

| Folder | Contains |
|---|---|
| `s3-connector/`, `ai-gateway/`, `processor/`, `frontend/` | The four components |
| `simulator/`, `fake-ai/` | Stand-ins for AWS and for the AI provider |
| `contracts/` | The formats that the components share: events, both APIs, settings and test cases |
| `config/` | Policies, buckets, people and gateway keys |
| `monitoring/` | The alert rules with their tests, and the dashboard |
| `e2e/` | The demo and the tests against the running system |
| `runtime/` | The local folders that stand in for S3. Git ignores their content |
| `docs/` | The documents listed [below](#documentation) |

### Tests

| Command | Checks | Needs | Takes about |
|---|---|---|---|
| `make test` | Every component, with real Kafka and Postgres containers for the processor | Go 1.27, Java 21, Maven, Node 22, a C compiler and Docker | 6 minutes, more the first time |
| `make e2e` | Whole stories through the running system | Docker and Python | 1 minute |
| `make browser` | The UI in a real browser, also while services are stopped | Docker and Node 22 | 5 minutes |
| `make failures` | Crashes and outages: nothing may be lost or doubled | Docker and Python | 9 minutes |
| `make monitoring` | Real failures: the right alerts must fire, and go away again | Docker and Python | 22 minutes |

All of them also run [on GitHub](https://github.com/amitpanwar789/data-movement-tracker/actions) after every push. Without `make`, copy the commands from the `Makefile`.

### Working on the UI

With the system running, this serves the UI on http://localhost:5173 and shows changes at once:

```bash
cd frontend && npm ci && npm run dev
```

After a change in `contracts/openapi.yaml` or `contracts/simulator.yaml`, run `npm run types` there. It generates the TypeScript types again.

## Limits

- **Edited files are recognised only by their text.** Encrypted files, images and scans are followed only while they stay unchanged.
- **Files from the same template**, such as contracts, can be linked by mistake. [More limits](docs/scope.md#what-it-cannot-recognise).
- **One source for each file.** A zip with five downloaded files is linked to only one of them.
- **Only prompts sent through the gateway are seen**, not the ChatGPT website.
- **Personal data:** only Indian PAN, Aadhaar and card numbers are found.
- **No login** on the API or the UI, so do not make them reachable from outside.

## Documentation

| Document | Read it to learn |
|---|---|
| [Scope](docs/scope.md) | What the project does and does not do, how files are compared, how well it works, and what comes next |
| [Design](docs/HLD.md) | How every part works, and why: formats, database, lineage, failures, monitoring, capacity |
| [Resilience and load testing](docs/resilience-and-load-testing.md) | What was broken on purpose, how the system reacted, and how much it can handle |
| [Runtime contract](contracts/runtime.md) | Ports, settings and files of every service |
| [API](contracts/openapi.yaml) | The processor's API, as OpenAPI |
