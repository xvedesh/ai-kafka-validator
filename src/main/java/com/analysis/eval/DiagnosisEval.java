package com.analysis.eval;

import com.analysis.ai.rag.ProjectChunk;
import com.analysis.ai.rag.ProjectKnowledgeBase;
import com.analysis.ai.rag.RetrievalService;
import com.analysis.failure.FailureAnalyzer;
import com.analysis.failure.FailureCategory;
import com.analysis.failure.FailureLlmSummaryGenerator;
import com.analysis.failure.model.FailureAnalysis;
import com.analysis.failure.model.FailureEvidence;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Scores the Failure Analysis Agent on a versioned labeled set of failure traces. Fully offline and
 * deterministic: no model is called. What is measured, and by what:
 * <ul>
 *   <li>primary diagnosis (category) - rule-based classifier in {@link FailureAnalyzer}; no LLM involvement;</li>
 *   <li>contract reason and cited event evidence - regular expressions in {@code EventEvidenceExtractor}. The
 *       contract reason is the analyzer reading the evaluator's own {@code EVENT CONTRACT FAILED: <REASON>} line, so
 *       it measures parsing, not diagnosis; the {@code naive-keyword+contract} system shows that;</li>
 *   <li>retrieval hit@3 - keyword retrieval ({@link RetrievalService}) that would feed the opt-in LLM prompt.</li>
 * </ul>
 * The optional LLM summary (free text) is not part of any score and is reported as "not run".
 *
 * <pre>DiagnosisEval [labeled-set.json] [output-dir]</pre>
 */
public final class DiagnosisEval {
    public static final String DEFAULT_SET = "src/test/resources/diagnosis-eval/v1/labeled-failures.json";
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private DiagnosisEval() {
    }

    public static void main(String[] args) throws IOException {
        Path set = Paths.get(args.length > 0 ? args[0] : DEFAULT_SET);
        Path out = Paths.get(args.length > 1 ? args[1] : "target/diagnosis-eval");
        JsonNode scorecard = run(Paths.get("").toAbsolutePath(), set, out);
        scorecard.path("systems").forEach(system -> System.out.println("[diagnosis-eval] " + system.path("name").asText()
                + ": primary " + system.path("primaryCorrect").asInt() + "/" + system.path("cases").asInt()
                + ", evidence@1 " + system.path("evidenceAt1").asInt() + "/" + system.path("evidenceCases").asInt()
                + ", contract reason " + system.path("contractReasonCorrect").asInt() + "/" + system.path("contractCases").asInt()));
        System.out.println("[diagnosis-eval] retrieval hit@3 " + scorecard.path("retrieval").path("hits").asInt() + "/"
                + scorecard.path("retrieval").path("cases").asInt() + " (keyword retrieval, contract-aware query)");
        System.out.println("[diagnosis-eval] LLM lane: " + scorecard.path("llmLane").asText());
        System.out.println("[diagnosis-eval] scorecard: " + out.resolve("scorecard.md").toString().replace('\\', '/'));
    }

    private interface DiagnosisSystem {
        String name();

        String description();

        Diagnosis diagnose(FailureEvidence evidence);
    }

    private record Diagnosis(FailureCategory category, String contractReason, List<String> citedEvents, FailureAnalysis analysis) {
    }

    public static JsonNode run(Path projectRoot, Path labeledSet, Path outputDir) throws IOException {
        JsonNode set = MAPPER.readTree(labeledSet.toFile());
        FailureAnalyzer shipped = new FailureAnalyzer(projectRoot, true, true);
        FailureAnalyzer withoutContractRule = new FailureAnalyzer(projectRoot, false, true);
        FailureAnalyzer preTask2 = new FailureAnalyzer(projectRoot, false, false);
        NaiveKeywordBaseline naive = NaiveKeywordBaseline.plain();
        NaiveKeywordBaseline naiveContract = NaiveKeywordBaseline.withContractKeyword();
        List<DiagnosisSystem> systems = List.of(
                system("naive-keyword", "one keyword table over scenario+step+error, first hit wins; cites every topic/partition@offset token",
                        evidence -> new Diagnosis(naive.classify(evidence), naive.contractReason(evidence), naive.citedEvents(evidence), null)),
                system("naive-keyword+contract", "naive-keyword plus \"event contract failed\" checked first and the reason read from that line by one regex",
                        evidence -> new Diagnosis(naiveContract.classify(evidence), naiveContract.contractReason(evidence),
                                naiveContract.citedEvents(evidence), null)),
                analyzer("analyzer-pre-task2", "FailureAnalyzer as before Task 2: no contract rule and no event citation, so its cited-event "
                        + "and contract-reason scores are 0 by construction", preTask2),
                analyzer("analyzer-without-contract-rule", "shipped analyzer minus the one contract string match (EventEvidenceExtractor still on); "
                        + "isolates what that single line contributes to the category score", withoutContractRule),
                analyzer("analyzer-shipped", "FailureAnalyzer as shipped: contract rule + EventEvidenceExtractor", shipped));

        RetrievalService retrieval = new RetrievalService(new ProjectKnowledgeBase(projectRoot).load());

        ObjectNode scorecard = MAPPER.createObjectNode();
        scorecard.put("labelSet", labeledSet.toString().replace('\\', '/'));
        scorecard.put("labelSetVersion", set.path("labelSetVersion").asText());
        scorecard.put("cases", set.path("cases").size());
        Map<String, Integer> provenance = new LinkedHashMap<>();
        set.path("cases").forEach(item -> provenance.merge(item.path("provenance").asText().split(":")[0], 1, Integer::sum));
        scorecard.set("provenance", MAPPER.valueToTree(provenance));
        scorecard.put("llmLane", "not run - the LLM summary is opt-in (-Dfailure.llm.enabled=true) and never decides the category; "
                + "awaiting approval for model spend");
        scorecard.put("labelingRule", set.path("labelingRule").asText());
        scorecard.put("contractReasonNote", "the contract reason is read from the evaluator's own 'EVENT CONTRACT FAILED: <REASON>' line "
                + "by one regular expression; any system that reads that line gets it (naive-keyword+contract), so it measures parsing, not diagnosis");
        Map<String, Integer> contractProvenance = new LinkedHashMap<>();
        set.path("cases").forEach(item -> {
            if (item.path("label").hasNonNull("contractReason")) {
                contractProvenance.merge(item.path("provenance").asText().split(":")[0], 1, Integer::sum);
            }
        });
        scorecard.set("contractCaseProvenance", MAPPER.valueToTree(contractProvenance));
        ArrayNode systemResults = scorecard.putArray("systems");
        ArrayNode perCase = scorecard.putArray("perCase");
        Map<String, ObjectNode> caseRows = new LinkedHashMap<>();

        for (DiagnosisSystem system : systems) {
            int primary = 0;
            int evidenceCases = 0;
            int evidenceAt1 = 0;
            int evidenceAll = 0;
            int contractCases = 0;
            int contractReason = 0;
            ArrayNode misses = MAPPER.createArrayNode();
            for (JsonNode item : set.path("cases")) {
                FailureEvidence evidence = toEvidence(item);
                Diagnosis diagnosis = system.diagnose(evidence);
                JsonNode label = item.path("label");
                FailureCategory expected = FailureCategory.valueOf(label.path("category").asText());
                boolean categoryOk = diagnosis.category() == expected;
                primary += categoryOk ? 1 : 0;
                if (!categoryOk) {
                    misses.add(item.path("id").asText() + ": expected " + expected + ", got " + diagnosis.category());
                }
                List<String> expectedRefs = new ArrayList<>();
                label.path("evidence").forEach(ref -> expectedRefs.add(ref.asText()));
                Boolean at1 = null;
                if (!expectedRefs.isEmpty()) {
                    evidenceCases++;
                    at1 = !diagnosis.citedEvents().isEmpty() && diagnosis.citedEvents().get(0).equals(expectedRefs.get(0));
                    evidenceAt1 += at1 ? 1 : 0;
                    evidenceAll += diagnosis.citedEvents().containsAll(expectedRefs) ? 1 : 0;
                }
                Boolean reasonOk = null;
                if (label.hasNonNull("contractReason")) {
                    contractCases++;
                    reasonOk = label.path("contractReason").asText().equals(diagnosis.contractReason());
                    contractReason += reasonOk ? 1 : 0;
                }
                ObjectNode row = caseRows.computeIfAbsent(item.path("id").asText(), id -> {
                    ObjectNode node = MAPPER.createObjectNode();
                    node.put("id", id);
                    node.put("provenance", item.path("provenance").asText().split(":")[0]);
                    node.put("label", expected.name() + (label.hasNonNull("contractReason") ? "/" + label.path("contractReason").asText() : ""));
                    return node;
                });
                row.put(system.name(), diagnosis.category() + (diagnosis.contractReason() == null ? "" : "/" + diagnosis.contractReason())
                        + (categoryOk ? " ok" : " MISS") + (at1 == null ? "" : at1 ? " evidence-ok" : " evidence-miss"));
                if ("analyzer-shipped".equals(system.name()) && item.hasNonNull("expectedSourceFile")) {
                    List<ProjectChunk> chunks = retrieval.retrieve(FailureLlmSummaryGenerator.retrievalQuery(diagnosis.analysis()), 3);
                    String expectedFile = item.path("expectedSourceFile").asText();
                    boolean hit = chunks.stream().anyMatch(chunk -> chunk.path().replace('\\', '/').endsWith(expectedFile));
                    row.put("retrievalTop3", String.join(", ", chunks.stream().map(chunk -> chunk.path().replace('\\', '/')).toList()));
                    row.put("retrievalHit", hit);
                }
            }
            int cases = set.path("cases").size();
            ObjectNode result = systemResults.addObject();
            result.put("name", system.name());
            result.put("description", system.description());
            result.put("cases", cases);
            result.put("primaryCorrect", primary);
            result.put("primaryAccuracy", round(primary, cases));
            result.put("evidenceCases", evidenceCases);
            result.put("evidenceAt1", evidenceAt1);
            result.put("evidenceAllCited", evidenceAll);
            result.put("contractCases", contractCases);
            result.put("contractReasonCorrect", contractReason);
            result.set("misses", misses);
        }
        caseRows.values().forEach(perCase::add);

        int retrievalCases = 0;
        int retrievalHits = 0;
        for (ObjectNode row : caseRows.values()) {
            if (row.has("retrievalHit")) {
                retrievalCases++;
                retrievalHits += row.path("retrievalHit").asBoolean() ? 1 : 0;
            }
        }
        ObjectNode retrievalResult = scorecard.putObject("retrieval");
        retrievalResult.put("method", "keyword overlap (RetrievalService) over ProjectKnowledgeBase, query = FailureLlmSummaryGenerator.retrievalQuery");
        retrievalResult.put("cases", retrievalCases);
        retrievalResult.put("hits", retrievalHits);
        retrievalResult.put("hitAt3", round(retrievalHits, retrievalCases));

        Files.createDirectories(outputDir);
        MAPPER.writeValue(outputDir.resolve("scorecard.json").toFile(), scorecard);
        Files.writeString(outputDir.resolve("scorecard.md"), markdown(scorecard), StandardCharsets.UTF_8);
        return scorecard;
    }

    private static DiagnosisSystem analyzer(String name, String description, FailureAnalyzer analyzer) {
        return system(name, description, evidence -> {
            FailureAnalysis analysis = analyzer.analyze(evidence);
            return new Diagnosis(analysis.getCategory(), analysis.getContractReason(), analysis.getCitedEvents(), analysis);
        });
    }

    private static DiagnosisSystem system(String name, String description, java.util.function.Function<FailureEvidence, Diagnosis> diagnose) {
        return new DiagnosisSystem() {
            public String name() {
                return name;
            }

            public String description() {
                return description;
            }

            public Diagnosis diagnose(FailureEvidence evidence) {
                return diagnose.apply(evidence);
            }
        };
    }

    static FailureEvidence toEvidence(JsonNode item) {
        String step = item.path("step").asText();
        int space = step.indexOf(' ');
        String keyword = space > 0 ? step.substring(0, space) : "";
        String text = space > 0 ? step.substring(space + 1) : step;
        return new FailureEvidence("Diagnosis eval", "src/test/resources/features/EventContractE2E.feature", 1,
                item.path("scenario").asText(), List.of(), 1, keyword, text, "", item.path("error").asText(), "", "");
    }

    private static double round(int numerator, int denominator) {
        return denominator == 0 ? 0.0 : Math.round(1000.0 * numerator / denominator) / 1000.0;
    }

    private static String markdown(JsonNode scorecard) {
        StringBuilder md = new StringBuilder("# Diagnosis eval scorecard\n\n");
        md.append("- Label set: `").append(scorecard.path("labelSet").asText()).append("` (version ")
                .append(scorecard.path("labelSetVersion").asText()).append(", n=").append(scorecard.path("cases").asInt())
                .append(", provenance ").append(scorecard.path("provenance").toString()).append(")\n");
        md.append("- Labeling rule: ").append(scorecard.path("labelingRule").asText()).append("\n");
        md.append("- LLM lane: ").append(scorecard.path("llmLane").asText()).append("\n");
        md.append("- Contract reason: ").append(scorecard.path("contractReasonNote").asText()).append("\n");
        md.append("- Contract cases by provenance: ").append(scorecard.path("contractCaseProvenance").toString())
                .append(" (offline-replay cases are ReplayGate verdicts rendered with the same failure message the live step throws)\n\n");
        md.append("| System | Primary diagnosis | Cited event @1 | All labeled events cited | Contract reason |\n|---|---|---|---|---|\n");
        for (JsonNode system : scorecard.path("systems")) {
            md.append("| `").append(system.path("name").asText()).append("` | ")
                    .append(system.path("primaryCorrect").asInt()).append("/").append(system.path("cases").asInt())
                    .append(" (").append(String.format(Locale.ROOT, "%.1f%%", 100 * system.path("primaryAccuracy").asDouble())).append(") | ")
                    .append(system.path("evidenceAt1").asInt()).append("/").append(system.path("evidenceCases").asInt()).append(" | ")
                    .append(system.path("evidenceAllCited").asInt()).append("/").append(system.path("evidenceCases").asInt()).append(" | ")
                    .append(system.path("contractReasonCorrect").asInt()).append("/").append(system.path("contractCases").asInt()).append(" |\n");
        }
        JsonNode retrieval = scorecard.path("retrieval");
        md.append("\nKeyword retrieval hit@3 (expected source file among the top 3 chunks): ")
                .append(retrieval.path("hits").asInt()).append("/").append(retrieval.path("cases").asInt()).append("\n\n");
        md.append("## Systems\n\n");
        scorecard.path("systems").forEach(system -> md.append("- `").append(system.path("name").asText()).append("`: ")
                .append(system.path("description").asText()).append("\n"));
        List<String> names = new ArrayList<>();
        scorecard.path("systems").forEach(system -> names.add(system.path("name").asText()));
        md.append("\n## Per case\n\n| Case | Provenance | Label | ").append(String.join(" | ", names)).append(" | retrieval hit |\n|---|---|---|")
                .append("---|".repeat(names.size())).append("---|\n");
        for (JsonNode row : scorecard.path("perCase")) {
            md.append("| ").append(row.path("id").asText()).append(" | ").append(row.path("provenance").asText()).append(" | ")
                    .append(row.path("label").asText()).append(" | ");
            names.forEach(name -> md.append(row.path(name).asText()).append(" | "));
            md.append(row.has("retrievalHit") ? (row.path("retrievalHit").asBoolean() ? "yes" : "no") : "n/a").append(" |\n");
        }
        md.append("\n## Misses\n\n");
        scorecard.path("systems").forEach(system -> system.path("misses").forEach(miss ->
                md.append("- `").append(system.path("name").asText()).append("` ").append(miss.asText()).append("\n")));
        return md.toString();
    }
}
