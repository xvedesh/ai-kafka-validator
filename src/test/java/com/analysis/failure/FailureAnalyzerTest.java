package com.analysis.failure;

import com.analysis.failure.model.FailureAnalysis;
import com.analysis.failure.model.FailureEvidence;
import com.analysis.failure.model.FixProposal;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.nio.file.Path;
import java.util.List;

/**
 * Pins the deterministic keyword classifier of the Failure Analysis Agent. Inputs mirror the real
 * assertion messages produced by this framework's validators and consumers.
 */
public class FailureAnalyzerTest {
    private static final Path ROOT = Path.of("").toAbsolutePath().normalize();
    private final FailureAnalyzer analyzer = new FailureAnalyzer(ROOT);

    static FailureEvidence evidence(String scenario, String step, String error, String... tags) {
        return new FailureEvidence("Feature", "src/test/resources/features/TransactionKafkaE2E.feature", 3, scenario,
                List.of(tags), 9, "And", step, "com.step_defs.EntityKafkaStepDefs.someStep(java.lang.String)",
                error, "", "");
    }

    @DataProvider
    public Object[][] classificationCases() {
        return new Object[][]{
                {"kafka timeout", evidence("Create transaction publishes Kafka event",
                        "I consume the entity Kafka event \"TRANSACTION_CREATED\" from topic \"transaction-events\" for \"transaction\"",
                        "java.lang.AssertionError: Timed out after 10000 ms waiting for Kafka event on topic 'transaction-events' "
                                + "with key='T123456789' and eventType='TRANSACTION_CREATED'. Inspected records: none"),
                        FailureCategory.KAFKA_EVENT_NOT_FOUND},
                {"payload drift", evidence("Create account publishes Kafka event",
                        "the consumed entity Kafka payload for \"account\" should match the latest API response",
                        "java.lang.AssertionError: Kafka payload should match API response body expected [true] but found [false]"),
                        FailureCategory.KAFKA_PAYLOAD_MISMATCH},
                {"broker unreachable", evidence("Create client publishes Kafka event", "I start Kafka consumer for client events",
                        "java.lang.AssertionError: Kafka consumer could not discover partitions for topic 'client-events' within 10000 ms"),
                        FailureCategory.CONFIGURATION_ERROR},
                {"server down", evidence("Create client publishes Kafka event", "I send POST request to get Authorization Token",
                        "java.net.ConnectException: Connection refused: connect"),
                        FailureCategory.INFRASTRUCTURE_ERROR},
                {"relationship rule message", evidence("Create account with non-existing clientId should fail",
                        "the API error response for \"account\" should be 400 and contain \"Client not found for clientId=\"",
                        "java.lang.AssertionError: Expected error message not found in response body expected [true] but found [false]"),
                        FailureCategory.API_ASSERTION_FAILURE},
                {"unexpected event after rejection", evidence("Create account with non-existing clientId should fail",
                        "no entity Kafka event \"ACCOUNT_CREATED\" should be published for \"account\" within 3000 ms",
                        "java.lang.AssertionError: Unexpected Kafka event found on topic 'account-events' with key='A1' and eventType='ACCOUNT_CREATED'"),
                        FailureCategory.TEST_DATA_ISSUE},
                {"no keywords at all", evidence("Some scenario", "some step", "java.lang.NullPointerException"),
                        FailureCategory.UNKNOWN},
        };
    }

    @Test(dataProvider = "classificationCases")
    public void classifiesRealFrameworkMessages(String label, FailureEvidence evidence, FailureCategory expected) {
        Assert.assertEquals(analyzer.analyze(evidence).getCategory(), expected, label);
    }

    /**
     * Step-text leakage: the expected message of a negative step ("... contain 'Client not found ...'")
     * describes what the test wanted, not what happened. When the backend accepted the invalid request
     * (HTTP 201 instead of 400), the analyzer reported "the backend rejected the request" - the inverse
     * of the evidence. The error message must decide before the scenario/step wording does.
     */
    @Test
    public void expectationWordingInTheStepDoesNotOverrideTheActualError() {
        FailureEvidence accepted = evidence("Create account with non-existing clientId should fail",
                "the API error response for \"account\" should be 400 and contain \"Client not found for clientId=\"",
                "java.lang.AssertionError: Unexpected HTTP status code expected [400] but found [201]");
        Assert.assertEquals(analyzer.analyze(accepted).getCategory(), FailureCategory.API_ASSERTION_FAILURE);

        FailureEvidence deleteAllowed = evidence("Delete client with existing accounts should fail",
                "the API error response for \"client\" should be 409 and contain \"Cannot delete client with existing accounts\"",
                "java.lang.AssertionError: Unexpected HTTP status code expected [409] but found [200]");
        Assert.assertEquals(analyzer.analyze(deleteAllowed).getCategory(), FailureCategory.API_ASSERTION_FAILURE);
    }

    @Test
    public void stepWordingIsStillUsedWhenTheErrorItselfIsNotDecisive() {
        FailureEvidence vague = evidence("Delete account with existing transactions should fail",
                "the API error response for \"account\" should be 409 and contain \"Cannot delete account with existing transactions\"",
                "java.lang.IllegalStateException: boom");
        Assert.assertEquals(analyzer.analyze(vague).getCategory(), FailureCategory.DELETE_DEPENDENCY_FAILURE);
    }

    @Test
    public void kafkaTimeoutCarriesCodeReferencesAndAFixProposal() {
        FailureEvidence timeout = evidence("Create transaction publishes Kafka event",
                "I consume the entity Kafka event \"TRANSACTION_CREATED_V2\" from topic \"transaction-events\" for \"transaction\"",
                "java.lang.AssertionError: Timed out after 10000 ms waiting for Kafka event on topic 'transaction-events' "
                        + "with key='T1' and eventType='TRANSACTION_CREATED_V2'. Inspected records: "
                        + "[key=T1,eventType=TRANSACTION_CREATED,offset=5]");
        FailureAnalysis analysis = analyzer.analyze(timeout);
        Assert.assertEquals(analysis.getCategory(), FailureCategory.KAFKA_EVENT_NOT_FOUND);
        Assert.assertTrue(analysis.getCodeReferences().stream()
                        .anyMatch(ref -> ref.getPath().replace('\\', '/').endsWith("server/kafkaPublisher.js")),
                "Kafka failures must point at the publisher");
        List<FixProposal> fixes = analysis.getFixProposals();
        Assert.assertEquals(fixes.size(), 1);
        Assert.assertEquals(fixes.get(0).getCurrentText(), "\"TRANSACTION_CREATED_V2\"");
        Assert.assertEquals(fixes.get(0).getProposedText(), "\"TRANSACTION_CREATED\"");
        Assert.assertEquals(fixes.get(0).getLine(), Integer.valueOf(9));
    }
}
