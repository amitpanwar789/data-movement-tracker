package com.datamovement.processor.ingest;

import com.datamovement.processor.ingest.ActivityEvent.Action;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Reads the topic one record at a time. Returning normally means that it is done; KafkaConfig decides
 * what happens to a record that throws.
 */
@Component
public class ActivityListener {

    private final EventParser parser;
    private final EventProcessor processor;
    private final Map<Action, Counter> stored = new EnumMap<>(Action.class);
    private final Counter duplicates;
    private final Timer delay;

    public ActivityListener(EventParser parser, EventProcessor processor, MeterRegistry registry) {
        this.parser = parser;
        this.processor = processor;
        // Prometheus sees an increase only if it knew the number before, so every counter starts at 0.
        for (Action action : Action.values()) {
            stored.put(action, Counter.builder("tracker.events.stored").description("Events saved, by action")
                    .tag("action", action.name()).register(registry));
        }
        duplicates = Counter.builder("tracker.events.duplicate").description("Events that were already stored").register(registry);
        delay = Timer.builder("tracker.event.delay").description("From the message's arrival in Kafka until it is saved")
                .serviceLevelObjectives(Stream.of(50, 100, 250, 500, 1000, 2500, 5000, 10_000, 30_000, 60_000, 300_000, 1_800_000)
                        .map(Duration::ofMillis).toArray(Duration[]::new))
                .register(registry);
    }

    @KafkaListener(topics = "${tracker.kafka-topic}")
    public void onMessage(ConsumerRecord<byte[], byte[]> message) throws InvalidEventException {
        String text = decode(message.value());
        ActivityEvent event = parser.parse(text);
        if (processor.process(event, text)) {
            stored.get(event.action()).increment();
        } else {
            duplicates.increment();
        }
        delay.record(Duration.ofMillis(Math.max(0, System.currentTimeMillis() - message.timestamp())));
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
