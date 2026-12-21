package com.step_defs;

import com.api.BaseTest;
import com.contract.CapturedEvent;
import com.contract.ChainCapture;
import com.contract.ChainContractEvaluator;
import com.contract.ContractReport;
import com.contract.ContractVerdict;
import com.contract.HttpOutcome;
import com.contract.PersonalDataMask;
import com.contract.ReplayFixture;
import com.contract.TraceContext;
import com.contract.live.ChainEventCapture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.kafka.KafkaConfig;
import com.utils.TestLogger;
import io.cucumber.java.After;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import io.restassured.response.Response;
import org.testng.Assert;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.restassured.RestAssured.given;

/**
 * Live event contract verification of the client -> account -> transaction chain against the real local broker.
 * The same capture is written in replay format so the offline {@code ReplayGate} reproduces the verdict.
 */
public class EventContractStepDefs {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path LIVE_DIR = Paths.get(System.getProperty("event.contract.live.dir", "target/event-contract/live"));

    private final Map<String, String> topics = new LinkedHashMap<>();
    private final Map<String, String> chain = new LinkedHashMap<>();
    private final List<HttpOutcome> http = new ArrayList<>();
    private final List<JsonNode> testSpans = new ArrayList<>();
    private final Set<String> personalValues = new LinkedHashSet<>();
    private ChainEventCapture capture;
    private TraceContext root;

    @Given("I start an event contract capture for the client, account and transaction topics")
    public void i_start_an_event_contract_capture() {
        topics.put("CLIENT", KafkaConfig.getClientEventsTopic());
        topics.put("ACCOUNT", KafkaConfig.getAccountEventsTopic());
        topics.put("TRANSACTION", KafkaConfig.getTransactionEventsTopic());
        capture = new ChainEventCapture(List.copyOf(topics.values()));
        root = TraceContext.newRoot();
        TestLogger.log("Event contract chain trace " + root.traceId() + " starting at offsets " + capture.startOffsets());
    }

    @When("I run the client account transaction chain through the API with W3C trace context")
    public void i_run_the_chain_with_trace_context() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String clientId = UUID.randomUUID().toString();
        String accountId = "A" + random.nextLong(1_000_000L, 10_000_000L);
        String transactionId = "T" + random.nextLong(1_000_000_000L, 10_000_000_000L);
        chain.put("clientId", clientId);
        chain.put("accountId", accountId);
        chain.put("transactionId", transactionId);

        ObjectNode client = MAPPER.createObjectNode();
        client.put("id", clientId);
        client.put("firstName", "Synthetic" + random.nextInt(1000, 10000));
        client.put("lastName", "Chain" + random.nextInt(1000, 10000));
        client.put("email", "contract.chain." + random.nextInt(1000, 10000) + "@example.test");
        client.put("phone", "000-000-" + random.nextInt(1000, 10000));
        ObjectNode address = client.putObject("address");
        address.put("street", random.nextInt(1, 999) + " Synthetic Way");
        address.put("city", "Testville");
        address.put("state", "NA");
        address.put("zipCode", "00000");
        for (String field : List.of("firstName", "lastName", "email", "phone")) {
            personalValues.add(client.get(field).asText());
        }
        personalValues.add(address.get("street").asText());

        ObjectNode account = MAPPER.createObjectNode();
        account.put("id", accountId);
        account.put("clientId", clientId);
        account.put("type", "Savings");
        account.put("balance", random.nextInt(0, 1_000_000));
        account.put("currency", "USD");
        account.put("creationDate", LocalDate.now().toString());

        ObjectNode transaction = MAPPER.createObjectNode();
        transaction.put("id", transactionId);
        transaction.put("clientId", clientId);
        transaction.put("accountId", accountId);
        transaction.put("date", LocalDate.now().toString());
        transaction.put("type", "Deposit");
        transaction.put("amount", random.nextInt(1, 100_000));
        transaction.put("currency", "USD");

        ObjectNode patch = MAPPER.createObjectNode();
        patch.put("amount", random.nextInt(1, 100_000));

        send("create client", "POST", "/clients", "CLIENT", clientId, client, 201);
        send("create account", "POST", "/accounts", "ACCOUNT", accountId, account, 201);
        send("create transaction", "POST", "/transactions", "TRANSACTION", transactionId, transaction, 201);
        send("patch transaction amount", "PATCH", "/transactions/" + transactionId, "TRANSACTION", transactionId, patch, 200);
    }

    @Then("the captured chain should satisfy event contract v1")
    public void the_captured_chain_should_satisfy_event_contract_v1() {
        Set<String> expected = new LinkedHashSet<>();
        http.stream().filter(HttpOutcome::isSuccess)
                .forEach(outcome -> expected.add(topics.get(outcome.entityType()) + "|" + outcome.entityId() + "|" + outcome.expectedEventType()));
        List<CapturedEvent> events = capture.captureUntil(Set.copyOf(chain.values()),
                seen -> seen.stream().map(event -> event.topic() + "|" + event.key() + "|" + event.text("eventType"))
                        .collect(java.util.stream.Collectors.toSet()).containsAll(expected),
                KafkaConfig.getConsumerTimeoutMs());

        List<JsonNode> spans = new ArrayList<>(testSpans);
        spans.addAll(fetchServerSpans(root.traceId()));
        spans.addAll(capture.consumerSpans());
        assertSpansCarryNoPersonalData(spans);

        ChainCapture live = new ChainCapture(Map.copyOf(topics), Map.copyOf(chain), List.copyOf(http), events, spans);
        ChainContractEvaluator evaluator = new ChainContractEvaluator();
        // The unmasked capture is authoritative. The stored copy is masked with a per-capture salted hash that keeps
        // equality, and it must evaluate to the same verdict, so `ReplayGate <live capture>` reproduces it offline.
        ContractVerdict verdict = evaluator.evaluate(live);
        ChainCapture stored = PersonalDataMask.mask(live);
        ContractVerdict storedVerdict = evaluator.evaluate(stored);
        if (!storedVerdict.signature().equals(verdict.signature())) {
            throw new AssertionError("PERSONAL DATA MASK CHANGED THE VERDICT: unmasked " + verdict.signature()
                    + " vs stored " + storedVerdict.signature());
        }

        String name = "chain-" + root.traceId();
        Path capturePath = LIVE_DIR.resolve(name + ".json");
        try {
            new ReplayFixture("1", "live-chain", "Live capture of the client -> account -> transaction chain",
                    null, provenance(verdict), null, stored).write(capturePath);
            ContractReport.write(LIVE_DIR, name, capturePath.toString(), verdict);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        TestLogger.attach(verdict.summaryLine() + System.lineSeparator()
                + String.join(System.lineSeparator(), verdict.traceChains()) + System.lineSeparator()
                + "capture=" + capturePath.toString().replace('\\', '/'), "Event contract verdict");
        TestLogger.log(verdict.summaryLine());

        if (!verdict.passed()) {
            throw new AssertionError(verdict.failureMessage(capturePath.toString()));
        }
    }

    @After(value = "@EventContract", order = 20000)
    public void closeCapture() {
        if (capture != null) {
            capture.close();
        }
    }

    private void send(String step, String method, String path, String entityType, String entityId, JsonNode body, int expectedStatus) {
        TraceContext span = root.child();
        long start = System.currentTimeMillis() * 1_000_000L;
        Response response = given()
                .headers(BaseTest.returnAuthHeaders())
                .header("traceparent", span.toTraceparent())
                .body(body.toString())
                .when()
                .request(method, BaseTest.baseURI + path);
        JsonNode responseBody;
        try {
            responseBody = MAPPER.readTree(response.getBody().asString());
        } catch (Exception notJson) {
            responseBody = MAPPER.getNodeFactory().textNode(response.getBody().asString());
        }
        http.add(new HttpOutcome(step, method, path, entityType, entityId, response.statusCode(), span.toTraceparent(),
                response.getHeader("traceresponse"), responseBody));
        testSpans.add(clientSpan(span, method, path, response.statusCode(), start));
        TestLogger.attach(method + " " + path + " -> " + response.statusCode() + System.lineSeparator()
                + "traceparent=" + span.toTraceparent() + System.lineSeparator()
                + "traceresponse=" + response.getHeader("traceresponse"), "HTTP " + step);
        Assert.assertEquals(response.statusCode(), expectedStatus, "Unexpected HTTP status code for " + step);
    }

    private JsonNode clientSpan(TraceContext span, String method, String path, int status, long startNanos) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("traceId", span.traceId());
        node.put("spanId", span.spanId());
        node.put("parentSpanId", root.spanId());
        node.put("name", method);
        node.put("kind", "CLIENT");
        node.put("startTimeUnixNano", String.valueOf(startNanos));
        node.put("endTimeUnixNano", String.valueOf(System.currentTimeMillis() * 1_000_000L));
        ObjectNode attributes = node.putObject("attributes");
        attributes.put("http.request.method", method);
        attributes.put("url.path", path);
        attributes.put("http.response.status_code", status);
        node.putObject("resource").put("service.name", "ai-kafka-validator-contract-tests");
        node.put("schemaUrl", "https://opentelemetry.io/schemas/1.30.0");
        return node;
    }

    private List<JsonNode> fetchServerSpans(String traceId) {
        Response response = given().headers(BaseTest.returnAuthHeaders()).when().get(BaseTest.baseURI + "/__traces/" + traceId);
        if (response.statusCode() != 200) {
            TestLogger.log("Server spans unavailable for trace " + traceId + ": HTTP " + response.statusCode());
            return List.of();
        }
        try {
            List<JsonNode> spans = new ArrayList<>();
            MAPPER.readTree(response.getBody().asString()).path("spans").forEach(spans::add);
            return spans;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void assertSpansCarryNoPersonalData(List<JsonNode> spans) {
        for (JsonNode span : spans) {
            span.path("attributes").fields().forEachRemaining(attribute -> {
                String key = attribute.getKey().toLowerCase(Locale.ROOT);
                String value = attribute.getValue().asText();
                if (key.contains("body") || key.contains("authorization") || key.contains("payload")
                        || personalValues.stream().anyMatch(value::contains)) {
                    throw new AssertionError("TRACE PRIVACY VIOLATION: span " + span.path("spanId").asText()
                            + " attribute " + attribute.getKey() + " carries request or payload data");
                }
            });
        }
    }

    private JsonNode provenance(ContractVerdict liveVerdict) {
        ObjectNode provenance = MAPPER.createObjectNode();
        provenance.put("source", "live local broker run");
        provenance.put("capturedAt", Instant.now().toString());
        provenance.put("baseURI", BaseTest.baseURI);
        provenance.put("bootstrapServers", KafkaConfig.getBootstrapServers());
        provenance.put("traceId", root.traceId());
        provenance.set("startOffsets", MAPPER.valueToTree(capture.startOffsets()));
        provenance.put("personalFields", "masked for storage with a " + PersonalDataMask.METHOD
                + "; the live verdict was computed on the unmasked capture and equals the masked one");
        provenance.set("liveVerdictSignature", MAPPER.valueToTree(liveVerdict.signature()));
        Response health = given().when().get(BaseTest.baseURI + "/health");
        if (health.statusCode() == 200) {
            JsonNode node;
            try {
                node = MAPPER.readTree(health.getBody().asString());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            provenance.set("serverEventSchemaVersion", node.path("eventSchemaVersion"));
            provenance.set("serverSeededFault", node.path("seededFault"));
        }
        return provenance;
    }
}
