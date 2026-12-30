package com.datamovement.processor.monitoring;

import static com.datamovement.processor.TestData.pans;
import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.IntegrationTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class WorkGaugesIT extends IntegrationTest {

    @Autowired
    private WorkGauges gauges;

    @Test
    void reportsWaitingWork() {
        gauges.read();
        assertThat(metric("tracker_database_up")).isOne();
        assertThat(metric("tracker_link_notes_waiting")).isZero();
        assertThat(metric("tracker_link_notes_oldest_seconds")).isZero();
        assertThat(metric("tracker_failed_scans_waiting")).isZero();

        save(read("s3:read", YASH_AWS, 5, "prod-data/a.csv", null),
                upload("s3:up", "xena", 0, "prod-data/missing.csv", "v1", List.of()).replace("\"v1\"", "\"v2\""));
        gauges.read();
        assertThat(metric("tracker_link_notes_waiting")).isEqualTo(2);
        assertThat(metric("tracker_failed_scans_waiting")).isOne();

        saveUnread(upload("s3:new", "xena", 6, "prod-data/new.csv", "v1", List.of()));
        jdbc.sql("UPDATE events SET received_at = now() - interval '10 minutes' WHERE event_id = 's3:new'").update();
        gauges.read();
        assertThat(metric("tracker_scans_waiting")).isOne();
        assertThat(metric("tracker_scans_oldest_seconds")).isBetween(600.0, 660.0);

        linkAll();
        save(delete("s3:del", 10, "prod-data/missing.csv", null)); // it may never be readable again
        gauges.read();
        assertThat(metric("tracker_link_notes_waiting")).isZero();
        assertThat(metric("tracker_scans_waiting")).isZero();
        assertThat(metric("tracker_scans_oldest_seconds")).isZero();
        assertThat(metric("tracker_failed_scans_waiting")).isZero();
    }

    /** Postponing moves a note into the future, and splitting creates new ones. Neither may hide how long it waits. */
    @Test
    void aNoteThatFailsOrIsSplitKeepsItsAge() {
        for (String name : List.of("a", "b")) {
            process(upload("s3:" + name, YASH_AWS, 10, "team-data/" + name + ".csv", "v1", pans(0, 20)));
        }
        process(upload("s3:up", "xena", 0, "prod-data/a.csv", "v1", pans(0, 20)));
        save(read("s3:read", YASH_AWS, 5, "prod-data/a.csv", null));
        jdbc.sql("UPDATE link_todo SET created_at = now() - interval '10 minutes'").update();

        linker.linkNext();
        assertThat(count("link_todo")).isEqualTo(2);
        double failures = metric("tracker_link_failures_total");
        jdbc.sql("ALTER TABLE lineage_edges RENAME TO away").update();
        try {
            linkAll();
        } finally {
            jdbc.sql("ALTER TABLE away RENAME TO lineage_edges").update();
        }
        assertThat(count("link_todo WHERE run_at > now()")).isEqualTo(2);
        gauges.read();
        assertThat(metric("tracker_link_notes_oldest_seconds")).isBetween(600.0, 660.0);
        assertThat(metric("tracker_link_failures_total")).isEqualTo(failures + 2);
    }

    @Test
    void reportsUnknownRatherThanOldNumbersWhenTheDatabaseFailsOrHangs() {
        Instant[] now = {Instant.parse("2027-01-04T10:00:00Z")};
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneId.of("UTC");
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now[0];
            }
        };
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        WorkGauges mine = new WorkGauges(jdbc, registry, clock);
        assertThat(registry.get("tracker.database.up").gauge().value()).as("before the first look").isZero();
        mine.read();
        assertThat(registry.get("tracker.database.up").gauge().value()).isOne();

        now[0] = now[0].plus(Duration.ofSeconds(21)); // the next look has not returned
        assertThat(registry.get("tracker.database.up").gauge().value()).isZero();
        assertThat(registry.get("tracker.link.notes.waiting").gauge().value()).isNaN();

        jdbc.sql("ALTER TABLE link_todo RENAME TO away").update();
        try {
            mine.read();
        } finally {
            jdbc.sql("ALTER TABLE away RENAME TO link_todo").update();
        }
        assertThat(registry.get("tracker.database.up").gauge().value()).isZero();
        mine.read();
        assertThat(registry.get("tracker.database.up").gauge().value()).isOne();
    }
}
