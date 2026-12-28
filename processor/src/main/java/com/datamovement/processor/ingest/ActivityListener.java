package com.datamovement.processor.ingest;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Reads the topic one record at a time. Returning normally commits the offset; KafkaConfig decides
 * what happens to a record that throws.
 */
@Component
public class ActivityListener {

    private final EventParser parser;
    private final EventProcessor processor;

    public ActivityListener(EventParser parser, EventProcessor processor) {
        this.parser = parser;
        this.processor = processor;
    }

    @KafkaListener(topics = "${tracker.kafka-topic}")
    public void onMessage(ConsumerRecord<byte[], byte[]> message) throws InvalidEventException {
        String text = decode(message.value());
        processor.process(parser.parse(text), text);
    }

    private static String decode(byte[] value) throws InvalidEventException {
        try {
            // Unlike new String(...), this rejects invalid UTF-8 instead of replacing it.
            return value == null ? null : StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(value)).toString();
        } catch (CharacterCodingException e) {
            throw new InvalidEventException();
        }
    }
}
