package com.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Rules not covered by a whole fixture, each exercised on an edited copy of the clean live capture. */
public class ChainContractEvaluatorTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ChainContractEvaluator evaluator = new ChainContractEvaluator();

    private static ChainCapture clean() throws IOException {
        return ReplayFixture.read(ContractReplayTest.FIXTURES.resolve("clean-chain.json")).capture();
    }

    private static ChainCapture withEvents(ChainCapture capture, List<CapturedEvent> events) {
        return new ChainCapture(capture.topics(), capture.chain(), capture.http(), events, capture.spans());
    }

    private static CapturedEvent edit(CapturedEvent event, java.util.function.Consumer<ObjectNode> change) {
        ObjectNode value = event.value().deepCopy();
        change.accept(value);
        return new CapturedEvent(event.topic(), event.partition(), event.offset(), event.key(), event.headers(), value);
    }

    private static int indexOf(ChainCapture capture, String eventType) {
        for (int i = 0; i < capture.events().size(); i++) {
            if (eventType.equals(capture.events().get(i).text("eventType"))) {
                return i;
            }
        }
        throw new AssertionError(eventType);
    }

    @Test
    public void schemaViolationOutranksTheHttpMismatchItAlsoCauses() throws IOException {
        ChainCapture capture = clean();
        List<CapturedEvent> events = new ArrayList<>(capture.events());
        int index = indexOf(capture, "TRANSACTION_CREATED");
        events.set(index, edit(events.get(index), value -> ((ObjectNode) value.get("payload"))
                .put("amount", value.get("payload").get("amount").asText())));
        ContractVerdict verdict = evaluator.evaluate(withEvents(capture, events));
        Assert.assertEquals(verdict.reason(), ContractReason.SCHEMA_VIOLATION);
        Assert.assertTrue(verdict.findings().stream().anyMatch(f -> f.reason() == ContractReason.HTTP_EVENT_MISMATCH));
        Assert.assertTrue(verdict.summaryLine().contains("also HTTP_EVENT_MISMATCH"), verdict.summaryLine());
    }

    @Test
    public void rejectedWriteThatStillPublishesIsAMismatch() throws IOException {
        ChainCapture capture = clean();
        List<HttpOutcome> http = new ArrayList<>(capture.http());
        HttpOutcome patch = http.get(3);
        http.set(3, new HttpOutcome(patch.step(), patch.method(), patch.path(), patch.entityType(), patch.entityId(), 400,
                patch.requestTraceparent(), patch.responseTraceresponse(), MAPPER.createObjectNode().put("message", "rejected")));
        ContractVerdict verdict = evaluator.evaluate(new ChainCapture(capture.topics(), capture.chain(), http,
                capture.events(), capture.spans()));
        Assert.assertEquals(verdict.reason(), ContractReason.HTTP_EVENT_MISMATCH, verdict.summaryLine());
    }

    @Test
    public void timestampsGoingBackwardsForOneKeyAreOutOfOrder() throws IOException {
        ChainCapture capture = clean();
        List<CapturedEvent> events = new ArrayList<>(capture.events());
        int index = indexOf(capture, "TRANSACTION_PATCHED");
        events.set(index, edit(events.get(index), value -> value.put("timestamp", "2020-01-01T00:00:00.000Z")));
        ContractVerdict verdict = evaluator.evaluate(withEvents(capture, events));
        Assert.assertEquals(verdict.reason(), ContractReason.OUT_OF_ORDER_PER_KEY);
        Assert.assertEquals(verdict.primaryFinding().pointer(), "/timestamp");
    }

    @Test
    public void eventsAfterDeleteForTheSameKeyAreOutOfOrder() throws IOException {
        ChainCapture capture = clean();
        List<CapturedEvent> events = new ArrayList<>(capture.events());
        int index = indexOf(capture, "TRANSACTION_CREATED");
        CapturedEvent created = events.get(index);
        CapturedEvent deleted = new CapturedEvent(created.topic(), created.partition(), created.offset() + 1, created.key(),
                created.headers(), edit(created, value -> {
            value.put("eventType", "TRANSACTION_DELETED");
            value.put("eventId", "00000000-0000-4000-8000-000000000001");
            value.remove("payload");
        }).value());
        int patched = indexOf(capture, "TRANSACTION_PATCHED");
        CapturedEvent original = events.get(patched);
        events.set(patched, new CapturedEvent(original.topic(), original.partition(), created.offset() + 2, original.key(),
                original.headers(), original.value()));
        events.add(deleted);
        ContractVerdict verdict = evaluator.evaluate(withEvents(capture, events));
        Assert.assertEquals(verdict.reason(), ContractReason.OUT_OF_ORDER_PER_KEY, verdict.summaryLine());
        Assert.assertTrue(verdict.primaryFinding().expected().startsWith("no event after TRANSACTION_DELETED"));
    }

    @Test
    public void correlationIdMustEqualTheTraceId() throws IOException {
        ChainCapture capture = clean();
        List<CapturedEvent> events = new ArrayList<>(capture.events());
        int index = indexOf(capture, "ACCOUNT_CREATED");
        events.set(index, edit(events.get(index), value -> value.put("correlationId", "0123456789abcdef0123456789abcdef")));
        ContractVerdict verdict = evaluator.evaluate(withEvents(capture, events));
        Assert.assertEquals(verdict.reason(), ContractReason.TRACE_CONTEXT_BROKEN);
        Assert.assertEquals(verdict.primaryFinding().pointer(), "/correlationId");
    }

    @Test
    public void producerSpanMustBeAChildOfTheServerSpanForTheRequest() throws IOException {
        ChainCapture capture = clean();
        List<JsonNode> spans = new ArrayList<>();
        for (JsonNode span : capture.spans()) {
            spans.add("SERVER".equals(span.path("kind").asText())
                    ? ((ObjectNode) span.deepCopy()).put("parentSpanId", "1111111111111111") : span);
        }
        ContractVerdict verdict = evaluator.evaluate(new ChainCapture(capture.topics(), capture.chain(), capture.http(),
                capture.events(), spans));
        Assert.assertEquals(verdict.reason(), ContractReason.TRACE_CONTEXT_BROKEN);
        Assert.assertTrue(verdict.traceChains().isEmpty());
    }

    @Test
    public void envelopeIdMustEqualTheRecordKey() throws IOException {
        ChainCapture capture = clean();
        List<CapturedEvent> events = new ArrayList<>(capture.events());
        int index = indexOf(capture, "ACCOUNT_CREATED");
        CapturedEvent account = events.get(index);
        events.set(index, new CapturedEvent(account.topic(), account.partition(), account.offset(), "A0000000",
                account.headers(), account.value()));
        ContractVerdict verdict = evaluator.evaluate(withEvents(capture, events));
        Assert.assertTrue(verdict.findings().stream().anyMatch(f -> f.reason() == ContractReason.CHAIN_LINK_BROKEN
                && "/entityId".equals(f.pointer())), verdict.findings().toString());
    }

    @Test
    public void accountMustReferenceTheChainClient() throws IOException {
        ChainCapture capture = clean();
        List<CapturedEvent> events = new ArrayList<>(capture.events());
        int index = indexOf(capture, "ACCOUNT_CREATED");
        events.set(index, edit(events.get(index), value -> ((ObjectNode) value.get("payload")).put("clientId", "someone-else")));
        List<HttpOutcome> http = new ArrayList<>();
        for (HttpOutcome outcome : capture.http()) {
            JsonNode body = outcome.responseBody();
            if ("ACCOUNT".equals(outcome.entityType())) {
                body = ((ObjectNode) body.deepCopy()).put("clientId", "someone-else");
            }
            http.add(new HttpOutcome(outcome.step(), outcome.method(), outcome.path(), outcome.entityType(), outcome.entityId(),
                    outcome.status(), outcome.requestTraceparent(), outcome.responseTraceresponse(), body));
        }
        ContractVerdict verdict = evaluator.evaluate(new ChainCapture(capture.topics(), capture.chain(), http, events, capture.spans()));
        Assert.assertEquals(verdict.reason(), ContractReason.CHAIN_LINK_BROKEN);
        Assert.assertEquals(verdict.primaryFinding().pointer(), "/payload/clientId");
    }

    @Test
    public void numbersCompareByValueAndTypesOtherwiseStrictly() {
        ObjectNode expected = MAPPER.createObjectNode().put("amount", 5);
        ObjectNode sameValue = MAPPER.createObjectNode();
        sameValue.set("amount", LongNode.valueOf(5L));
        Assert.assertNull(ChainContractEvaluator.firstDifference(expected, sameValue, ""));
        ObjectNode asString = MAPPER.createObjectNode().put("amount", "5");
        Assert.assertEquals(ChainContractEvaluator.firstDifference(expected, asString, "/payload").pointer(), "/payload/amount");
        ObjectNode extra = MAPPER.createObjectNode().put("amount", 5).put("extra", true);
        Assert.assertEquals(ChainContractEvaluator.firstDifference(expected, extra, "").pointer(), "/extra");
    }

    @Test
    public void maskingKeepsTypesSoTheVerdictIsUnchanged() throws IOException {
        ChainCapture capture = clean();
        ChainCapture masked = PersonalDataMask.mask(capture);
        Assert.assertEquals(evaluator.evaluate(masked).reason(), evaluator.evaluate(capture).reason());
        Map<String, Object> unmasked = new LinkedHashMap<>();
        unmasked.put("id", 7);
        unmasked.put("firstName", "Synthetic");
        unmasked.put("email", "synthetic@example.test");
        unmasked.put("address", Map.of("street", "1 Test Way"));
        JsonNode result = PersonalDataMask.maskClient(MAPPER.valueToTree(unmasked));
        Assert.assertEquals(result.get("id").asInt(), 7);
        Assert.assertEquals(result.get("firstName").asText(), PersonalDataMask.MASK);
        Assert.assertEquals(result.get("email").asText(), PersonalDataMask.MASK);
        Assert.assertEquals(result.get("address").get("street").asText(), PersonalDataMask.MASK);
    }

    @Test
    public void topicsWithoutAContractAreNotedInsteadOfCrashing() throws IOException {
        ChainCapture capture = clean();
        Map<String, String> topics = new LinkedHashMap<>(capture.topics());
        topics.put("PORTFOLIO", "portfolio-events");
        ContractVerdict verdict = evaluator.evaluate(new ChainCapture(topics, capture.chain(), capture.http(),
                capture.events(), capture.spans()));
        Assert.assertEquals(verdict.reason(), ContractReason.CONTRACT_OK);
        Assert.assertTrue(verdict.notes().stream().anyMatch(note -> note.contains("portfolio-events (PORTFOLIO) has no v1 contract")));
    }

    @Test
    public void eventsOutsideTheChainTopicsAreNotedNotEvaluated() throws IOException {
        ChainCapture capture = clean();
        List<CapturedEvent> events = new ArrayList<>(capture.events());
        events.add(new CapturedEvent("portfolio-events", 0, 1, "P1", Map.of(), MAPPER.createObjectNode().put("eventType", "X")));
        ContractVerdict verdict = evaluator.evaluate(withEvents(capture, events));
        Assert.assertEquals(verdict.reason(), ContractReason.CONTRACT_OK);
        Assert.assertTrue(verdict.notes().stream().anyMatch(note -> note.contains("portfolio-events/0@1")));
    }
}
