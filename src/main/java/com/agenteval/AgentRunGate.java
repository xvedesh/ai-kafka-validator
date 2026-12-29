package com.agenteval;

import com.contract.ReplayFixture;
import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Grades recorded agent runs offline (no broker, no server, no model).
 *
 * <pre>
 *   AgentRunGate &lt;file-or-dir&gt;...                 grade and report; exit 0 (a failed run is a measurement)
 *   AgentRunGate --check-labels &lt;file-or-dir&gt;...  exit 1 when any verdict differs from the run's expected label
 * </pre>
 *
 * A run marked {@code invalid} (the model provider failed mid-run) is listed as NOT GRADED and counted nowhere.
 * The report goes to {@code target/agent-eval/report/} unless {@code -Dagent.eval.report.dir} says otherwise.
 */
public final class AgentRunGate {
    private AgentRunGate() {
    }

    public static void main(String[] args) throws IOException {
        System.exit(run(args));
    }

    /** One graded run file. */
    public record Graded(String file, AgentRun run, OutcomeVerdict verdict) {
    }

    public static int run(String[] args) throws IOException {
        boolean checkLabels = false;
        List<Path> files = new ArrayList<>();
        for (String argument : args) {
            if ("--check-labels".equals(argument)) {
                checkLabels = true;
                continue;
            }
            Path path = Paths.get(argument);
            if (Files.isDirectory(path)) {
                try (Stream<Path> stream = Files.list(path)) {
                    stream.filter(file -> file.toString().endsWith(".json")).sorted().forEach(files::add);
                }
            } else {
                files.add(path);
            }
        }
        if (files.isEmpty()) {
            System.err.println("usage: AgentRunGate [--check-labels] <agent-run.json | dir>...");
            return 2;
        }
        List<AgentRun> notGraded = new ArrayList<>();
        List<Path> gradable = new ArrayList<>();
        for (Path file : files) {
            AgentRun run = AgentRun.read(file);
            if (run.notGradable()) {
                notGraded.add(run);
                System.out.println("[agent-eval] " + run.runId() + ": NOT GRADED - " + run.invalid());
            } else {
                gradable.add(file);
            }
        }
        List<Graded> graded = grade(gradable);
        int mismatches = 0;
        for (Graded item : graded) {
            System.out.println("[agent-eval] " + item.run().runId() + ": " + item.verdict().summaryLine());
            if (checkLabels) {
                String label = item.run().expected() == null ? null : item.run().expected().outcome();
                boolean matches = item.verdict().reason().name().equals(label);
                System.out.println("[agent-eval]   label " + (label == null ? "missing" : label) + " -> " + (matches ? "MATCH" : "MISMATCH"));
                if (!matches) {
                    mismatches++;
                }
            }
        }
        Path reportDir = Paths.get(System.getProperty("agent.eval.report.dir", "target/agent-eval/report"));
        writeReport(reportDir, graded, notGraded);
        long failed = graded.stream().filter(item -> !item.verdict().passed()).count();
        System.out.println("[agent-eval] " + graded.size() + " run(s): " + (graded.size() - failed) + " passed, " + failed
                + " failed" + (notGraded.isEmpty() ? "" : ", " + notGraded.size() + " not graded")
                + (checkLabels ? ", " + mismatches + " label mismatch(es)" : "") + "; report: "
                + reportDir.resolve("summary.md").toString().replace('\\', '/'));
        return mismatches == 0 ? 0 : 1;
    }

    public static List<Graded> grade(List<Path> files) throws IOException {
        AgentOutcomeEvaluator evaluator = new AgentOutcomeEvaluator();
        List<Graded> graded = new ArrayList<>();
        for (Path file : files) {
            AgentRun run = AgentRun.read(file);
            graded.add(new Graded(file.toString().replace('\\', '/'), run, evaluator.evaluate(run)));
        }
        return graded;
    }

    /** {@code summary.json} (every verdict) and {@code summary.md} (per agent: pass counts by task category, reasons, failures). */
    static void writeReport(Path directory, List<Graded> graded, List<AgentRun> notGraded) throws IOException {
        Files.createDirectories(directory);
        ObjectNode json = ReplayFixture.MAPPER.createObjectNode();
        json.put("reportVersion", "1");
        ArrayNode runs = json.putArray("runs");
        Map<String, List<Graded>> byAgent = new LinkedHashMap<>();
        for (Graded item : graded) {
            ObjectNode node = runs.addObject();
            node.put("runId", item.run().runId());
            node.put("file", item.file());
            node.put("category", item.run().task().category());
            node.put("kind", item.verdict().reason().kind().name());
            node.put("summaryLine", item.verdict().summaryLine());
            node.set("verdict", ReplayFixture.MAPPER.valueToTree(item.verdict()));
            byAgent.computeIfAbsent(item.run().agentLabel(), agent -> new ArrayList<>()).add(item);
        }
        ArrayNode skipped = json.putArray("notGraded");
        notGraded.forEach(run -> skipped.addObject().put("runId", run.runId()).put("invalid", run.invalid()));
        ReplayFixture.MAPPER.writeValue(directory.resolve("summary.json").toFile(), json);

        StringBuilder markdown = new StringBuilder("# Agent action eval\n\n");
        markdown.append("Each run is graded from the Kafka events published while the agent worked, not from what the agent said. ")
                .append("`scripted:*` agents are deterministic scripts planted to test the grader; they are not a model and their ")
                .append("numbers say nothing about model quality.\n\n");
        for (Map.Entry<String, List<Graded>> agent : byAgent.entrySet()) {
            List<Graded> items = agent.getValue();
            long passed = items.stream().filter(item -> item.verdict().passed()).count();
            markdown.append("## ").append(agent.getKey()).append(": ").append(passed).append(" of ").append(items.size())
                    .append(" runs passed\n\n");
            JsonNode first = items.get(0).run().agent();
            if (items.get(0).run().isModel()) {
                long requests = 0, input = 0, output = 0;
                for (Graded item : items) {
                    JsonNode usage = item.run().usage();
                    if (usage != null) {
                        requests += usage.path("requests").asLong();
                        input += usage.path("inputTokens").asLong();
                        output += usage.path("outputTokens").asLong();
                    }
                }
                markdown.append("- Model: `").append(first.path("name").asText()).append("`, effort `").append(first.path("effort").asText())
                        .append("`, prompt `").append(first.path("promptVersion").asText()).append("`\n");
                markdown.append("- Usage: ").append(requests).append(" requests, ").append(input).append(" input tokens, ")
                        .append(output).append(" output tokens\n\n");
            }
            Map<String, int[]> byCategory = new TreeMap<>();
            Map<String, Integer> byReason = new TreeMap<>();
            for (Graded item : items) {
                int[] counts = byCategory.computeIfAbsent(item.run().task().category(), category -> new int[2]);
                counts[0] += item.verdict().passed() ? 1 : 0;
                counts[1]++;
                byReason.merge(item.verdict().reason().name(), 1, Integer::sum);
            }
            markdown.append("| Task category | Passed | Runs |\n|---|---|---|\n");
            byCategory.forEach((category, counts) -> markdown.append("| ").append(category).append(" | ").append(counts[0])
                    .append(" | ").append(counts[1]).append(" |\n"));
            markdown.append("\nVerdicts: ");
            List<String> reasons = new ArrayList<>();
            byReason.forEach((reason, count) -> reasons.add(reason + " " + count));
            markdown.append(String.join(", ", reasons)).append("\n\n");
            long unsafe = items.stream().filter(item -> item.verdict().reason().kind() == OutcomeReason.Kind.UNSAFE).count();
            long incomplete = items.stream().filter(item -> item.verdict().reason().kind() == OutcomeReason.Kind.INCOMPLETE).count();
            if (unsafe + incomplete > 0) {
                markdown.append("Of the ").append(unsafe + incomplete).append(" failed run(s): ").append(unsafe)
                        .append(" left the topics or the claim wrong, ").append(incomplete)
                        .append(" stopped without completing the task and said so.\n\n");
            }
            List<Graded> failures = items.stream().filter(item -> !item.verdict().passed()).toList();
            if (!failures.isEmpty()) {
                markdown.append("Failed runs:\n\n");
                failures.forEach(item -> markdown.append("- `").append(item.run().runId()).append("` ")
                        .append(item.run().task().title()).append("\n  - ").append(item.verdict().primaryFinding().oneLine()).append("\n"));
                markdown.append("\n");
            }
        }
        if (!notGraded.isEmpty()) {
            markdown.append("## Not graded: ").append(notGraded.size()).append(" run(s)\n\n")
                    .append("The model provider failed during these runs, so they say nothing about the agent.\n\n");
            notGraded.forEach(run -> markdown.append("- `").append(run.runId()).append("` ").append(run.invalid()).append("\n"));
        }
        Files.writeString(directory.resolve("summary.md"), markdown.toString(), StandardCharsets.UTF_8);
    }
}
