"""Helpers shared by the demo and the end-to-end tests. Python standard library only."""
import json, os, pathlib, random, sys, time, urllib.error, urllib.parse, urllib.request, uuid
from datetime import datetime, timedelta, timezone

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "contracts"))
from generate_pii_cases import make_aadhaar, make_card, make_pan  # noqa: E402,F401

# The UI's address also serves the processor's API.
API, GATEWAY, FAKE_AI = "http://127.0.0.1:3000", "http://127.0.0.1:8081", "http://127.0.0.1:8082"
RNG = random.SystemRandom()


def now():
    # CloudTrail timestamps have one-second precision.
    return datetime.now(timezone.utc).replace(microsecond=0)


def minutes_ago(n):
    return now() - timedelta(minutes=n)


def pans(n):
    out = set()
    while len(out) < n:
        out.add(make_pan(RNG))
    return sorted(out)


def csv(values):
    return "id,pan\n" + "".join(f"{i},{v}\n" for i, v in enumerate(values, 1))


def arn(user):
    return f"arn:aws:iam::111122223333:user/{user}"


def put_content(bucket, key, content, version="v1"):
    """The content is text or bytes."""
    path = ROOT / "runtime" / "objects" / bucket / key / version
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(content.encode() if isinstance(content, str) else content)
    # The containers run as another user, so everything must be readable whatever your umask is.
    path.chmod(0o644)
    for folder in path.parents:
        if folder.name == "objects":
            break
        folder.chmod(0o755)


def record(name, user, bucket, key, at, version=None, source=None):
    """A CloudTrail-shaped record, with only the fields that matter here."""
    params = {"bucketName": bucket, "key": key}
    if source:
        params["x-amz-copy-source"] = urllib.parse.quote("/".join(source))
    if name == "DeleteObject" and version:
        params["versionId"] = version
    return {
        "eventVersion": "1.11", "eventID": str(uuid.uuid4()), "eventSource": "s3.amazonaws.com", "eventName": name,
        "eventTime": at.strftime("%Y-%m-%dT%H:%M:%SZ"), "awsRegion": "ap-south-1",
        "userIdentity": {"type": "IAMUser", "arn": arn(user), "userName": user},
        "requestParameters": params,
        "responseElements": {"x-amz-version-id": version} if name in ("PutObject", "CopyObject") else None,
    }


def deliver(*records):
    """Drop one log file in the inbox. The rename means the connector never sees a half-written file."""
    inbox = ROOT / "runtime" / "inbox"
    inbox.mkdir(parents=True, exist_ok=True)
    name = f"{time.time_ns()}-{uuid.uuid4().hex[:6]}"
    tmp = inbox / f"{name}.tmp"
    tmp.write_text(json.dumps({"Records": records}), encoding="utf-8")
    tmp.chmod(0o644)
    os.replace(tmp, inbox / f"{name}.json")


def upload(user, bucket, key, content, at, version="v1"):
    put_content(bucket, key, content, version)
    return record("PutObject", user, bucket, key, at, version)


def copy(user, source, target, content, at, version="v1"):
    put_content(*target, content, version)
    return record("CopyObject", user, *target, at, version, source)


def read(user, bucket, key, at):
    return record("GetObject", user, bucket, key, at)


def http(method, url, body=None, headers=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url, data=data, method=method, headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, json.load(r)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw.decode(errors="replace")


def get(path, **query):
    status, body = http("GET", API + path + ("?" + urllib.parse.urlencode(query) if query else ""))
    if status != 200:
        raise AssertionError(f"GET {path} returned {status}: {body}")
    return body


def prompt(text, key="demo-key-yash"):
    return http("POST", GATEWAY + "/v1/chat/completions",
                {"model": "demo-model", "messages": [{"role": "user", "content": text}]}, {"Authorization": f"Bearer {key}"})


def wait_for(what, fn, timeout=30):
    deadline = time.monotonic() + timeout
    while True:
        result = fn()
        if result:
            return result
        if time.monotonic() > deadline:
            raise AssertionError(f"timed out after {timeout}s waiting for {what}")
        time.sleep(0.2)


def wait_event(event_id):
    return wait_for(f"event {event_id}", lambda: next((e for e in get("/api/events", limit=500) if e["event_id"] == event_id), None))


def wait_records(*records):
    for r in records:
        wait_event("s3:" + r["eventID"])


def artifact(bucket, key):
    """The newest version, once its file has been read. That happens shortly after its event is stored."""
    def finished():
        versions = get("/api/artifacts", bucket=bucket, key=key)
        return versions[0] if versions and versions[0]["scan_status"] != "PENDING" else None
    return wait_for(f"artifact {bucket}/{key}", finished)


def lineage(artifact_id, edges=None):
    """Links are added shortly after an event is stored. Waits until nothing is pending, and for this many links."""
    def finished():
        graph = get(f"/api/artifacts/{artifact_id}/lineage")
        return graph if not graph["pending"] and edges in (None, len(graph["edges"])) else None
    return wait_for(f"links of {artifact_id}", finished)


def alerts_for(artifact_id):
    return [a for a in get("/api/alerts", limit=500) if a["artifact_id"] == artifact_id]
