package com.datamovement.processor;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/**
 * Command-line tool ("make replay-dlq") that sends dead letters to the main topic again, after the cause
 * has been fixed. It remembers where it stopped, so each dead letter is replayed once.
 */
public final class ReplayDeadLetters {

    private static final Duration STALLED = Duration.ofSeconds(30);

    public record Result(int replayed, int tooLarge) {}

    private ReplayDeadLetters() {}

    public static void main(String[] args) throws Exception {
        String topic = System.getenv().getOrDefault("KAFKA_TOPIC", "activity.v1");
        Result result = replay(System.getenv().getOrDefault("KAFKA_BROKERS", "localhost:9092"), topic);
        System.out.println("Replayed " + result.replayed() + " dead letters");
        if (result.tooLarge() > 0) {
            System.out.println(result.tooLarge() + " were too large for " + topic + " and remain only in " + topic + ".dlq");
            System.exit(1);
        }
    }

    /** Replays every partition of the dead-letter topic, one after the other. */
    public static Result replay(String brokers, String topic) throws InterruptedException, ExecutionException {
        Result total = new Result(0, 0);
        try (var consumer = new KafkaConsumer<>(Map.<String, Object>of(
                        "bootstrap.servers", brokers,
                        "group.id", "dlq-replay",
                        "enable.auto.commit", false,
                        // Used when nothing was replayed before, or the saved position no longer exists.
                        "auto.offset.reset", "earliest"),
                new ByteArrayDeserializer(), new ByteArrayDeserializer());
                var producer = new KafkaProducer<>(Map.<String, Object>of(
                        "bootstrap.servers", brokers,
                        "compression.type", "gzip",
                        "buffer.memory", 67108864L,
                        "max.request.size", 67108864),
                new ByteArraySerializer(), new ByteArraySerializer())) {
            List<TopicPartition> partitions = consumer.partitionsFor(topic + ".dlq").stream()
                    .map(info -> new TopicPartition(info.topic(), info.partition()))
                    .toList();
            if (partitions.isEmpty()) {
                throw new IllegalStateException("There is no topic " + topic + ".dlq");
            }
            // All ends are read before the first message is sent. A message that is still bad comes back
            // to the dead-letter topic, and reading that copy too would never end.
            Map<TopicPartition, Long> ends = consumer.endOffsets(partitions);
            for (TopicPartition letters : partitions) {
                Result result = replay(consumer, producer, topic, letters, ends.get(letters));
                total = new Result(total.replayed() + result.replayed(), total.tooLarge() + result.tooLarge());
            }
        }
        return total;
    }

    private static Result replay(KafkaConsumer<byte[], byte[]> consumer, KafkaProducer<byte[], byte[]> producer,
            String topic, TopicPartition letters, long end) throws InterruptedException, ExecutionException {
        int replayed = 0;
        int tooLarge = 0;
        consumer.assign(List.of(letters));
        long lastProgress = System.nanoTime();
        while (consumer.position(letters) < end) {
            for (ConsumerRecord<byte[], byte[]> letter : consumer.poll(Duration.ofSeconds(1))) {
                if (letter.offset() >= end) {
                    break;
                }
                try {
                    producer.send(new ProducerRecord<>(topic, letter.key(), letter.value())).get();
                    replayed++;
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof RecordTooLargeException)) {
                        throw e;
                    }
                    tooLarge++;
                }
                // Saved only after Kafka has the message: stopping here repeats one, and never skips one.
                consumer.commitSync(Map.of(letters, new OffsetAndMetadata(letter.offset() + 1)));
                lastProgress = System.nanoTime();
            }
            if (System.nanoTime() - lastProgress > STALLED.toNanos()) {
                throw new IllegalStateException("Kafka stopped sending dead letters; run this again");
            }
        }
        return new Result(replayed, tooLarge);
    }
}
