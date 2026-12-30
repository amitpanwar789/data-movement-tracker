package com.datamovement.processor;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Upgrades a database that already holds data. */
class MigrationIT {

    @Test
    void readsAllKnownFilesAgainAndKeepsTheirLinks() throws SQLException {
        try (PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine")) {
            postgres.start();
            PGSimpleDataSource database = new PGSimpleDataSource();
            database.setUrl(postgres.getJdbcUrl());
            database.setUser(postgres.getUsername());
            database.setPassword(postgres.getPassword());
            JdbcClient jdbc = JdbcClient.create(database);

            Flyway.configure().dataSource(database).target("5").load().migrate();
            for (String status : List.of("SCANNED", "SKIPPED", "FAILED", "PROMPT")) {
                jdbc.sql("INSERT INTO events (event_id, source, action, person_id, occurred_at, payload) VALUES (?, 's', 'a', 'yash', now(), '{}')")
                        .param(status).update();
                jdbc.sql("""
                        INSERT INTO artifacts (id, kind, event_id, person_id, created_at, scan_status, scan_retries, next_scan_at)
                        VALUES (gen_random_uuid(), ?, ?, 'yash', now(), ?, 3, ?)
                        """).params(status.equals("PROMPT") ? "PROMPT" : "S3_OBJECT", status, status.equals("PROMPT") ? "SCANNED" : status, null).update();
            }
            jdbc.sql("""
                    INSERT INTO lineage_edges (child_id, parent_id, method, confidence, evidence)
                    SELECT p.id, s.id, 'PII_OVERLAP', 'PROBABLE', '{}' FROM artifacts p, artifacts s WHERE p.kind = 'PROMPT' AND s.event_id = 'SCANNED'
                    """).update();

            Flyway.configure().dataSource(database).load().migrate();

            assertThat(jdbc.sql("SELECT concat_ws(' ', event_id, scan_status, scan_attempts, next_scan_at <= now()) FROM artifacts ORDER BY 1")
                    .query(String.class).list())
                    .containsExactly("FAILED PENDING 0 t", "PROMPT SCANNED 3", "SCANNED PENDING 0 t", "SKIPPED PENDING 0 t");
            assertThat(jdbc.sql("SELECT count(*) FROM lineage_edges").query(Integer.class).single()).isOne();
        }
    }
}
