package com.contract;

import com.contract.EventSchemaRegistry.Entity;
import com.contract.EventSchemaRegistry.Violation;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.List;

public class EventSchemaRegistryTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final EventSchemaRegistry registry = new EventSchemaRegistry();

    static ObjectNode transactionEvent() {
        ObjectNode event = MAPPER.createObjectNode();
        event.put("eventType", "TRANSACTION_CREATED");
        event.put("entityType", "TRANSACTION");
        event.put("entityId", "T1000000001");
        event.put("timestamp", "2026-12-21T10:15:30.123Z");
        event.put("eventId", "0f8b7f0e-3f4b-4b8a-9a55-7c1d2e3f4a5b");
        event.put("schemaVersion", "1.1");
        event.put("correlationId", "4bf92f3577b34da6a3ce929d0e0e4736");
        ObjectNode payload = event.putObject("payload");
        payload.put("id", "T1000000001");
        payload.put("clientId", "5b665f9b-4971-437a-be1c-2b734961f1b7");
        payload.put("accountId", "A1000001");
        payload.put("type", "Deposit");
        payload.put("amount", 2500);
        payload.put("currency", "USD");
        payload.put("date", "2026-12-21");
        return event;
    }

    @Test
    public void validEventPassesAndUnknownFieldsAreTolerated() {
        ObjectNode event = transactionEvent();
        event.put("producerHint", "ignored by tolerant readers");
        ((ObjectNode) event.get("payload")).put("memo", "extra field");
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, event), List.of());
    }

    @Test
    public void amountAsStringIsATypeViolationAtTheExactPointer() {
        ObjectNode event = transactionEvent();
        ((ObjectNode) event.get("payload")).put("amount", "2500");
        List<Violation> violations = registry.validate(Entity.TRANSACTION, event);
        Assert.assertEquals(violations.size(), 1, violations.toString());
        Assert.assertEquals(violations.get(0).pointer(), "/payload/amount");
        Assert.assertEquals(violations.get(0).keyword(), "type");
        Assert.assertEquals(violations.get(0).expected(), "integer");
        Assert.assertEquals(violations.get(0).actual(), "string");
    }

    @Test
    public void requiredFormatAndBusinessRulesAreAsserted() {
        ObjectNode missingId = transactionEvent();
        missingId.remove("eventId");
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, missingId).get(0).pointer(), "/eventId");

        ObjectNode badUuid = transactionEvent();
        badUuid.put("eventId", "not-a-uuid");
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, badUuid).get(0).keyword(), "format");

        ObjectNode badTimestamp = transactionEvent();
        badTimestamp.put("timestamp", "21/12/2026");
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, badTimestamp).get(0).pointer(), "/timestamp");

        ObjectNode negative = transactionEvent();
        ((ObjectNode) negative.get("payload")).put("amount", 0);
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, negative).get(0).pointer(), "/payload/amount");

        ObjectNode lowerCurrency = transactionEvent();
        ((ObjectNode) lowerCurrency.get("payload")).put("currency", "usd");
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, lowerCurrency).get(0).pointer(), "/payload/currency");

        ObjectNode renamed = transactionEvent();
        ((ObjectNode) renamed.get("payload")).remove("accountId");
        ((ObjectNode) renamed.get("payload")).put("account_id", "A1000001");
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, renamed).get(0).pointer(), "/payload/accountId");
    }

    @Test
    public void deleteEventsMustNotCarryAPayloadAndOtherEventsMust() {
        ObjectNode deleted = transactionEvent();
        deleted.put("eventType", "TRANSACTION_DELETED");
        Assert.assertFalse(registry.validate(Entity.TRANSACTION, deleted).isEmpty(), "DELETED with payload");
        deleted.remove("payload");
        Assert.assertEquals(registry.validate(Entity.TRANSACTION, deleted), List.of());

        ObjectNode created = transactionEvent();
        created.remove("payload");
        Assert.assertFalse(registry.validate(Entity.TRANSACTION, created).isEmpty(), "CREATED without payload");
    }

    @Test
    public void legacyEnvelopeWithoutMetadataDoesNotSatisfyV1() {
        ObjectNode legacy = transactionEvent();
        legacy.remove("eventId");
        legacy.remove("schemaVersion");
        legacy.remove("correlationId");
        List<String> pointers = registry.validate(Entity.TRANSACTION, legacy).stream().map(Violation::pointer).toList();
        Assert.assertEquals(pointers, List.of("/eventId", "/schemaVersion"));
    }

    @Test
    public void eventTypeAndEntityTypeAreBoundToTheTopicContract() {
        ObjectNode wrongTopic = transactionEvent();
        Assert.assertFalse(registry.validate(Entity.ACCOUNT, wrongTopic).isEmpty());
        JsonNode client = MAPPER.createObjectNode()
                .put("eventType", "CLIENT_DELETED").put("entityType", "CLIENT").put("clientId", "42")
                .put("timestamp", "2026-12-21T10:15:30Z").put("eventId", "0f8b7f0e-3f4b-4b8a-9a55-7c1d2e3f4a5b")
                .put("schemaVersion", "1.1");
        Assert.assertEquals(registry.validate(Entity.CLIENT, client), List.of());
    }
}
