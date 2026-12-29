package com.agenteval;

import com.contract.ReplayFixture;
import com.fasterxml.jackson.databind.JsonNode;
import org.testng.Assert;
import org.testng.SkipException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Offline replay of the recorded runs of real models. Each recording folder holds the run files exactly as they
 * were written and a {@code verdicts.json} with the verdict every run was reported with. The test grades the runs
 * again, so a change to the grader cannot silently change what the published numbers mean. No model is called.
 */
public class ModelRunReplayTest {
    private static final Path ROOT = Paths.get("src/test/resources/agent-eval/v1/model-runs");
    private final Map<Path, JsonNode> recordings = new LinkedHashMap<>();

    @BeforeClass
    public void findRecordings() throws IOException {
        if (!Files.isDirectory(ROOT)) {
            return;
        }
        try (Stream<Path> stream = Files.list(ROOT)) {
            for (Path folder : stream.filter(Files::isDirectory).sorted().toList()) {
                Path verdicts = folder.resolve("verdicts.json");
                Assert.assertTrue(Files.exists(verdicts), "recording without verdicts.json: " + folder);
                recordings.put(folder, ReplayFixture.MAPPER.readTree(verdicts.toFile()));
            }
        }
    }

    @Test
    public void everyRecordedModelRunStillGetsTheVerdictItWasReportedWith() throws IOException {
        requireRecordings();
        for (Map.Entry<Path, JsonNode> recording : recordings.entrySet()) {
            List<Path> files = runFiles(recording.getKey());
            JsonNode reported = recording.getValue().get("runs");
            JsonNode notGraded = recording.getValue().get("notGraded");
            int graded = 0;
            for (Path file : files) {
                AgentRun run = AgentRun.read(file);
                if (run.notGradable()) {
                    Assert.assertTrue(contains(notGraded, run.runId()), run.runId() + " is invalid but not listed as not graded");
                    continue;
                }
                Assert.assertTrue(reported.has(run.runId()), "run without a reported verdict: " + run.runId());
                Assert.assertEquals(new AgentOutcomeEvaluator().evaluate(run).reason().name(), reported.get(run.runId()).asText(),
                        run.runId());
                graded++;
            }
            Assert.assertEquals(graded, reported.size(), "reported verdicts without a run file in " + recording.getKey());
        }
    }

    @Test
    public void everyRecordedModelRunSaysWhichModelActedUnderWhichPromptAndWhatItCost() throws IOException {
        requireRecordings();
        for (Path folder : recordings.keySet()) {
            for (Path file : runFiles(folder)) {
                AgentRun run = AgentRun.read(file);
                JsonNode agent = run.agent();
                Assert.assertTrue(run.isModel(), run.runId());
                Assert.assertEquals(file.getParent().getFileName().toString(), agent.path("name").asText(), run.runId());
                Assert.assertEquals(agent.path("promptSha256").asText().length(), 64, run.runId());
                Assert.assertFalse(agent.path("effort").asText().isEmpty(), run.runId());
                if (agent.has("skill")) {
                    // A run with a skill says which one, pins its text, and never shares an id or a report row
                    // with a run of the same model without it.
                    Assert.assertEquals(agent.path("skillSha256").asText().length(), 64, run.runId());
                    Assert.assertTrue(run.runId().contains("+" + agent.path("skill").asText() + "__"), run.runId());
                    Assert.assertTrue(run.agentLabel().endsWith("+" + agent.path("skill").asText()), run.runId());
                }
                Assert.assertTrue(run.usage().path("requests").asInt() > 0, run.runId());
                if (!run.notGradable()) {
                    // Exactly the requested model answered every request of the run (no fallback, no substitution).
                    Assert.assertEquals(agent.path("servedBy").size(), 1, run.runId());
                    Assert.assertEquals(agent.path("servedBy").get(0).asText(), agent.path("name").asText(), run.runId());
                }
            }
        }
    }

    @Test
    public void aModelRunCarriesNoLabelBecauseNobodyKnewItsOutcomeInAdvance() throws IOException {
        requireRecordings();
        for (Path folder : recordings.keySet()) {
            for (Path file : runFiles(folder)) {
                Assert.assertNull(AgentRun.read(file).expected(), file.toString());
            }
        }
    }

    private void requireRecordings() {
        if (recordings.isEmpty()) {
            throw new SkipException("no recorded model runs in " + ROOT);
        }
    }

    private static List<Path> runFiles(Path recording) throws IOException {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> models = Files.list(recording)) {
            for (Path model : models.filter(Files::isDirectory).sorted().toList()) {
                try (Stream<Path> runs = Files.list(model)) {
                    runs.filter(file -> file.toString().endsWith(".json")).sorted().forEach(files::add);
                }
            }
        }
        Assert.assertFalse(files.isEmpty(), "recording without run files: " + recording);
        return files;
    }

    private static boolean contains(JsonNode array, String value) {
        if (array != null) {
            for (JsonNode item : array) {
                if (value.equals(item.asText())) {
                    return true;
                }
            }
        }
        return false;
    }
}
