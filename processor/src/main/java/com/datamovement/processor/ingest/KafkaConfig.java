package com.datamovement.processor.ingest;

import java.sql.SQLException;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    /** Retries a failed record every second until it works, so no event is lost while Postgres is down. */
    @Bean
    DefaultErrorHandler errorHandler() {
        DefaultErrorHandler handler = new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
        // By default a few exception types are skipped without a retry. Retry every type instead.
        handler.setClassifications(Map.of(), true);
        handler.setRetryListeners((record, error, attempt) -> log.warn("Retrying offset {} (attempt {}): {}",
                record.offset(), attempt, describe(error)));
        return handler;
    }

    /** Names the cause without its message, because database error messages can quote stored values. */
    private static String describe(Throwable error) {
        while (error.getCause() != null) {
            error = error.getCause();
        }
        String name = error.getClass().getSimpleName();
        return error instanceof SQLException sql ? name + " with SQLState " + sql.getSQLState() : name;
    }
}
