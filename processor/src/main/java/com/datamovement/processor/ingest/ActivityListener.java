package com.datamovement.processor.ingest;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Reads the topic one record at a time. Returning normally commits the offset; throwing makes
 * Kafka deliver the same record again (see KafkaConfig).
 */
@Component
public class ActivityListener {

    private static final Logger log = LoggerFactory.getLogger(ActivityListener.class);

    private final EventParser parser;
    private final EventProcessor processor;

    public ActivityListener(EventParser parser, EventProcessor processor) {
        this.parser = parser;
        this.processor = processor;
    }

    @KafkaListener(topics = "${tracker.kafka-topic}")
    public void onMessage(ConsumerRecord<String, String> message) {
        try {
            processor.process(parser.parse(message.value()), message.value());
        } catch (InvalidEventException e) {
            log.warn("Skipped invalid message at offset {}", message.offset());
        } catch (DataIntegrityViolationException e) {
            // Postgres works but can never store this message, for example because it contains a NUL
            // character. Retrying would block the topic for ever. Its error text can quote the message,
            // so it is not logged. Any other database error is thrown, and so retried.
            log.error("Skipped message that the database cannot store at offset {}", message.offset());
        }
    }
}
