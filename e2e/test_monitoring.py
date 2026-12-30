"""
Causes real failures, and checks that Prometheus raises the right alert, nothing else, and that it goes away.
Takes about 25 minutes, because most alerts wait a while on purpose. Run one with: test_monitoring.py Monitoring.test_3
"""
import json, subprocess, time, unittest, urllib.parse, uuid

import tracker as t
from test_failures import compose, crash, healthy, sql

PROMETHEUS, GRAFANA = "http://127.0.0.1:9090", "http://127.0.0.1:3001"
# These look back over some minutes, or a day, so they stay after the cause is gone.
LINGERING = {"NewDeadLetter", "PromptsRefused", "ProviderFailing", "ServiceKeepsRestarting", "EventsLost", "LogsNotUnderstood"}


def query(expression):
    status, body = t.http("GET", f"{PROMETHEUS}/api/v1/query?" + urllib.parse.urlencode({"query": expression}))
    if status != 200:
        raise AssertionError(f"{expression}: {body}")
    return [(r["metric"], float(r["value"][1])) for r in body["data"]["result"]]


def number(expression):
    [(_, value)] = query(expression)
    return value


def firing():
    return {m["alertname"] for m, _ in query('ALERTS{alertstate="firing"}')}


class Monitoring(unittest.TestCase):
    def setUp(self):
        self.run_id = uuid.uuid4().hex[:8]
        self.addCleanup(healthy)
        healthy()
        self.quiet()
        self.before = firing()

    def quiet(self):
        t.wait_for("all alerts but the lingering ones to go away", lambda: firing() <= LINGERING, timeout=240)

    def expect(self, *alerts, also=(), timeout=300):
        """Waits for exactly these alerts. "also" may fire too, because they have the same cause."""
        expected = set(alerts)
        t.wait_for(f"alerts {expected}, but only {firing()} fire", lambda: firing() >= expected, timeout=timeout)
        self.assertEqual(firing() - self.before - expected - set(also), set(), "wrong alerts")

    def upload(self, name, bucket="team-data"):
        record = t.upload("xena", bucket, f"{self.run_id}/{name}", t.csv(t.pans(3)), t.now())
        t.deliver(record)
        return record

    def uploads(self, count):
        """Different names, so that every partition gets some."""
        t.deliver(*[t.upload("xena", "team-data", f"{self.run_id}/{i}.csv", t.csv(t.pans(3)), t.now()) for i in range(count)])

    def lock(self, table):
        """Another program locks a table, for up to 10 minutes. Returns how to end that."""
        blocker = subprocess.Popen(["docker", "compose", "exec", "-T", "postgres", "psql", "-U", "tracker", "-d", "tracker", "-c",
                                    f"BEGIN; LOCK TABLE {table}; SELECT pg_sleep(600)"], cwd=t.ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        def unlock():
            sql("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE query LIKE '%pg_sleep(600)%' AND pid <> pg_backend_pid()")
        self.addCleanup(blocker.wait)
        self.addCleanup(unlock)
        t.wait_for("the lock", lambda: sql(f"SELECT 1 FROM pg_locks WHERE relation = '{table}'::regclass "
                                           "AND mode = 'AccessExclusiveLock' AND granted"))
        return unlock

    def produce(self, topic, message, *options):
        compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server", "localhost:9092",
                "--topic", topic, *options, stdin=message + "\n")

    def test_1_a_healthy_system_is_quiet_and_the_numbers_are_right(self):
        def stored():
            return number("sum(tracker_events_stored_total)")
        time.sleep(6)
        before, answered = stored(), number('gateway_requests_total{outcome="answered"}')
        self.uploads(30)
        for _ in range(3):
            self.assertEqual(t.prompt("Hello")[0], 200)
        t.wait_for("33 more events", lambda: stored() == before + 33)
        t.wait_for("3 answered prompts", lambda: number('gateway_requests_total{outcome="answered"}') == answered + 3)
        # After a fresh start, Prometheus has no number about the queue for some seconds. The comparison gives nothing then.
        t.wait_for("an empty queue", lambda: query("sum(tracker:events_waiting) == 0"), timeout=60)
        t.get("/api/alerts")
        t.wait_for("the API's times", lambda: query('http_server_requests_seconds_max{uri="/api/alerts"}'))
        t.wait_for("no links waiting", lambda: query("max(tracker_link_notes_waiting) == 0"))
        self.assertEqual(firing(), self.before)

        # Every chart must get data. A wrong name in a query would only show an empty chart.
        status, body = t.http("GET", f"{GRAFANA}/api/dashboards/uid/tracker")
        self.assertEqual(status, 200)
        expressions = [target["expr"] for panel in body["dashboard"]["panels"] for target in panel.get("targets", [])]
        self.assertGreater(len(expressions), 25)
        for expression in expressions:
            if "ALERTS" not in expression:
                self.assertTrue(query(expression.replace("$__rate_interval", "1m")), f"no data for: {expression}")

    def test_2_processor_down(self):
        compose("stop", "processor")
        self.uploads(40)
        # Both alerts wait a minute. Which one is first depends on when the last event before the stop was processed.
        self.expect("ProcessorDown", also=["ProcessingStopped"], timeout=90)
        self.expect("ProcessorDown", "ProcessingStopped")
        self.assertEqual(number("sum(tracker:events_waiting)"), 40)
        healthy()
        self.quiet()
        self.assertEqual(number("sum(tracker:events_waiting)"), 0)

    def test_3_database_hangs(self):
        """Paused, not stopped: connections stay open, and nothing fails. Only the answers never come."""
        compose("pause", "postgres")
        self.addCleanup(lambda: "postgres" in compose("ps", "--status", "paused", "--services") and compose("unpause", "postgres"))
        self.uploads(40)
        self.expect("DatabaseDown", also=["ProcessingStopped", "DatabaseConnectionsUsedUp"], timeout=120)
        self.expect("DatabaseDown", "ProcessingStopped", also=["DatabaseConnectionsUsedUp"])
        self.assertEqual(query("max(tracker_link_notes_waiting) >= 0"), [], "an old number is shown as if it were true")
        compose("unpause", "postgres")
        self.quiet()

    def test_4_kafka_down(self):
        compose("stop", "kafka")
        self.uploads(5)
        self.assertEqual(t.prompt("Hello")[0], 503)
        self.expect("KafkaDown", "PromptsRefused", "ConnectorStuck")
        healthy()
        self.quiet()

    def test_5_several_small_failures_at_once(self):
        # A log and a message that make no sense, a file that cannot be fetched, no AI provider, and linking that is blocked.
        (t.ROOT / "runtime" / "inbox" / f"{self.run_id}.json").write_text("not json")
        self.produce("activity.v1", f"not json {self.run_id}")
        self.upload("missing.csv")
        path = t.ROOT / "runtime" / "objects" / "team-data" / self.run_id / "missing.csv" / "v1"
        t.wait_for("the first scan", lambda: sql(f"SELECT 1 FROM artifacts WHERE object_key = '{self.run_id}/missing.csv'"))
        never = t.upload("xena", "team-data", f"{self.run_id}/never.csv", "", t.now())
        (path.parent.parent / "never.csv" / "v1").unlink()
        t.deliver(never)
        # Also if this test fails. Otherwise the alert stays, and every later test waits for it to go away.
        self.addCleanup(t.put_content, "team-data", f"{self.run_id}/never.csv", t.csv(t.pans(3)))
        compose("stop", "fake-ai")
        for _ in range(5):
            self.assertEqual(t.prompt("Hello")[0], 502)
        unlock = self.lock("lineage_edges")
        self.uploads(5)

        self.expect("LogsNotUnderstood", "NewDeadLetter", "ProviderFailing", also=["FilesCannotBeScanned"], timeout=60)
        self.expect("LogsNotUnderstood", "NewDeadLetter", "ProviderFailing", "FilesCannotBeScanned", "LinkingBehind")
        self.assertEqual(number("max(tracker_failed_scans_waiting)"), 1)

        # Repair all of it.
        unlock()
        t.put_content("team-data", f"{self.run_id}/never.csv", t.csv(t.pans(3)))
        self.quiet()

    def test_5b_files_are_not_read(self):
        """The workers cannot store what they found, so new files pile up. Events are still stored, and links still made."""
        unlock = self.lock("findings")
        self.uploads(5)
        self.expect("ScanningBehind")
        self.assertEqual(number("max(tracker_scans_waiting)"), 5)
        unlock()
        self.quiet()
        self.assertEqual(number("max(tracker_scans_waiting)"), 0)

    def test_6_one_event_blocks_its_partition_while_everything_looks_healthy(self):
        """The dead-letter topic refuses the bad message, so it is tried for ever. All services are up."""
        def limit(value):
            compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-configs.sh", "--bootstrap-server", "localhost:9092", "--alter",
                    "--topic", "activity.v1.dlq", "--add-config", f"max.message.bytes={value}")
        self.addCleanup(limit, 2097152)
        limit(10)
        self.produce("activity.v1", f"key:not json {self.run_id}", "--reader-property", "parse.key=true", "--reader-property", "key.separator=:")
        time.sleep(5)
        self.uploads(40)
        self.expect("ProcessingStopped")
        self.assertEqual(len(query('ALERTS{alertname="ProcessingStopped", alertstate="firing"}')), 1, "only one partition is blocked")
        self.assertIn("healthy", compose("ps", "processor", "--format", "{{.Status}}"))
        limit(2097152)
        self.quiet()

    def test_7_gateway_and_connector_down(self):
        compose("stop", "ai-gateway", "s3-connector")
        self.expect("ServiceDown", timeout=90)
        t.wait_for("both to be named", lambda: {m["job"] for m, _ in query('ALERTS{alertname="ServiceDown", alertstate="firing"}')}
                   == {"ai-gateway", "s3-connector"})
        healthy()
        self.quiet()

    def test_8_processor_crashes_again_and_again(self):
        """Each time Docker has it back before "down" would be noticed."""
        def started():
            return query('process_start_time_seconds{job="processor"} and up{job="processor"} == 1')
        for _ in range(3):
            before = started()
            crash("processor")
            t.wait_for("the processor to be back", lambda: started() and started()[0][1] != before[0][1], timeout=60)
        self.expect("ServiceKeepsRestarting", timeout=60)

    def test_9_kafka_deletes_events_before_they_are_processed(self):
        """Really happens after 7 days. The processor itself goes on without an error, so the alert must stay."""
        self.uploads(8)
        t.wait_for("the events", lambda: sql(f"SELECT count(*) FROM events WHERE payload->'resource'->>'key' LIKE '{self.run_id}/%'") == "8")
        time.sleep(6)
        compose("stop", "processor")
        self.uploads(40)
        t.wait_for("40 events to wait", lambda: number("sum(tracker:events_waiting)") == 40)
        everything = {"partitions": [{"topic": "activity.v1", "partition": p, "offset": -1} for p in range(4)], "version": 1}
        compose("exec", "-T", "kafka", "sh", "-c", "cat > /tmp/all.json && /opt/kafka/bin/kafka-delete-records.sh "
                "--bootstrap-server localhost:9092 --offset-json-file /tmp/all.json", stdin=json.dumps(everything))
        t.wait_for("the loss to be counted", lambda: number("sum(tracker:events_lost)") == 40)
        self.expect("EventsLost", also=["ProcessorDown", "ProcessingStopped"], timeout=60)
        healthy()
        self.uploads(8)
        self.quiet()
        self.assertIn("EventsLost", firing())


if __name__ == "__main__":
    unittest.main(verbosity=2, durations=0)
