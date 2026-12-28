// Command fake-ai stands in for an AI provider: it returns a fixed reply and
// remembers what it was sent, so tests can prove what left the gateway.
package main

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"sync"
	"syscall"
	"time"
)

const (
	maxKept     = 200
	maxBody     = 2 << 20
	stopTimeout = 5 * time.Second
	reply       = `{"id":"chatcmpl-fake","object":"chat.completion","created":1700000000,"model":"fake-model",` +
		`"choices":[{"index":0,"message":{"role":"assistant","content":"This is a fixed reply from fake-ai."},"finish_reason":"stop"}],` +
		`"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}`
)

type server struct {
	mu     sync.Mutex
	count  int
	bodies []string
}

func newHandler() http.Handler {
	s := &server{bodies: []string{}}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "ok") })
	mux.HandleFunc("POST /v1/chat/completions", s.chat)
	mux.HandleFunc("GET /requests", s.requests)
	return mux
}

func (s *server) chat(w http.ResponseWriter, r *http.Request) {
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxBody))
	if err != nil {
		http.Error(w, "cannot read body", http.StatusBadRequest)
		return
	}
	s.mu.Lock()
	s.count++
	s.bodies = append(s.bodies, string(body))
	if len(s.bodies) > maxKept {
		s.bodies = s.bodies[1:]
	}
	s.mu.Unlock()

	w.Header().Set("Content-Type", "application/json")
	io.WriteString(w, reply)
}

// requests reports every request in count, but only the latest bodies.
func (s *server) requests(w http.ResponseWriter, _ *http.Request) {
	s.mu.Lock()
	defer s.mu.Unlock()
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(map[string]any{"count": s.count, "bodies": s.bodies})
}

// run serves until ctx is cancelled, then lets open requests finish.
func run(ctx context.Context, ln net.Listener) error {
	srv := &http.Server{Handler: newHandler(), ReadTimeout: 15 * time.Second, WriteTimeout: 15 * time.Second}
	served := make(chan error, 1)
	go func() { served <- srv.Serve(ln) }()
	select {
	case err := <-served:
		return err
	case <-ctx.Done():
	}
	stopCtx, cancel := context.WithTimeout(context.Background(), stopTimeout)
	defer cancel()
	return srv.Shutdown(stopCtx)
}

func main() {
	slog.SetDefault(slog.New(slog.NewJSONHandler(os.Stdout, nil)))
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	addr := os.Getenv("LISTEN_ADDR")
	if addr == "" {
		addr = ":8082"
	}
	ln, err := net.Listen("tcp", addr)
	if err == nil {
		slog.Info("fake-ai listening", "addr", ln.Addr().String())
		err = run(ctx, ln)
	}
	if err != nil {
		slog.Error("fake-ai stopped", "error", err)
		os.Exit(1)
	}
}
