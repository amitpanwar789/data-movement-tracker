# Data Movement Tracker

Tracks sensitive data as it moves through S3 and into AI prompts, and explains **how it got there**.

A plain scanner says "this prompt contains 40 PAN numbers". This one adds "they probably came from `prod-data/customers.csv`, which Yash downloaded 12 minutes earlier", even though the file was edited on a laptop we cannot see.

```
CloudTrail records -> s3-connector (Go) --+
                                          +-> Kafka -> processor (Java) -> Postgres -> REST API
User -> ai-gateway (Go) -> AI provider ---+            scan, lineage, policies, alerts
```

This is a proof of concept. It reads CloudTrail-format files from a local folder. **It has not been connected to a real AWS account.**

## Run it

You need Docker with Compose v2 and Python 3. About 4 GB of memory for Docker is enough to be comfortable.

```bash
docker compose up -d --build --wait
```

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
curl -s http://localhost:8080/api/alerts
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
| Downloaded and re-uploaded unchanged | Same person read it within 24 hours, same SHA-256 | High |
| Downloaded, edited, then uploaded or pasted | Same person read it within 24 hours; at least 10 matching values, making up at least half of the new content | Probable |

Matching uses keyed hashes (HMAC-SHA256). Raw values are never stored in Kafka, Postgres or logs.

**Events arrive late.** A prompt is recorded at once, but CloudTrail usually reports a download minutes later. So every new event recalculates the links it could affect, and the final graph does not depend on arrival order. A test runs each of three scenarios in all 120 orders.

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

`make test` needs Go 1.27, Java 21, Maven, a C compiler (for Go's race detector) and Docker. `make e2e` needs only Docker and Python. Without `make`, copy the commands from the `Makefile`.

Stop everything and delete the stored data:

```bash
docker compose down -v
```

## Limits

- Encrypted, masked or screenshotted data cannot be matched.
- Only prompts sent through the gateway are seen, not the ChatGPT website.
- CSV, JSON and TXT files up to 10 MB; Indian PAN, Aadhaar and card numbers.
- No login on the API, no retries for failed file scans, no load testing yet.

The full design, more limits and next steps are in [docs/HLD.md](docs/HLD.md).
