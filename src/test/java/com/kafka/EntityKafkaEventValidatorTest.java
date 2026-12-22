package com.kafka;

import org.json.JSONObject;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Unit checks for the entity/client event validators: each assertion must reject a wrong value. */
public class EntityKafkaEventValidatorTest {

    private static ConsumedEntityKafkaMessage entityMessage(String topic, String key, String eventType, String entityType,
                                                           String entityId, String timestamp, Map<String, Object> payload) {
        EntityEvent event = new EntityEvent();
        event.setEventType(eventType);
        event.setEntityType(entityType);
        event.setEntityId(entityId);
        event.setTimestamp(timestamp);
        event.setPayload(payload);
        return new ConsumedEntityKafkaMessage(topic, key, 0, 42L, "{}", event);
    }

    private static ConsumedEntityKafkaMessage validAccountCreated() {
        return entityMessage("account-events", "A100001", "ACCOUNT_CREATED", "ACCOUNT", "A100001",
                Instant.now().toString(), accountPayload(1500));
    }

    private static Map<String, Object> accountPayload(int balance) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", "A100001");
        payload.put("clientId", "c-1");
        payload.put("type", "Savings");
        payload.put("balance", balance);
        payload.put("currency", "USD");
        return payload;
    }

    @Test
    public void validMetadataPasses() {
        EntityKafkaEventValidator.validateMetadata(validAccountCreated(), "account-events", "A100001",
                "ACCOUNT_CREATED", "ACCOUNT");
    }

    @Test
    public void wrongTopicKeyEventTypeAndEntityTypeAreEachRejected() {
        ConsumedEntityKafkaMessage message = validAccountCreated();
        assertFailsWith(() -> EntityKafkaEventValidator.validateMetadata(message, "transaction-events", "A100001",
                "ACCOUNT_CREATED", "ACCOUNT"), "Kafka topic mismatch");
        assertFailsWith(() -> EntityKafkaEventValidator.validateMetadata(message, "account-events", "A999999",
                "ACCOUNT_CREATED", "ACCOUNT"), "Kafka key should match entity id");
        assertFailsWith(() -> EntityKafkaEventValidator.validateMetadata(message, "account-events", "A100001",
                "ACCOUNT_UPDATED", "ACCOUNT"), "Kafka eventType mismatch");
        assertFailsWith(() -> EntityKafkaEventValidator.validateMetadata(message, "account-events", "A100001",
                "ACCOUNT_CREATED", "PORTFOLIO"), "Kafka entityType mismatch");
    }

    @Test
    public void entityIdInEnvelopeMustMatchTheKey() {
        ConsumedEntityKafkaMessage message = entityMessage("account-events", "A100001", "ACCOUNT_CREATED", "ACCOUNT",
                "A100002", Instant.now().toString(), accountPayload(1));
        assertFailsWith(() -> EntityKafkaEventValidator.validateMetadata(message, "account-events", "A100001",
                "ACCOUNT_CREATED", "ACCOUNT"), "Kafka entityId mismatch");
    }

    @Test
    public void epochTimestampIsRejected() {
        // Regression proof for mutant "bad-event-timestamp": the presence-only check accepted the epoch.
        ConsumedEntityKafkaMessage message = entityMessage("account-events", "A100001", "ACCOUNT_CREATED", "ACCOUNT",
                "A100001", "1970-01-01T00:00:00.000Z", accountPayload(1));
        assertFailsWith(() -> EntityKafkaEventValidator.validateMetadata(message, "account-events", "A100001",
                "ACCOUNT_CREATED", "ACCOUNT"), "older than the freshness window");
    }

    @Test
    public void nonIsoAndFutureTimestampsAreRejected() {
        Instant now = Instant.parse("2026-12-21T12:00:00Z");
        Duration window = Duration.ofMinutes(5);
        assertFailsWith(() -> KafkaTimestampAssertions.assertFreshIsoTimestamp("21/12/2026 12:00", now, window),
                "ISO-8601");
        assertFailsWith(() -> KafkaTimestampAssertions.assertFreshIsoTimestamp("2026-12-21T12:05:00Z", now, window),
                "in the future");
        assertFailsWith(() -> KafkaTimestampAssertions.assertFreshIsoTimestamp(null, now, window), "present");
        Assert.assertEquals(KafkaTimestampAssertions.assertFreshIsoTimestamp("2026-12-21T11:59:59.123Z", now, window),
                Instant.parse("2026-12-21T11:59:59.123Z"));
    }

    @Test
    public void payloadMustEqualTheApiResponse() {
        JSONObject apiResponse = new JSONObject(accountPayload(1500));
        EntityKafkaEventValidator.validatePayloadAgainstApiResponse(validAccountCreated(), apiResponse);

        JSONObject drifted = new JSONObject(accountPayload(1501));
        assertFailsWith(() -> EntityKafkaEventValidator.validatePayloadAgainstApiResponse(validAccountCreated(), drifted),
                "Kafka payload should match API response body");
    }

    @Test
    public void numericPayloadSerialisedAsStringIsRejected() {
        Map<String, Object> payload = accountPayload(0);
        payload.put("balance", "1500");
        ConsumedEntityKafkaMessage message = entityMessage("account-events", "A100001", "ACCOUNT_CREATED", "ACCOUNT",
                "A100001", Instant.now().toString(), payload);
        assertFailsWith(() -> EntityKafkaEventValidator.validatePayloadAgainstApiResponse(message,
                new JSONObject(accountPayload(1500))), "Kafka payload should match API response body");
    }

    @Test
    public void deleteEventMustNotCarryAPayload() {
        ConsumedEntityKafkaMessage withPayload = entityMessage("account-events", "A100001", "ACCOUNT_DELETED", "ACCOUNT",
                "A100001", Instant.now().toString(), accountPayload(1));
        assertFailsWith(() -> EntityKafkaEventValidator.validateDeleteEvent(withPayload), "Delete event payload should be empty");

        ConsumedEntityKafkaMessage empty = entityMessage("account-events", "A100001", "ACCOUNT_DELETED", "ACCOUNT",
                "A100001", Instant.now().toString(), null);
        EntityKafkaEventValidator.validateDeleteEvent(empty);
    }

    @Test
    public void clientValidatorRejectsFieldDriftAndWrongEntityType() {
        ClientEvent event = new ClientEvent();
        event.setEventType("CLIENT_CREATED");
        event.setEntityType("CLIENT");
        event.setClientId("c-1");
        event.setTimestamp(Instant.now().toString());
        ClientEvent.ClientPayload payload = new ClientEvent.ClientPayload();
        payload.setId("c-1");
        payload.setFirstName("Test");
        payload.setLastName("Client");
        payload.setEmail("test.client@example.test");
        payload.setPhone("000-000-0000");
        ClientEvent.AddressPayload address = new ClientEvent.AddressPayload();
        address.setStreet("1 Synthetic Way");
        address.setCity("Testville");
        address.setState("TS");
        address.setZipCode("00000");
        payload.setAddress(address);
        event.setPayload(payload);
        ConsumedKafkaMessage message = new ConsumedKafkaMessage("client-events", "c-1", 0, 7L, "{}", event);

        KafkaEventValidator.validateMetadata(message, "client-events", "c-1", "CLIENT_CREATED");

        JSONObject response = new JSONObject(Map.of(
                "id", "c-1", "firstName", "Test", "lastName", "Client", "email", "test.client@example.test",
                "phone", "000-000-0000",
                "address", Map.of("street", "1 Synthetic Way", "city", "Testville", "state", "TS", "zipCode", "00000")));
        KafkaEventValidator.validatePayloadAgainstApiResponse(message, response);

        JSONObject drifted = new JSONObject(response.toString());
        drifted.getJSONObject("address").put("zipCode", "11111");
        assertFailsWith(() -> KafkaEventValidator.validatePayloadAgainstApiResponse(message, drifted), "Kafka zipCode mismatch");

        event.setEntityType("ACCOUNT");
        assertFailsWith(() -> KafkaEventValidator.validateMetadata(message, "client-events", "c-1", "CLIENT_CREATED"),
                "Kafka entityType mismatch");
    }

    private static void assertFailsWith(Runnable action, String expectedMessageFragment) {
        AssertionError error = Assert.expectThrows(AssertionError.class, action::run);
        Assert.assertTrue(error.getMessage() != null && error.getMessage().contains(expectedMessageFragment),
                "expected failure containing '" + expectedMessageFragment + "' but got: " + error.getMessage());
    }

    @Test
    public void helperItselfDetectsAMissingFailure() {
        AssertionError error = Assert.expectThrows(AssertionError.class,
                () -> assertFailsWith(() -> { }, "anything"));
        Assert.assertTrue(error.getMessage().contains("Expected AssertionError"), error.getMessage());
        Assert.assertEquals(List.of(1).size(), 1);
    }
}
