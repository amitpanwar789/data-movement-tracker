"""End-to-end scenarios from docs/HLD.md section 11, run against the Docker Compose stack."""
import subprocess, unittest, uuid

import tracker as t

SECRETS = []  # every raw value generated in this run; none may be stored or logged


def new_pans(n):
    values = t.pans(n)
    SECRETS.extend(values)
    return values


def compose(*args):
    return subprocess.run(["docker", "compose", *args], cwd=t.ROOT, check=True, capture_output=True, timeout=90,
                          encoding="utf-8", errors="replace").stdout


class EndToEnd(unittest.TestCase):
    def setUp(self):
        self.run_id = uuid.uuid4().hex[:8]

    def key(self, name):
        return f"{self.run_id}/{name}"

    def seed(self, values, at, name="customers.csv"):
        r = t.upload("xena", "prod-data", self.key(name), t.csv(values), at)
        t.deliver(r)
        t.wait_records(r)
        return t.artifact("prod-data", self.key(name))

    def prompt_artifact(self, marker):
        """Find the prompt by a harmless marker kept in its redacted text."""
        def find():
            return next((e for e in t.get("/api/events", limit=500)
                         if e["action"] == "PROMPT_SUBMITTED" and marker in e["payload"]["prompt"]["redacted_text"]), None)
        event = t.wait_for("prompt event", find)
        return event, next((a for a in t.get("/api/alerts", limit=500) if a["event_id"] == event["event_id"]), None)

    def test_1_copy_chain_reaches_a_public_bucket(self):
        content, k = t.csv(new_pans(500)), self.key
        recs = [
            t.upload("xena", "prod-data", k("customers.csv"), content, t.minutes_ago(30)),
            t.copy("rahul", ("prod-data", k("customers.csv")), ("team-data", k("temp file.csv")), content, t.minutes_ago(20)),
            t.copy("rahul", ("team-data", k("temp file.csv")), ("public-site", k("data.csv")), content, t.minutes_ago(10)),
        ]
        t.deliver(*recs)
        t.wait_records(*recs)
        public = t.artifact("public-site", k("data.csv"))
        graph = t.lineage(public["id"], edges=2)
        self.assertEqual([n["label"] for n in graph["nodes"]],
                         [f"prod-data/{k('customers.csv')}", f"team-data/{k('temp file.csv')}", f"public-site/{k('data.csv')}"])
        self.assertEqual([(e["method"], e["confidence"]) for e in graph["edges"]], [("DIRECT_COPY", "CERTAIN")] * 2)
        self.assertEqual(public["findings"], [{"data_type": "IN_PAN", "distinct_count": 500}])
        [alert] = t.alerts_for(public["id"])
        self.assertEqual((alert["policy_id"], alert["severity"], alert["person_id"]), ("sensitive-file-in-public-bucket", "CRITICAL", "rahul"))
        self.assertEqual(t.alerts_for(t.artifact("team-data", k("temp file.csv"))["id"]), [])

    def test_2_unchanged_reupload(self):
        values = new_pans(20)
        source = self.seed(values, t.minutes_ago(30))
        recs = [t.read("yash", "prod-data", self.key("customers.csv"), t.minutes_ago(20)),
                t.upload("yash", "team-data", self.key("renamed.csv"), t.csv(values), t.minutes_ago(10))]
        t.deliver(*recs)
        t.wait_records(*recs)
        [edge] = t.lineage(t.artifact("team-data", self.key("renamed.csv"))["id"], edges=1)["edges"]
        self.assertEqual((edge["parent_id"], edge["method"], edge["confidence"]), (source["id"], "SAME_CONTENT", "HIGH"))

    def test_3_modified_reupload(self):
        values = new_pans(500)
        source = self.seed(values, t.minutes_ago(30))
        recs = [t.read("yash", "prod-data", self.key("customers.csv"), t.minutes_ago(20)),
                t.upload("yash", "team-data", self.key("report.csv"), t.csv(values[:290] + new_pans(10)), t.minutes_ago(10))]
        t.deliver(*recs)
        t.wait_records(*recs)
        [edge] = t.lineage(t.artifact("team-data", self.key("report.csv"))["id"], edges=1)["edges"]
        self.assertEqual((edge["parent_id"], edge["method"], edge["confidence"]), (source["id"], "SIMILAR_CONTENT", "PROBABLE"))
        self.assertAlmostEqual(edge["evidence"]["share_of_new"], 290 / 300, places=1)
        self.assertAlmostEqual(edge["evidence"]["share_of_old"], 290 / 500, places=1)

    SAMPLES = t.ROOT / "processor" / "src" / "test" / "resources" / "files"

    def move_sample(self, before, after):
        """Yash downloads one sample file and uploads another. Returns the new file and its links."""
        recs = [t.upload("xena", "prod-data", self.key("before"), (self.SAMPLES / before).read_bytes(), t.minutes_ago(30)),
                t.read("yash", "prod-data", self.key("before"), t.minutes_ago(20)),
                t.upload("yash", "team-data", self.key("after"), (self.SAMPLES / after).read_bytes(), t.minutes_ago(10))]
        t.deliver(*recs)
        t.wait_records(*recs)
        file = t.artifact("team-data", self.key("after"))
        return file, [(e["method"], e["confidence"]) for e in t.lineage(file["id"])["edges"]]

    def test_3b_documents_and_tables_in_other_formats(self):
        for before, after, confidence in [
            ("report.docx", "report.pdf", "HIGH"), ("report.docx", "report-edited.pdf", "PROBABLE"), ("report.doc", "mixed.zip", "PROBABLE"),
            ("customers.xlsx", "customers.json", "HIGH"), ("customers.csv", "customers-edited.xlsx", "PROBABLE"), ("slides.pptx", "slides.pdf", "HIGH"),
        ]:
            with self.subTest(before=before, after=after):
                self.run_id = uuid.uuid4().hex[:8]
                self.assertEqual(self.move_sample(before, after)[1], [("SIMILAR_CONTENT", confidence)])
        # Nothing here ever downloads the second file. Otherwise it would be linked to that download, also in the next test run.
        for before, after in [("report.docx", "other.docx"), ("customers.xlsx", "customers-other.xlsx"), ("tone.mp3", "scan.png")]:
            with self.subTest(before=before, after=after):
                self.run_id = uuid.uuid4().hex[:8]
                self.assertEqual(self.move_sample(before, after)[1], [])

    def test_3c_a_file_without_text_is_followed_while_it_stays_the_same(self):
        for sample, reason, media_type in [("tone.mp3", "NO_TEXT", "audio/mpeg"), ("scan.pdf", "NO_TEXT", "application/pdf"), ("locked.pdf", "LOCKED", "application/pdf")]:
            with self.subTest(sample=sample):
                self.run_id = uuid.uuid4().hex[:8]
                file, links = self.move_sample(sample, sample)
                self.assertEqual((file["scan_status"], file["scan_reason"], file["media_type"]), ("HASH_ONLY", reason, media_type))
                self.assertEqual(links, [("SAME_CONTENT", "HIGH")])

    def leak(self, read_first):
        values, marker = new_pans(500), f"marker-{self.run_id}"
        source = self.seed(values, t.minutes_ago(30))
        read = t.read("yash", "prod-data", self.key("customers.csv"), t.minutes_ago(12))
        if read_first:
            t.deliver(read)
            t.wait_records(read)
        before = t.http("GET", t.FAKE_AI + "/requests")[1]["count"]
        status, body = t.prompt(f"{marker} Summarise these customers:\n" + "\n".join(values[:40]))
        self.assertEqual(status, 403, body)
        self.assertEqual(body["error"]["policy_id"], "pan-in-prompt")
        self.assertEqual(t.http("GET", t.FAKE_AI + "/requests")[1]["count"], before)
        _, alert = self.prompt_artifact(marker)
        self.assertEqual((alert["severity"], alert["action_taken"], alert["person_id"]), ("HIGH", "BLOCK", "yash"))
        if not read_first:
            self.assertEqual(t.lineage(alert["artifact_id"])["edges"], [])
            t.deliver(read)
            t.wait_records(read)
        t.lineage(alert["artifact_id"], edges=1)
        graph = t.get(f"/api/alerts/{alert['id']}")["lineage"]
        [edge] = graph["edges"]
        self.assertEqual((edge["parent_id"], edge["method"], edge["evidence"]["shared_values"]), (source["id"], "PII_OVERLAP", 40))
        self.assertEqual([n["label"] for n in graph["nodes"]], [f"prod-data/{self.key('customers.csv')}", "AI prompt"])

    def test_4_download_then_paste_into_a_prompt(self):
        self.leak(read_first=True)

    def test_5_download_event_arrives_after_the_prompt(self):
        self.leak(read_first=False)

    def test_6_unrelated_data_is_not_linked(self):
        self.seed(new_pans(300), t.minutes_ago(30))
        recs = [t.read("yash", "prod-data", self.key("customers.csv"), t.minutes_ago(20)),
                t.upload("yash", "team-data", self.key("other.csv"), t.csv(new_pans(300)), t.minutes_ago(10))]
        t.deliver(*recs)
        t.wait_records(*recs)
        other = t.artifact("team-data", self.key("other.csv"))
        self.assertEqual((other["scan_status"], other["findings"]), ("SCANNED", [{"data_type": "IN_PAN", "distinct_count": 300}]))
        self.assertEqual(t.lineage(other["id"])["edges"], [])

    def test_7_duplicate_delivery_changes_nothing(self):
        r = t.upload("xena", "public-site", self.key("dup.csv"), t.csv(new_pans(20)), t.minutes_ago(5))
        last = t.read("xena", "public-site", self.key("dup.csv"), t.minutes_ago(4))
        t.deliver(r)
        t.deliver(r)
        t.deliver(last)  # the same file, so the same partition: once this is stored the duplicates have been handled
        t.wait_records(last)
        self.assertEqual(len(t.get("/api/artifacts", bucket="public-site", key=self.key("dup.csv"))), 1)
        self.assertEqual(len(t.alerts_for(t.artifact("public-site", self.key("dup.csv"))["id"])), 1)
        self.assertEqual(sum(e["event_id"] == "s3:" + r["eventID"] for e in t.get("/api/events", limit=500)), 1)

    def test_8_clean_prompt_is_forwarded(self):
        marker = f"marker-{self.run_id}"
        status, body = t.prompt(f"{marker} Write a haiku about Kafka")
        self.assertEqual(status, 200, body)
        self.assertTrue(body["choices"][0]["message"]["content"])
        sent = t.http("GET", t.FAKE_AI + "/requests")[1]["bodies"]
        self.assertEqual(sum(marker in b for b in sent), 1)
        event, alert = self.prompt_artifact(marker)
        self.assertEqual(event["payload"]["prompt"]["decision"], "ALLOW")
        self.assertIsNone(alert)

    def test_8b_cards_and_aadhaars_are_redacted_in_the_record(self):
        # Fixed test numbers. The four digits in front once hid the real number from the scan.
        card, aadhaar, marker = "4111 1111 1111 1111", "9999 9999 0019", f"marker-{self.run_id}"
        SECRETS.extend([card, card.replace(" ", ""), aadhaar, aadhaar.replace(" ", "")])
        status, body = t.prompt(f"{marker} order 1234 {card}, year 2024 {aadhaar}")
        self.assertEqual(status, 200, body)
        event, _ = self.prompt_artifact(marker)
        found = {f["data_type"]: f["distinct_count"] for f in event["payload"]["prompt"]["findings"]}
        self.assertEqual(found, {"CARD": 1, "AADHAAR": 1})

    def test_9_no_raw_pii_is_stored_or_logged(self):
        self.assertGreater(len(SECRETS), 1000, "run the whole file: this checks data from the other tests")
        stores = {
            "Kafka": compose("exec", "-T", "kafka", "/opt/kafka/bin/kafka-console-consumer.sh", "--bootstrap-server", "localhost:9092",
                             "--topic", "activity.v1", "--from-beginning", "--timeout-ms", "8000"),
            "Postgres": compose("exec", "-T", "postgres", "pg_dump", "-U", "tracker", "--data-only", "tracker"),
        }
        for name, dump in stores.items():
            self.assertIn("PROMPT_SUBMITTED", dump, f"{name} dump looks empty")
        stores["service logs"] = compose("logs", "--no-color", "processor", "ai-gateway", "s3-connector")
        for name, dump in stores.items():
            upper = dump.upper()
            leaked = sum(s in upper for s in SECRETS)
            self.assertEqual(leaked, 0, f"{leaked} raw values found in {name}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
