package com.contract;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Result of evaluating one chain capture.
 *
 * @param traceChains one line per HTTP write: request span -> server span -> producer span (record) -> consumer span
 */
public record ContractVerdict(String status, ContractReason reason, List<Finding> findings, List<String> notes,
                              List<String> traceIds, List<String> traceChains, int recordsCaptured,
                              int uniqueEvents, int duplicatesTolerated) {

    @JsonIgnore
    public boolean passed() {
        return reason.isPassing();
    }

    /** Primary finding: the first finding carrying the primary reason. */
    @JsonIgnore
    public Finding primaryFinding() {
        return findings.stream().filter(finding -> finding.reason() == reason).findFirst().orElse(null);
    }

    /**
     * The assertion message of a failing chain, identical for the live step and the replay gate: summary line,
     * up to six findings, and the command that replays the stored capture.
     */
    @JsonIgnore
    public String failureMessage(String capturePath) {
        StringBuilder message = new StringBuilder(summaryLine());
        findings.stream().limit(6).forEach(finding -> message.append("\n  - ").append(finding.oneLine()));
        message.append("\n  replay: ReplayGate ").append(capturePath.replace('\\', '/'));
        return message.toString();
    }

    /**
     * Value-free fingerprint of the verdict (status, reason, every finding's reason/event/pointer, number of trace
     * chains). Used to prove that masking did not change the verdict and that replay reproduces the live verdict.
     */
    @JsonIgnore
    public List<String> signature() {
        List<String> signature = new java.util.ArrayList<>();
        signature.add("status=" + status);
        signature.add("reason=" + reason);
        findings.forEach(finding -> signature.add(finding.reason() + " " + finding.eventRef() + " " + finding.pointer()));
        signature.add("traceChains=" + traceChains.size());
        return List.copyOf(signature);
    }

    /** The line a failing test, the replay gate and the failure analyzer all key on. */
    @JsonIgnore
    public String summaryLine() {
        String trace = traceIds.isEmpty() ? "none" : String.join(",", traceIds);
        if (passed()) {
            return "EVENT CONTRACT PASSED: " + reason + " records=" + recordsCaptured + " uniqueEvents=" + uniqueEvents
                    + " duplicatesTolerated=" + duplicatesTolerated + " traceId=" + trace;
        }
        Finding primary = primaryFinding();
        long sameReason = findings.stream().filter(finding -> finding.reason() == reason).count();
        String others = findings.stream().map(Finding::reason).filter(other -> other != reason).distinct()
                .map(Enum::name).collect(Collectors.joining(","));
        return "EVENT CONTRACT FAILED: " + primary.oneLine().replaceFirst("^" + reason.name(), reason.name() + " on")
                + " (" + sameReason + " finding(s) for " + reason + (others.isEmpty() ? "" : "; also " + others) + ")"
                + " traceId=" + trace;
    }
}
