"""Breaks the running Docker Compose stack in different ways, and checks that no event is lost or stored twice."""
import gzip, json, subprocess, time, unittest, uuid

import tracker as t

SERVICES = ["postgres", "kafka", "processor", "ai-gateway", "fake-ai", "s3-connector", "frontend", "kafka-exporter", "prometheus", "grafana"]


def docker(*args, stdin=None):
    done = subprocess.run(["docker", *args], cwd=t.ROOT, input=stdin, capture_output=True, timeout=180,
                          encoding="utf-8", errors="replace")
    if done.returncode:
        raise AssertionError(f"docker {' '.join(args)} failed: {done.stderr}")
    return done.stdout.strip()


def compose(*args, stdin=None):
    return docker("compose", *args, stdin=stdin)


def inspect(service, field):
    return docker("inspect", "-f", "{{%s}}" % field, compose("ps", "-aq", service))


def crash(service):
    """Kill the process itself. After "docker kill" Docker would not restart the container."""
    before = int(inspect(service, ".RestartCount"))
    docker("run", "--rm", "--privileged", "--pid=host", "alpine:3", "kill", "-9", inspect(service, ".State.Pid"))
    t.wait_for(f"{service} to be restarted", lambda: int(inspect(service, ".RestartCount")) > before)


def healthy():
    compose("up", "-d", "--no-build", "--no-recreate", "--wait", *SERVICES)


def sql(query):
    return compose("exec", "-T", "postgres", "psql", "-U", "tracker", "-d", "tracker", "-Atc", query)


class Failures(unittest.TestCase):
    def setUp(self):
        self.run_id = uuid.uuid4().hex[:8]
        self.addCleanup(healthy)
        self.letters = self.count_dead_letters()

    def tearDown(self):
        # An outage must never send good messages to the dead-letter topic.
        if self.letters is not None:
            self.assertEqual(self.count_dead_letters(), self.letters, "good messages became dead letters")

    def count_dead_letters(self):
        out = compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-get-offsets.sh", "--bootstrap-server", "localhost:9092",
                      "--topic", "activity.v1.dlq")
        return sum(int(line.rsplit(":", 1)[1]) for line in out.splitlines())

    def key(self, name):
        return f"{self.run_id}/{name}"

    def files(self, count, start=0):
        """
        Uploads into a public bucket, so each must give exactly one event, artifact and alert. They are
        dated two days ago because the API lists the newest 500, and these must not hide other tests' events.
        """
        return [t.upload("xena", "public-site", self.key(f"{i}.csv"), t.csv(t.pans(5)), t.minutes_ago(2 * 24 * 60))
                for i in range(start, start + count)]

    def stored(self):
        """Events, artifacts and alerts of this test."""
        return tuple(int(n) for n in sql(f"""
            SELECT count(DISTINCT e.event_id), count(DISTINCT a.id), count(DISTINCT l.id) FROM events e
            LEFT JOIN artifacts a USING (event_id) LEFT JOIN alerts l USING (event_id)
            WHERE e.payload->'resource'->>'key' LIKE '{self.run_id}/%'""").split("|"))

    def assert_all_stored(self, count):
        """A file is read shortly after its event is stored, and only then can there be an alert."""
        t.wait_for(f"{count} events", lambda: self.stored()[0] >= count, timeout=90)
        t.wait_for("all files to be read", lambda: sql(f"""
            SELECT count(*) FROM artifacts WHERE object_key LIKE '{self.run_id}/%' AND scan_status = 'PENDING'""") == "0", timeout=90)
        self.assertEqual(self.stored(), (count, count, count))

    def test_1_processor_crashes_in_the_middle_of_a_burst(self):
        records = self.files(1500)
        for i in range(0, len(records), 100):
            t.deliver(*records[i:i + 100])
        t.wait_for("the burst to start", lambda: self.stored()[0] > 50)
        crash("processor")
        done = self.stored()[0]
        self.assertLess(done, 1500, "the burst ended before the crash, so this proves nothing")
        healthy()
        self.assert_all_stored(1500)

    def test_2_connector_crashes_and_sends_its_files_again(self):
        t.deliver(*self.files(20))
        self.assert_all_stored(20)
        crash("s3-connector")
        t.deliver(*self.files(1, start=20))
        self.assert_all_stored(21)

    def test_3_database_is_down_for_a_while(self):
        compose("stop", "postgres")
        t.deliver(*self.files(20))
        status, _ = t.prompt("Hello while the database is down")
        self.assertEqual(status, 200, "the gateway does not need the database")
        time.sleep(30)  # longer than the few attempts that a bad message gets
        compose("up", "-d", "--no-build", "--no-recreate", "--wait", "postgres")  # until it accepts queries
        self.assert_all_stored(20)

    def test_4_database_crashes(self):
        t.deliver(*self.files(200))
        crash("postgres")
        t.deliver(*self.files(20, start=200))
        healthy()
        self.assert_all_stored(220)

    def test_5_nothing_is_sent_to_the_ai_while_kafka_is_down(self):
        marker = f"marker-{self.run_id}"
        crash("kafka")
        compose("stop", "kafka")
        t.deliver(*self.files(20))
        status, body = t.prompt(f"{marker} Hello")
        self.assertEqual((status, body["error"]["type"]), (503, "service_unavailable"))
        compose("start", "kafka")
        self.assert_all_stored(20)
        t.wait_for("the gateway to work again", lambda: t.prompt("Hello again")[0] == 200)
        sent = t.http("GET", t.FAKE_AI + "/requests")[1]["bodies"]
        self.assertFalse(any(marker in body for body in sent))

    def test_6_bad_message_does_not_block_the_topic(self):
        self.letters = None
        bad = f"not json {self.run_id}"
        self.produce("activity.v1", bad)
        t.deliver(*self.files(1))
        self.assert_all_stored(1)
        t.wait_for("the dead letter", lambda: self.dead_letters().count(bad) == 1)

        # A replay handles the good message, and must end although the bad one comes back.
        event = {"schema_version": 1, "event_id": f"s3:{self.run_id}", "source": "aws_s3", "action": "OBJECT_READ",
                 "occurred_at": "2026-01-01T00:00:00Z", "actor": {"raw_id": "xena"}, "prompt": None, "copy_source": None,
                 "resource": {"bucket": "prod-data", "key": "replayed.csv", "version_id": None}}
        self.produce("activity.v1.dlq", json.dumps(event))
        self.assertIn("Replayed", compose("exec", "-T", "processor", "java", "-cp", "/app/processor.jar",
                                          "com.datamovement.processor.ReplayDeadLetters"))
        t.wait_for("the replayed event", lambda: sql(f"SELECT 1 FROM events WHERE event_id = 's3:{self.run_id}'"))
        t.wait_for("the bad message to come back", lambda: self.dead_letters().count(bad) == 2)

    def produce(self, topic, message):
        compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-producer.sh", "--bootstrap-server", "localhost:9092",
                "--topic", topic, stdin=message + "\n")

    def dead_letters(self):
        return compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-consumer.sh", "--bootstrap-server", "localhost:9092",
                       "--topic", "activity.v1.dlq", "--from-beginning", "--timeout-ms", "5000").splitlines()

    def test_7_file_store_is_unavailable_for_a_while(self):
        content = t.csv(t.pans(50))
        source = t.upload("xena", "public-site", self.key("late.csv"), content, t.minutes_ago(30))
        path = t.ROOT / "runtime" / "objects" / "public-site" / self.key("late.csv") / "v1"
        path.unlink()
        reupload = [t.read("yash", "public-site", self.key("late.csv"), t.minutes_ago(20)),
                    t.upload("yash", "team-data", self.key("copy.csv"), content, t.minutes_ago(10))]
        t.deliver(source, *reupload)
        t.wait_records(source, *reupload)
        late, copy = t.artifact("public-site", self.key("late.csv")), t.artifact("team-data", self.key("copy.csv"))
        self.assertEqual((late["scan_status"], t.alerts_for(late["id"]), t.lineage(copy["id"])["edges"]), ("FAILED", [], []))

        t.put_content("public-site", self.key("late.csv"), content)
        t.wait_for("the scan to be retried", lambda: t.artifact("public-site", self.key("late.csv"))["scan_status"] == "SCANNED", timeout=60)
        self.assertEqual(len(t.alerts_for(late["id"])), 1)
        [edge] = t.lineage(copy["id"], edges=1)["edges"]
        self.assertEqual((edge["parent_id"], edge["method"]), (late["id"], "SAME_CONTENT"))

    def test_7b_malicious_files_stop_nobody_else(self):
        """There are four scan workers, and four files that would keep one busy for hours or fill its memory."""
        slow = "a" + "\u0300" * 2_000_000 + "\u0316" * 2_000_000  # sorting these signs correctly takes hours
        bad = {"slow-1": slow, "slow-2": "b" + slow, "grows": "\ufdfa" * 5_000_000,  # each sign becomes 18 letters
               "bomb": b"some text " * 30_000_000, "zeros": "a,b\nx,0." + "0" * 9_000_000 + "1\ny,2\n"}
        restarts = inspect("processor", ".RestartCount")
        t.deliver(*[t.upload("xena", "prod-data", self.key(f"{name}.gz"), gzip.compress(c if isinstance(c, bytes) else c.encode(), 1), t.minutes_ago(9))
                    for name, c in bad.items()])
        t.wait_for("the workers to be busy", lambda: sql("SELECT count(*) FROM artifacts WHERE next_scan_at > now()") != "0")
        good = [t.upload("xena", "public-site", self.key(f"{i}.csv"), t.csv(t.pans(5)), t.minutes_ago(2 * 24 * 60)) for i in range(20)]
        t.deliver(*good)
        t.wait_for("the alerts of the ordinary files", lambda: self.stored()[2] == 20, timeout=60)
        t.wait_for("the end of the others", lambda: sql(f"""
            SELECT count(*) FROM artifacts WHERE object_key LIKE '{self.run_id}/%.gz' AND scan_status IN ('SCANNED', 'HASH_ONLY')""") == "5", timeout=240)
        reasons = dict(line.split("|") for line in sql(f"""
            SELECT split_part(object_key, '/', 2), scan_reason FROM artifacts WHERE object_key LIKE '{self.run_id}/%.gz' AND scan_reason IS NOT NULL""").splitlines())
        self.assertEqual(reasons, {"slow-1.gz": "TOO_SLOW", "slow-2.gz": "TOO_SLOW", "grows.gz": "TOO_LARGE", "bomb.gz": "TOO_LARGE"})
        self.assertEqual(inspect("processor", ".RestartCount"), restarts, "the processor crashed")

    def test_8_replacing_every_container_keeps_the_data(self):
        t.deliver(*self.files(5))
        self.assert_all_stored(5)
        compose("down")
        compose("up", "-d", "--no-build", "--wait")
        self.assertEqual(self.stored(), (5, 5, 5))
        t.deliver(*self.files(1, start=5))
        self.assert_all_stored(6)

    def test_9_processor_crashes_while_it_links(self):
        chains, records = 400, []
        for i in range(chains):
            content, at = t.csv(t.pans(12)), t.minutes_ago(2 * 24 * 60)
            source, target = self.key(f"{i}.csv"), self.key(f"{i}-again.csv")
            records += [t.upload("yash", "team-data", target, content + "\n", at + t.timedelta(minutes=10)),
                        t.read("yash", "prod-data", source, at + t.timedelta(minutes=5)),
                        t.upload("xena", "prod-data", source, content, at)]
        links = lambda: int(sql(f"""
            SELECT count(*) FROM lineage_edges e JOIN artifacts c ON c.id = e.child_id JOIN artifacts p ON p.id = e.parent_id
            WHERE c.object_key LIKE '{self.run_id}/%-again.csv' AND c.object_key = replace(p.object_key, '.csv', '-again.csv')"""))
        for i in range(0, len(records), 100):
            t.deliver(*records[i:i + 100])
        for already in (20, 150):
            t.wait_for("linking to start", lambda: links() > already, timeout=90)
            crash("processor")
            self.assertLess(links(), chains, "all links existed before the crash, so this proves nothing")
        healthy()
        t.wait_for("every link", lambda: links() == chains, timeout=120)
        t.wait_for("no work left", lambda: sql("SELECT count(*) FROM link_todo") == "0")


if __name__ == "__main__":
    unittest.main(verbosity=2, durations=0)
