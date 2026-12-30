package main

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

type sim struct {
	*testing.T
	inbox, objects string
	handler        http.Handler
}

func newSim(t *testing.T) *sim {
	dir := t.TempDir()
	s := &sim{T: t, inbox: filepath.Join(dir, "inbox"), objects: filepath.Join(dir, "objects")}
	s.restart()
	return s
}

// restart forgets everything that is only in memory.
func (s *sim) restart() {
	s.Helper()
	store, err := openStore(s.inbox, s.objects)
	if err != nil {
		s.Fatal(err)
	}
	s.handler = newHandler(store)
}

func (s *sim) request(method, path, contentType, body string) *httptest.ResponseRecorder {
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	w := httptest.NewRecorder()
	s.handler.ServeHTTP(w, req)
	return w
}

// post expects success and returns the step.
func (s *sim) post(path, body string) step {
	s.Helper()
	w := s.request("POST", path, "application/json", body)
	var got step
	if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil || w.Code != 200 {
		s.Fatalf("POST %s = %d %s (%v)", path, w.Code, w.Body, err)
	}
	if got.EventID != "s3:"+got.Record.EventID {
		s.Errorf("event_id %q does not match record %q", got.EventID, got.Record.EventID)
	}
	return got
}

// fails expects an error in the documented format.
func (s *sim) fails(status int, method, path, contentType, body string) {
	s.Helper()
	w := s.request(method, path, contentType, body)
	var got map[string]string
	if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil || w.Code != status || len(got) != 1 || got["error"] == "" {
		s.Errorf("%s %s %s = %d %s, want %d and one error sentence", method, path, body, w.Code, w.Body, status)
	}
}

func (s *sim) upload(key, count string) step {
	s.Helper()
	return s.post("/sim/uploads", `{"person":"xena","bucket":"prod-data","key":"`+key+`","count":`+count+`}`)
}

func (s *sim) values(bucket, key, count string) []string {
	s.Helper()
	w := s.request("GET", "/sim/values?"+url.Values{"bucket": {bucket}, "key": {key}, "count": {count}}.Encode(), "", "")
	var got []string
	if err := json.Unmarshal(w.Body.Bytes(), &got); err != nil || w.Code != 200 || got == nil {
		s.Fatalf("values = %d %s (%v)", w.Code, w.Body, err)
	}
	return got
}

// content reads the file version that a step says it created.
func (s *sim) content(st step) []byte {
	s.Helper()
	p := st.Record.RequestParameters
	data, err := os.ReadFile(filepath.Join(s.objects, p.BucketName, p.Key, st.Record.ResponseElements.VersionID))
	if err != nil {
		s.Fatal(err)
	}
	return data
}

// logs returns the delivered records in the order the s3-connector reads them.
func (s *sim) logs() []record {
	s.Helper()
	entries, err := os.ReadDir(s.inbox)
	if err != nil {
		s.Fatal(err)
	}
	all := []record{}
	for _, entry := range entries {
		data, err := os.ReadFile(filepath.Join(s.inbox, entry.Name()))
		if err != nil {
			s.Fatal(err)
		}
		var file struct{ Records []record }
		if err := json.Unmarshal(data, &file); err != nil || len(file.Records) != 1 || filepath.Ext(entry.Name()) != ".json" {
			s.Fatalf("bad log file %s: %v", entry.Name(), err)
		}
		all = append(all, file.Records[0])
	}
	return all
}

var panPattern = regexp.MustCompile(`^[A-Z]{3}[ABCFGHJLPT][A-Z][0-9]{4}[A-Z]$`)

func TestUpload(t *testing.T) {
	s := newSim(t)
	got := s.upload("play-a1/customers.csv", "1000")

	r := got.Record
	if !got.Delivered || r.EventName != "PutObject" || r.EventSource != "s3.amazonaws.com" ||
		r.UserIdentity.ARN != "arn:aws:iam::111122223333:user/xena" ||
		r.RequestParameters != (requestParameters{BucketName: "prod-data", Key: "play-a1/customers.csv"}) {
		t.Errorf("unexpected step: %+v", got)
	}
	if logs := s.logs(); len(logs) != 1 || logs[0].EventID != r.EventID || *logs[0].ResponseElements != *r.ResponseElements {
		t.Errorf("logs = %+v, want the returned record", logs)
	}

	values := s.values("prod-data", "play-a1/customers.csv", "1000")
	distinct := map[string]bool{}
	for _, v := range values {
		distinct[v] = true
		if !panPattern.MatchString(v) {
			t.Fatalf("%q is not a valid PAN", v)
		}
	}
	if len(values) != 1000 || len(distinct) != 1000 {
		t.Errorf("got %d values, %d distinct, want 1000", len(values), len(distinct))
	}
	if start := "id,pan\n1," + values[0] + "\n2," + values[1] + "\n"; !strings.HasPrefix(string(s.content(got)), start) {
		t.Errorf("unexpected file layout")
	}
}

func TestEmptyUpload(t *testing.T) {
	s := newSim(t)
	if got := string(s.content(s.upload("play-a1/empty.txt", "0"))); got != "id,pan\n" {
		t.Errorf("content = %q", got)
	}
	if got := s.values("prod-data", "play-a1/empty.txt", "5"); len(got) != 0 {
		t.Errorf("values = %v, want none", got)
	}
}

func TestSampleUpload(t *testing.T) {
	s := newSim(t)
	for sample, start := range map[string]string{"policy.docx": "PK", "policy-edited.pdf": "%PDF-"} {
		got := s.post("/sim/uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/`+sample+`","sample":"`+sample+`"}`)
		if content := string(s.content(got)); !strings.HasPrefix(content, start) || len(content) < 10_000 {
			t.Errorf("%s: unexpected content of %d bytes", sample, len(content))
		}
	}
}

func TestCopy(t *testing.T) {
	s := newSim(t)
	s.upload("play-a1/a.csv", "5")
	newest := s.upload("play-a1/a.csv", "6")
	got := s.post("/sim/copies", `{"person":"yash","source":{"bucket":"prod-data","key":"play-a1/a.csv"},"target":{"bucket":"team-data","key":"play-a1/b.csv"}}`)
	if !bytes.Equal(s.content(got), s.content(newest)) {
		t.Error("the copy differs from the newest version")
	}
	if r := got.Record; r.EventName != "CopyObject" || r.RequestParameters != (requestParameters{"team-data", "play-a1/b.csv", "prod-data/play-a1/a.csv"}) {
		t.Errorf("unexpected record: %+v", r)
	}
}

func TestReadWritesOnlyALog(t *testing.T) {
	s := newSim(t)
	s.upload("play-a1/a.csv", "5")
	got := s.post("/sim/reads", `{"person":"yash","source":{"bucket":"prod-data","key":"play-a1/a.csv"}}`)
	if r := got.Record; !got.Delivered || r.EventName != "GetObject" || r.ResponseElements != nil {
		t.Errorf("unexpected step: %+v", got)
	}
	if n := len(s.logs()); n != 2 {
		t.Errorf("%d logs, want 2", n)
	}
	files, err := filepath.Glob(filepath.Join(s.objects, "*", "*", "*", "*"))
	if err != nil || len(files) != 1 {
		t.Errorf("files = %v (%v), want only the upload", files, err)
	}
}

func TestHeldReadIsDeliveredOnRelease(t *testing.T) {
	s := newSim(t)
	s.upload("play-a1/a.csv", "5")
	const read = `{"person":"yash","hold":true,"source":{"bucket":"prod-data","key":"play-a1/a.csv"}}`
	held := s.post("/sim/reads", read)
	after := s.upload("play-a1/b.csv", "5")
	if n := len(s.logs()); held.Delivered || n != 2 {
		t.Fatalf("delivered = %v with %d logs, want a log held back", held.Delivered, n)
	}

	release := "/sim/held/" + held.EventID + "/release"
	got := s.post(release, "")
	if !got.Delivered || got.Record != held.Record {
		t.Errorf("released %+v, want the held record %+v", got, held)
	}
	// The log arrives last, although the read happened before the second upload.
	logs := s.logs()
	if last := logs[len(logs)-1]; len(logs) != 3 || last.EventID != held.Record.EventID || last.EventTime >= after.Record.EventTime {
		t.Errorf("unexpected logs after release: %+v", logs)
	}
	s.fails(404, "POST", release, "application/json", "") // already released

	forgotten := s.post("/sim/reads", read)
	s.restart()
	s.fails(404, "POST", "/sim/held/"+forgotten.EventID+"/release", "application/json", "")
}

func TestFailedReleaseCanBeRetried(t *testing.T) {
	s := newSim(t)
	s.upload("play-a1/a.csv", "5")
	held := s.post("/sim/reads", `{"person":"yash","hold":true,"source":{"bucket":"prod-data","key":"play-a1/a.csv"}}`)
	release := "/sim/held/" + held.EventID + "/release"
	if err := os.Rename(s.inbox, s.inbox+"-gone"); err != nil {
		t.Fatal(err)
	}
	s.fails(500, "POST", release, "application/json", "")
	if err := os.Rename(s.inbox+"-gone", s.inbox); err != nil {
		t.Fatal(err)
	}
	s.post(release, "")
}

func TestEdit(t *testing.T) {
	s := newSim(t)
	original := s.upload("play-a1/a.csv", "20")
	edit := func(keep, add string) step {
		return s.post("/sim/edits", `{"person":"yash","source":{"bucket":"prod-data","key":"play-a1/a.csv"},"target":{"bucket":"team-data","key":"play-a1/b.csv"},"keep":`+keep+`,"add":`+add+`}`)
	}

	same := edit("20", "0")
	if !bytes.Equal(s.content(same), s.content(original)) {
		t.Error("keeping everything must give a byte-identical file")
	}
	if r := same.Record; r.EventName != "PutObject" || r.RequestParameters.CopySource != "" || len(s.logs()) != 2 {
		t.Errorf("an edit must be logged as one upload, got %+v", r)
	}

	edit("12", "3")
	before := s.values("prod-data", "play-a1/a.csv", "1000")
	after := s.values("team-data", "play-a1/b.csv", "1000")
	if len(after) != 15 || !slices.Equal(after[:12], before[:12]) {
		t.Errorf("got %d values, want the first 12 and 3 new ones", len(after))
	}
	for _, v := range after[12:] {
		if slices.Contains(before[:12], v) {
			t.Error("a new value is not new")
		}
	}
	if first := s.values("team-data", "play-a1/b.csv", "2"); !slices.Equal(first, before[:2]) {
		t.Error("values must return the first ones")
	}
}

func TestNewestVersionIsFoundAfterRestart(t *testing.T) {
	s := newSim(t)
	for _, count := range []string{"3", "9", "4"} {
		s.upload("play-a1/a.csv", count)
	}
	s.restart()
	if got := s.values("prod-data", "play-a1/a.csv", "1000"); len(got) != 4 {
		t.Errorf("%d values, want the 4 of the newest version", len(got))
	}
}

func TestTimesAndFilenamesAreInOrder(t *testing.T) {
	s := newSim(t)
	var wg sync.WaitGroup
	for range 50 { // at the same time, so that many share a millisecond
		wg.Go(func() {
			s.request("POST", "/sim/uploads", "application/json", `{"person":"xena","bucket":"prod-data","key":"play-a1/a.csv","count":1}`)
		})
	}
	wg.Wait()
	logs := s.logs()
	if len(logs) != 50 {
		t.Fatalf("%d logs, want 50", len(logs))
	}
	var last time.Time
	for _, r := range logs {
		at, err := time.Parse(time.RFC3339, r.EventTime)
		if err != nil || !strings.HasSuffix(r.EventTime, "Z") || at.Sub(last) < time.Millisecond {
			t.Fatalf("event time %s after %s (%v)", r.EventTime, last, err)
		}
		last = at
	}
	if d := time.Since(last).Abs(); d > time.Minute {
		t.Errorf("event times are %s away from the real time", d)
	}
}

func TestClockGoingBack(t *testing.T) {
	s := newStore("", "")
	future := time.Now().UTC().Add(time.Hour).Truncate(time.Millisecond)
	s.last = future
	if got := s.now(); !got.Equal(future.Add(time.Millisecond)) {
		t.Errorf("now = %s, want 1 ms after %s", got, future)
	}
}

func TestBadBodies(t *testing.T) {
	s := newSim(t)
	s.upload("play-a1/a.csv", "5")
	const (
		file   = `{"bucket":"prod-data","key":"play-a1/a.csv"}`
		absent = `{"bucket":"team-data","key":"play-a1/a.csv"}`
	)
	tests := []struct {
		name   string
		status int
		path   string
		body   string
	}{
		{"not JSON", 400, "uploads", `count=1`},
		{"no body", 400, "uploads", ``},
		{"null", 400, "uploads", `null`},
		{"two values", 400, "reads", `{"person":"xena","source":` + file + `}{}`},
		{"unknown field", 400, "reads", `{"person":"xena","source":` + file + `,"held":true}`},
		{"unknown nested field", 400, "reads", `{"person":"xena","source":{"bucket":"prod-data","key":"play-a1/a.csv","version":"v1"}}`},
		{"too large", 400, "reads", `{"person":"xena","source":` + file + strings.Repeat(" ", maxBody) + `}`},
		{"unknown person", 400, "reads", `{"person":"zoe","source":` + file + `}`},
		{"missing person", 400, "reads", `{"source":` + file + `}`},
		{"unknown bucket", 400, "reads", `{"person":"xena","source":{"bucket":"..","key":"play-a1/a.csv"}}`},
		{"missing count", 400, "uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/n.csv"}`},
		{"count and sample", 400, "uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/n.csv","count":1,"sample":"policy.docx"}`},
		{"unknown sample", 400, "uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/n.csv","sample":"other.docx"}`},
		{"sample outside its folder", 400, "uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/n.csv","sample":"../server.go"}`},
		{"negative count", 400, "uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/n.csv","count":-1}`},
		{"count too large", 400, "uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/n.csv","count":1001}`},
		{"fractional count", 400, "uploads", `{"person":"xena","bucket":"prod-data","key":"play-a1/n.csv","count":1.5}`},
		{"copy without target", 400, "copies", `{"person":"xena","source":` + file + `}`},
		{"copy of an absent file", 404, "copies", `{"person":"xena","source":` + absent + `,"target":` + file + `}`},
		{"read of an absent file", 404, "reads", `{"person":"xena","source":` + absent + `}`},
		{"edit of an absent file", 404, "edits", `{"person":"xena","source":` + absent + `,"target":` + file + `,"keep":0,"add":0}`},
		{"keep more than there is", 400, "edits", `{"person":"xena","source":` + file + `,"target":` + absent + `,"keep":6,"add":0}`},
		{"edit without keep", 400, "edits", `{"person":"xena","source":` + file + `,"target":` + absent + `,"add":0}`},
		{"edit without add", 400, "edits", `{"person":"xena","source":` + file + `,"target":` + absent + `,"keep":0}`},
		{"release of an unknown event", 404, "held/s3:nope/release", ``},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			(&sim{T: t, handler: s.handler}).fails(tt.status, "POST", "/sim/"+tt.path, "application/json", tt.body)
		})
	}
	if n := len(s.logs()); n != 1 {
		t.Errorf("%d logs, want only the first upload: a refused request must not write anything", n)
	}
}

func TestKeysCannotLeaveTheirFolder(t *testing.T) {
	s := newSim(t)
	for _, key := range []string{
		"", "a.csv", "../../etc/a.csv", "play-a1/../a.csv", "play-a1/../../a.csv", "play-../a.csv", "/play-a1/a.csv",
		"play-a1/..csv", "play-a1/.a.csv", `play-a1/..\a.csv`, "play-a1/b/a.csv", "play-a1//a.csv", "play-a1/a.csv/", "play-a1/a.csv\n",
		"play-a1/a.csv\x00", "play-a1/a.json", "play-a1/a b.csv", "play-A1/a.csv", "play-/a.csv", "play-abcdefghijklm/a.csv",
		"other/a.csv", "play-a1/" + strings.Repeat("a", 62) + ".csv",
	} {
		quoted, err := json.Marshal(key)
		if err != nil {
			t.Fatal(err)
		}
		good, bad := `{"bucket":"prod-data","key":"play-a1/a.csv"}`, `{"bucket":"prod-data","key":`+string(quoted)+`}`
		s.fails(400, "POST", "/sim/uploads", "application/json", `{"person":"xena","bucket":"prod-data","key":`+string(quoted)+`,"count":1}`)
		s.fails(400, "POST", "/sim/copies", "application/json", `{"person":"xena","source":`+bad+`,"target":`+good+`}`)
		s.fails(400, "POST", "/sim/copies", "application/json", `{"person":"xena","source":`+good+`,"target":`+bad+`}`)
		s.fails(400, "POST", "/sim/reads", "application/json", `{"person":"xena","source":`+bad+`}`)
		s.fails(400, "POST", "/sim/edits", "application/json", `{"person":"xena","source":`+good+`,"target":`+bad+`,"keep":0,"add":0}`)
		s.fails(400, "GET", "/sim/values?"+url.Values{"bucket": {"prod-data"}, "key": {key}, "count": {"1"}}.Encode(), "", "")
	}
	if entries, err := os.ReadDir(s.objects); err != nil || len(entries) != 0 {
		t.Errorf("files were written: %v (%v)", entries, err)
	}
	s.upload("play-abcdefghijkl/"+strings.Repeat("a", 61)+".txt", "1") // the longest allowed key
}

func TestValuesErrors(t *testing.T) {
	s := newSim(t)
	s.upload("play-a1/a.csv", "5")
	const file = "/sim/values?bucket=prod-data&key=play-a1/a.csv"
	for _, path := range []string{file, file + "&count=0", file + "&count=1001", file + "&count=x", "/sim/values?bucket=nope&key=play-a1/a.csv&count=1"} {
		s.fails(400, "GET", path, "", "")
	}
	s.fails(404, "GET", "/sim/values?bucket=prod-data&key=play-a1/b.csv&count=1", "", "")
}

func TestOtherWebsitesCannotPost(t *testing.T) {
	s := newSim(t)
	const body = `{"person":"xena","bucket":"prod-data","key":"play-a1/a.csv","count":1}`
	for _, path := range []string{"uploads", "copies", "reads", "edits", "held/s3:x/release"} {
		for _, contentType := range []string{"", "text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=x"} {
			s.fails(415, "POST", "/sim/"+path, contentType, body)
		}
	}
	w := s.request("POST", "/sim/uploads", "application/json; charset=utf-8", body)
	if w.Code != 200 || w.Header().Get("Access-Control-Allow-Origin") != "" {
		t.Errorf("got %d with headers %v", w.Code, w.Header())
	}
}

func TestRunServesAndStopsCleanly(t *testing.T) {
	s := newSim(t)
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, stop := context.WithCancel(t.Context())
	done := make(chan error, 1)
	go func() { done <- run(ctx, ln, s.handler) }()
	resp, err := http.Get("http://" + ln.Addr().String() + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if body, _ := io.ReadAll(resp.Body); resp.StatusCode != 200 || string(body) != "ok" {
		t.Errorf("healthz = %d %s", resp.StatusCode, body)
	}
	stop()
	select {
	case err := <-done:
		if err != nil {
			t.Errorf("run returned %v", err)
		}
	case <-time.After(5 * time.Second):
		t.Error("run did not stop")
	}
}
