package com.analysis.eval;

import com.analysis.failure.FailureCategory;
import com.analysis.failure.model.FailureEvidence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deliberately simple comparison points: one keyword table scanned over scenario + step + error text, first hit
 * wins, no precedence for the error message; evidence = every {@code topic/partition@offset} token in the text.
 * <p>
 * {@link #withContractKeyword()} is the same baseline with one extra row checked first ({@code "event contract failed"})
 * plus the one regular expression that reads the reason after it. It shows how much of the analyzer's contract score
 * any system gets by reading the evaluator's own output line.
 */
public final class NaiveKeywordBaseline {
    private static final Pattern OFFSET_REF = Pattern.compile("\\b([a-z][a-z0-9._-]*/\\d+@\\d+)\\b");
    private static final Pattern CONTRACT_REASON = Pattern.compile("EVENT CONTRACT FAILED: ([A-Z_]+)");

    private final Map<String, FailureCategory> table = new LinkedHashMap<>();
    private final boolean readsContractReason;

    private NaiveKeywordBaseline(boolean contractKeyword) {
        if (contractKeyword) {
            table.put("event contract failed", FailureCategory.EVENT_CONTRACT_VIOLATION);
        }
        table.put("kafka", FailureCategory.KAFKA_EVENT_NOT_FOUND);
        table.put("status code", FailureCategory.API_ASSERTION_FAILURE);
        table.put("connection", FailureCategory.INFRASTRUCTURE_ERROR);
        table.put("not found", FailureCategory.RELATIONSHIP_VALIDATION_FAILURE);
        table.put("delete", FailureCategory.DELETE_DEPENDENCY_FAILURE);
        table.put("schema", FailureCategory.EVENT_CONTRACT_VIOLATION);
        this.readsContractReason = contractKeyword;
    }

    /** The original table (no contract keyword, no reason extraction). */
    public static NaiveKeywordBaseline plain() {
        return new NaiveKeywordBaseline(false);
    }

    /** The original table plus "event contract failed" checked first, and the contract reason read from that line. */
    public static NaiveKeywordBaseline withContractKeyword() {
        return new NaiveKeywordBaseline(true);
    }

    public FailureCategory classify(FailureEvidence evidence) {
        String text = (evidence.getScenarioName() + " " + evidence.getFailedStepText() + " " + evidence.getErrorMessage())
                .toLowerCase(Locale.ROOT);
        return table.entrySet().stream().filter(entry -> text.contains(entry.getKey())).map(Map.Entry::getValue)
                .findFirst().orElse(FailureCategory.UNKNOWN);
    }

    public String contractReason(FailureEvidence evidence) {
        if (!readsContractReason) {
            return null;
        }
        Matcher matcher = CONTRACT_REASON.matcher(String.valueOf(evidence.getErrorMessage()));
        return matcher.find() ? matcher.group(1) : null;
    }

    public List<String> citedEvents(FailureEvidence evidence) {
        List<String> refs = new ArrayList<>();
        Matcher matcher = OFFSET_REF.matcher(String.valueOf(evidence.getErrorMessage()));
        while (matcher.find()) {
            if (!refs.contains(matcher.group(1))) {
                refs.add(matcher.group(1));
            }
        }
        return refs;
    }
}
