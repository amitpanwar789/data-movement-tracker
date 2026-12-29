package main

import (
	"context"
	"log/slog"
	"net"
	"net/http"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

// Every request ends with exactly one of these outcomes.
const (
	unauthorized   = "unauthorized"     // unknown gateway key
	invalid        = "invalid"          // not a request that we can check
	notRecorded    = "not_recorded"     // Kafka did not confirm the event, so the prompt was not sent
	blocked        = "blocked"          // by policy
	providerFailed = "provider_failed"  // sent, but without a usable answer
	refused        = "provider_refused" // for example unknown model, or quota used up
	abandoned      = "abandoned"        // the caller hung up while the provider was working
	answered       = "answered"
)

// metrics are the numbers that Prometheus collects.
type metrics struct {
	registry *prometheus.Registry
	requests *prometheus.CounterVec
	inFlight prometheus.Gauge
	record   prometheus.Histogram
	provider prometheus.Histogram
}

func newMetrics() *metrics {
	m := &metrics{
		registry: prometheus.NewRegistry(),
		requests: prometheus.NewCounterVec(prometheus.CounterOpts{
			Name: "gateway_requests_total", Help: "Finished requests by outcome.",
		}, []string{"outcome"}),
		inFlight: prometheus.NewGauge(prometheus.GaugeOpts{
			Name: "gateway_requests_in_flight", Help: "Requests being handled now.",
		}),
		record: prometheus.NewHistogram(prometheus.HistogramOpts{
			Name: "gateway_record_seconds", Help: "Time until Kafka confirmed the event.",
			Buckets: []float64{.001, .0025, .005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10},
		}),
		provider: prometheus.NewHistogram(prometheus.HistogramOpts{
			Name: "gateway_provider_seconds", Help: "Time until the AI provider answered or failed.",
			Buckets: []float64{.005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10, 30, 60},
		}),
	}
	// Prometheus sees an increase only if it knew the number before, so every counter starts at 0.
	for _, outcome := range []string{unauthorized, invalid, notRecorded, blocked, providerFailed, refused, abandoned, answered} {
		m.requests.WithLabelValues(outcome)
	}
	m.registry.MustRegister(m.requests, m.inFlight, m.record, m.provider,
		collectors.NewGoCollector(), collectors.NewProcessCollector(collectors.ProcessCollectorOpts{}))
	return m
}

// serve answers GET /metrics until ctx is cancelled. It has its own port, because callers of the
// gateway have no business reading it.
func (m *metrics) serve(ctx context.Context, ln net.Listener, log *slog.Logger) {
	mux := http.NewServeMux()
	mux.Handle("GET /metrics", promhttp.HandlerFor(m.registry, promhttp.HandlerOpts{}))
	srv := &http.Server{Handler: mux, ReadTimeout: 5 * time.Second, WriteTimeout: 10 * time.Second}
	context.AfterFunc(ctx, func() { srv.Close() })
	if err := srv.Serve(ln); err != nil && ctx.Err() == nil {
		log.Error("metrics are not available", "error", err)
	}
}

func observe(h prometheus.Histogram, start time.Time) { h.Observe(time.Since(start).Seconds()) }
