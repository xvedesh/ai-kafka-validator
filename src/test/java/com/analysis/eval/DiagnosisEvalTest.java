package com.analysis.eval;

import com.fasterxml.jackson.databind.JsonNode;
import org.testng.Assert;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * Regression gate over the labeled diagnosis set (v1, n=16). The thresholds are the scorecard recorded when the
 * set was created: they stop the analyzer from getting worse; they are not a claim about unseen failures.
 */
public class DiagnosisEvalTest {
    private JsonNode scorecard;
    private final Map<String, JsonNode> systems = new HashMap<>();

    @BeforeClass
    public void runEval() throws IOException {
        scorecard = DiagnosisEval.run(Paths.get("").toAbsolutePath(), Paths.get(DiagnosisEval.DEFAULT_SET),
                Paths.get("target/diagnosis-eval-test"));
        scorecard.path("systems").forEach(system -> systems.put(system.path("name").asText(), system));
    }

    @Test
    public void everyCaseIsScoredByEverySystemAndNoModelIsCalled() {
        Assert.assertEquals(scorecard.path("cases").asInt(), 16);
        Assert.assertEquals(systems.keySet().size(), 3);
        Assert.assertTrue(scorecard.path("llmLane").asText().startsWith("not run"));
        Assert.assertTrue(Files.exists(Paths.get("target/diagnosis-eval-test/scorecard.md")));
    }

    @Test
    public void contractAwareAnalyzerDoesNotRegress() {
        JsonNode shipped = systems.get("analyzer-contract-aware");
        Assert.assertTrue(shipped.path("primaryCorrect").asInt() >= 13, shipped.toString());
        Assert.assertEquals(shipped.path("evidenceAt1").asInt(), shipped.path("evidenceCases").asInt(), shipped.toString());
        Assert.assertEquals(shipped.path("contractReasonCorrect").asInt(), shipped.path("contractCases").asInt());
    }

    @Test
    public void shippedAnalyzerBeatsBothComparisonPoints() {
        int shipped = systems.get("analyzer-contract-aware").path("primaryCorrect").asInt();
        Assert.assertTrue(shipped > systems.get("analyzer-pre-contract").path("primaryCorrect").asInt());
        Assert.assertTrue(shipped > systems.get("naive-keyword-baseline").path("primaryCorrect").asInt());
    }
}
