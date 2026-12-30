package com.datamovement.processor.monitoring;

import com.datamovement.processor.Failures;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.ToDoubleFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Work that waits in the database, for Prometheus. The numbers are read in the background, because the
 * metrics page must still answer when the database does not. Every instance reports the same numbers.
 */
@Component
@EnableScheduling
public class WorkGauges {

    private static final Logger log = LoggerFactory.getLogger(WorkGauges.class);

    private static final Duration TOO_OLD = Duration.ofSeconds(20);

    /** The age is 0 if nothing waits. */
    record Work(double databaseUp, double linkNotes, double oldestLinkNoteSeconds, double pendingScans,
                double oldestPendingScanSeconds, double failedScans) {

        /** An old number would look like a real one, so "unknown" is reported instead. */
        static final Work UNKNOWN = new Work(0, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
    }

    private final JdbcClient jdbc;
    private final Clock clock;
    private volatile Work work = Work.UNKNOWN;
    private volatile Instant readAt = Instant.EPOCH;

    @Autowired
    WorkGauges(JdbcClient jdbc, MeterRegistry registry) {
        this(jdbc, registry, Clock.systemUTC());
    }

    WorkGauges(JdbcClient jdbc, MeterRegistry registry, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
        gauge(registry, "tracker.database.up", "1 if the database answers", Work::databaseUp);
        gauge(registry, "tracker.link.notes.waiting", "Notes that the linking workers have not handled yet", Work::linkNotes);
        gauge(registry, "tracker.link.notes.oldest.seconds", "How long the oldest note has waited", Work::oldestLinkNoteSeconds);
        gauge(registry, "tracker.scans.waiting", "New files that the scan workers have not read yet", Work::pendingScans);
        gauge(registry, "tracker.scans.oldest.seconds", "How long the oldest new file has waited", Work::oldestPendingScanSeconds);
        gauge(registry, "tracker.failed.scans.waiting", "Files whose content could not be fetched yet, without deleted ones", Work::failedScans);
    }

    private void gauge(MeterRegistry registry, String name, String description, ToDoubleFunction<Work> value) {
        Gauge.builder(name, this, gauges -> value.applyAsDouble(gauges.current())).description(description).register(registry);
    }

    /** A database that hangs gives no error for minutes, so numbers that are too old count as unknown. */
    private Work current() {
        return Duration.between(readAt, clock.instant()).compareTo(TOO_OLD) > 0 ? Work.UNKNOWN : work;
    }

    @Scheduled(fixedDelay = 5000)
    public void read() {
        try {
            work = jdbc.sql("""
                    SELECT 1 AS database_up,
                           (SELECT count(*) FROM link_todo) AS link_notes,
                           (SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0) FROM link_todo) AS oldest_link_note_seconds,
                           pending_scans, oldest_pending_scan_seconds, failed_scans
                    FROM (SELECT count(*) FILTER (WHERE scan_status = 'PENDING') AS pending_scans,
                                 coalesce(extract(epoch FROM now() - min(received_at) FILTER (WHERE scan_status = 'PENDING')), 0)
                                     AS oldest_pending_scan_seconds,
                                 count(*) FILTER (WHERE scan_status = 'FAILED' AND deleted_at IS NULL) AS failed_scans
                          FROM artifacts JOIN events USING (event_id)
                          WHERE next_scan_at IS NOT NULL) scans
                    """).query(Work.class).single();
            readAt = clock.instant();
        } catch (RuntimeException e) {
            work = Work.UNKNOWN;
            log.warn("Could not read the waiting work: {}", Failures.describe(e));
        }
    }
}
