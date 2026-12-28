"""Runs the main story and prints the evidence. Start the stack first: docker compose up -d --build --wait"""
import uuid

import tracker as t


def show(graph):
    names = {n["id"]: n for n in graph["nodes"]}
    for e in graph["edges"]:
        child, parent = names[e["child_id"]], names[e["parent_id"]]
        print(f"    {parent['label']}  ->  {child['label']}")
        print(f"      by {child['person_id']}, {e['method']}, confidence {e['confidence']}")
        ev = e["evidence"]
        if "shared_values" in ev:
            print(f"      {ev['shared_values']} of {ev['child_values']} values match; downloaded at {ev['read_at']}")


run, values = uuid.uuid4().hex[:6], t.pans(500)
source, content = ("prod-data", f"demo-{run}/customers.csv"), t.csv(values)

print("1. Xena uploads customers.csv with 500 generated PANs to prod-data")
first = t.upload("xena", *source, content, t.minutes_ago(30))
t.deliver(first)
t.wait_records(first)

print("2. Rahul copies it to team-data, then to public-site")
mid, public = ("team-data", f"demo-{run}/temp.csv"), ("public-site", f"demo-{run}/data.csv")
copies = [t.copy("rahul", source, mid, content, t.minutes_ago(25)), t.copy("rahul", mid, public, content, t.minutes_ago(20))]
t.deliver(*copies)
t.wait_records(*copies)
[alert] = t.alerts_for(t.artifact(*public)["id"])
print(f"   ALERT {alert['severity']}: {alert['policy_id']}. How the data got there:")
show(t.get(f"/api/alerts/{alert['id']}")["lineage"])

print("3. Yash downloads customers.csv, then pastes 40 rows into an AI prompt")
download = t.read("yash", *source, t.minutes_ago(12))
t.deliver(download)
t.wait_records(download)
marker = f"demo-{run}"
status, body = t.prompt(f"{marker}: summarise these customers\n" + "\n".join(values[100:140]))
print(f"   Gateway answered {status}: {body['error']['message']}")
event = t.wait_for("prompt event", lambda: next((e for e in t.get("/api/events", limit=500) if e["action"] == "PROMPT_SUBMITTED" and marker in e["payload"]["prompt"]["redacted_text"]), None))
alert = next(a for a in t.get("/api/alerts", limit=500) if a["event_id"] == event["event_id"])
print(f"   ALERT {alert['severity']}: {alert['policy_id']}. Where the data came from:")
show(t.get(f"/api/alerts/{alert['id']}")["lineage"])
print(f"\nOpen this alert: {t.API}/api/alerts/{alert['id']}")
