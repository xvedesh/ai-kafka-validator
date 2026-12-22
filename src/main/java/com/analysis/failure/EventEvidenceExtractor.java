package com.analysis.failure;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pulls Kafka event references out of failure text, deterministically (regular expressions, no model):
 * {@code topic/partition@offset} for observed records and {@code topic#key:EVENT_TYPE} for records that were
 * expected but not found. Also extracts the named contract reason from an event contract failure.
 */
public final class EventEvidenceExtractor {
    private static final Pattern OBSERVED = Pattern.compile("\\b([a-z][a-z0-9._-]*/\\d+@\\d+)\\b");
    private static final Pattern MISSING = Pattern.compile("\\b([a-z][a-z0-9._-]*#[A-Za-z0-9-]+:[A-Z][A-Z0-9_]+)\\b");
    private static final Pattern CONSUMER_TIMEOUT =
            Pattern.compile("topic '([^']+)' with key='([^']+)' and eventType='([A-Z0-9_]+)'");
    private static final Pattern CONTRACT_REASON = Pattern.compile("EVENT CONTRACT FAILED: ([A-Z_]+)");
    private static final Pattern REPLAY_PATH = Pattern.compile("replay: ReplayGate (\\S+\\.json)");

    private EventEvidenceExtractor() {
    }

    /** Event references in order of appearance; the first one is the primary cited event. */
    public static List<String> citedEvents(String text) {
        if (text == null) {
            return List.of();
        }
        Set<String> refs = new LinkedHashSet<>();
        Matcher contract = CONTRACT_REASON.matcher(text);
        int searchFrom = contract.find() ? contract.end() : 0;
        String relevant = text.substring(searchFrom);
        collect(OBSERVED, relevant, refs);
        collect(MISSING, relevant, refs);
        Matcher timeout = CONSUMER_TIMEOUT.matcher(text);
        while (timeout.find()) {
            refs.add(timeout.group(1) + "#" + timeout.group(2) + ":" + timeout.group(3));
        }
        return new ArrayList<>(refs);
    }

    public static String contractReason(String text) {
        if (text == null) {
            return null;
        }
        Matcher matcher = CONTRACT_REASON.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    public static String replayCapture(String text) {
        if (text == null) {
            return null;
        }
        Matcher matcher = REPLAY_PATH.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static void collect(Pattern pattern, String text, Set<String> refs) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            refs.add(matcher.group(1));
        }
    }
}
