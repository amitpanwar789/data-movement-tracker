package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"
)

func start(t *testing.T) (url string, stop context.CancelFunc, done <-chan error) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	result := make(chan error, 1)
	go func() { result <- run(ctx, ln) }()
	t.Cleanup(cancel)
	return "http://" + ln.Addr().String(), cancel, result
}

func do(t *testing.T, method, url, body string) (int, []byte) {
	t.Helper()
	req, err := http.NewRequest(method, url, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(resp.Body)
	if err != nil {
		t.Fatal(err)
	}
	return resp.StatusCode, data
}

type recorded struct {
	Count  int      `json:"count"`
	Bodies []string `json:"bodies"`
}

func getRequests(t *testing.T, url string) recorded {
	t.Helper()
	status, data := do(t, "GET", url+"/requests", "")
	var got recorded
	if err := json.Unmarshal(data, &got); err != nil || status != 200 {
		t.Fatalf("GET /requests = %d %s (%v)", status, data, err)
	}
	return got
}

func TestReplyAndRecording(t *testing.T) {
	url, _, _ := start(t)
	if status, _ := do(t, "GET", url+"/healthz", ""); status != 200 {
		t.Fatalf("healthz = %d", status)
	}
	if got := getRequests(t, url); got.Count != 0 || got.Bodies == nil {
		t.Fatalf("before any request: %+v, want count 0 and an empty array", got)
	}

	const sent = `{"model":"m",  "messages":[]}`
	status, data := do(t, "POST", url+"/v1/chat/completions", sent)
	var completion struct {
		Choices []struct {
			Message struct{ Role, Content string }
		}
	}
	if err := json.Unmarshal(data, &completion); err != nil || status != 200 {
		t.Fatalf("chat = %d %s (%v)", status, data, err)
	}
	if len(completion.Choices) != 1 || completion.Choices[0].Message.Role != "assistant" || completion.Choices[0].Message.Content == "" {
		t.Errorf("unexpected completion: %s", data)
	}
	if got := getRequests(t, url); got.Count != 1 || got.Bodies[0] != sent {
		t.Errorf("recorded %+v, want the raw body", got)
	}
}

func TestKeepsLast200Bodies(t *testing.T) {
	url, _, _ := start(t)
	for i := range maxKept + 5 {
		do(t, "POST", url+"/v1/chat/completions", fmt.Sprint(i))
	}
	got := getRequests(t, url)
	if got.Count != 205 || len(got.Bodies) != 200 || got.Bodies[0] != "5" || got.Bodies[199] != "204" {
		t.Errorf("count %d, kept %d, first %q", got.Count, len(got.Bodies), got.Bodies[0])
	}
}

func TestStopsCleanly(t *testing.T) {
	_, stop, done := start(t)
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
