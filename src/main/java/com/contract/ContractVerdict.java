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
