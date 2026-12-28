// Command s3-connector turns CloudTrail S3 records into activity.v1 events.
package main

import (
	"context"
	"fmt"
	"log/slog"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"
)

type config struct {
	brokers        []string
	topic          string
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
		inboxDir:       env("INBOX_DIR", "../runtime/inbox"),
		pollInterval:   interval,
		publishTimeout: 10 * time.Second,
		ignored:        ignored,
	}, nil
}

// run connects the parts and works until ctx is cancelled.
func run(ctx context.Context, cfg config, log *slog.Logger) error {
	kafka, err := newKafkaClient(cfg)
	if err != nil {
		return err
	}
	defer kafka.Close()

	c := &connector{
		source:         newFolderSource(cfg.inboxDir, log),
		mapper:         mapper{ignored: cfg.ignored, log: log},
		kafka:          kafka,
		publishTimeout: cfg.publishTimeout,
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

	cfg, err := loadConfig(os.Getenv)
	if err == nil {
		err = run(ctx, cfg, log)
	}
	if err != nil {
		log.Error("s3-connector failed", "error", err)
		os.Exit(1)
	}
}
