package com.datamovement.processor.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import com.datamovement.processor.Failures;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.util.backoff.BackOffExecution;

class FailuresTest {

    private static Exception wrapped(String state) {
        return new RuntimeException("outer", new SQLException("quotes ABCPE1234F", state));
    }

    private static int attempts(Throwable error) {
        BackOffExecution backOff = KafkaConfig.backOffFor(error).start();
        int attempts = 1;
        while (attempts < 1000 && backOff.nextBackOff() != BackOffExecution.STOP) {
            attempts++;
        }
        return attempts;
    }

    /** Connection lost, deadlock, disk full, shutting down, read-only, missing table, no permission. */
    @ParameterizedTest
    @ValueSource(strings = {"08006", "40P01", "53100", "57P01", "25006", "42P01", "42501"})
    void outagesAreRetriedForEver(String state) {
        assertThat(attempts(wrapped(state))).isEqualTo(1000);
    }

    @Test
    void connectionProblemsWithoutASqlStateAreOutages() {
        assertThat(attempts(new RuntimeException(new SQLTransientConnectionException("pool is empty")))).isEqualTo(1000);
        assertThat(attempts(new SQLException("I/O error", "08006", new SocketTimeoutException()))).isEqualTo(1000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"22P05", "23505", "54000"})
    void badDataIsTriedFourTimes(String state) {
        assertThat(attempts(wrapped(state))).isEqualTo(4);
    }

    @Test
    void bugsAreTriedFourTimesAndInvalidEventsOnce() {
        assertThat(attempts(new RuntimeException(new NullPointerException()))).isEqualTo(4);
        assertThat(attempts(new RuntimeException(new InvalidEventException()))).isEqualTo(1);
    }

    @Test
    void descriptionLeavesOutTheMessage() {
        assertThat(Failures.describe(wrapped("22P05"))).isEqualTo("SQLException with SQLState 22P05");
    }
}
