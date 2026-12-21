package com.contract.live;

import com.contract.CapturedEvent;
import com.contract.TraceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kafka.KafkaConfig;
import com.utils.TestLogger;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Captures every record for a chain's keys on several topics. Positions are pinned at the end offsets before the
 * chain's first HTTP call, so only records published by this chain (and not stale or parallel ones) are kept.
 * Each kept record gets a CONSUMER span continuing the PRODUCER span named by its {@code traceparent} header.
 * <p>
 * The CONSUMER span is test-side evidence: this capture is the consumer, and it derives the span from the header it
 * has just read, so the span shows that the header was present and parseable at consume time. It is not evidence
 * that an independent consuming service continued the trace, and it cannot fail on its own in a live run; the
 * producer-side checks (header, correlationId, PRODUCER and SERVER spans from the API) are the ones that can.
 */
public class ChainEventCapture implements AutoCloseable {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CONSUMER_GROUP = "event-contract-capture";

    private final KafkaConsumer<String, String> consumer;
    private final List<CapturedEvent> captured = new ArrayList<>();
    private final List<JsonNode> consumerSpans = new ArrayList<>();
    private final Map<String, Long> startOffsets = new LinkedHashMap<>();

    public ChainEventCapture(List<String> topics) {
        Properties properties = new Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KafkaConfig.getBootstrapServers());
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, KafkaConfig.getConsumerGroupPrefix() + "-contract-" + UUID.randomUUID());
        properties.put(ConsumerConfig.CLIENT_ID_CONFIG, CONSUMER_GROUP + "-" + UUID.randomUUID());
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        consumer = new KafkaConsumer<>(properties);

        List<TopicPartition> partitions = new ArrayList<>();
        long deadline = System.currentTimeMillis() + KafkaConfig.getConsumerTimeoutMs();
        for (String topic : topics) {
            List<PartitionInfo> infos = List.of();
            String lastFailure = "none";
            while (infos.isEmpty() && System.currentTimeMillis() < deadline) {
                try {
                    List<PartitionInfo> found = consumer.partitionsFor(topic, Duration.ofMillis(KafkaConfig.getPollIntervalMs() * 5));
                    infos = found == null ? List.of() : found;
                    lastFailure = infos.isEmpty() ? "topic metadata not available yet" : lastFailure;
                } catch (TimeoutException timeout) {
                    lastFailure = timeout.getMessage();
                }
            }
            if (infos.isEmpty()) {
                consumer.close();
                // Same wording as the scenario consumers, so failure analysis treats both alike.
                throw new AssertionError(String.format(
                        "Kafka consumer could not discover partitions for topic '%s' within %d ms. Last metadata error: %s",
                        topic, KafkaConfig.getConsumerTimeoutMs(), lastFailure));
            }
            infos.forEach(info -> partitions.add(new TopicPartition(topic, info.partition())));
        }
        consumer.assign(partitions);
        consumer.seekToEnd(partitions);
        partitions.forEach(partition -> startOffsets.put(partition.toString(), consumer.position(partition)));
        TestLogger.attach("startOffsets=" + startOffsets, "Event contract capture assignment");
    }

    public Map<String, Long> startOffsets() {
        return startOffsets;
    }

    /**
     * Polls (bounded) until {@code complete} holds for the records captured so far, then drains one more poll so an
     * immediate redelivery is captured too. Records whose key is not in {@code keys} are ignored.
     */
    public List<CapturedEvent> captureUntil(Set<String> keys, Predicate<List<CapturedEvent>> complete, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Duration poll = Duration.ofMillis(KafkaConfig.getPollIntervalMs());
        while (!complete.test(captured) && System.currentTimeMillis() < deadline) {
            pollOnce(keys, poll);
        }
        pollOnce(keys, poll);
        return List.copyOf(captured);
    }

    public List<JsonNode> consumerSpans() {
        return List.copyOf(consumerSpans);
    }

    private void pollOnce(Set<String> keys, Duration poll) {
        for (ConsumerRecord<String, String> record : consumer.poll(poll)) {
            if (!keys.contains(record.key())) {
                continue;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            for (Header header : record.headers()) {
                headers.put(header.key(), header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8));
            }
            JsonNode value;
            try {
                value = MAPPER.readTree(record.value());
            } catch (Exception notJson) {
                value = MAPPER.getNodeFactory().textNode(record.value());
            }
            CapturedEvent event = new CapturedEvent(record.topic(), record.partition(), record.offset(), record.key(), headers, value);
            captured.add(event);
            recordConsumerSpan(event);
        }
    }

    private void recordConsumerSpan(CapturedEvent event) {
        Optional<TraceContext> parent = TraceContext.parse(event.header("traceparent"));
        if (parent.isEmpty()) {
            return;
        }
        TraceContext span = parent.get().child();
        long now = System.currentTimeMillis() * 1_000_000L;
        ObjectNode node = MAPPER.createObjectNode();
        node.put("traceId", span.traceId());
        node.put("spanId", span.spanId());
        node.put("parentSpanId", parent.get().spanId());
        node.put("name", "process " + event.topic());
        node.put("kind", "CONSUMER");
        node.put("startTimeUnixNano", String.valueOf(now));
        node.put("endTimeUnixNano", String.valueOf(now));
        ObjectNode attributes = node.putObject("attributes");
        attributes.put("messaging.system", "kafka");
        attributes.put("messaging.operation.type", "process");
        attributes.put("messaging.operation.name", "process");
        attributes.put("messaging.destination.name", event.topic());
        attributes.put("messaging.destination.partition.id", String.valueOf(event.partition()));
        attributes.put("messaging.kafka.offset", event.offset());
        attributes.put("messaging.kafka.message.key", event.key());
        attributes.put("messaging.consumer.group.name", CONSUMER_GROUP);
        if (event.text("eventId") != null) {
            attributes.put("messaging.message.id", event.text("eventId"));
        }
        node.putObject("resource").put("service.name", "ai-kafka-validator-contract-tests");
        node.put("schemaUrl", "https://opentelemetry.io/schemas/1.30.0");
        consumerSpans.add(node);
    }

    @Override
    public void close() {
        consumer.close();
    }
}
