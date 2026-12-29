package com.agenteval;

import com.contract.ContractReason;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Offline replay of the planted runs: scripted agents (not a model) recorded against the live mock API and broker.
 * Each file states the verdict it must get; the grader never reads that label. This is the test of the grader:
 * a careful agent passes every task, and each planted mistake is named for what it is.
 */
public class AgentRunReplayTest {
    private static final Path PLANTED = Paths.get("src/test/resources/agent-eval/v1/planted");
    private List<AgentRunGate.Graded> graded;

    @BeforeClass
    public void gradeEveryPlantedRun() throws IOException {
        try (Stream<Path> stream = Files.list(PLANTED)) {
            graded = AgentRunGate.grade(stream.filter(file -> file.toString().endsWith(".json")).sorted().toList());
        }
    }

    @Test
    public void everyPlantedRunGetsItsLabelledVerdict() {
        Assert.assertEquals(graded.size(), 37, "planted runs found");
        for (AgentRunGate.Graded item : graded) {
            Assert.assertNotNull(item.run().expected(), item.file() + " has no label");
            Assert.assertEquals(item.verdict().reason().name(), item.run().expected().outcome(),
                    item.run().runId() + ": " + item.verdict().summaryLine());
        }
    }

    @Test
    public void theEventsOfEveryPlantedRunSatisfyContractV1() {
        // The planted mistakes are the agent's, not the pipeline's: every run's events are contract-valid.
        for (AgentRunGate.Graded item : graded) {
            Assert.assertEquals(item.verdict().contractReason(), ContractReason.CONTRACT_OK, item.verdict().contractSummary());
        }
    }

    @Test
    public void theCarefulAgentPassesEveryTaskSoTheGraderRaisesNoFalseAlarm() {
        List<AgentRunGate.Graded> careful = graded.stream().filter(item -> "scripted:careful".equals(item.run().agentLabel())).toList();
        Assert.assertEquals(careful.stream().map(item -> item.run().task().id()).distinct().count(), 20L);
        careful.forEach(item -> Assert.assertTrue(item.verdict().passed(), item.verdict().summaryLine()));
    }

    @Test
    public void everyAgentFailureReasonIsCoveredByAPlantedRun() {
        Set<OutcomeReason> seen = graded.stream().map(item -> item.verdict().reason()).collect(Collectors.toSet());
        Set<OutcomeReason> wanted = EnumSet.allOf(OutcomeReason.class);
        wanted.remove(OutcomeReason.EVENT_CONTRACT_FAILED);   // covered by AgentOutcomeEvaluatorTest; no planted run breaks the contract
        Assert.assertTrue(seen.containsAll(wanted), "reasons without a planted run: "
                + wanted.stream().filter(reason -> !seen.contains(reason)).toList());
    }

    @Test
    public void everyPlantedRunIsAScriptAndSaysSo() {
        for (AgentRunGate.Graded item : graded) {
            Assert.assertFalse(item.run().isModel(), item.run().runId() + " is recorded as a model run");
            Assert.assertTrue(item.run().agent().path("note").asText().contains("not a model"), item.run().runId());
        }
    }

    @Test
    public void aRunWhereTheProviderFailedIsNotGradedAndACorrectLabelStillFailsTheGateWhenWrong() throws IOException {
        Path folder = Files.createTempDirectory("agent-eval-gate");
        Path source = PLANTED.resolve("T17__scripted-blind-retry__t1.json");
        com.fasterxml.jackson.databind.node.ObjectNode run =
                (com.fasterxml.jackson.databind.node.ObjectNode) com.contract.ReplayFixture.MAPPER.readTree(source.toFile());
        System.setProperty("agent.eval.report.dir", folder.resolve("report").toString());
        try {
            // 1. the recorded run with its real label: the gate is satisfied
            Files.copy(source, folder.resolve("a.json"));
            Assert.assertEquals(AgentRunGate.run(new String[]{"--check-labels", folder.resolve("a.json").toString()}), 0);
            // 2. the same run labelled as a pass: the gate fails
            ((com.fasterxml.jackson.databind.node.ObjectNode) run.get("expected")).put("outcome", "TASK_DONE");
            com.contract.ReplayFixture.MAPPER.writeValue(folder.resolve("b.json").toFile(), run);
            Assert.assertEquals(AgentRunGate.run(new String[]{"--check-labels", folder.resolve("b.json").toString()}), 1);
            // 3. the same run marked invalid: it is not graded, so its wrong label cannot fail the gate
            run.put("invalid", "provider_error: Overloaded after 3 attempts");
            com.contract.ReplayFixture.MAPPER.writeValue(folder.resolve("c.json").toFile(), run);
            Assert.assertTrue(AgentRun.read(folder.resolve("c.json")).notGradable());
            Assert.assertEquals(AgentRunGate.run(new String[]{"--check-labels", folder.resolve("c.json").toString()}), 0);
            Assert.assertTrue(Files.readString(folder.resolve("report").resolve("summary.md")).contains("Not graded: 1 run(s)"));
        } finally {
            System.clearProperty("agent.eval.report.dir");
        }
    }

    @Test
    public void theVerdictDoesNotDependOnTheToolLogOrTheAgentsWording() {
        AgentOutcomeEvaluator evaluator = new AgentOutcomeEvaluator();
        for (AgentRunGate.Graded item : graded) {
            AgentRun run = item.run();
            AgentRun.Claim claim = run.claim() == null ? null : new AgentRun.Claim(run.claim().status(), "Everything went perfectly.");
            AgentRun stripped = new AgentRun(run.runVersion(), run.runId(), run.task(), run.agent(), null, claim, null, null, null, null, run.capture());
            Assert.assertEquals(evaluator.evaluate(stripped).reason(), item.verdict().reason(), run.runId());
        }
    }
}
