package com.datamovement.processor.ingest;

import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
class KafkaConfig {

    /** Retries a failed record every second until it works, so no event is lost while Postgres is down. */
    @Bean
    DefaultErrorHandler errorHandler() {
        DefaultErrorHandler handler = new DefaultErrorHandler(new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
        // By default a few exception types are skipped without a retry. Retry every type instead.
        handler.setClassifications(Map.of(), true);
        return handler;
    }
}
