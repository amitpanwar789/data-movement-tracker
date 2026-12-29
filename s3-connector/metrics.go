package main

import (
	"context"
	"io"
	"log/slog"
	"net"
	"net/http"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

// metrics are the numbers that Prometheus collects.
type metrics struct {
	registry     *prometheus.Registry
	records      *prometheus.CounterVec
	files        *prometheus.CounterVec
	pollFailures prometheus.Counter
	filesWaiting prometheus.Gauge
}

func newMetrics() *metrics {
	m := &metrics{
		registry: prometheus.NewRegistry(),
		records: prometheus.NewCounterVec(prometheus.CounterOpts{
			Name: "connector_records_total", Help: "CloudTrail records by result: published, ignored (not relevant) or skipped (unusable).",
		}, []string{"result"}),
		files: prometheus.NewCounterVec(prometheus.CounterOpts{
			Name: "connector_files_total", Help: "Log files by result: published or malformed.",
		}, []string{"result"}),
		pollFailures: prometheus.NewCounter(prometheus.CounterOpts{
			Name: "connector_poll_failures_total", Help: "Attempts that failed, for example because Kafka was down. They are repeated.",
		}),
		filesWaiting: prometheus.NewGauge(prometheus.GaugeOpts{
			Name: "connector_files_waiting", Help: "Log files that are not published yet.",
		}),
	}
	// Prometheus sees an increase only if it knew the number before, so every counter starts at 0.
	for _, result := range []string{"published", "ignored", "skipped"} {
		m.records.WithLabelValues(result)
	}
	for _, result := range []string{"published", "malformed"} {
		m.files.WithLabelValues(result)
	}
	m.registry.MustRegister(m.records, m.files, m.pollFailures, m.filesWaiting,
		collectors.NewGoCollector(), collectors.NewProcessCollector(collectors.ProcessCollectorOpts{}))
	return m
}

// serve answers GET /metrics and GET /healthz until ctx is cancelled.
func (m *metrics) serve(ctx context.Context, ln net.Listener, log *slog.Logger) {
	mux := http.NewServeMux()
	mux.Handle("GET /metrics", promhttp.HandlerFor(m.registry, promhttp.HandlerOpts{}))
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "ok") })
	srv := &http.Server{Handler: mux, ReadTimeout: 5 * time.Second, WriteTimeout: 10 * time.Second}
	context.AfterFunc(ctx, func() { srv.Close() })
	if err := srv.Serve(ln); err != nil && ctx.Err() == nil {
		log.Error("metrics are not available", "error", err)
	}
}
