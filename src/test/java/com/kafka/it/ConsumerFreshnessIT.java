package com.kafka.it;

import com.kafka.ConsumedEntityKafkaMessage;
import com.kafka.ConsumedKafkaMessage;
import com.kafka.EntityKafkaEventConsumer;
import com.kafka.KafkaConfig;
import com.kafka.KafkaEventConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.time.Instant;
import java.util.Properties;
import java.util.UUID;

/**
 * Live-broker regression proof for scenario consumers (needs Kafka on kafkaBootstrapServers).
 *
 * <p>A scenario consumer must only accept events published after it started. Before the fix the
 * consumers sought to offset 0, so an event left in the topic by an earlier run with the same key
 * satisfied {@code waitFor...} (false pass) or tripped {@code assertNo...} (false failure).
 */
public class ConsumerFreshnessIT {
    private static final long SHORT_TIMEOUT_MS = 2_500L;
    private KafkaProducer<String, String> producer;

    @BeforeClass
    public void startProducer() {
        Properties properties = new Properties();
        properties.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KafkaConfig.getBootstrapServers());
        properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.put(ProducerConfig.ACKS_CONFIG, "all");
        producer = new KafkaProducer<>(properties);
    }

    @AfterClass(alwaysRun = true)
    public void stopProducer() {
        if (producer != null) {
            producer.close();
        }
    }

    @Test
    public void entityConsumerIgnoresEventsPublishedBeforeItStarted() throws Exception {
        String topic = KafkaConfig.getTransactionEventsTopic();
        String key = "T-stale-" + UUID.randomUUID();
        RecordMetadata stale = publish(topic, key, entityEvent("TRANSACTION_DELETED", "TRANSACTION", key));

        try (EntityKafkaEventConsumer consumer = new EntityKafkaEventConsumer(topic)) {
            AssertionError timeout = Assert.expectThrows(AssertionError.class,
                    () -> consumer.waitForEntityEvent(key, "TRANSACTION_DELETED", SHORT_TIMEOUT_MS));
            Assert.assertTrue(timeout.getMessage().contains("Timed out"),
                    "stale event at offset " + stale.offset() + " must not satisfy the wait: " + timeout.getMessage());

            RecordMetadata fresh = publish(topic, key, entityEvent("TRANSACTION_DELETED", "TRANSACTION", key));
            ConsumedEntityKafkaMessage consumed = consumer.waitForEntityEvent(key, "TRANSACTION_DELETED", 10_000L);
            Assert.assertEquals(consumed.getOffset(), fresh.offset(), "the fresh event must be the one consumed");
        }
    }

    @Test
    public void negativeAssertionIsNotTrippedByAStaleEvent() throws Exception {
        String topic = KafkaConfig.getAccountEventsTopic();
        String key = "A-stale-" + UUID.randomUUID();
        publish(topic, key, entityEvent("ACCOUNT_UPDATED", "ACCOUNT", key));

        try (EntityKafkaEventConsumer consumer = new EntityKafkaEventConsumer(topic)) {
            consumer.assertNoEntityEvent(key, "ACCOUNT_UPDATED", SHORT_TIMEOUT_MS);
        }
    }

    @Test
    public void clientConsumerIgnoresEventsPublishedBeforeItStarted() throws Exception {
        String topic = KafkaConfig.getClientEventsTopic();
        String key = "client-stale-" + UUID.randomUUID();
        publish(topic, key, "{\"eventType\":\"CLIENT_DELETED\",\"entityType\":\"CLIENT\",\"clientId\":\"" + key
                + "\",\"timestamp\":\"" + Instant.now() + "\"}");

        try (KafkaEventConsumer consumer = new KafkaEventConsumer(topic)) {
            AssertionError timeout = Assert.expectThrows(AssertionError.class,
                    () -> consumer.waitForClientEvent(key, "CLIENT_DELETED", SHORT_TIMEOUT_MS));
            Assert.assertTrue(timeout.getMessage().contains("Timed out"), timeout.getMessage());

            RecordMetadata fresh = publish(topic, key, "{\"eventType\":\"CLIENT_DELETED\",\"entityType\":\"CLIENT\",\"clientId\":\""
                    + key + "\",\"timestamp\":\"" + Instant.now() + "\"}");
            ConsumedKafkaMessage consumed = consumer.waitForClientEvent(key, "CLIENT_DELETED", 10_000L);
            Assert.assertEquals(consumed.getOffset(), fresh.offset());
        }
    }

    private RecordMetadata publish(String topic, String key, String value) throws Exception {
        return producer.send(new ProducerRecord<>(topic, key, value)).get();
    }

    private static String entityEvent(String eventType, String entityType, String entityId) {
        return "{\"eventType\":\"" + eventType + "\",\"entityType\":\"" + entityType + "\",\"entityId\":\"" + entityId
                + "\",\"timestamp\":\"" + Instant.now() + "\"}";
    }
}
