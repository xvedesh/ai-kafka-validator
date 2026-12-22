package com.kafka;

import com.utils.ConfigurationReader;

import java.util.Optional;

public final class KafkaConfig {

    private KafkaConfig() {
    }

    public static String getBootstrapServers() {
        return resolve("kafkaBootstrapServers", "KAFKA_BOOTSTRAP_SERVERS");
    }

    public static String getClientEventsTopic() {
        return resolve("kafkaClientEventsTopic", "KAFKA_CLIENT_EVENTS_TOPIC");
    }

    public static String getAccountEventsTopic() {
        return resolve("kafkaAccountEventsTopic", "KAFKA_ACCOUNT_EVENTS_TOPIC");
    }

    public static String getPortfolioEventsTopic() {
        return resolve("kafkaPortfolioEventsTopic", "KAFKA_PORTFOLIO_EVENTS_TOPIC");
    }

    public static String getTransactionEventsTopic() {
        return resolve("kafkaTransactionEventsTopic", "KAFKA_TRANSACTION_EVENTS_TOPIC");
    }

    public static String getConsumerGroupPrefix() {
        return resolve("kafkaConsumerGroupPrefix", "KAFKA_CONSUMER_GROUP_PREFIX");
    }

    public static long getConsumerTimeoutMs() {
        return Long.parseLong(resolve("kafkaConsumerTimeoutMs", "KAFKA_CONSUMER_TIMEOUT_MS"));
    }

    public static long getPollIntervalMs() {
        return Long.parseLong(resolve("kafkaPollIntervalMs", "KAFKA_POLL_INTERVAL_MS"));
    }

    /** Maximum accepted age of a consumed event's envelope timestamp (default 5 minutes). */
    public static long getEventMaxAgeMs() {
        String value = resolve("kafkaEventMaxAgeMs", "KAFKA_EVENT_MAX_AGE_MS");
        return value == null || value.isBlank() ? 300_000L : Long.parseLong(value.trim());
    }

    /**
     * Where a scenario consumer starts reading: {@code end} (default) only considers events published
     * after the consumer was started, so events left in the topic by earlier runs can never satisfy
     * an assertion. {@code beginning} restores the original replay-from-offset-0 behaviour.
     */
    public static String getConsumerStartPosition() {
        String value = resolve("kafkaConsumerStartPosition", "KAFKA_CONSUMER_START_POSITION");
        return value == null || value.isBlank() ? "end" : value.trim().toLowerCase();
    }

    private static String resolve(String propertyKey, String envKey) {
        return Optional.ofNullable(System.getProperty(propertyKey))
                .orElseGet(() -> Optional.ofNullable(System.getenv(envKey))
                        .orElse(ConfigurationReader.getProperty(propertyKey)));
    }
}
