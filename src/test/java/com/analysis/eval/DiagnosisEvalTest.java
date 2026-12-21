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
        Assert.assertEquals(systems.keySet().size(), 5);
        Assert.assertTrue(scorecard.path("llmLane").asText().startsWith("not run"));
        Assert.assertTrue(Files.exists(Paths.get("target/diagnosis-eval-test/scorecard.md")));
    }

    @Test
    public void contractAwareAnalyzerDoesNotRegress() {
        JsonNode shipped = systems.get("analyzer-shipped");
        Assert.assertTrue(shipped.path("primaryCorrect").asInt() >= 13, shipped.toString());
        Assert.assertEquals(shipped.path("evidenceAt1").asInt(), shipped.path("evidenceCases").asInt(), shipped.toString());
        Assert.assertEquals(shipped.path("contractReasonCorrect").asInt(), shipped.path("contractCases").asInt());
    }

    @Test
    public void shippedAnalyzerBeatsEveryComparisonPoint() {
        int shipped = systems.get("analyzer-shipped").path("primaryCorrect").asInt();
        for (String other : new String[]{"naive-keyword", "naive-keyword+contract", "analyzer-pre-task2", "analyzer-without-contract-rule"}) {
            Assert.assertTrue(shipped > systems.get(other).path("primaryCorrect").asInt(), other);
        }
    }

    @Test
    public void contractReasonIsParsingThatAnyLineReaderGets() {
        // Disclosed in the scorecard: reading the evaluator's own line is enough for the contract-reason score.
        Assert.assertEquals(systems.get("naive-keyword+contract").path("contractReasonCorrect").asInt(),
                systems.get("analyzer-shipped").path("contractReasonCorrect").asInt());
        Assert.assertEquals(systems.get("analyzer-pre-task2").path("evidenceAt1").asInt(), 0, "no citation feature before Task 2");
    }
}
