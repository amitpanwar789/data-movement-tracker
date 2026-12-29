// Command simulator is for demos only. It plays the part of AWS: it writes
// generated files and CloudTrail-format logs into the folders that the real
// components read, whenever the browser's Playground asks for it.
package main

import (
	"context"
	"log/slog"
	"net"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
)

const stopTimeout = 5 * time.Second

func env(name, fallback string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return fallback
}

// openStore creates the folders if needed. It gives up root in between, so
// that everything after OBJECTS_DIR itself belongs to that folder's owner.
func openStore(inbox, objects string) (*store, error) {
	if err := os.MkdirAll(objects, 0o755); err != nil {
		return nil, err
	}
	if err := dropRoot(objects); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(inbox, 0o755); err != nil {
		return nil, err
	}
	return newStore(inbox, objects), nil
}

// run serves until ctx is cancelled, then lets open requests finish.
func run(ctx context.Context, ln net.Listener, h http.Handler) error {
	srv := &http.Server{Handler: h, ReadTimeout: 15 * time.Second, WriteTimeout: 15 * time.Second}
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

	s, err := openStore(env("INBOX_DIR", "../runtime/inbox"), env("OBJECTS_DIR", "../runtime/objects"))
	var ln net.Listener
	if err == nil {
		ln, err = net.Listen("tcp", env("LISTEN_ADDR", ":8083"))
	}
	if err == nil {
		slog.Info("simulator listening", "addr", ln.Addr().String(), "uid", os.Getuid())
		err = run(ctx, ln, newHandler(s))
	}
	if err != nil {
		slog.Error("simulator stopped", "error", err)
		os.Exit(1)
	}
}
