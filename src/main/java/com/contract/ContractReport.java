package com.contract;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/** Writes {@code <name>-report.json} and {@code <name>-report.md} for one verdict. */
public final class ContractReport {
    private ContractReport() {
    }

    public static Path write(Path directory, String name, String source, ContractVerdict verdict) throws IOException {
        Files.createDirectories(directory);
        ObjectNode report = ReplayFixture.MAPPER.createObjectNode();
        report.put("reportVersion", "1");
        report.put("generatedAt", Instant.now().toString());
        report.put("source", source.replace('\\', '/'));
        report.put("contractVersion", EventSchemaRegistry.CONTRACT_VERSION);
        ArrayNode schemas = report.putArray("schemas");
        for (EventSchemaRegistry.Entity entity : EventSchemaRegistry.Entity.values()) {
            schemas.add(EventSchemaRegistry.resourceFor(entity));
        }
        ArrayNode semantics = report.putArray("declaredSemantics");
        ChainContractEvaluator.DECLARED_SEMANTICS.forEach(semantics::add);
        report.put("summaryLine", verdict.summaryLine());
        if (!verdict.passed()) {
            report.put("failureMessage", verdict.failureMessage(source));
        }
        report.set("verdict", ReplayFixture.MAPPER.valueToTree(verdict));
        Path json = directory.resolve(name + "-report.json");
        ReplayFixture.MAPPER.writeValue(json.toFile(), report);

        StringBuilder markdown = new StringBuilder();
        markdown.append("# Event contract report: ").append(name).append("\n\n");
        markdown.append("- Source: `").append(source.replace('\\', '/')).append("`\n");
        markdown.append("- Contract: `").append(EventSchemaRegistry.CONTRACT_VERSION).append("` (JSON Schema 2020-12)\n");
        markdown.append("- Verdict: **").append(verdict.status()).append(" / ").append(verdict.reason()).append("** - ")
                .append(verdict.reason().meaning()).append("\n");
        markdown.append("- Records captured: ").append(verdict.recordsCaptured()).append(", unique events: ")
                .append(verdict.uniqueEvents()).append(", duplicates tolerated: ").append(verdict.duplicatesTolerated()).append("\n\n");
        markdown.append("```text\n").append(verdict.summaryLine()).append("\n```\n\n");
        if (!verdict.findings().isEmpty()) {
            markdown.append("## Findings\n\n");
            verdict.findings().forEach(finding -> markdown.append("- ").append(finding.oneLine()).append("\n"));
            markdown.append("\n");
        }
        if (!verdict.traceChains().isEmpty()) {
            markdown.append("## Trace chains (W3C trace context, span-shaped records; not the OTel SDK)\n\n");
            verdict.traceChains().forEach(chain -> markdown.append("- `").append(chain).append("`\n"));
            markdown.append("\n");
        }
        markdown.append("## Notes\n\n");
        verdict.notes().forEach(note -> markdown.append("- ").append(note).append("\n"));
        Files.writeString(directory.resolve(name + "-report.md"), markdown.toString(), StandardCharsets.UTF_8);
        return json;
    }
}
