package main

import (
	"encoding/json/v2"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLoadS3WritesWhatTheConnectorReads(t *testing.T) {
	inbox, objects := t.TempDir(), t.TempDir()
	open := func() (*store, error) { return newStore(inbox, objects), nil }
	var out strings.Builder
	args := []string{"s3", "-rate", "95", "-seconds", "1", "-pans", "3", "-hot-file", "30", "-hot-person", "50"}
	if err := loadCommand(t.Context(), args, open, &out); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out.String(), "done: 95 events") {
		t.Errorf("output %q", out.String())
	}

	files, _ := filepath.Glob(filepath.Join(inbox, "*.json"))
	count, hot, busy := map[string]int{}, 0, 0
	for _, name := range files {
		data, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		var log map[string][]record
		if err := json.Unmarshal(data, &log); err != nil {
			t.Fatal(err)
		}
		for _, rec := range log["Records"] {
			count[rec.EventName]++
			o := object{rec.RequestParameters.BucketName, rec.RequestParameters.Key}
			if strings.HasSuffix(o.Key, "/hot.csv") {
				hot++
			}
			if rec.UserIdentity.UserName == "load-busy" {
				busy++
			}
			if rec.EventName == "GetObject" {
				continue
			}
			content, err := os.ReadFile(filepath.Join(objects, o.Bucket, o.Key, rec.ResponseElements.VersionID))
			if err != nil || len(fromCSV(content)) != 3 {
				t.Errorf("content of %v: %q, %v", o, content, err)
			}
		}
	}
	if count["PutObject"] < 38 || count["CopyObject"] < 8 || count["GetObject"] < 40 || hot < 10 || busy < 25 {
		t.Errorf("events %v, %d for the hot file, %d by the busy person", count, hot, busy)
	}
}

func TestLoadPromptsReportsTheAnswers(t *testing.T) {
	gateway := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		if r.Header.Get("Authorization") != "Bearer demo-key-yash" || strings.Count(string(body), ", ") != 4 {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		w.WriteHeader(http.StatusForbidden)
	}))
	defer gateway.Close()
	var out strings.Builder
	args := []string{"prompts", "-rate", "50", "-seconds", "1", "-pans", "5", "-parallel", "4", "-gateway", gateway.URL}
	if err := loadCommand(t.Context(), args, nil, &out); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out.String(), "done: 50 prompts") || !strings.Contains(out.String(), "status 403   50") {
		t.Errorf("output %q", out.String())
	}
}

func TestLoadRefusesWrongUse(t *testing.T) {
	for _, args := range [][]string{nil, {"x"}, {"s3", "-rate", "0"}, {"s3", "-hot-file", "101"}, {"s3", "-unknown"}} {
		if err := loadCommand(t.Context(), args, nil, io.Discard); err == nil {
			t.Errorf("no error for %v", args)
		}
	}
}
