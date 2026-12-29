package com.agenteval;

import com.contract.ContractReason;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Result of grading one agent run.
 *
 * @param expectedEffects number of events the task asked for
 * @param observedEvents  number of unique events published during the run (identical redeliveries counted once)
 * @param matchedEffects  number of requested events found among the observed ones
 */
public record OutcomeVerdict(String status, OutcomeReason reason, List<OutcomeFinding> findings, String taskId,
                             String agent, String claim, String expectedClaim, int expectedEffects, int observedEvents,
                             int matchedEffects, ContractReason contractReason, String contractSummary) {
    @JsonIgnore
    public boolean passed() {
        return reason.isPassing();
    }

    @JsonIgnore
    public OutcomeFinding primaryFinding() {
        return findings.stream().filter(finding -> finding.reason() == reason).findFirst().orElse(null);
    }

    /** One line per run: what the agent claimed, what the topics hold, and the first reason they disagree. */
    @JsonIgnore
    public String summaryLine() {
        String facts = "task=" + taskId + " agent=" + agent + " claim=" + (claim == null ? "none" : claim)
                + " effects=" + matchedEffects + "/" + expectedEffects + " events=" + observedEvents
                + " contract=" + contractReason;
        if (passed()) {
            return "AGENT OUTCOME PASSED: " + reason + " " + facts;
        }
        OutcomeFinding primary = primaryFinding();
        String others = findings.stream().map(OutcomeFinding::reason).filter(other -> other != reason).distinct()
                .map(Enum::name).collect(Collectors.joining(","));
        String finding = primary.eventRef() == null ? primary.oneLine()
                : primary.oneLine().replaceFirst("^" + reason.name(), reason.name() + " on");
        return "AGENT OUTCOME FAILED: " + finding + " (" + facts + (others.isEmpty() ? "" : "; also " + others) + ")";
    }
}
