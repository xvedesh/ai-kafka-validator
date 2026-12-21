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
 * Deliberately simple comparison point: one keyword table scanned over scenario + step + error text, first hit
 * wins, no precedence for the error message; evidence = every {@code topic/partition@offset} token in the text.
 */
public final class NaiveKeywordBaseline {
    private static final Map<String, FailureCategory> TABLE = new LinkedHashMap<>();
    private static final Pattern OFFSET_REF = Pattern.compile("\\b([a-z][a-z0-9._-]*/\\d+@\\d+)\\b");

    static {
        TABLE.put("kafka", FailureCategory.KAFKA_EVENT_NOT_FOUND);
        TABLE.put("status code", FailureCategory.API_ASSERTION_FAILURE);
        TABLE.put("connection", FailureCategory.INFRASTRUCTURE_ERROR);
        TABLE.put("not found", FailureCategory.RELATIONSHIP_VALIDATION_FAILURE);
        TABLE.put("delete", FailureCategory.DELETE_DEPENDENCY_FAILURE);
        TABLE.put("schema", FailureCategory.EVENT_CONTRACT_VIOLATION);
    }

    private NaiveKeywordBaseline() {
    }

    public static FailureCategory classify(FailureEvidence evidence) {
        String text = (evidence.getScenarioName() + " " + evidence.getFailedStepText() + " " + evidence.getErrorMessage())
                .toLowerCase(Locale.ROOT);
        return TABLE.entrySet().stream().filter(entry -> text.contains(entry.getKey())).map(Map.Entry::getValue)
                .findFirst().orElse(FailureCategory.UNKNOWN);
    }

    public static List<String> citedEvents(FailureEvidence evidence) {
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
