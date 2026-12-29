package main

import (
	"context"
	"encoding/json/v2"
	"fmt"
	"log/slog"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"
)

type connector struct {
	source         RecordSource
	mapper         mapper
	kafka          *kgo.Client
	publishTimeout time.Duration
	metrics        *metrics
	log            *slog.Logger
}

func newKafkaClient(cfg config) (*kgo.Client, error) {
	return kgo.NewClient(
		kgo.SeedBrokers(cfg.brokers...),
		kgo.DefaultProduceTopic(cfg.topic),
		kgo.RequiredAcks(kgo.AllISRAcks()),
		// Lets the publish timeout apply to a request already sent. The cost is
		// a possible duplicate, which the processor ignores by event ID.
		kgo.AllowIdempotentProduceCancellation(),
	)
}

// run polls the source until ctx is cancelled.
func (c *connector) run(ctx context.Context, interval time.Duration) {
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		if err := c.drain(ctx); err != nil && ctx.Err() == nil {
			c.metrics.pollFailures.Inc()
			c.log.Error("poll failed, will retry", "error", err)
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// drain publishes every waiting batch, stopping at the first failure so that
// the order is kept.
func (c *connector) drain(ctx context.Context) error {
	for ctx.Err() == nil {
		b, err := c.source.Next(ctx)
		if err != nil || b == nil {
			return err
		}
		published, err := c.publish(ctx, b)
		if err != nil {
			return fmt.Errorf("publish %s: %w", b.Name, err)
		}
		if err := c.source.Ack(ctx, b); err != nil {
			return fmt.Errorf("acknowledge %s: %w", b.Name, err)
		}
		c.log.Info("file processed", "file", b.Name, "records", len(b.Records), "published", published)
	}
	return nil
}

// publish sends the batch's events and waits until Kafka has confirmed all of them.
func (c *connector) publish(ctx context.Context, b *batch) (int, error) {
	var messages []*kgo.Record
	skipped := 0
	for i, raw := range b.Records {
		e, err := c.mapper.toEvent(raw)
		if err != nil {
			skipped++
			c.log.Warn("record skipped", "file", b.Name, "index", i, "reason", err)
			continue
		}
		if e == nil {
			continue
		}
		value, err := json.Marshal(e)
		if err != nil {
			return 0, err
		}
		messages = append(messages, &kgo.Record{Key: []byte(e.kafkaKey()), Value: value})
	}
	ctx, cancel := context.WithTimeout(ctx, c.publishTimeout)
	defer cancel()
	if err := c.kafka.ProduceSync(ctx, messages...).FirstErr(); err != nil {
		return 0, err
	}
	// Counted only now, because a batch that fails is published again as a whole.
	c.metrics.records.WithLabelValues("published").Add(float64(len(messages)))
	c.metrics.records.WithLabelValues("skipped").Add(float64(skipped))
	c.metrics.records.WithLabelValues("ignored").Add(float64(len(b.Records) - len(messages) - skipped))
	c.metrics.files.WithLabelValues("published").Inc()
	return len(messages), nil
}
