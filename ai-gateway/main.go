// Command ai-gateway checks AI prompts against policy, records them in Kafka,
// and only then forwards them to the provider.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
)

type config struct {
	listenAddr      string
	metricsAddr     string
	brokers         []string
	topic           string
	configDir       string
	fingerprintKey  []byte
	upstreamURL     string
	upstreamKey     string
	publishTimeout  time.Duration
	upstreamTimeout time.Duration
}

func loadConfig(getenv func(string) string) (config, error) {
	env := func(name, fallback string) string {
		if v := getenv(name); v != "" {
			return v
		}
		return fallback
	}
	cfg := config{
		listenAddr:      env("LISTEN_ADDR", ":8081"),
		metricsAddr:     env("METRICS_ADDR", ":9100"),
		brokers:         strings.Split(env("KAFKA_BROKERS", "localhost:9092"), ","),
		topic:           env("KAFKA_TOPIC", "activity.v1"),
		configDir:       env("CONFIG_DIR", "../config"),
		fingerprintKey:  []byte(getenv("FINGERPRINT_KEY")),
		upstreamURL:     strings.TrimSuffix(env("UPSTREAM_BASE_URL", "http://localhost:8082"), "/"),
		upstreamKey:     getenv("UPSTREAM_API_KEY"),
		publishTimeout:  5 * time.Second,
		upstreamTimeout: 60 * time.Second,
	}
	if len(cfg.fingerprintKey) == 0 {
		return config{}, errors.New("FINGERPRINT_KEY is required")
	}
	if u, err := url.Parse(cfg.upstreamURL); err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
		return config{}, errors.New("UPSTREAM_BASE_URL must be an http or https URL")
	}
	return cfg, nil
}

// run connects the parts and serves until ctx is cancelled.
func run(ctx context.Context, cfg config, ln, metricsLn net.Listener, log *slog.Logger) error {
	policies, err := loadPolicies(filepath.Join(cfg.configDir, "policies.yaml"))
	if err != nil {
		return err
	}
	keys, err := loadKeys(filepath.Join(cfg.configDir, "gateway-keys.yaml"))
	if err != nil {
		return err
	}
	kafka, err := newKafkaClient(cfg)
	if err != nil {
		return fmt.Errorf("kafka client: %w", err)
	}
	defer kafka.Close()

	m := newMetrics()
	go m.serve(ctx, metricsLn, log)
	g := &gateway{cfg: cfg, keys: keys, policies: policies, kafka: kafka, upstream: newUpstreamClient(cfg.upstreamTimeout), metrics: m, log: log}
	srv := &http.Server{
		Handler:           g.handler(),
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		// Must outlast reading, publishing and the upstream call.
		WriteTimeout: 20*time.Second + cfg.publishTimeout + cfg.upstreamTimeout,
		IdleTimeout:  60 * time.Second,
		ErrorLog:     slog.NewLogLogger(log.Handler(), slog.LevelError),
	}
	served := make(chan error, 1)
	go func() { served <- srv.Serve(ln) }()
	log.Info("ai-gateway started", "addr", ln.Addr().String(), "prompt_policies", len(policies))
	select {
	case err := <-served:
		return err
	case <-ctx.Done():
	}

	// Docker kills a container 10 seconds after SIGTERM.
	stopCtx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	err = srv.Shutdown(stopCtx)
	log.Info("ai-gateway stopped")
	return err
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if err := start(ctx, log); err != nil {
		log.Error("ai-gateway failed", "error", err)
		os.Exit(1)
	}
}

func start(ctx context.Context, log *slog.Logger) error {
	cfg, err := loadConfig(os.Getenv)
	if err != nil {
		return err
	}
	ln, err := net.Listen("tcp", cfg.listenAddr)
	if err != nil {
		return err
	}
	defer ln.Close()
	metricsLn, err := net.Listen("tcp", cfg.metricsAddr)
	if err != nil {
		return err
	}
	defer metricsLn.Close()
	return run(ctx, cfg, ln, metricsLn, log)
}
