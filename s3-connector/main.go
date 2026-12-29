// Command s3-connector turns CloudTrail S3 records into activity.v1 events.
package main

import (
	"context"
	"fmt"
	"log/slog"
	"net"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

type config struct {
	brokers        []string
	topic          string
	metricsAddr    string
	inboxDir       string
	pollInterval   time.Duration
	publishTimeout time.Duration
	ignored        map[string]bool
}

func loadConfig(getenv func(string) string) (config, error) {
	env := func(name, fallback string) string {
		if v := getenv(name); v != "" {
			return v
		}
		return fallback
	}
	interval, err := time.ParseDuration(env("POLL_INTERVAL", "500ms"))
	if err != nil || interval <= 0 {
		return config{}, fmt.Errorf("POLL_INTERVAL must be a positive duration such as 500ms")
	}
	ignored := map[string]bool{}
	for arn := range strings.SplitSeq(getenv("IGNORED_PRINCIPALS"), ",") {
		if arn = strings.TrimSpace(arn); arn != "" {
			ignored[arn] = true
		}
	}
	return config{
		brokers:        strings.Split(env("KAFKA_BROKERS", "localhost:9092"), ","),
		topic:          env("KAFKA_TOPIC", "activity.v1"),
		metricsAddr:    env("METRICS_ADDR", ":9100"),
		inboxDir:       env("INBOX_DIR", "../runtime/inbox"),
		pollInterval:   interval,
		publishTimeout: 10 * time.Second,
		ignored:        ignored,
	}, nil
}

// run connects the parts and works until ctx is cancelled.
func run(ctx context.Context, cfg config, metricsLn net.Listener, log *slog.Logger) error {
	kafka, err := newKafkaClient(cfg)
	if err != nil {
		return err
	}
	defer kafka.Close()

	m := newMetrics()
	go m.serve(ctx, metricsLn, log)
	c := &connector{
		source:         newFolderSource(cfg.inboxDir, m, log),
		mapper:         mapper{ignored: cfg.ignored, log: log},
		kafka:          kafka,
		publishTimeout: cfg.publishTimeout,
		metrics:        m,
		log:            log,
	}
	log.Info("s3-connector started", "inbox", cfg.inboxDir, "topic", cfg.topic)
	c.run(ctx, cfg.pollInterval)
	log.Info("s3-connector stopped")
	return nil
}

func main() {
	log := slog.New(slog.NewJSONHandler(os.Stdout, nil))
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if err := start(ctx, log); err != nil {
		log.Error("s3-connector failed", "error", err)
		os.Exit(1)
	}
}

func start(ctx context.Context, log *slog.Logger) error {
	cfg, err := loadConfig(os.Getenv)
	if err != nil {
		return err
	}
	metricsLn, err := net.Listen("tcp", cfg.metricsAddr)
	if err != nil {
		return err
	}
	return run(ctx, cfg, metricsLn, log)
}
