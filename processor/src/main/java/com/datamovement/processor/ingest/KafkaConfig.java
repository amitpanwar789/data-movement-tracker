package com.datamovement.processor.ingest;

import com.datamovement.processor.Failures;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.kafka.event.ConsumerStoppedEvent;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.LoggingProducerListener;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    /**
     * An outage is retried until it ends, so no event is lost while Postgres is down. Anything else is
     * the message's own fault: after a few attempts it goes to the dead-letter topic, so that it cannot
     * block the events behind it.
     */
    @Bean
    DefaultErrorHandler errorHandler(DeadLetters deadLetters) {
        DefaultErrorHandler handler = new DefaultErrorHandler(deadLetters);
        // By default a few exception types are never retried. The function below decides for every type.
        handler.setClassifications(Map.of(), true);
        handler.setBackOffFunction((message, error) -> backOffFor(error));
        handler.setRetryListeners((message, error, attempt) -> log.warn("Attempt {} failed at offset {}: {}",
                attempt, message.offset(), Failures.describe(error)));
        return handler;
    }

    /** By default a failed send logs the whole message, which can contain sensitive values. */
    @Bean
    LoggingProducerListener<Object, Object> producerListener() {
        LoggingProducerListener<Object, Object> listener = new LoggingProducerListener<>();
        listener.setIncludeContents(false);
        return listener;
    }

    static BackOff backOffFor(Throwable error) {
        if (Failures.isOutage(error)) {
            ExponentialBackOff untilItWorks = new ExponentialBackOff(1000, 2);
            untilItWorks.setMaxInterval(10_000);
            return untilItWorks;
        }
        return Failures.isInvalidEvent(error) ? new FixedBackOff(0, 0) : new FixedBackOff(1000, 3);
    }

    /**
     * After a fatal error Spring stops the consumer but keeps the service running, which looks healthy
     * while nothing is processed. Exit instead, so that Docker starts a fresh one.
     */
    @EventListener
    void onConsumerStopped(ConsumerStoppedEvent event) {
        if (event.getReason() != ConsumerStoppedEvent.Reason.NORMAL) {
            log.error("Kafka consumer stopped ({}), so the service exits", event.getReason());
            // A new thread, because the shutdown waits for the consumer thread that is running this.
            new Thread(() -> System.exit(1), "exit").start();
        }
    }
}
