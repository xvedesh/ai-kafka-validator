package com.contract;

import com.fasterxml.jackson.databind.JsonNode;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Offline replay of every versioned fixture: the verdict computed from the capture must equal the fixture's label
 * (status, named reason, pointer and cited event). Runs in the normal offline suite; it is green when the
 * evaluator detects each seeded defect, and red when it misses one or raises a false alarm.
 */
public class ContractReplayTest {
    static final Path FIXTURES = Paths.get("src/test/resources/contract-replay/v1");
    private final ChainContractEvaluator evaluator = new ChainContractEvaluator();

    @DataProvider(name = "fixtures")
    public Object[][] fixtures() throws IOException {
        try (Stream<Path> files = Files.list(FIXTURES)) {
            return files.filter(path -> path.toString().endsWith(".json")).sorted()
                    .map(path -> new Object[]{path.getFileName().toString()}).toArray(Object[][]::new);
        }
    }

    @Test(dataProvider = "fixtures")
    public void replayVerdictMatchesTheFixtureLabel(String fileName) throws IOException {
        ReplayFixture fixture = ReplayFixture.read(FIXTURES.resolve(fileName));
        ReplayFixture.Expected expected = fixture.expected();
        Assert.assertNotNull(expected, fileName + " has no label");
        Assert.assertNotNull(fixture.domainSemantics(), fileName + " must declare its domain semantics");

        ContractVerdict verdict = evaluator.evaluate(fixture.capture());

        Assert.assertEquals(verdict.reason(), expected.reason(), fileName + ": " + verdict.summaryLine());
        Assert.assertEquals(verdict.status(), expected.status(), fileName);
        if (!verdict.passed()) {
            Finding primary = verdict.primaryFinding();
            Assert.assertTrue(verdict.summaryLine().startsWith("EVENT CONTRACT FAILED: " + expected.reason() + " on "),
                    verdict.summaryLine());
            if (expected.pointer() != null) {
                Assert.assertEquals(primary.pointer(), expected.pointer(), fileName);
            }
            Assert.assertTrue(expected.evidence().contains(primary.eventRef()),
                    fileName + ": cited " + primary.eventRef() + " but the label names " + expected.evidence());
        } else {
            Assert.assertEquals(verdict.traceChains().size(), fixture.capture().http().size(),
                    fileName + ": every HTTP write should have one complete trace chain");
        }
        if (expected.reason() == ContractReason.DUPLICATE_DELIVERY_TOLERATED) {
            Assert.assertEquals(verdict.duplicatesTolerated(), 1);
            Assert.assertEquals(verdict.uniqueEvents(), verdict.recordsCaptured() - 1);
        }
    }

    @Test
    public void everyNamedScenarioHasAFixture() throws IOException {
        for (String scenario : new String[]{"clean-chain", "schema-drift", "missing-event", "duplicate-delivery",
                "out-of-order-same-key", "cross-key-interleaving", "duplicate-conflict", "trace-context-broken",
                "chain-link-broken", "unexpected-event", "unsolicited-delete", "two-writes-one-event",
                "timestamp-out-of-window", "spans-missing"}) {
            Assert.assertTrue(Files.exists(FIXTURES.resolve(scenario + ".json")), scenario);
        }
    }

    @Test
    public void checkLabelsFailsWhenALabelDisagreesWithTheVerdict() throws IOException {
        // The gate must not be satisfiable by editing a label: relabel the seeded drift as a pass and expect a mismatch.
        ReplayFixture drift = ReplayFixture.read(FIXTURES.resolve("schema-drift.json"));
        Path dir = Paths.get("target/event-contract/relabelled-test");
        Files.createDirectories(dir);
        new ReplayFixture(drift.fixtureVersion(), drift.scenario(), drift.description(), drift.domainSemantics(),
                drift.provenance(), new ReplayFixture.Expected("PASS", ContractReason.CONTRACT_OK, java.util.List.of(), null),
                drift.capture()).write(dir.resolve("schema-drift-relabelled.json"));
        System.setProperty("event.contract.report.dir", "target/event-contract/relabelled-test-reports");
        try {
            Assert.assertEquals(ReplayGate.run(new String[]{"--check-labels", dir.resolve("schema-drift-relabelled.json").toString()}), 1);
        } finally {
            System.clearProperty("event.contract.report.dir");
        }
    }

    @Test(dataProvider = "liveRecorded")
    public void liveRecordedFixturesReplayToTheVerdictRecordedLive(String fileName) throws IOException {
        ReplayFixture fixture = ReplayFixture.read(FIXTURES.resolve(fileName));
        JsonNode recorded = fixture.provenance().path("liveVerdictSignature");
        Assert.assertTrue(recorded.isArray() && recorded.size() > 0, fileName + " must carry the verdict signature recorded live");
        List<String> live = new ArrayList<>();
        recorded.forEach(item -> live.add(item.asText()));
        Assert.assertEquals(evaluator.evaluate(fixture.capture()).signature(), live,
                fileName + ": the offline verdict must equal the one the live step computed on the unmasked capture");
    }

    @DataProvider(name = "liveRecorded")
    public Object[][] liveRecorded() {
        return new Object[][]{{"clean-chain.json"}, {"schema-drift.json"}};
    }

    @Test
    public void seededDriftWasCaughtByTheContractWhileEveryHttpStatusWas2xx() throws IOException {
        ReplayFixture drift = ReplayFixture.read(FIXTURES.resolve("schema-drift.json"));
        Assert.assertEquals(drift.provenance().path("serverSeededFault").asText(), "transaction-amount-as-string");
        Assert.assertTrue(drift.capture().http().stream().allMatch(HttpOutcome::isSuccess));
        ContractVerdict verdict = evaluator.evaluate(drift.capture());
        Assert.assertEquals(verdict.reason(), ContractReason.SCHEMA_VIOLATION);
        Assert.assertEquals(verdict.primaryFinding().pointer(), "/payload/amount");
        Assert.assertEquals(verdict.primaryFinding().expected(), "integer");
        Assert.assertEquals(verdict.primaryFinding().actual(), "string");
    }

    @Test
    public void reportsAreWrittenAndGateExitCodesFollowTheVerdict() throws IOException {
        System.setProperty("event.contract.report.dir", "target/event-contract/replay-test");
        try {
            Assert.assertEquals(ReplayGate.run(new String[]{"--check-labels", FIXTURES.toString()}), 0);
            Assert.assertEquals(ReplayGate.run(new String[]{FIXTURES.resolve("clean-chain.json").toString()}), 0);
            Assert.assertEquals(ReplayGate.run(new String[]{FIXTURES.resolve("schema-drift.json").toString()}), 1);
            Assert.assertEquals(ReplayGate.run(new String[]{}), 2);
            Assert.assertTrue(Files.exists(Paths.get("target/event-contract/replay-test/schema-drift-report.json")));
            Assert.assertTrue(Files.readString(Paths.get("target/event-contract/replay-test/schema-drift-report.md"))
                    .contains("SCHEMA_VIOLATION"));
        } finally {
            System.clearProperty("event.contract.report.dir");
        }
    }
}
