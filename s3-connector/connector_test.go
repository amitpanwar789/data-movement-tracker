package main

import (
	"bytes"
	"context"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/santhosh-tekuri/jsonschema/v6"
	"github.com/twmb/franz-go/pkg/kerr"
	"github.com/twmb/franz-go/pkg/kfake"
	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/kmsg"
)

const topic = "activity.v1"

// syncBuffer lets the test read logs while the service writes them.
type syncBuffer struct {
	mu      sync.Mutex
	buf     bytes.Buffer
	metrics string // address of the service's metrics server
}

func (b *syncBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *syncBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func (b *syncBuffer) waitFor(t *testing.T, text string) {
	t.Helper()
	for range 500 {
		if strings.Contains(b.String(), text) {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("log never contained %q:\n%s", text, b.String())
}

// waitForMetrics waits until the metrics page has all these lines.
func (b *syncBuffer) waitForMetrics(t *testing.T, want ...string) {
	t.Helper()
	var page string
	for range 200 {
		resp, err := http.Get(b.metrics + "/metrics")
		if err != nil {
			t.Fatal(err)
		}
		data, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		page = "\n" + string(data)
		if !slices.ContainsFunc(want, func(line string) bool { return !strings.Contains(page, "\n"+line+"\n") }) {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	t.Fatalf("want %q in\n%s", want, page)
}

func newCluster(t *testing.T) *kfake.Cluster {
	t.Helper()
	cluster, err := kfake.NewCluster(kfake.NumBrokers(1), kfake.SeedTopics(1, topic))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(cluster.Close)
	return cluster
}

// startConnector runs the real service and returns its logs and a function
// that stops it and waits for it to finish.
func startConnector(t *testing.T, cluster *kfake.Cluster, inbox string) (*syncBuffer, func()) {
	t.Helper()
	cfg, err := loadConfig(func(name string) string {
		return map[string]string{
			"KAFKA_BROKERS": strings.Join(cluster.ListenAddrs(), ","),
			"INBOX_DIR":     inbox,
			"POLL_INTERVAL": "20ms",
		}[name]
	})
	if err != nil {
		t.Fatal(err)
	}
	cfg.publishTimeout = 500 * time.Millisecond

	logs := &syncBuffer{}
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan error, 1)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	logs.metrics = "http://" + ln.Addr().String()
	go func() { done <- run(ctx, cfg, ln, slog.New(slog.NewJSONHandler(logs, nil))) }()
	stop := sync.OnceFunc(func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Errorf("run returned %v", err)
			}
		case <-time.After(5 * time.Second):
			t.Error("connector did not stop")
		}
	})
	t.Cleanup(stop)
	return logs, stop
}

// consume reads n messages from the start of the topic, then checks that no
// more follow.
func consume(t *testing.T, cluster *kfake.Cluster, n int) []*kgo.Record {
	t.Helper()
	client, err := kgo.NewClient(kgo.SeedBrokers(cluster.ListenAddrs()...), kgo.ConsumeTopics(topic),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()), kgo.FetchMaxWait(100*time.Millisecond))
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	var got []*kgo.Record
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	for len(got) < n && ctx.Err() == nil {
		got = append(got, client.PollFetches(ctx).Records()...)
	}
	extra, cancelExtra := context.WithTimeout(t.Context(), 300*time.Millisecond)
	defer cancelExtra()
	got = append(got, client.PollFetches(extra).Records()...)
	if len(got) != n {
		t.Fatalf("got %d messages, want %d", len(got), n)
	}
	return got
}

func eventIDs(t *testing.T, messages []*kgo.Record) []string {
	t.Helper()
	schema, err := jsonschema.NewCompiler().Compile("../contracts/event.schema.json")
	if err != nil {
		t.Fatal(err)
	}
	var ids []string
	for _, m := range messages {
		doc, err := jsonschema.UnmarshalJSON(bytes.NewReader(m.Value))
		if err != nil {
			t.Fatal(err)
		}
		if err := schema.Validate(doc); err != nil {
			t.Errorf("event breaks the contract: %v\n%s", err, m.Value)
		}
		ids = append(ids, doc.(map[string]any)["event_id"].(string))
	}
	return ids
}

// drop writes an inbox file the way the contract asks: temporary name, then rename.
func drop(t *testing.T, inbox, name string, content []byte) {
	t.Helper()
	path := filepath.Join(inbox, name)
	if err := os.WriteFile(path+".tmp", content, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".tmp", path); err != nil {
		t.Fatal(err)
	}
}

func file(t *testing.T, records ...any) []byte {
	return toJSON(t, map[string]any{"Records": records})
}

func read(id string) fields { return ctRecord("GetObject", fields{"eventID": id}) }

func TestPublishesFilesInOrderAndSkipsBadOnes(t *testing.T) {
	cluster, inbox := newCluster(t), t.TempDir()
	version := fields{"x-amz-version-id": "v1"}
	drop(t, inbox, "02.json", file(t,
		ctRecord("CopyObject", fields{"eventID": "copy", "responseElements": version, "requestParameters": fields{
			"bucketName": "team-data", "key": "temp.csv", "x-amz-copy-source": "/prod-data/my%20file.csv"}}),
		ctRecord("DeleteObject", fields{"eventID": "delete"})))
	drop(t, inbox, "01.json", file(t,
		ctRecord("PutObject", fields{"eventID": "upload", "responseElements": version}),
		"not a record",
		ctRecord("PutObject", fields{"eventID": "unversioned"}),
		ctRecord("GetObject", fields{"eventID": "denied", "errorCode": "AccessDenied"}),
		read("read")))
	drop(t, inbox, "00-truncated.json", []byte(`{"Records": [`))
	drop(t, inbox, "00-other.json", []byte(`{"hello": 1}`))
	drop(t, inbox, "00-duplicate-field.json", []byte(`{"Records":[{"eventName":"GetObject","eventName":"GetObject"},`+string(toJSON(t, read("after-bad")))+`]}`))
	drop(t, inbox, "notes.txt", file(t, read("wrong-extension")))
	if err := os.Mkdir(filepath.Join(inbox, "folder.json"), 0o755); err != nil {
		t.Fatal(err)
	}

	logs, _ := startConnector(t, cluster, inbox)
	logs.waitFor(t, `"file":"02.json"`)
	messages := consume(t, cluster, 5)

	want := []string{"s3:after-bad", "s3:upload", "s3:read", "s3:copy", "s3:delete"}
	if got := eventIDs(t, messages); !slices.Equal(got, want) {
		t.Errorf("event IDs %v, want %v", got, want)
	}
	if got := string(messages[3].Key); got != "team-data/temp.csv" {
		t.Errorf("Kafka key %q", got)
	}
	for _, text := range []string{"00-truncated.json", "00-other.json", "no version ID"} {
		if !strings.Contains(logs.String(), text) {
			t.Errorf("logs do not mention %q", text)
		}
	}
}

func TestProcessesEachFilenameOnce(t *testing.T) {
	cluster, inbox := newCluster(t), t.TempDir()
	drop(t, inbox, "01.json", file(t, read("a")))
	logs, _ := startConnector(t, cluster, inbox)
	logs.waitFor(t, `"file":"01.json"`)
	drop(t, inbox, "01.json", file(t, read("rewritten")))
	drop(t, inbox, "02.json", file(t, read("b")))
	logs.waitFor(t, `"file":"02.json"`)

	if got := eventIDs(t, consume(t, cluster, 2)); !slices.Equal(got, []string{"s3:a", "s3:b"}) {
		t.Errorf("event IDs %v", got)
	}
}

func TestMetricsShowWhatWaitsAndWhatHappened(t *testing.T) {
	cluster, inbox := newCluster(t), t.TempDir()
	logs, _ := startConnector(t, cluster, inbox)
	// Prometheus must know every number before it changes, or it misses the first increase.
	logs.waitForMetrics(t, "connector_files_waiting 0", `connector_files_total{result="published"} 0`,
		`connector_records_total{result="skipped"} 0`, "connector_poll_failures_total 0")

	fault := cluster.Fault(kfake.Fault{Keys: []kmsg.Key{kmsg.Produce}, Err: kerr.InvalidRequiredAcks, Count: -1})
	drop(t, inbox, "01.json", file(t, read("a"), read("b"), record{EventID: "x", EventName: "ListBuckets"}, record{EventName: "GetObject"}))
	drop(t, inbox, "02.json", file(t, read("c")))
	logs.waitFor(t, "poll failed, will retry")
	logs.waitForMetrics(t, "connector_files_waiting 2", `connector_records_total{result="published"} 0`)

	fault.Remove()
	drop(t, inbox, "03.json", []byte("not json"))
	// A batch that was repeated is counted once.
	logs.waitForMetrics(t, "connector_files_waiting 0",
		`connector_files_total{result="published"} 2`, `connector_files_total{result="malformed"} 1`,
		`connector_records_total{result="published"} 3`, `connector_records_total{result="ignored"} 1`, `connector_records_total{result="skipped"} 1`)
}

func TestAnUnreadableInboxIsAFailure(t *testing.T) {
	inbox := filepath.Join(t.TempDir(), "inbox")
	logs, _ := startConnector(t, newCluster(t), inbox)
	logs.waitFor(t, "poll failed, will retry")
	logs.waitForMetrics(t, "connector_files_waiting NaN")
	if err := os.Mkdir(inbox, 0o755); err != nil {
		t.Fatal(err)
	}
	logs.waitForMetrics(t, "connector_files_waiting 0")
}

func TestRetriesFileAfterKafkaFailure(t *testing.T) {
	cluster, inbox := newCluster(t), t.TempDir()
	fault := cluster.Fault(kfake.Fault{Keys: []kmsg.Key{kmsg.Produce}, Err: kerr.InvalidRequiredAcks, Count: -1})
	drop(t, inbox, "01.json", file(t, read("a"), read("b")))
	drop(t, inbox, "02.json", file(t, read("c")))

	logs, _ := startConnector(t, cluster, inbox)
	logs.waitFor(t, "poll failed, will retry")
	if strings.Contains(logs.String(), "file processed") {
		t.Fatal("a file was marked as processed while Kafka was failing")
	}
	fault.Remove()
	logs.waitFor(t, `"file":"02.json"`)
	if got := eventIDs(t, consume(t, cluster, 3)); !slices.Equal(got, []string{"s3:a", "s3:b", "s3:c"}) {
		t.Errorf("event IDs %v", got)
	}
}

func TestPublishTimeoutIsBounded(t *testing.T) {
	cluster, inbox := newCluster(t), t.TempDir()
	cluster.ControlKey(int16(kmsg.Produce), func(kmsg.Request) (kmsg.Response, error, bool) {
		cluster.KeepControl()
		cluster.SleepControl(func() { time.Sleep(3 * time.Second) }) // a broker that hangs
		return nil, nil, false
	})
	drop(t, inbox, "01.json", file(t, read("a")))
	start := time.Now()
	logs, stop := startConnector(t, cluster, inbox)
	logs.waitFor(t, "poll failed, will retry")
	if waited := time.Since(start); waited > 2*time.Second {
		t.Errorf("publish gave up after %v, want about 500ms", waited)
	}
	stop() // must not hang either
}

func TestLoadConfig(t *testing.T) {
	env := map[string]string{"IGNORED_PRINCIPALS": " arn:a , arn:b,,", "KAFKA_BROKERS": "k1:1,k2:2"}
	cfg, err := loadConfig(func(k string) string { return env[k] })
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.ignored) != 2 || !cfg.ignored["arn:a"] || !cfg.ignored["arn:b"] {
		t.Errorf("ignored = %v", cfg.ignored)
	}
	if !slices.Equal(cfg.brokers, []string{"k1:1", "k2:2"}) || cfg.topic != topic || cfg.pollInterval != 500*time.Millisecond {
		t.Errorf("unexpected config %+v", cfg)
	}
	for _, bad := range []string{"0s", "-1s", "soon"} {
		if _, err := loadConfig(func(k string) string { return map[string]string{"POLL_INTERVAL": bad}[k] }); err == nil {
			t.Errorf("POLL_INTERVAL=%s was accepted", bad)
		}
	}
}
