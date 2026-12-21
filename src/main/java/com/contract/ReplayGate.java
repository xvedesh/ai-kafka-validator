package com.contract;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Offline replay of stored captures (no broker, no server, no network).
 *
 * <pre>
 *   ReplayGate &lt;file-or-dir&gt;...                 exit 1 when any capture violates the contract (seeded-failure command)
 *   ReplayGate --check-labels &lt;file-or-dir&gt;...  exit 1 when any verdict differs from the fixture's expected label
 * </pre>
 *
 * Reports go to {@code target/event-contract/replay/} unless {@code -Devent.contract.report.dir} says otherwise.
 */
public final class ReplayGate {
    private ReplayGate() {
    }

    public static void main(String[] args) throws IOException {
        System.exit(run(args));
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
            System.err.println("usage: ReplayGate [--check-labels] <capture-or-fixture.json | dir>...");
            return 2;
        }

        Path reportDir = Paths.get(System.getProperty("event.contract.report.dir", "target/event-contract/replay"));
        ChainContractEvaluator evaluator = new ChainContractEvaluator();
        int failures = 0;
        for (Path file : files) {
            ReplayFixture fixture = ReplayFixture.read(file);
            ContractVerdict verdict = evaluator.evaluate(fixture.capture());
            String name = file.getFileName().toString().replaceFirst("\\.json$", "");
            ContractReport.write(reportDir, name, file.toString(), verdict);
            System.out.println("[replay] " + name + ": " + verdict.summaryLine());
            if (checkLabels) {
                ReplayFixture.Expected expected = fixture.expected();
                boolean matches = expected != null && expected.reason() == verdict.reason()
                        && expected.status().equals(verdict.status())
                        && (expected.pointer() == null || (verdict.primaryFinding() != null
                        && expected.pointer().equals(verdict.primaryFinding().pointer())));
                System.out.println("[replay]   label " + (expected == null ? "missing" : expected.status() + "/" + expected.reason())
                        + " -> " + (matches ? "MATCH" : "MISMATCH"));
                if (!matches) {
                    failures++;
                }
            } else if (!verdict.passed()) {
                failures++;
            }
        }
        System.out.println("[replay] " + files.size() + " file(s), " + failures + (checkLabels ? " label mismatch(es)" : " contract failure(s)"));
        return failures == 0 ? 0 : 1;
    }
}
