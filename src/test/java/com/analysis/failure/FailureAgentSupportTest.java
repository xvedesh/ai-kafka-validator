package com.analysis.failure;

import com.analysis.ai.OpenAiCompatibleConfig;
import com.analysis.failure.model.FailureAnalysis;
import com.analysis.failure.model.FailureEvidence;
import com.analysis.failure.model.FixProposal;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Unit checks for the parser, fix proposer, rerun builder and the LLM opt-in gate. */
public class FailureAgentSupportTest {
    private static final Path ROOT = Path.of("").toAbsolutePath().normalize();

    @Test
    public void parserExtractsTheFirstFailedStepWithItsErrorAndRerunReference() throws Exception {
        Path project = Files.createTempDirectory("failure-parser");
        Path target = Files.createDirectories(project.resolve("target"));
        String cucumberJson = """
                [{"name":"Transaction API to Kafka event validation","uri":"file:src/test/resources/features/TransactionKafkaE2E.feature",
                  "elements":[{"type":"scenario","name":"Create transaction publishes Kafka event","line":6,
                    "tags":[{"name":"@Kafka"},{"name":"@KafkaCreateTransaction"}],
                    "steps":[
                      {"keyword":"Given ","name":"I send POST request to get Authorization Token","line":7,"result":{"status":"passed"}},
                      {"keyword":"And ","name":"I consume the entity Kafka event \\"TRANSACTION_CREATED\\"","line":11,
                       "match":{"location":"com.step_defs.EntityKafkaStepDefs.i_consume(java.lang.String)"},
                       "result":{"status":"failed","error_message":"java.lang.AssertionError: Timed out after 10000 ms"}},
                      {"keyword":"And ","name":"later step","line":12,"result":{"status":"skipped"}}]}]}]
                """;
        Files.writeString(target.resolve("cucumber.json"), cucumberJson, StandardCharsets.UTF_8);
        Files.writeString(target.resolve("rerun.txt"), "src/test/resources/features/TransactionKafkaE2E.feature:6",
                StandardCharsets.UTF_8);

        List<FailureEvidence> failures = new CucumberFailureParser(project).parse();
        Assert.assertEquals(failures.size(), 1);
        FailureEvidence failure = failures.get(0);
        Assert.assertEquals(failure.getScenarioName(), "Create transaction publishes Kafka event");
        Assert.assertEquals(failure.getFailedStepLine(), 11);
        Assert.assertEquals(failure.getErrorMessage(), "java.lang.AssertionError: Timed out after 10000 ms");
        Assert.assertEquals(failure.getFeatureUri(), "src/test/resources/features/TransactionKafkaE2E.feature");
        Assert.assertEquals(failure.getRerunReference(), "src/test/resources/features/TransactionKafkaE2E.feature:6");
        Assert.assertEquals(failure.getTags(), List.of("@Kafka", "@KafkaCreateTransaction"));
    }

    @Test
    public void parserReturnsNothingWithoutArtifacts() throws Exception {
        Assert.assertTrue(new CucumberFailureParser(Files.createTempDirectory("empty")).parse().isEmpty());
    }

    @Test
    public void fixProposerDistinguishesKeyMismatchFromNothingPublished() {
        FixProposer proposer = new FixProposer();
        FailureEvidence keyMismatch = FailureAnalyzerTest.evidence("s",
                "I consume the entity Kafka event \"ACCOUNT_CREATED\" from topic \"account-events\" for \"account\"",
                "Timed out ... key='A1' ... Inspected records: [key=A2,eventType=ACCOUNT_CREATED,offset=3]");
        List<FixProposal> keyFix = proposer.propose(FailureCategory.KAFKA_EVENT_NOT_FOUND, keyMismatch);
        Assert.assertEquals(keyFix.size(), 1);
        Assert.assertTrue(keyFix.get(0).getDescription().contains("business key did not match"));
        Assert.assertFalse(keyFix.get(0).hasFileEdit());

        FailureEvidence nothing = FailureAnalyzerTest.evidence("s",
                "I consume the entity Kafka event \"ACCOUNT_CREATED\" from topic \"account-events\" for \"account\"",
                "Timed out ... Inspected records: none");
        List<FixProposal> noneFix = proposer.propose(FailureCategory.KAFKA_EVENT_NOT_FOUND, nothing);
        Assert.assertTrue(noneFix.get(0).getDescription().startsWith("No events were found on the topic"));

        Assert.assertTrue(proposer.propose(FailureCategory.API_ASSERTION_FAILURE, nothing).isEmpty());
    }

    /**
     * Captured from a real run against mutant "skip-patch-put-events": the producer never published
     * ACCOUNT_PATCHED, and the only ACCOUNT_* records the consumer saw belonged to other entities created
     * by parallel scenarios. Proposing "expect ACCOUNT_CREATED instead" would weaken the test until it
     * passes on the regression. A test edit may only be proposed from same-key evidence.
     */
    @Test
    public void fixProposerNeverWeakensTheTestFromAnotherEntitysEvent() {
        FailureEvidence producerRegression = FailureAnalyzerTest.evidence("Patch account publishes Kafka event",
                "I consume the entity Kafka event \"ACCOUNT_PATCHED\" from topic \"account-events\" for \"account\"",
                "java.lang.AssertionError: Timed out after 10000 ms waiting for Kafka event on topic 'account-events' with "
                        + "key='A514316' and eventType='ACCOUNT_PATCHED'. Inspected records: "
                        + "[key=A700001,eventType=ACCOUNT_CREATED,offset=88, key=A700002,eventType=ACCOUNT_CREATED,offset=89]");
        List<FixProposal> fixes = new FixProposer().propose(FailureCategory.KAFKA_EVENT_NOT_FOUND, producerRegression);
        Assert.assertEquals(fixes.size(), 1);
        Assert.assertFalse(fixes.get(0).hasFileEdit(), "must not propose editing the expected event type: "
                + fixes.get(0).getDescription());
        Assert.assertTrue(fixes.get(0).getDescription().contains("server/kafkaPublisher.js"), fixes.get(0).getDescription());

        FailureEvidence renamedForSameKey = FailureAnalyzerTest.evidence("Patch account publishes Kafka event",
                "I consume the entity Kafka event \"ACCOUNT_PATCHED\" from topic \"account-events\" for \"account\"",
                "java.lang.AssertionError: Timed out after 10000 ms waiting for Kafka event on topic 'account-events' with "
                        + "key='A514316' and eventType='ACCOUNT_PATCHED'. Inspected records: "
                        + "[key=A700001,eventType=ACCOUNT_CREATED,offset=88, key=A514316,eventType=ACCOUNT_PATCHED_V2,offset=90]");
        List<FixProposal> renameFix = new FixProposer().propose(FailureCategory.KAFKA_EVENT_NOT_FOUND, renamedForSameKey);
        Assert.assertTrue(renameFix.get(0).hasFileEdit());
        Assert.assertEquals(renameFix.get(0).getProposedText(), "\"ACCOUNT_PATCHED_V2\"");
    }

    @Test
    public void rerunCommandPrefersScenarioTagsAndHonoursTheRuntimeBaseUri() {
        FailureAnalyzer analyzer = new FailureAnalyzer(ROOT);
        FailureAnalysis specific = analyzer.analyze(FailureAnalyzerTest.evidence("a", "step", "Timed out after",
                "@Kafka", "@KafkaTransactionData", "@KafkaCreateTransaction"));
        FailureAnalysis broadOnly = analyzer.analyze(FailureAnalyzerTest.evidence("b", "step", "Timed out after", "@ClientData"));

        String previous = System.getProperty("baseURI");
        System.setProperty("baseURI", "http://localhost:3300");
        try {
            String command = new RerunCommandBuilder(ROOT).build(List.of(specific));
            Assert.assertTrue(command.contains("-Dcucumber.filter.tags=\"@KafkaCreateTransaction\""), command);
            Assert.assertTrue(command.contains("-DbaseURI=http://localhost:3300"),
                    "the rerun command must target the server the run actually used: " + command);

            String fallback = new RerunCommandBuilder(ROOT).build(List.of(broadOnly));
            Assert.assertTrue(fallback.contains("-Dcucumber.filter.tags=\"@ClientData\""), fallback);
            Assert.assertNull(new RerunCommandBuilder(ROOT).build(List.of()));
        } finally {
            if (previous == null) {
                System.clearProperty("baseURI");
            } else {
                System.setProperty("baseURI", previous);
            }
        }
    }

    @Test
    public void llmSummaryNeedsAnExplicitOptInEvenWhenAKeyIsConfigured() {
        String[] keys = {"failure.llm.apiKey", "failure.llm.enabled"};
        String[] previous = {System.getProperty(keys[0]), System.getProperty(keys[1])};
        try {
            System.setProperty("failure.llm.apiKey", "sk-test-not-a-real-key");
            System.clearProperty("failure.llm.enabled");
            OpenAiCompatibleConfig gated = OpenAiCompatibleConfig.forFailureAnalysis();
            Assert.assertFalse(gated.isEnabled(), "a key alone must never enable a live call");
            Assert.assertEquals(gated.apiKey(), "", "the key must not even be read without the opt-in");
            Assert.assertTrue(gated.modeDescription().contains("not opted in"));

            System.setProperty("failure.llm.enabled", "true");
            OpenAiCompatibleConfig optedIn = OpenAiCompatibleConfig.forFailureAnalysis();
            Assert.assertTrue(optedIn.isEnabled());
            Assert.assertFalse(optedIn.toString().contains("sk-test-not-a-real-key"), "toString must redact the key");
        } finally {
            restore(keys[0], previous[0]);
            restore(keys[1], previous[1]);
        }
    }

    @Test
    public void disabledSummaryGeneratorMakesNoCallAndReturnsNull() {
        OpenAiCompatibleConfig disabled = new OpenAiCompatibleConfig("", "gpt-test", "http://127.0.0.1:9", 0.0, "OpenAI");
        FailureLlmSummaryGenerator generator = new FailureLlmSummaryGenerator(ROOT, disabled);
        FailureAnalysis analysis = new FailureAnalyzer(ROOT).analyze(
                FailureAnalyzerTest.evidence("s", "step", "Timed out after"));
        Assert.assertFalse(generator.isAvailable());
        Assert.assertNull(generator.tryGenerateSummary(List.of(analysis), "all"));
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
