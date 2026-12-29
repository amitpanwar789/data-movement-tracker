package com.datamovement.processor.ingest;

import com.datamovement.processor.Failures;
import com.datamovement.processor.TrackerProperties;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.stereotype.Component;

/**
 * Moves a message that cannot be processed to the dead-letter topic. Spring's own version is not used
 * because it adds the exception text as a header, and that text can quote sensitive values.
 * The copy has the original bytes, so even a message that is not text stays intact.
 */
@Component
class DeadLetters implements ConsumerRecordRecoverer {

    private static final Logger log = LoggerFactory.getLogger(DeadLetters.class);

    private final KafkaTemplate<byte[], byte[]> kafka;
    private final String topic;

    DeadLetters(KafkaTemplate<byte[], byte[]> kafka, TrackerProperties properties) {
        this.kafka = kafka;
        this.topic = properties.kafkaTopic() + ".dlq";
    }

    /** Waits for Kafka to confirm. If that fails this throws, and the message stays on the main topic. */
    @Override
    public void accept(ConsumerRecord<?, ?> message, Exception error) {
        String reason = Failures.describe(error);
        ProducerRecord<byte[], byte[]> copy =
                new ProducerRecord<>(topic, (byte[]) message.key(), (byte[]) message.value());
        header(copy, "dlq-reason", reason);
        header(copy, "dlq-source", message.topic() + "-" + message.partition() + "@" + message.offset());
        try {
            kafka.send(copy).join();
        } catch (RuntimeException e) {
            pause(); // the message is delivered again at once, so do not spin while Kafka is unavailable
            throw e;
        }
        log.error("Moved message at offset {} to {}: {}", message.offset(), topic, reason);
    }

    private static void pause() {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void header(ProducerRecord<byte[], byte[]> message, String name, String value) {
        message.headers().add(name, value.getBytes(StandardCharsets.UTF_8));
    }
}
