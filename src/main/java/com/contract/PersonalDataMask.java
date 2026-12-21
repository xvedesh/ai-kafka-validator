package com.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * Masks client personal fields before a capture is written to disk. The values are already synthetic, but stored
 * evidence should not look like personal records.
 * <p>
 * Each string is replaced by {@code masked:<HMAC-SHA256(salt, value), 24 hex>} with one random salt per capture
 * that is never stored. Within one capture equal values map to equal masks and different values to different
 * masks, so a conflict or mismatch that involves a personal field (same eventId with another email, an event
 * lastName that differs from the HTTP body) still fails after masking, and the stored capture replays to the
 * verdict of the unmasked one. Types are kept (strings stay strings).
 */
public final class PersonalDataMask {
    public static final String PREFIX = "masked:";
    public static final String METHOD = "per-capture salted HMAC-SHA256 (salt not stored); equality within the capture is preserved";
    private static final Set<String> PERSONAL_FIELDS = Set.of("firstName", "lastName", "email", "phone");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Mac mac;

    private PersonalDataMask(byte[] salt) {
        try {
            mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /** Masks with a fresh random salt (one call = one capture). */
    public static ChainCapture mask(ChainCapture capture) {
        byte[] salt = new byte[32];
        RANDOM.nextBytes(salt);
        return mask(capture, salt);
    }

    /** Masks with the given salt; the same salt must be used for every part of one capture. */
    public static ChainCapture mask(ChainCapture capture, byte[] salt) {
        PersonalDataMask mask = new PersonalDataMask(salt);
        String clientTopic = capture.topics() == null ? null : capture.topics().get("CLIENT");
        List<HttpOutcome> http = new ArrayList<>();
        for (HttpOutcome outcome : capture.http() == null ? List.<HttpOutcome>of() : capture.http()) {
            JsonNode body = "CLIENT".equals(outcome.entityType()) ? mask.client(outcome.responseBody()) : outcome.responseBody();
            http.add(new HttpOutcome(outcome.step(), outcome.method(), outcome.path(), outcome.entityType(), outcome.entityId(),
                    outcome.status(), outcome.requestTraceparent(), outcome.responseTraceresponse(), body));
        }
        List<CapturedEvent> events = new ArrayList<>();
        for (CapturedEvent event : capture.events() == null ? List.<CapturedEvent>of() : capture.events()) {
            JsonNode value = event.value();
            if (value != null && value.isObject() && event.topic().equals(clientTopic) && value.has("payload")) {
                ObjectNode copy = value.deepCopy();
                copy.set("payload", mask.client(copy.get("payload")));
                value = copy;
            }
            events.add(new CapturedEvent(event.topic(), event.partition(), event.offset(), event.key(), event.headers(), value));
        }
        return new ChainCapture(capture.topics(), capture.chain(), http, events, capture.spans());
    }

    JsonNode client(JsonNode client) {
        if (client == null || !client.isObject()) {
            return client;
        }
        ObjectNode copy = client.deepCopy();
        PERSONAL_FIELDS.forEach(field -> {
            if (copy.hasNonNull(field) && copy.get(field).isTextual()) {
                copy.put(field, token(copy.get(field).asText()));
            }
        });
        if (copy.has("address") && copy.get("address").isObject()) {
            ObjectNode address = (ObjectNode) copy.get("address");
            List<String> names = new ArrayList<>();
            address.fieldNames().forEachRemaining(names::add);
            names.forEach(name -> {
                if (address.get(name).isTextual()) {
                    address.put(name, token(address.get(name).asText()));
                }
            });
        }
        return copy;
    }

    private String token(String value) {
        byte[] digest = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        return PREFIX + HexFormat.of().formatHex(digest, 0, 12);
    }

    /** Test hook: mask one client object with a fixed salt. */
    static JsonNode maskClient(JsonNode client, byte[] salt) {
        return new PersonalDataMask(salt).client(client);
    }
}
