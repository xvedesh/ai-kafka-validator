package com.kafka;

import org.testng.Assert;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * Shared timestamp contract for every Kafka event envelope.
 *
 * <p>The producer writes {@code new Date().toISOString()} at publish time, so a consumed event must
 * carry an ISO-8601 UTC instant that is neither in the future (beyond a small clock-skew allowance)
 * nor older than the configured freshness window. A presence-only check accepted any string,
 * including the epoch or garbage.
 */
public final class KafkaTimestampAssertions {
    static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    private KafkaTimestampAssertions() {
    }

    public static Instant assertFreshIsoTimestamp(String timestamp, Instant now, Duration maxAge) {
        Assert.assertNotNull(timestamp, "Kafka timestamp should be present");
        Instant parsed;
        try {
            parsed = Instant.parse(timestamp);
        } catch (DateTimeParseException exception) {
            throw new AssertionError("Kafka timestamp should be an ISO-8601 UTC instant but was '" + timestamp + "'");
        }
        Assert.assertFalse(parsed.isAfter(now.plus(CLOCK_SKEW)),
                "Kafka timestamp " + parsed + " is in the future relative to " + now);
        Assert.assertFalse(parsed.isBefore(now.minus(maxAge)),
                "Kafka timestamp " + parsed + " is older than the freshness window of " + maxAge.toMillis()
                        + " ms (now=" + now + ")");
        return parsed;
    }

    public static Instant assertFreshIsoTimestamp(String timestamp) {
        return assertFreshIsoTimestamp(timestamp, Instant.now(), Duration.ofMillis(KafkaConfig.getEventMaxAgeMs()));
    }
}
