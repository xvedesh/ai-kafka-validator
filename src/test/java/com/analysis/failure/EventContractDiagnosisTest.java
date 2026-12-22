package com.analysis.failure;

import com.analysis.failure.model.FailureAnalysis;
import com.analysis.failure.model.FixProposal;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.nio.file.Paths;
import java.util.List;

public class EventContractDiagnosisTest {
    private static final String CONTRACT_FAILURE = "java.lang.AssertionError: EVENT CONTRACT FAILED: SCHEMA_VIOLATION on "
            + "event=transaction-events/0@158 eventId=f9d779f6-9084-4a85-b69c-b0e67cad3c71 pointer=/payload/amount "
            + "expected=integer actual=string (2 finding(s) for SCHEMA_VIOLATION; also HTTP_EVENT_MISMATCH) "
            + "traceId=9f480d28bb0d47e3ed1077880bc00f50\n"
            + "  - HTTP_EVENT_MISMATCH event=transaction-events/0@159 pointer=/payload/amount\n"
            + "  replay: ReplayGate target/event-contract/live/chain-9f480d28bb0d47e3ed1077880bc00f50.json";

    private static com.analysis.failure.model.FailureEvidence contractEvidence() {
        return FailureAnalyzerTest.evidence("Client account transaction chain satisfies event contract v1 with W3C trace context",
                "the captured chain should satisfy event contract v1", CONTRACT_FAILURE, "@EventContract");
    }

    @Test
    public void contractFailureIsDiagnosedWithReasonAndCitedEvent() {
        FailureAnalysis analysis = new FailureAnalyzer(Paths.get("").toAbsolutePath()).analyze(contractEvidence());
        Assert.assertEquals(analysis.getCategory(), FailureCategory.EVENT_CONTRACT_VIOLATION);
        Assert.assertEquals(analysis.getContractReason(), "SCHEMA_VIOLATION");
        Assert.assertEquals(analysis.getCitedEvents(), List.of("transaction-events/0@158", "transaction-events/0@159"));
        Assert.assertEquals(analysis.getConfidence(), "HIGH");
        FixProposal fix = analysis.getFixProposals().get(0);
        Assert.assertFalse(fix.hasFileEdit(), "a contract violation must never be 'fixed' by editing the test");
        Assert.assertTrue(fix.getDescription().contains("-Dexec.args=target/event-contract/live/chain-9f480d28bb0d47e3ed1077880bc00f50.json"),
                fix.getDescription());
    }

    @Test
    public void ablationWithoutContractRulesDoesNotRecogniseIt() {
        FailureAnalysis analysis = new FailureAnalyzer(Paths.get("").toAbsolutePath(), false).analyze(contractEvidence());
        Assert.assertNotEquals(analysis.getCategory(), FailureCategory.EVENT_CONTRACT_VIOLATION);
        Assert.assertTrue(analysis.getCitedEvents().isEmpty());
        Assert.assertNull(analysis.getContractReason());
    }

    @Test
    public void extractorReadsEveryEvidenceFormat() {
        Assert.assertEquals(EventEvidenceExtractor.citedEvents("EVENT CONTRACT FAILED: MISSING_EVENT on "
                + "event=transaction-events#T3859301366:TRANSACTION_PATCHED expected=TRANSACTION_PATCHED"),
                List.of("transaction-events#T3859301366:TRANSACTION_PATCHED"));
        Assert.assertEquals(EventEvidenceExtractor.citedEvents("Timed out after 10000 ms waiting for Kafka event on topic "
                + "'account-events' with key='A514316' and eventType='ACCOUNT_PATCHED'. Inspected records: [key=A1,eventType=ACCOUNT_CREATED,offset=138]"),
                List.of("account-events#A514316:ACCOUNT_PATCHED"));
        Assert.assertEquals(EventEvidenceExtractor.citedEvents("Unexpected HTTP status code expected [400] but found [201]"), List.of());
        Assert.assertNull(EventEvidenceExtractor.contractReason("no contract here"));
        Assert.assertNull(EventEvidenceExtractor.replayCapture(null));
    }
}
