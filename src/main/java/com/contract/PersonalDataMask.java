package com.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Masks client personal fields before a capture is written to disk. The values are already synthetic (Faker),
 * but stored evidence should not look like personal records. Types are kept (strings stay strings), so a masked
 * capture replays to the same verdict as the unmasked one.
 */
public final class PersonalDataMask {
    public static final String MASK = "***";
    private static final Set<String> PERSONAL_FIELDS = Set.of("firstName", "lastName", "email", "phone");

    private PersonalDataMask() {
    }

    public static ChainCapture mask(ChainCapture capture) {
        String clientTopic = capture.topics() == null ? null : capture.topics().get("CLIENT");
        List<HttpOutcome> http = new ArrayList<>();
        for (HttpOutcome outcome : capture.http() == null ? List.<HttpOutcome>of() : capture.http()) {
            JsonNode body = "CLIENT".equals(outcome.entityType()) ? maskClient(outcome.responseBody()) : outcome.responseBody();
            http.add(new HttpOutcome(outcome.step(), outcome.method(), outcome.path(), outcome.entityType(), outcome.entityId(),
                    outcome.status(), outcome.requestTraceparent(), outcome.responseTraceresponse(), body));
        }
        List<CapturedEvent> events = new ArrayList<>();
        for (CapturedEvent event : capture.events() == null ? List.<CapturedEvent>of() : capture.events()) {
            JsonNode value = event.value();
            if (value != null && value.isObject() && event.topic().equals(clientTopic) && value.has("payload")) {
                ObjectNode copy = value.deepCopy();
                copy.set("payload", maskClient(copy.get("payload")));
                value = copy;
            }
            events.add(new CapturedEvent(event.topic(), event.partition(), event.offset(), event.key(), event.headers(), value));
        }
        return new ChainCapture(capture.topics(), capture.chain(), http, events, capture.spans());
    }

    static JsonNode maskClient(JsonNode client) {
        if (client == null || !client.isObject()) {
            return client;
        }
        ObjectNode copy = client.deepCopy();
        PERSONAL_FIELDS.forEach(field -> {
            if (copy.hasNonNull(field) && copy.get(field).isTextual()) {
                copy.put(field, MASK);
            }
        });
        if (copy.has("address") && copy.get("address").isObject()) {
            ObjectNode address = (ObjectNode) copy.get("address");
            List<String> names = new ArrayList<>();
            address.fieldNames().forEachRemaining(names::add);
            names.forEach(name -> {
                if (address.get(name).isTextual()) {
                    address.put(name, MASK);
                }
            });
        }
        return copy;
    }
}
