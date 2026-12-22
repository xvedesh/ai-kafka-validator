package com.contract;

import com.contract.EventSchemaRegistry.Entity;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Evaluates one {@link ChainCapture} against event contract v1 and the declared domain semantics:
 * <ul>
 *   <li>delivery is at-least-once: identical redelivery (same eventId, same content) is tolerated and deduplicated;</li>
 *   <li>ordering is guaranteed per key within a partition only: cross-key/cross-topic arrival order is not asserted;</li>
 *   <li>every HTTP 2xx write publishes exactly one event of the promised type for its key, equal to the response body
 *       and stamped inside the SERVER span that handled the write; every event for a chain key is claimed by
 *       exactly one write (matching is one-to-one);</li>
 *   <li>account and transaction reference the chain's client/account and share the account currency;</li>
 *   <li>W3C trace context ties the HTTP request, the server span, the Kafka record and the consumer span together,
 *       with one complete chain per 2xx write. The CONSUMER span is recorded by the test's own capture consumer:
 *       it shows the header was readable at consume time, not that an independent service consumed it.</li>
 * </ul>
 * The evaluator is deterministic and reads nothing but the capture (no clock, no network, no fixture label).
 */
public class ChainContractEvaluator {
    public static final List<String> DECLARED_SEMANTICS = List.of(
            "delivery: at-least-once; identical redelivery (same eventId and content) is tolerated, idempotency key = eventId",
            "ordering: per key within one partition only; cross-key and cross-topic arrival order is not asserted",
            "completeness: each HTTP 2xx write claims exactly one event of the promised type for its key (one-to-one); an event for a chain key that no write claims is UNEXPECTED_EVENT; rejected writes publish nothing",
            "agreement: event payload equals the HTTP response body; envelope id equals the record key; event timestamp lies inside the handling SERVER span +/- 5 s (same clock as the producer)",
            "chain: account.clientId = client, transaction.clientId = client, transaction.accountId = account, transaction.currency = account.currency",
            "trace: one complete chain per 2xx write: HTTP traceparent -> SERVER span (= traceresponse span) -> PRODUCER span named by the Kafka traceparent header -> CONSUMER span (recorded by the test's capture consumer), every span in the request's trace; correlationId = trace id; traceparent must be lowercase W3C level 1");

    /** Allowed distance between an event timestamp and the SERVER span that handled the write. */
    public static final long TIMESTAMP_TOLERANCE_NANOS = 5_000_000_000L;

    private final EventSchemaRegistry registry;

    public ChainContractEvaluator() {
        this(new EventSchemaRegistry());
    }

    public ChainContractEvaluator(EventSchemaRegistry registry) {
        this.registry = registry;
    }

    public ContractVerdict evaluate(ChainCapture capture) {
        List<Finding> findings = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Map<String, String> topics = capture.topics() == null ? Map.of() : capture.topics();
        Map<String, Entity> entityByTopic = new HashMap<>();
        topics.forEach((entity, topic) -> {
            String name = entity.toUpperCase(Locale.ROOT);
            if (Arrays.stream(Entity.values()).anyMatch(known -> known.name().equals(name))) {
                entityByTopic.put(topic, Entity.valueOf(name));
            } else {
                notes.add("topic " + topic + " (" + entity + ") has no v1 contract; its records are not schema-checked");
            }
        });

        List<CapturedEvent> records = new ArrayList<>(capture.events() == null ? List.of() : capture.events());
        records.sort(Comparator.comparing(CapturedEvent::topic).thenComparingInt(CapturedEvent::partition)
                .thenComparingLong(CapturedEvent::offset));

        checkSchemas(records, entityByTopic, findings, notes);
        notePartitionSplits(records, notes);
        Dedup dedup = deduplicate(records, findings, notes);
        List<JsonNode> spans = capture.spans() == null ? List.of() : capture.spans();
        Map<HttpOutcome, CapturedEvent> produced = checkHttpAgreement(capture, topics, entityByTopic, dedup.unique(), spans,
                findings, notes);
        checkChainLinks(capture, topics, dedup.unique(), findings);
        checkPerKeyOrdering(dedup.unique(), findings, notes);
        List<String> traceChains = new ArrayList<>();
        Set<String> traceIds = checkTraceContext(capture, produced, spans, findings, traceChains);

        findings.sort(Comparator.comparingInt(finding -> finding.reason().ordinal()));
        ContractReason reason = findings.stream().map(Finding::reason).min(Comparator.naturalOrder())
                .orElse(dedup.duplicates() > 0 ? ContractReason.DUPLICATE_DELIVERY_TOLERATED : ContractReason.CONTRACT_OK);
        return new ContractVerdict(reason.isPassing() ? "PASS" : "FAIL", reason, List.copyOf(findings), List.copyOf(notes),
                List.copyOf(traceIds), List.copyOf(traceChains), records.size(), dedup.unique().size(), dedup.duplicates());
    }

    private void checkSchemas(List<CapturedEvent> records, Map<String, Entity> entityByTopic,
                              List<Finding> findings, List<String> notes) {
        for (CapturedEvent record : records) {
            Entity entity = entityByTopic.get(record.topic());
            if (entity == null) {
                notes.add("record " + record.ref() + " is on a topic outside the chain contract and was not evaluated");
                continue;
            }
            if (record.value() == null || !record.value().isObject()) {
                findings.add(new Finding(ContractReason.SCHEMA_VIOLATION, record.ref(), null, record.key(), "/",
                        "JSON object", "not a JSON object", "record value is not a JSON object"));
                continue;
            }
            for (EventSchemaRegistry.Violation violation : registry.validate(entity, record.value())) {
                findings.add(new Finding(ContractReason.SCHEMA_VIOLATION, record.ref(), record.text("eventId"), record.key(),
                        violation.pointer(), violation.expected(), violation.actual(),
                        EventSchemaRegistry.resourceFor(entity) + ": " + violation.message()));
            }
        }
    }

    private record Dedup(List<CapturedEvent> unique, int duplicates) {
    }

    private Dedup deduplicate(List<CapturedEvent> records, List<Finding> findings, List<String> notes) {
        Map<String, List<CapturedEvent>> byEventId = new LinkedHashMap<>();
        for (CapturedEvent record : records) {
            String eventId = record.text("eventId");
            byEventId.computeIfAbsent(eventId == null ? "no-event-id:" + record.ref() : eventId, id -> new ArrayList<>())
                    .add(record);
        }
        List<CapturedEvent> unique = new ArrayList<>();
        int duplicates = 0;
        for (List<CapturedEvent> group : byEventId.values()) {
            CapturedEvent first = group.get(0);
            unique.add(first);
            for (CapturedEvent other : group.subList(1, group.size())) {
                Difference difference;
                if (!first.topic().equals(other.topic())) {
                    difference = new Difference("record:topic", first.topic(), other.topic());
                } else if (!Objects.equals(first.key(), other.key())) {
                    difference = new Difference("record:key", first.key(), other.key());
                } else if (first.partition() != other.partition()) {
                    // Same key on another partition: per-key ordering can no longer hold, so it is not a plain redelivery.
                    difference = new Difference("record:partition", String.valueOf(first.partition()), String.valueOf(other.partition()));
                } else {
                    difference = firstDifference(first.value(), other.value(), "");
                }
                if (difference == null) {
                    duplicates++;
                    notes.add("redelivery of eventId=" + other.text("eventId") + " at " + other.ref() + " (first seen at "
                            + first.ref() + ") deduplicated by eventId");
                } else {
                    findings.add(new Finding(ContractReason.DUPLICATE_CONFLICT, other.ref(), other.text("eventId"), other.key(),
                            difference.pointer(), difference.expected(), difference.actual(),
                            "eventId already used by " + first.ref() + " for different content"));
                }
            }
        }
        return new Dedup(unique, duplicates);
    }

    /**
     * One-to-one matching: each 2xx write claims at most one unclaimed event of its promised type and key (preferring
     * the event whose PRODUCER span is a child of the write's SERVER span, then the same trace, then offset order).
     * Rejected writes look only at events no 2xx write claimed. Whatever is left on a chain topic for a chain key is
     * UNEXPECTED_EVENT.
     */
    private Map<HttpOutcome, CapturedEvent> checkHttpAgreement(ChainCapture capture, Map<String, String> topics,
                                                               Map<String, Entity> entityByTopic, List<CapturedEvent> unique,
                                                               List<JsonNode> spans, List<Finding> findings, List<String> notes) {
        Map<HttpOutcome, CapturedEvent> produced = new IdentityHashMap<>();
        Set<CapturedEvent> claimed = Collections.newSetFromMap(new IdentityHashMap<>());
        List<HttpOutcome> outcomes = capture.http() == null ? List.of() : capture.http();

        for (HttpOutcome http : outcomes) {
            if (!http.isSuccess()) {
                continue;
            }
            String topic = topics.get(http.entityType());
            String eventType = http.expectedEventType();
            List<CapturedEvent> candidates = candidates(unique, claimed, topic, http.entityId(), eventType);
            if (candidates.isEmpty()) {
                findings.add(new Finding(ContractReason.MISSING_EVENT, topic + "#" + http.entityId() + ":" + eventType, null,
                        http.entityId(), null, eventType, "not consumed", "HTTP " + http.status() + " " + http.method() + " "
                        + http.path() + " succeeded but no unclaimed " + eventType + " for key " + http.entityId()
                        + " was consumed from " + topic));
                continue;
            }
            CapturedEvent event = pick(candidates, http, spans);
            claimed.add(event);
            produced.put(http, event);
            if (!"DELETE".equalsIgnoreCase(http.method())) {
                Difference difference = firstDifference(http.responseBody(), event.value().get("payload"), "/payload");
                if (difference != null) {
                    findings.add(new Finding(ContractReason.HTTP_EVENT_MISMATCH, event.ref(), event.text("eventId"), event.key(),
                            difference.pointer(), difference.expected(), difference.actual(),
                            "event payload differs from the HTTP " + http.status() + " response body of " + http.method() + " " + http.path()));
                }
            }
        }

        for (HttpOutcome http : outcomes) {
            if (http.isSuccess()) {
                continue;
            }
            List<CapturedEvent> published = candidates(unique, claimed, topics.get(http.entityType()), http.entityId(),
                    http.expectedEventType());
            if (!published.isEmpty()) {
                CapturedEvent event = published.get(0);
                claimed.add(event);
                findings.add(new Finding(ContractReason.HTTP_EVENT_MISMATCH, event.ref(), event.text("eventId"), http.entityId(),
                        null, "no event", http.expectedEventType(),
                        "HTTP " + http.status() + " rejected " + http.method() + " " + http.path() + " but the event was published"));
            }
        }

        Set<String> chainKeys = new LinkedHashSet<>();
        outcomes.forEach(http -> chainKeys.add(http.entityId()));
        if (capture.chain() != null) {
            chainKeys.addAll(capture.chain().values());
        }
        for (CapturedEvent event : unique) {
            if (claimed.contains(event) || !entityByTopic.containsKey(event.topic())) {
                continue;
            }
            if (!chainKeys.contains(event.key())) {
                notes.add("record " + event.ref() + " has key " + event.key() + ", which is not part of this chain; not claimed");
                continue;
            }
            findings.add(new Finding(ContractReason.UNEXPECTED_EVENT, event.ref(), event.text("eventId"), event.key(),
                    "/eventType", "no event without a matching HTTP 2xx write", String.valueOf(event.text("eventType")),
                    "no HTTP 2xx write of this chain promised this event (each write claims exactly one event)"));
        }
        return produced;
    }

    private static List<CapturedEvent> candidates(List<CapturedEvent> unique, Set<CapturedEvent> claimed, String topic,
                                                  String key, String eventType) {
        return unique.stream()
                .filter(event -> !claimed.contains(event) && Objects.equals(event.topic(), topic)
                        && Objects.equals(event.key(), key) && Objects.equals(event.text("eventType"), eventType))
                .toList();
    }

    private static CapturedEvent pick(List<CapturedEvent> candidates, HttpOutcome http, List<JsonNode> spans) {
        Optional<TraceContext> request = TraceContext.parse(http.requestTraceparent());
        Optional<TraceContext> response = TraceContext.parse(http.responseTraceresponse());
        if (request.isPresent() && response.isPresent()) {
            String traceId = request.get().traceId();
            for (CapturedEvent candidate : candidates) {
                Optional<TraceContext> header = TraceContext.parse(candidate.header("traceparent"));
                JsonNode producer = header.map(h -> spanById(spans, traceId, h.spanId())).orElse(null);
                if (producer != null && response.get().spanId().equals(producer.path("parentSpanId").asText())) {
                    return candidate;
                }
            }
        }
        String requestTraceId = request.map(TraceContext::traceId).orElse(null);
        return candidates.stream()
                .filter(candidate -> Objects.equals(requestTraceId,
                        TraceContext.parse(candidate.header("traceparent")).map(TraceContext::traceId).orElse(null)))
                .findFirst().orElse(candidates.get(0));
    }

    private void checkChainLinks(ChainCapture capture, Map<String, String> topics, List<CapturedEvent> unique,
                                 List<Finding> findings) {
        Map<String, String> chain = capture.chain() == null ? Map.of() : capture.chain();
        String clientId = chain.get("clientId");
        String accountId = chain.get("accountId");
        String transactionId = chain.get("transactionId");

        for (CapturedEvent event : unique) {
            String envelopeId = event.text("entityId") != null ? event.text("entityId") : event.text("clientId");
            if (envelopeId != null && !envelopeId.equals(event.key())) {
                findings.add(new Finding(ContractReason.CHAIN_LINK_BROKEN, event.ref(), event.text("eventId"), event.key(),
                        event.text("entityId") != null ? "/entityId" : "/clientId", event.key(), envelopeId,
                        "envelope id differs from the Kafka record key (partitioning and per-key ordering rely on it)"));
            }
        }

        String accountCurrency = null;
        for (CapturedEvent event : eventsFor(unique, topics.get("ACCOUNT"), accountId)) {
            JsonNode payload = event.value().get("payload");
            if (payload == null) {
                continue;
            }
            expectLink(findings, event, payload, "clientId", clientId);
            if (payload.hasNonNull("currency")) {
                accountCurrency = payload.get("currency").asText();
            }
        }
        for (CapturedEvent event : eventsFor(unique, topics.get("TRANSACTION"), transactionId)) {
            JsonNode payload = event.value().get("payload");
            if (payload == null) {
                continue;
            }
            expectLink(findings, event, payload, "clientId", clientId);
            expectLink(findings, event, payload, "accountId", accountId);
            if (accountCurrency != null) {
                expectLink(findings, event, payload, "currency", accountCurrency);
            }
        }
    }

    private static List<CapturedEvent> eventsFor(List<CapturedEvent> unique, String topic, String key) {
        if (topic == null || key == null) {
            return List.of();
        }
        return unique.stream().filter(event -> topic.equals(event.topic()) && key.equals(event.key())).toList();
    }

    private static void expectLink(List<Finding> findings, CapturedEvent event, JsonNode payload, String field, String expected) {
        if (expected == null) {
            return;
        }
        String actual = payload.hasNonNull(field) ? payload.get(field).asText() : null;
        if (!expected.equals(actual)) {
            findings.add(new Finding(ContractReason.CHAIN_LINK_BROKEN, event.ref(), event.text("eventId"), event.key(),
                    "/payload/" + field, expected, actual == null ? "missing" : actual,
                    event.text("eventType") + " does not reference the chain's " + field));
        }
    }

    /** Computed on every record (before dedup), so a redelivery to another partition is visible too. */
    private static void notePartitionSplits(List<CapturedEvent> records, List<String> notes) {
        Map<String, Set<Integer>> partitionsByTopicKey = new LinkedHashMap<>();
        for (CapturedEvent event : records) {
            partitionsByTopicKey.computeIfAbsent(event.topic() + "|" + event.key(), k -> new LinkedHashSet<>()).add(event.partition());
        }
        partitionsByTopicKey.forEach((topicKey, partitions) -> {
            if (partitions.size() > 1) {
                notes.add("key " + topicKey + " appears on partitions " + partitions + ": no ordering guarantee across them");
            }
        });
    }

    private void checkPerKeyOrdering(List<CapturedEvent> unique, List<Finding> findings, List<String> notes) {
        Map<String, List<CapturedEvent>> byKey = new LinkedHashMap<>();
        for (CapturedEvent event : unique) {
            byKey.computeIfAbsent(event.topic() + "|" + event.partition() + "|" + event.key(), k -> new ArrayList<>()).add(event);
        }
        for (List<CapturedEvent> sequence : byKey.values()) {
            sequence.sort(Comparator.comparingLong(CapturedEvent::offset));
            CapturedEvent previous = null;
            Instant previousTimestamp = null;
            for (int index = 0; index < sequence.size(); index++) {
                CapturedEvent event = sequence.get(index);
                String eventType = String.valueOf(event.text("eventType"));
                Instant timestamp = parseInstant(event.text("timestamp"));
                if (previous != null) {
                    String previousType = String.valueOf(previous.text("eventType"));
                    if (eventType.endsWith("_CREATED")) {
                        findings.add(new Finding(ContractReason.OUT_OF_ORDER_PER_KEY, event.ref(), event.text("eventId"), event.key(),
                                "/eventType", "first event for key " + event.key(), eventType + " after " + previousType + " at " + previous.ref(),
                                "lifecycle order broken within the key's partition"));
                    } else if (previousType.endsWith("_DELETED")) {
                        findings.add(new Finding(ContractReason.OUT_OF_ORDER_PER_KEY, event.ref(), event.text("eventId"), event.key(),
                                "/eventType", "no event after " + previousType, eventType, "event published after the entity was deleted"));
                    }
                    if (timestamp != null && previousTimestamp != null && timestamp.isBefore(previousTimestamp)) {
                        findings.add(new Finding(ContractReason.OUT_OF_ORDER_PER_KEY, event.ref(), event.text("eventId"), event.key(),
                                "/timestamp", ">= " + previousTimestamp + " (" + previous.ref() + ")", timestamp.toString(),
                                "timestamps for one key must not go backwards in offset order"));
                    }
                }
                previous = event;
                previousTimestamp = timestamp != null ? timestamp : previousTimestamp;
            }
        }
        notes.add("ordering asserted per key within a partition only; cross-key and cross-topic arrival order was not asserted");
    }

    private Set<String> checkTraceContext(ChainCapture capture, Map<HttpOutcome, CapturedEvent> produced, List<JsonNode> spans,
                                          List<Finding> findings, List<String> traceChains) {
        Set<String> traceIds = new LinkedHashSet<>();
        for (HttpOutcome http : capture.http() == null ? List.<HttpOutcome>of() : capture.http()) {
            String httpRef = "http:" + http.method() + " " + http.path();
            Optional<TraceContext> request = TraceContext.parse(http.requestTraceparent());
            if (request.isEmpty()) {
                findings.add(new Finding(ContractReason.TRACE_CONTEXT_BROKEN, httpRef, null, http.entityId(), "header:traceparent",
                        "valid lowercase W3C traceparent", String.valueOf(http.requestTraceparent()),
                        "HTTP request carried no valid traceparent"));
                continue;
            }
            String traceId = request.get().traceId();
            traceIds.add(traceId);
            Optional<TraceContext> response = TraceContext.parse(http.responseTraceresponse());
            if (response.isEmpty() || !traceId.equals(response.get().traceId())) {
                findings.add(new Finding(ContractReason.TRACE_CONTEXT_BROKEN, httpRef, null, http.entityId(), "header:traceresponse",
                        traceId, response.map(TraceContext::traceId).orElse("missing"), "server did not continue the caller's trace"));
                continue;
            }
            CapturedEvent event = produced.get(http);
            if (event == null) {
                continue;
            }
            Optional<TraceContext> header = TraceContext.parse(event.header("traceparent"));
            if (header.isEmpty() || !traceId.equals(header.get().traceId())) {
                findings.add(new Finding(ContractReason.TRACE_CONTEXT_BROKEN, event.ref(), event.text("eventId"), event.key(),
                        "header:traceparent", traceId, header.map(TraceContext::traceId).orElse("missing"),
                        "Kafka record does not carry the HTTP request's trace"));
                continue;
            }
            String correlationId = event.text("correlationId");
            if (!traceId.equals(correlationId)) {
                findings.add(new Finding(ContractReason.TRACE_CONTEXT_BROKEN, event.ref(), event.text("eventId"), event.key(),
                        "/correlationId", traceId, correlationId == null ? "missing" : correlationId,
                        "envelope correlationId must equal the W3C trace id for header-unaware consumers"));
            }

            // One complete chain per 2xx write, live and replay alike: a capture without spans cannot prove it.
            JsonNode producer = spanById(spans, traceId, header.get().spanId());
            JsonNode server = producer == null ? null : spanById(spans, traceId, producer.path("parentSpanId").asText(null));
            JsonNode consumer = producer == null ? null : spans.stream()
                    .filter(span -> "CONSUMER".equals(span.path("kind").asText()) && traceId.equals(span.path("traceId").asText())
                            && producer.path("spanId").asText().equals(span.path("parentSpanId").asText()))
                    .findFirst().orElse(null);
            String problem = null;
            if (spans.isEmpty()) {
                problem = "no spans recorded, so HTTP -> SERVER -> PRODUCER -> CONSUMER cannot be verified";
            } else if (producer == null || !"PRODUCER".equals(producer.path("kind").asText())) {
                problem = "no PRODUCER span " + header.get().spanId() + " in trace " + traceId + " named by the record's traceparent";
            } else if (!event.topic().equals(producer.path("attributes").path("messaging.destination.name").asText())
                    || !Objects.equals(event.text("eventId"), producer.path("attributes").path("messaging.message.id").asText(null))) {
                problem = "PRODUCER span attributes name another destination or message id";
            } else if (server == null || !"SERVER".equals(server.path("kind").asText())
                    || !request.get().spanId().equals(server.path("parentSpanId").asText())) {
                problem = "PRODUCER span is not a child of a SERVER span (in this trace) whose parent is the HTTP request span";
            } else if (!response.get().spanId().equals(server.path("spanId").asText())) {
                problem = "traceresponse names span " + response.get().spanId() + " but the SERVER span that produced the event is "
                        + server.path("spanId").asText();
            } else if (consumer == null) {
                problem = "no CONSUMER span in this trace continues the PRODUCER span";
            }
            if (problem != null) {
                findings.add(new Finding(ContractReason.TRACE_CONTEXT_BROKEN, event.ref(), event.text("eventId"), event.key(),
                        "spans", "HTTP -> SERVER -> PRODUCER -> CONSUMER", "broken", problem));
                continue;
            }
            checkTimestampWindow(event, server, http, findings);
            traceChains.add(traceId + ": HTTP " + http.method() + " " + http.path() + " span=" + request.get().spanId()
                    + " -> SERVER span=" + server.path("spanId").asText()
                    + " -> PRODUCER span=" + producer.path("spanId").asText() + " (" + event.ref() + " eventId=" + event.text("eventId") + ")"
                    + " -> CONSUMER span=" + consumer.path("spanId").asText() + " (test capture consumer) -> report");
        }
        return traceIds;
    }

    /** The producer stamps the event while the SERVER span is open, on the same clock; allow 5 s either side. */
    private static void checkTimestampWindow(CapturedEvent event, JsonNode server, HttpOutcome http, List<Finding> findings) {
        Instant timestamp = parseInstant(event.text("timestamp"));
        Long start = parseNanos(server.path("startTimeUnixNano").asText(null));
        Long end = parseNanos(server.path("endTimeUnixNano").asText(null));
        if (timestamp == null || start == null || end == null) {
            return;
        }
        long eventNanos = timestamp.getEpochSecond() * 1_000_000_000L + timestamp.getNano();
        if (eventNanos < start - TIMESTAMP_TOLERANCE_NANOS || eventNanos > end + TIMESTAMP_TOLERANCE_NANOS) {
            findings.add(new Finding(ContractReason.HTTP_EVENT_MISMATCH, event.ref(), event.text("eventId"), event.key(), "/timestamp",
                    "within SERVER span " + server.path("spanId").asText() + " [" + toInstant(start) + ", " + toInstant(end) + "] +/- 5 s",
                    timestamp.toString(), "event timestamp is outside the SERVER span that handled " + http.method() + " " + http.path()));
        }
    }

    private static Long parseNanos(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Instant toInstant(long nanos) {
        return Instant.ofEpochSecond(nanos / 1_000_000_000L, nanos % 1_000_000_000L);
    }

    /** Span lookup within one trace: a span id alone is not enough. */
    private static JsonNode spanById(List<JsonNode> spans, String traceId, String spanId) {
        if (spanId == null || traceId == null) {
            return null;
        }
        return spans.stream().filter(span -> spanId.equals(span.path("spanId").asText()) && traceId.equals(span.path("traceId").asText()))
                .findFirst().orElse(null);
    }

    private static Instant parseInstant(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    record Difference(String pointer, String expected, String actual) {
    }

    /** First structural difference between expected and actual (numbers compared by value, types otherwise strict). */
    static Difference firstDifference(JsonNode expected, JsonNode actual, String pointer) {
        String here = pointer.isEmpty() ? "/" : pointer;
        if (expected == null || expected.isMissingNode()) {
            return actual == null || actual.isMissingNode() ? null : new Difference(here, "missing", describe(actual));
        }
        if (actual == null || actual.isMissingNode()) {
            return new Difference(here, describe(expected), "missing");
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0 ? null
                    : new Difference(here, describe(expected), describe(actual));
        }
        if (expected.getNodeType() != actual.getNodeType()) {
            return new Difference(here, describe(expected), describe(actual));
        }
        if (expected.isObject()) {
            Set<String> names = new LinkedHashSet<>();
            expected.fieldNames().forEachRemaining(names::add);
            actual.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                Difference difference = firstDifference(expected.get(name), actual.get(name), pointer + "/" + name);
                if (difference != null) {
                    return difference;
                }
            }
            return null;
        }
        if (expected.isArray()) {
            if (expected.size() != actual.size()) {
                return new Difference(here, expected.size() + " items", actual.size() + " items");
            }
            Iterator<JsonNode> left = expected.elements();
            Iterator<JsonNode> right = actual.elements();
            int index = 0;
            while (left.hasNext()) {
                Difference difference = firstDifference(left.next(), right.next(), pointer + "/" + index++);
                if (difference != null) {
                    return difference;
                }
            }
            return null;
        }
        return expected.equals(actual) ? null : new Difference(here, describe(expected), describe(actual));
    }

    private static String describe(JsonNode node) {
        if (node == null || node.isMissingNode()) {
            return "missing";
        }
        String type = node.isTextual() ? "string" : node.isIntegralNumber() ? "integer" : node.isNumber() ? "number"
                : node.isBoolean() ? "boolean" : node.isNull() ? "null" : node.isArray() ? "array" : "object";
        if (node.isContainerNode()) {
            return type;
        }
        String text = node.isTextual() ? "\"" + node.asText() + "\"" : node.asText();
        return type + " " + (text.length() > 40 ? text.substring(0, 40) + "..." : text);
    }
}
