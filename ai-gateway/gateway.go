package main

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"strings"
	"time"
	"uuid"

	"github.com/twmb/franz-go/pkg/kgo"
)

const (
	maxRequestBody  = 1 << 20
	maxResponseBody = 10 << 20
	maxRedactedText = 2000
)

type gateway struct {
	cfg      config
	keys     []gatewayKey
	policies []policy
	kafka    *kgo.Client
	upstream *http.Client
	metrics  *metrics
	log      *slog.Logger
}

func newKafkaClient(cfg config) (*kgo.Client, error) {
	return kgo.NewClient(
		kgo.SeedBrokers(cfg.brokers...),
		kgo.DefaultProduceTopic(cfg.topic),
		kgo.RequiredAcks(kgo.AllISRAcks()),
		// Lets the publish timeout apply to a request already sent. The event may
		// then still be stored although the caller got a 503 and nothing was forwarded.
		kgo.AllowIdempotentProduceCancellation(),
	)
}

func newUpstreamClient(timeout time.Duration) *http.Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	// By default only 2 connections stay open, so under load nearly every prompt opens a new one, until
	// the machine has no free ports left.
	transport.MaxIdleConnsPerHost = 500
	transport.MaxIdleConns = 500
	return &http.Client{
		Timeout:   timeout,
		Transport: transport,
		// Following a redirect could send the prompt to an unexpected host.
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
}

func (g *gateway) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "ok") })
	mux.HandleFunc("POST /v1/chat/completions", func(w http.ResponseWriter, r *http.Request) {
		g.metrics.inFlight.Inc()
		defer g.metrics.inFlight.Dec()
		g.metrics.requests.WithLabelValues(g.chat(w, r)).Inc()
	})
	return mux
}

// chat handles one request and returns its outcome, for the metrics.
func (g *gateway) chat(w http.ResponseWriter, r *http.Request) string {
	scheme, secret, _ := strings.Cut(r.Header.Get("Authorization"), " ")
	user := findKey(g.keys, secret)
	if user == "" || !strings.EqualFold(scheme, "Bearer") {
		writeError(w, http.StatusUnauthorized, apiError{Type: "authentication_error", Message: "unknown gateway key"})
		return unauthorized
	}

	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxRequestBody))
	if _, tooLarge := errors.AsType[*http.MaxBytesError](err); tooLarge {
		writeError(w, http.StatusRequestEntityTooLarge, apiError{Type: "invalid_request_error", Message: "the request body is larger than 1 MB"})
		return invalid
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, apiError{Type: "invalid_request_error", Message: "the request body could not be read"})
		return invalid
	}
	req, err := parseChatRequest(body)
	if err != nil {
		writeError(w, http.StatusBadRequest, apiError{Type: "invalid_request_error", Message: err.Error()})
		return invalid
	}

	found := detected{}
	texts := req.texts()
	redacted := make([]string, len(texts))
	for i, text := range texts {
		redacted[i] = found.scan(*text)
	}
	decision, policyID := decide(g.policies, found)

	e := event{
		SchemaVersion: 1,
		EventID:       "ai:" + uuid.New().String(),
		Source:        "ai_gateway",
		Action:        "PROMPT_SUBMITTED",
		OccurredAt:    time.Now().UTC(),
		Actor:         actor{RawID: "gwkey:" + user},
		Prompt: prompt{
			Model:        req.Model,
			RedactedText: truncate(strings.Join(redacted, "\n"), maxRedactedText),
			Decision:     decision,
			PolicyID:     policyID,
			Findings:     found.findings(g.cfg.fingerprintKey),
		},
	}
	log := g.log.With("event_id", e.EventID, "actor", e.Actor.RawID, "decision", decision)

	// The event is recorded even if the caller hangs up, so that a blocked
	// attempt cannot be hidden by closing the connection.
	if err := g.publish(context.WithoutCancel(r.Context()), e); err != nil {
		log.Error("event not published, prompt not forwarded", "error", err)
		writeError(w, http.StatusServiceUnavailable, apiError{Type: "service_unavailable", Message: "the request could not be recorded, so it was not sent"})
		return notRecorded
	}
	log.Info("prompt recorded")
	// Lets the caller find this prompt in the processor API.
	w.Header().Set("X-Event-Id", e.EventID)

	switch decision {
	case block:
		writeError(w, http.StatusForbidden, apiError{Type: "policy_violation", PolicyID: *policyID, Message: "the prompt was blocked because it contains sensitive data"})
		return blocked
	case redact:
		for i, text := range texts {
			*text = redacted[i]
		}
	}
	status, err := g.forward(r.Context(), w, req)
	if err != nil {
		log.Error("upstream request failed", "error", err)
		writeError(w, http.StatusBadGateway, apiError{Type: "upstream_error", Message: "the AI provider did not return a usable response"})
		if r.Context().Err() != nil {
			return abandoned
		}
		return providerFailed
	}
	if status >= 400 {
		return refused
	}
	return answered
}

func (g *gateway) publish(ctx context.Context, e event) error {
	value, err := json.Marshal(e)
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(ctx, g.cfg.publishTimeout)
	defer cancel()
	defer observe(g.metrics.record, time.Now())
	return g.kafka.ProduceSync(ctx, &kgo.Record{Key: []byte(e.Actor.RawID), Value: value}).FirstErr()
}

// forward sends the request to the provider, copies its response and returns its
// status. It writes nothing to w if it returns an error.
func (g *gateway) forward(ctx context.Context, w http.ResponseWriter, req *chatRequest) (int, error) {
	body, err := json.Marshal(req)
	if err != nil {
		return 0, err
	}
	out, err := http.NewRequestWithContext(ctx, http.MethodPost, g.cfg.upstreamURL+"/v1/chat/completions", bytes.NewReader(body))
	if err != nil {
		return 0, err
	}
	out.Header.Set("Content-Type", "application/json")
	if g.cfg.upstreamKey != "" {
		out.Header.Set("Authorization", "Bearer "+g.cfg.upstreamKey)
	}
	defer observe(g.metrics.provider, time.Now())
	resp, err := g.upstream.Do(out)
	if err != nil {
		return 0, err
	}
	defer resp.Body.Close()

	// Client errors such as 400 or 429 are useful to the caller. Redirects,
	// server errors and a refused provider key are our problem, not theirs.
	unauthorised := resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden
	if unauthorised || resp.StatusCode >= 500 || (resp.StatusCode >= 300 && resp.StatusCode < 400) {
		return 0, fmt.Errorf("provider returned status %d", resp.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBody+1))
	if err != nil {
		return 0, err
	}
	if len(data) > maxResponseBody {
		return 0, errors.New("provider response is too large")
	}
	w.Header().Set("Content-Type", resp.Header.Get("Content-Type"))
	w.WriteHeader(resp.StatusCode)
	w.Write(data)
	return resp.StatusCode, nil
}

type apiError struct {
	Type     string `json:"type"`
	PolicyID string `json:"policy_id,omitzero"`
	Message  string `json:"message"`
}

func writeError(w http.ResponseWriter, status int, e apiError) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.MarshalWrite(w, map[string]apiError{"error": e})
}

// truncate keeps the first limit characters (runes, not bytes).
func truncate(s string, limit int) string {
	count := 0
	for i := range s {
		if count == limit {
			return s[:i]
		}
		count++
	}
	return s
}
