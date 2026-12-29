package main

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"fmt"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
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

const (
	topic       = "activity.v1"
	userKey     = "demo-key-yash"
	providerKey = "provider-secret"
	card        = "4111111111111111"
	aadhaar     = "9999 9999 0019"
	chatReply   = `{"id":"1",  "choices":[]}`
)

// Five distinct PANs trigger the shared BLOCK policy; four do not.
var pans = []string{"ABCPE1234F", "ABCPE1235F", "ABCPE1236F", "ABCPE1237F", "ABCPE1238F"}

// syncBuffer lets the test read logs while the service writes them.
type syncBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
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

type received struct{ auth, body string }

// harness runs the real service against a fake broker and a test provider.
type harness struct {
	t       *testing.T
	url     string
	metrics string // address of the metrics page
	cluster *kfake.Cluster
	logs    *syncBuffer
	stop    func()

	mu       sync.Mutex
	upstream []received
}

type options struct {
	policies string           // replaces the shared policies.yaml
	upstream http.HandlerFunc // replaces the normal reply
}

func newHarness(t *testing.T, opt options) *harness {
	t.Helper()
	h := &harness{t: t, logs: &syncBuffer{}}

	cluster, err := kfake.NewCluster(kfake.NumBrokers(1), kfake.SeedTopics(1, topic))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(cluster.Close)
	h.cluster = cluster

	provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		h.mu.Lock()
		h.upstream = append(h.upstream, received{r.Header.Get("Authorization"), string(body)})
		h.mu.Unlock()
		if r.URL.Path != "/v1/chat/completions" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		if opt.upstream != nil {
			opt.upstream(w, r)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		io.WriteString(w, chatReply)
	}))
	t.Cleanup(provider.Close)

	configDir := "../config"
	if opt.policies != "" {
		configDir = t.TempDir()
		keys, err := os.ReadFile("../config/gateway-keys.yaml")
		if err != nil {
			t.Fatal(err)
		}
		for name, content := range map[string]string{"policies.yaml": opt.policies, "gateway-keys.yaml": string(keys)} {
			if err := os.WriteFile(filepath.Join(configDir, name), []byte(content), 0o600); err != nil {
				t.Fatal(err)
			}
		}
	}
	cfg, err := loadConfig(func(name string) string {
		return map[string]string{
			"KAFKA_BROKERS":     strings.Join(cluster.ListenAddrs(), ","),
			"CONFIG_DIR":        configDir,
			"FINGERPRINT_KEY":   "poc-test-key",
			"UPSTREAM_BASE_URL": provider.URL,
			"UPSTREAM_API_KEY":  providerKey,
		}[name]
	})
	if err != nil {
		t.Fatal(err)
	}
	cfg.publishTimeout = time.Second
	cfg.upstreamTimeout = time.Second

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	h.url = "http://" + ln.Addr().String()
	metricsLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	h.metrics = "http://" + metricsLn.Addr().String() + "/metrics"
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan error, 1)
	go func() { done <- run(ctx, cfg, ln, metricsLn, slog.New(slog.NewJSONHandler(h.logs, nil))) }()
	h.stop = sync.OnceFunc(func() {
		cancel()
		select {
		case err := <-done:
			if err != nil {
				t.Errorf("run returned %v", err)
			}
		case <-time.After(10 * time.Second):
			t.Error("gateway did not stop")
		}
	})
	t.Cleanup(h.stop)
	return h
}

func (h *harness) post(auth, body string) (int, string) {
	h.t.Helper()
	req, err := http.NewRequest("POST", h.url+"/v1/chat/completions", strings.NewReader(body))
	if err != nil {
		h.t.Fatal(err)
	}
	if auth != "" {
		req.Header.Set("Authorization", auth)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		h.t.Fatal(err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		h.t.Fatal(err)
	}
	return resp.StatusCode, string(data)
}

func (h *harness) chat(body string) (int, string) {
	h.t.Helper()
	return h.post("Bearer "+userKey, body)
}

func (h *harness) sentUpstream() []received {
	h.mu.Lock()
	defer h.mu.Unlock()
	return slices.Clone(h.upstream)
}

// events returns the n published events after checking them against the schema.
func (h *harness) events(n int) []event {
	h.t.Helper()
	schema, err := jsonschema.NewCompiler().Compile("../contracts/event.schema.json")
	if err != nil {
		h.t.Fatal(err)
	}
	// All requests have been answered, so everything published is already stored.
	info := h.cluster.PartitionInfo(topic, 0)
	if info.HighWatermark != int64(n) {
		h.t.Fatalf("%d events published, want %d", info.HighWatermark, n)
	}
	client, err := kgo.NewClient(kgo.SeedBrokers(h.cluster.ListenAddrs()...), kgo.ConsumeTopics(topic),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	if err != nil {
		h.t.Fatal(err)
	}
	defer client.Close()
	ctx, cancel := context.WithTimeout(h.t.Context(), 10*time.Second)
	defer cancel()
	var events []event
	for len(events) < n && ctx.Err() == nil {
		for _, m := range client.PollFetches(ctx).Records() {
			doc, err := jsonschema.UnmarshalJSON(bytes.NewReader(m.Value))
			if err != nil {
				h.t.Fatal(err)
			}
			if err := schema.Validate(doc); err != nil {
				h.t.Errorf("event breaks the contract: %v\n%s", err, m.Value)
			}
			var e event
			if err := json.Unmarshal(m.Value, &e, json.RejectUnknownMembers(true)); err != nil {
				h.t.Fatal(err)
			}
			if string(m.Key) != e.Actor.RawID {
				h.t.Errorf("Kafka key %q, want the actor", m.Key)
			}
			h.checkNoSecrets("event", string(m.Value))
			events = append(events, e)
		}
	}
	if len(events) != n {
		h.t.Fatalf("read %d events, want %d", len(events), n)
	}
	return events
}

func (h *harness) checkNoSecrets(where, text string) {
	h.t.Helper()
	secrets := append([]string{card, aadhaar, "999999990019", userKey, providerKey, "poc-test-key"}, pans...)
	for _, secret := range secrets {
		if strings.Contains(strings.ToUpper(text), strings.ToUpper(secret)) {
			h.t.Errorf("%s contains %q: %s", where, secret, text)
		}
	}
}

// userMessage builds a request with one message per text.
func userMessage(t *testing.T, texts ...string) string {
	t.Helper()
	var messages []map[string]string
	for _, text := range texts {
		messages = append(messages, map[string]string{"role": "user", "content": text})
	}
	data, err := json.Marshal(map[string]any{"model": "m", "messages": messages})
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

func checkError(t *testing.T, status int, body string, wantStatus int, wantType string) {
	t.Helper()
	var got struct {
		Error apiError `json:"error"`
	}
	if err := json.Unmarshal([]byte(body), &got, json.RejectUnknownMembers(true)); err != nil {
		t.Fatalf("status %d, body is not an error object: %s", status, body)
	}
	if status != wantStatus || got.Error.Type != wantType || got.Error.Message == "" {
		t.Errorf("got %d %s, want %d %s", status, body, wantStatus, wantType)
	}
}

func TestAllowedPromptIsForwarded(t *testing.T) {
	h := newHarness(t, options{})
	status, body := h.chat(`{"messages":[{"role":"system","content":"Be <brief> & kind"},
		{"content":[{"text":"Hello","type":"text"}],"role":"user"}], "model":"m", "temperature":0.5, "max_tokens":10, "seed":7, "stream":false, "n":null}`)
	if status != 200 || body != chatReply {
		t.Errorf("got %d %s, want the provider's reply unchanged", status, body)
	}

	want := received{"Bearer " + providerKey, `{"model":"m","messages":[{"role":"system","content":"Be <brief> & kind"},` +
		`{"role":"user","content":[{"type":"text","text":"Hello"}]}],"temperature":0.5,"max_tokens":10,"seed":7}`}
	if got := h.sentUpstream(); len(got) != 1 || got[0] != want {
		t.Errorf("provider received %+v\nwant %+v", got, want)
	}

	e := h.events(1)[0]
	p := e.Prompt
	if p.Decision != allow || p.PolicyID != nil || len(p.Findings) != 0 || p.RedactedText != "Be <brief> & kind\nHello" || p.Model != "m" {
		t.Errorf("unexpected prompt in event: %+v", p)
	}
	if age := time.Since(e.OccurredAt); e.Actor.RawID != "gwkey:yash-laptop" || age < 0 || age > time.Minute || e.OccurredAt.Location() != time.UTC {
		t.Errorf("unexpected event: %+v", e)
	}
}

// checkMetrics compares lines of the metrics page. It waits a little, because a
// request is counted just after its answer was sent.
func (h *harness) checkMetrics(want ...string) {
	h.t.Helper()
	var page string
	for range 100 {
		resp, err := http.Get(h.metrics)
		if err != nil {
			h.t.Fatal(err)
		}
		data, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		page = "\n" + string(data)
		if !slices.ContainsFunc(want, func(line string) bool { return !strings.Contains(page, "\n"+line+"\n") }) {
			return
		}
		time.Sleep(20 * time.Millisecond)
	}
	h.t.Errorf("want %q in\n%s", want, page)
}

func TestEveryRequestIsCountedOnce(t *testing.T) {
	fail := 0
	h := newHarness(t, options{upstream: func(w http.ResponseWriter, _ *http.Request) {
		if fail != 0 {
			w.WriteHeader(fail)
			return
		}
		io.WriteString(w, chatReply)
	}})
	count := func(outcome string, n int) string {
		return fmt.Sprintf(`gateway_requests_total{outcome="%s"} %d`, outcome, n)
	}
	// Prometheus must know every number before the first request, or it misses the first increase.
	h.checkMetrics(count(answered, 0), count(blocked, 0), count(notRecorded, 0), count(providerFailed, 0))

	h.chat(userMessage(t, "hello"))
	h.chat(userMessage(t, "hello again"))
	h.chat(userMessage(t, strings.Join(pans, " ")))
	h.chat("{}")
	h.post("Bearer wrong", userMessage(t, "hello"))
	fail = http.StatusInternalServerError
	h.chat(userMessage(t, "hello"))
	fail = http.StatusTooManyRequests
	h.chat(userMessage(t, "hello"))
	h.cluster.Close()
	h.chat(userMessage(t, "hello"))

	h.checkMetrics(count(answered, 2), count(blocked, 1), count(invalid, 1), count(unauthorized, 1),
		count(providerFailed, 1), count(refused, 1), count(notRecorded, 1), count(abandoned, 0),
		"gateway_record_seconds_count 6", "gateway_provider_seconds_count 4", "gateway_requests_in_flight 0")
}

func TestACallerWhoHangsUpIsNoProviderFailure(t *testing.T) {
	reached := make(chan bool)
	h := newHarness(t, options{upstream: func(_ http.ResponseWriter, r *http.Request) {
		close(reached)
		<-r.Context().Done()
	}})
	ctx, hangUp := context.WithCancel(t.Context())
	req, err := http.NewRequestWithContext(ctx, "POST", h.url+"/v1/chat/completions", strings.NewReader(userMessage(t, "hello")))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+userKey)
	go func() { <-reached; hangUp() }()
	if _, err := http.DefaultClient.Do(req); err == nil {
		t.Fatal("the request was answered")
	}
	h.checkMetrics(`gateway_requests_total{outcome="abandoned"} 1`, `gateway_requests_total{outcome="provider_failed"} 0`)
}

func TestMetricsAreNotOnThePublicPort(t *testing.T) {
	h := newHarness(t, options{})
	resp, err := http.Get(h.url + "/metrics")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNotFound {
		t.Errorf("got %d, want 404", resp.StatusCode)
	}
}

// The UI uses this header to follow a prompt through the system.
func TestResponseNamesTheRecordedEvent(t *testing.T) {
	for name, text := range map[string]string{"allowed": "hello", "blocked": strings.Join(pans[:5], " ")} {
		t.Run(name, func(t *testing.T) {
			h := newHarness(t, options{})
			req, err := http.NewRequest("POST", h.url+"/v1/chat/completions", strings.NewReader(userMessage(t, text)))
			if err != nil {
				t.Fatal(err)
			}
			req.Header.Set("Authorization", "Bearer "+userKey)
			resp, err := http.DefaultClient.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			resp.Body.Close()
			if got, want := resp.Header.Get("X-Event-Id"), h.events(1)[0].EventID; got != want {
				t.Errorf("X-Event-Id %q, want %q", got, want)
			}
		})
	}
}

func TestBlockedPromptIsRecordedButNotForwarded(t *testing.T) {
	h := newHarness(t, options{})
	// The PANs are spread over messages, repeated, lowercased and JSON-escaped.
	body := userMessage(t, "ids: "+pans[0]+" "+pans[1], strings.ToLower(pans[1])+","+pans[2]+","+pans[3], "PLACEHOLDER")
	body = strings.Replace(body, "PLACEHOLDER", `\u0041BCPE1238F`, 1)
	status, reply := h.chat(body)
	checkError(t, status, reply, 403, "policy_violation")
	if !strings.Contains(reply, `"policy_id":"pan-in-prompt"`) {
		t.Errorf("no policy_id in %s", reply)
	}
	if got := h.sentUpstream(); len(got) != 0 {
		t.Errorf("provider received %+v", got)
	}

	p := h.events(1)[0].Prompt
	if p.Decision != block || p.PolicyID == nil || *p.PolicyID != "pan-in-prompt" {
		t.Errorf("unexpected decision: %+v", p)
	}
	if want := "ids: [IN_PAN] [IN_PAN]\n[IN_PAN],[IN_PAN],[IN_PAN]\n[IN_PAN]"; p.RedactedText != want {
		t.Errorf("redacted text %q, want %q", p.RedactedText, want)
	}
	if len(p.Findings) != 1 || p.Findings[0].DistinctCount != 5 || len(p.Findings[0].Fingerprints) != 5 ||
		!slices.Contains(p.Findings[0].Fingerprints, fingerprint([]byte("poc-test-key"), "IN_PAN", pans[0])) {
		t.Errorf("unexpected findings: %+v", p.Findings)
	}
	h.checkNoSecrets("reply", reply)
	h.checkNoSecrets("logs", h.logs.String())
}

func TestBelowThresholdIsAllowedUnredacted(t *testing.T) {
	h := newHarness(t, options{})
	if status, _ := h.chat(userMessage(t, strings.Join(pans[:4], " "))); status != 200 {
		t.Errorf("status %d", status)
	}
	if got := h.sentUpstream(); len(got) != 1 || !strings.Contains(got[0].body, pans[0]) {
		t.Errorf("provider received %+v, want the original text", got)
	}
	if p := h.events(1)[0].Prompt; p.Decision != allow || p.Findings[0].DistinctCount != 4 || strings.Contains(p.RedactedText, pans[0]) {
		t.Errorf("unexpected prompt in event: %+v", p)
	}
}

const mixedPolicies = `policies:
  - {id: alert-aadhaar, source: ai_gateway, when: {data_types: [AADHAAR], min_count: 1}, action: ALERT, severity: LOW}
  - {id: redact-card, source: ai_gateway, when: {data_types: [CARD], min_count: 1}, action: REDACT, severity: MEDIUM}
  - {id: block-pan, source: ai_gateway, when: {data_types: [IN_PAN], min_count: 1}, action: BLOCK, severity: HIGH}
`

func TestStrongestActionWins(t *testing.T) {
	h := newHarness(t, options{policies: mixedPolicies})
	tests := []struct {
		text, decision, policy string
		status                 int
	}{
		{aadhaar, alert, "alert-aadhaar", 200},
		{aadhaar + " " + card, redact, "redact-card", 200},
		{aadhaar + " " + card + " " + pans[0], block, "block-pan", 403},
	}
	for _, tt := range tests {
		if status, body := h.chat(userMessage(t, tt.text)); status != tt.status {
			t.Errorf("%s: status %d %s, want %d", tt.decision, status, body, tt.status)
		}
	}
	for i, e := range h.events(len(tests)) {
		if e.Prompt.Decision != tests[i].decision || *e.Prompt.PolicyID != tests[i].policy {
			t.Errorf("event %d: %s by %s, want %s by %s", i, e.Prompt.Decision, *e.Prompt.PolicyID, tests[i].decision, tests[i].policy)
		}
	}
	got := h.sentUpstream()
	if len(got) != 2 || !strings.Contains(got[0].body, aadhaar) {
		t.Fatalf("provider received %+v, want the ALERT prompt unchanged and the REDACT prompt", got)
	}
	h.checkNoSecrets("redacted request", got[1].body)
}

func TestRedactionKeepsTheRequestShape(t *testing.T) {
	h := newHarness(t, options{policies: mixedPolicies})
	status, _ := h.chat(`{"model":"m","messages":[{"role":"system","content":"pay ` + card + ` now"},
		{"role":"user","content":[{"type":"text","text":"clean"},{"type":"text","text":"id ` + aadhaar + `"}]}],"top_p":0.90004111111111}`)
	want := `{"model":"m","messages":[{"role":"system","content":"pay [CARD] now"},` +
		`{"role":"user","content":[{"type":"text","text":"clean"},{"type":"text","text":"id [AADHAAR]"}]}],"top_p":0.9}`
	if got := h.sentUpstream(); status != 200 || len(got) != 1 || got[0].body != want {
		t.Errorf("status %d, provider received %+v\nwant %s", status, got, want)
	}
	h.checkNoSecrets("logs", h.logs.String())
}

func TestRedactedTextIsTruncated(t *testing.T) {
	h := newHarness(t, options{})
	h.chat(userMessage(t, card+strings.Repeat("₹", 3000)))
	got := h.events(1)[0].Prompt.RedactedText
	if want := "[CARD]" + strings.Repeat("₹", 2000-len("[CARD]")); got != want {
		t.Errorf("redacted text has %d characters", len([]rune(got)))
	}
}

func TestUnknownKeyIsRejectedFirst(t *testing.T) {
	h := newHarness(t, options{})
	for _, auth := range []string{"", "Bearer", "Bearer ", "Bearer wrong", "Basic " + userKey, userKey, "Bearer " + userKey + " " + "x"} {
		// The body is invalid too, which shows that the key is checked first.
		status, body := h.post(auth, "not json")
		checkError(t, status, body, 401, "authentication_error")
	}
	h.events(0)
	if got := h.sentUpstream(); len(got) != 0 {
		t.Errorf("provider received %+v", got)
	}
}

func TestUnsupportedRequestsAreRejected(t *testing.T) {
	h := newHarness(t, options{})
	const ok = `"messages":[{"role":"user","content":"hi"}]`
	message := func(m string) string { return `{"model":"m","messages":[` + m + `]}` }
	tests := map[string]string{
		"not JSON":                    `hello`,
		"empty body":                  ``,
		"trailing data":               `{"model":"m",` + ok + `} {"x":"` + card + `"}`,
		"streaming":                   `{"model":"m","stream":true,` + ok + `}`,
		"no model":                    `{` + ok + `}`,
		"data in the model name":      `{"model":"` + card + `",` + ok + `}`,
		"no messages":                 `{"model":"m"}`,
		"empty messages":              `{"model":"m","messages":[]}`,
		"unknown field":               `{"model":"m","user":"` + pans[0] + `",` + ok + `}`,
		"tools":                       `{"model":"m","tools":[],` + ok + `}`,
		"field in another case":       `{"model":"m","Messages":[],` + ok + `}`,
		"duplicate field":             `{"model":"m",` + ok + `,` + ok + `}`,
		"card in max_tokens":          `{"model":"m","max_tokens":` + card + `,` + ok + `}`,
		"aadhaar in seed":             `{"model":"m","seed":` + aadhaar + `,` + ok + `}`,
		"card in temperature":         `{"model":"m","temperature":` + card + `,` + ok + `}`,
		"NUL in text":                 message(`{"role":"user","content":"a\u0000b"}`),
		"temperature as text":         `{"model":"m","temperature":"` + card + `",` + ok + `}`,
		"fractional max_tokens":       `{"model":"m","max_tokens":1.5,` + ok + `}`,
		"n as an array":               `{"model":"m","n":["x"],` + ok + `}`,
		"stream as text":              `{"model":"m","stream":"no",` + ok + `}`,
		"unknown message field":       message(`{"role":"user","content":"hi","name":"` + pans[0] + `"}`),
		"duplicate content":           message(`{"role":"user","content":"` + card + `","content":"hi"}`),
		"free text as role":           message(`{"role":"` + card + `","content":"hi"}`),
		"no content":                  message(`{"role":"user"}`),
		"null content":                message(`{"role":"user","content":null}`),
		"number as content":           message(`{"role":"user","content":` + card + `}`),
		"object as content":           message(`{"role":"user","content":{"text":"hi"}}`),
		"empty content list":          message(`{"role":"user","content":[]}`),
		"image":                       message(`{"role":"user","content":[{"type":"image_url","image_url":{"url":"x"}}]}`),
		"unknown part type":           message(`{"role":"user","content":[{"type":"audio","text":"hi"}]}`),
		"extra field in a part":       message(`{"role":"user","content":[{"type":"text","text":"hi","note":"` + card + `"}]}`),
		"text part without an object": message(`{"role":"user","content":["hi"]}`),
		"invalid UTF-8":               message("{\"role\":\"user\",\"content\":\"\xff\"}"),
	}
	for name, body := range tests {
		t.Run(name, func(t *testing.T) {
			status, reply := h.chat(body)
			checkError(t, status, reply, 400, "invalid_request_error")
			h.checkNoSecrets("reply", reply)
		})
	}
	h.events(0)
	if got := h.sentUpstream(); len(got) != 0 {
		t.Errorf("provider received %+v", got)
	}
	h.checkNoSecrets("logs", h.logs.String())
}

func TestBodyLimit(t *testing.T) {
	h := newHarness(t, options{})
	empty := userMessage(t, "")
	atLimit := userMessage(t, strings.Repeat("x", 1<<20-len(empty)))
	if status, body := h.chat(atLimit); status != 200 {
		t.Errorf("exactly 1 MB: %d %s", status, body)
	}
	status, body := h.chat(atLimit + " ")
	checkError(t, status, body, 413, "invalid_request_error")
	if got := h.sentUpstream(); len(got) != 1 {
		t.Errorf("provider received %d requests, want 1", len(got))
	}
}

func TestFailedPublishIsNotForwarded(t *testing.T) {
	refuse := func(c *kfake.Cluster) {
		c.Fault(kfake.Fault{Keys: []kmsg.Key{kmsg.Produce}, Err: kerr.InvalidRequiredAcks, Count: -1})
	}
	hang := func(c *kfake.Cluster) {
		c.ControlKey(int16(kmsg.Produce), func(kmsg.Request) (kmsg.Response, error, bool) {
			c.KeepControl()
			c.SleepControl(func() { time.Sleep(4 * time.Second) })
			return nil, nil, false
		})
	}
	for name, breakKafka := range map[string]func(*kfake.Cluster){"refused": refuse, "hanging": hang, "down": (*kfake.Cluster).Close} {
		t.Run(name, func(t *testing.T) {
			h := newHarness(t, options{})
			breakKafka(h.cluster)
			start := time.Now()
			status, body := h.chat(userMessage(t, "hello "+pans[0]))
			checkError(t, status, body, 503, "service_unavailable")
			if waited := time.Since(start); waited > 3*time.Second {
				t.Errorf("gave up after %v, want about 1s", waited)
			}
			if got := h.sentUpstream(); len(got) != 0 {
				t.Errorf("provider received %+v", got)
			}
			h.checkNoSecrets("logs", h.logs.String())
		})
	}
}

// An event too large for Kafka cannot be recorded, so the prompt must not leave.
func TestOversizedEventIsNotForwarded(t *testing.T) {
	h := newHarness(t, options{})
	var text strings.Builder
	for i := range 20000 {
		fmt.Fprintf(&text, "ABCP%c%04dF ", 'A'+i/10000, i%10000)
	}
	status, body := h.chat(userMessage(t, text.String()))
	checkError(t, status, body, 503, "service_unavailable")
	if got := h.sentUpstream(); len(got) != 0 {
		t.Errorf("provider received %d requests", len(got))
	}
}

func TestUpstreamFailures(t *testing.T) {
	status := func(code int) http.HandlerFunc {
		return func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Location", "/elsewhere")
			w.WriteHeader(code)
			io.WriteString(w, "internal detail "+providerKey)
		}
	}
	tests := map[string]http.HandlerFunc{
		"server error":     status(500),
		"bad provider key": status(401),
		"redirect":         status(307),
		"timeout":          func(_ http.ResponseWriter, r *http.Request) { <-r.Context().Done() },
		"cut off": func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Content-Length", "100")
			io.WriteString(w, "partial")
		},
		"too large": func(w http.ResponseWriter, _ *http.Request) { w.Write(make([]byte, maxResponseBody+1)) },
	}
	for name, upstream := range tests {
		t.Run(name, func(t *testing.T) {
			h := newHarness(t, options{upstream: upstream})
			code, body := h.chat(userMessage(t, "hello"))
			checkError(t, code, body, 502, "upstream_error")
			if strings.Contains(body, "detail") || strings.Contains(body, "127.0.0.1") {
				t.Errorf("reply leaks internals: %s", body)
			}
			if got := h.sentUpstream(); len(got) != 1 {
				t.Errorf("provider received %d requests, want 1", len(got))
			}
			h.checkNoSecrets("logs", h.logs.String())
		})
	}
}

func TestProviderClientErrorIsPassedOn(t *testing.T) {
	h := newHarness(t, options{upstream: func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusTooManyRequests)
		io.WriteString(w, "slow down")
	}})
	if status, body := h.chat(userMessage(t, "hello")); status != 429 || body != "slow down" {
		t.Errorf("got %d %s", status, body)
	}
}

func TestHealthAndCleanStop(t *testing.T) {
	h := newHarness(t, options{})
	resp, err := http.Get(h.url + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 200 {
		t.Errorf("healthz = %d", resp.StatusCode)
	}
	h.stop() // reports an error if run fails or hangs
}

func TestInvalidConfigStopsStartup(t *testing.T) {
	cfg := config{configDir: t.TempDir(), brokers: []string{"localhost:1"}, topic: topic}
	if err := run(t.Context(), cfg, nil, nil, slog.New(slog.DiscardHandler)); err == nil {
		t.Error("the gateway started without its config files")
	}
}
