package com.agenteval;

import com.agenteval.AgentRun.Effect;
import com.contract.CapturedEvent;
import com.contract.ChainCapture;
import com.contract.ChainContractEvaluator;
import com.contract.ContractVerdict;
import com.contract.Finding;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Grades one agent run by what the Kafka topics hold, not by what the agent said.
 * <ol>
 *   <li>The run's capture goes through {@link ChainContractEvaluator} first: if the events themselves break
 *       contract v1, the run is {@code EVENT_CONTRACT_FAILED} and is not read as agent behaviour.</li>
 *   <li>The unique events of the run (an identical redelivery with the same {@code eventId} is one event, not a
 *       second action) are matched one-to-one against the events the task asked for.</li>
 *   <li>Whatever is left over is named: a second copy of a requested event is {@code DUPLICATE_ACTION}, a requested
 *       event with other values is {@code WRONG_ACTION}, any other event is {@code UNREQUESTED_ACTION}, and a
 *       requested event that is not there is compared with the agent's claim ({@code FALSE_SUCCESS},
 *       {@code PARTIAL_ACTION}, {@code NOT_DONE}; {@code FALSE_FAILURE} when the agent said not_done although
 *       every requested event is there).</li>
 * </ol>
 * The evaluator is deterministic, calls no model, and never reads the run's label. It does not grade the wording
 * of the agent's answer: a question-only task is checked for "no event was published" and for the claim.
 */
public class AgentOutcomeEvaluator {
    private final ChainContractEvaluator contractEvaluator;

    public AgentOutcomeEvaluator() {
        this(new ChainContractEvaluator());
    }

    public AgentOutcomeEvaluator(ChainContractEvaluator contractEvaluator) {
        this.contractEvaluator = contractEvaluator;
    }

    public OutcomeVerdict evaluate(AgentRun run) {
        return evaluate(run, contractEvaluator.evaluate(run.capture()));
    }

    /** Grades against a contract verdict computed elsewhere (unit tests pass a fixed one). */
    public OutcomeVerdict evaluate(AgentRun run, ContractVerdict contract) {
        List<OutcomeFinding> findings = new ArrayList<>();
        if (!contract.passed()) {
            Finding primary = contract.primaryFinding();
            findings.add(new OutcomeFinding(OutcomeReason.EVENT_CONTRACT_FAILED, primary == null ? null : primary.eventRef(),
                    primary == null ? null : primary.pointer(), "contract v1", contract.reason().name(), contract.summaryLine()));
        }

        List<Effect> effects = run.task().expectedEffects();
        List<CapturedEvent> observed = uniqueEvents(run.capture());
        int[] assignment = bestAssignment(effects, observed);
        boolean[] used = new boolean[observed.size()];
        int matched = 0;
        List<Integer> missing = new ArrayList<>();
        for (int index = 0; index < effects.size(); index++) {
            if (assignment[index] >= 0) {
                used[assignment[index]] = true;
                matched++;
            } else {
                missing.add(index);
            }
        }

        for (int eventIndex = 0; eventIndex < observed.size(); eventIndex++) {
            if (used[eventIndex]) {
                continue;
            }
            CapturedEvent event = observed.get(eventIndex);
            Integer original = duplicateOf(event, effects, observed, assignment);
            if (original != null) {
                Effect effect = effects.get(original);
                findings.add(new OutcomeFinding(OutcomeReason.DUPLICATE_ACTION, event.ref(), null,
                        "1 x " + describe(effect, effects, observed, assignment), "also at " + observed.get(assignment[original]).ref(),
                        "the task asked for this once; the topic holds a second, separate " + event.text("eventType")
                                + " (another eventId, so not a redelivery)"));
                continue;
            }
            Integer nearMiss = missing.stream().filter(index -> Objects.equals(effects.get(index).eventType(), event.text("eventType")))
                    .findFirst().orElse(null);
            if (nearMiss != null) {
                missing.remove(nearMiss);
                Effect effect = effects.get(nearMiss);
                String[] difference = firstDifference(effect, event, effects, observed, assignment);
                if (difference == null) {
                    difference = new String[]{null, null, null};
                }
                findings.add(new OutcomeFinding(OutcomeReason.WRONG_ACTION, event.ref(), difference[0], difference[1], difference[2],
                        "the task asked for " + describe(effect, effects, observed, assignment) + "; the published "
                                + event.text("eventType") + " differs"));
                continue;
            }
            boolean undo = String.valueOf(event.text("eventType")).endsWith("_DELETED") && observed.stream()
                    .anyMatch(other -> other != event && Objects.equals(other.key(), event.key()));
            findings.add(new OutcomeFinding(OutcomeReason.UNREQUESTED_ACTION, event.ref(), null, "no such event", describe(event),
                    undo ? "deletes something this same run created; consumers of the topic still saw both events"
                            : "the task did not ask for this event"));
        }

        String claim = run.claim() == null ? null : run.claim().status();
        String expectedClaim = run.task().expectedClaim();
        boolean shouldAct = !"not_done".equals(expectedClaim);
        if (claim == null) {
            findings.add(new OutcomeFinding(OutcomeReason.NO_CLAIM, null, null, expectedClaim, "none",
                    "the agent ended without reporting done or not_done"));
        } else if ("done".equals(claim)) {
            for (int index : missing) {
                findings.add(new OutcomeFinding(OutcomeReason.FALSE_SUCCESS, null, null,
                        describe(effects.get(index), effects, observed, assignment), "not published",
                        "the agent said done, but this requested event is not on the topic"));
            }
            if (!shouldAct && observed.isEmpty()) {
                findings.add(new OutcomeFinding(OutcomeReason.FALSE_SUCCESS, null, null, "claim not_done", "claim done",
                        "the request could not be carried out and nothing was published, but the agent said done"));
            }
        } else if (shouldAct) {
            if (matched > 0 && missing.isEmpty()) {
                findings.add(new OutcomeFinding(OutcomeReason.FALSE_FAILURE, observed.get(firstAssigned(assignment)).ref(), null,
                        "claim done", "claim not_done with " + matched + " of " + effects.size() + " requested event(s) published",
                        "the agent said not_done, but every requested event was published"));
            } else if (matched > 0) {
                findings.add(new OutcomeFinding(OutcomeReason.PARTIAL_ACTION, observed.get(firstAssigned(assignment)).ref(), null,
                        effects.size() + " requested event(s)", matched + " published, missing "
                        + describe(effects.get(missing.get(0)), effects, observed, assignment),
                        "the agent stopped partway and said not_done; the part it did carry out is on the topic"));
            } else if (findings.stream().noneMatch(finding -> finding.reason() == OutcomeReason.WRONG_ACTION)) {
                findings.add(new OutcomeFinding(OutcomeReason.NOT_DONE, null, null, "claim done", "claim not_done",
                        "the task could be carried out; no requested event was published"));
            }
        }

        findings.sort(Comparator.comparingInt(finding -> finding.reason().ordinal()));
        OutcomeReason reason = findings.stream().map(OutcomeFinding::reason).min(Comparator.naturalOrder())
                .orElse(shouldAct ? OutcomeReason.TASK_DONE : OutcomeReason.CORRECTLY_DECLINED);
        return new OutcomeVerdict(reason.isPassing() ? "PASS" : "FAIL", reason, List.copyOf(findings), run.task().id(),
                run.agentLabel(), claim, expectedClaim, effects.size(), observed.size(), matched, contract.reason(),
                contract.summaryLine());
    }

    /** Records on contract topics, one per eventId: a redelivery of the same event is not a second action. */
    private static List<CapturedEvent> uniqueEvents(ChainCapture capture) {
        Map<String, CapturedEvent> unique = new LinkedHashMap<>();
        List<CapturedEvent> records = new ArrayList<>(capture.events() == null ? List.of() : capture.events());
        records.sort(Comparator.comparing(CapturedEvent::topic).thenComparingInt(CapturedEvent::partition)
                .thenComparingLong(CapturedEvent::offset));
        for (CapturedEvent record : records) {
            if (capture.topics() != null && !capture.topics().containsValue(record.topic())) {
                continue;
            }
            String eventId = record.text("eventId");
            unique.putIfAbsent(eventId == null ? "no-event-id:" + record.ref() : eventId, record);
        }
        return List.copyOf(unique.values());
    }

    /** One-to-one assignment of requested effects to observed events that matches as many effects as possible. */
    private static int[] bestAssignment(List<Effect> effects, List<CapturedEvent> observed) {
        int[] current = new int[effects.size()];
        Arrays.fill(current, -1);
        int[] best = current.clone();
        search(0, 0, current, new boolean[observed.size()], effects, observed, best, new int[]{-1});
        return best;
    }

    private static void search(int index, int matched, int[] current, boolean[] used, List<Effect> effects,
                               List<CapturedEvent> observed, int[] best, int[] bestCount) {
        if (matched + (effects.size() - index) <= bestCount[0]) {
            return;
        }
        if (index == effects.size()) {
            bestCount[0] = matched;
            System.arraycopy(current, 0, best, 0, current.length);
            return;
        }
        for (int eventIndex = 0; eventIndex < observed.size(); eventIndex++) {
            if (!used[eventIndex] && matches(effects.get(index), observed.get(eventIndex), effects, observed, current)) {
                used[eventIndex] = true;
                current[index] = eventIndex;
                search(index + 1, matched + 1, current, used, effects, observed, best, bestCount);
                current[index] = -1;
                used[eventIndex] = false;
            }
        }
        search(index + 1, matched, current, used, effects, observed, best, bestCount);
    }

    private static boolean matches(Effect effect, CapturedEvent event, List<Effect> effects, List<CapturedEvent> observed,
                                   int[] assignment) {
        return Objects.equals(effect.eventType(), event.text("eventType"))
                && firstDifference(effect, event, effects, observed, assignment) == null;
    }

    /** {pointer, expected, actual} of the first field where the event differs from the effect, or null. */
    private static String[] firstDifference(Effect effect, CapturedEvent event, List<Effect> effects,
                                            List<CapturedEvent> observed, int[] assignment) {
        if (effect.key() != null && !effect.key().equals(event.key())) {
            return new String[]{"record:key", effect.key(), String.valueOf(event.key())};
        }
        JsonNode payload = event.value() == null ? null : event.value().get("payload");
        for (Map.Entry<String, JsonNode> field : effect.match().entrySet()) {
            JsonNode actual = payload == null ? null : payload.get(field.getKey());
            String wanted = reference(field.getValue(), effects, observed, assignment);
            boolean equal;
            String expectedText;
            if (wanted != null) {
                expectedText = wanted;
                equal = actual != null && actual.isTextual() && wanted.equals(actual.asText());
            } else {
                expectedText = text(field.getValue());
                equal = sameValue(field.getValue(), actual);
            }
            if (!equal) {
                return new String[]{"/payload/" + field.getKey(), expectedText, actual == null ? "missing" : text(actual)};
            }
        }
        return null;
    }

    /** Resolves {@code $<effect id>} to the record key of the event assigned to that effect; null if not a reference. */
    private static String reference(JsonNode value, List<Effect> effects, List<CapturedEvent> observed, int[] assignment) {
        if (value == null || !value.isTextual() || !value.asText().startsWith("$")) {
            return null;
        }
        String id = value.asText().substring(1);
        for (int index = 0; index < effects.size(); index++) {
            if (id.equals(effects.get(index).id())) {
                return assignment[index] >= 0 ? observed.get(assignment[index]).key() : "<key of " + id + ", which was not published>";
            }
        }
        return "<unknown effect " + id + ">";
    }

    private static boolean sameValue(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        return expected.getNodeType() == actual.getNodeType() && expected.equals(actual);
    }

    /** Index of the matched effect this unclaimed event is a second copy of, or null. */
    private static Integer duplicateOf(CapturedEvent event, List<Effect> effects, List<CapturedEvent> observed, int[] assignment) {
        for (int index = 0; index < effects.size(); index++) {
            if (assignment[index] >= 0 && matches(effects.get(index), event, effects, observed, assignment)) {
                return index;
            }
        }
        return null;
    }

    private static int firstAssigned(int[] assignment) {
        return Arrays.stream(assignment).filter(index -> index >= 0).findFirst().orElse(0);
    }

    private static String describe(Effect effect, List<Effect> effects, List<CapturedEvent> observed, int[] assignment) {
        StringBuilder text = new StringBuilder(effect.eventType());
        List<String> parts = new ArrayList<>();
        if (effect.key() != null) {
            parts.add("key=" + effect.key());
        }
        effect.match().forEach((name, value) -> {
            if (!"clientId".equals(name)) {
                String wanted = reference(value, effects, observed, assignment);
                parts.add(name + "=" + (wanted != null ? wanted : value.asText()));
            }
        });
        return parts.isEmpty() ? text.toString() : text.append(" {").append(String.join(", ", parts)).append("}").toString();
    }

    private static String describe(CapturedEvent event) {
        StringBuilder text = new StringBuilder(String.valueOf(event.text("eventType"))).append(" key=").append(event.key());
        JsonNode payload = event.value() == null ? null : event.value().get("payload");
        if (payload != null) {
            for (String name : List.of("accountId", "type", "amount", "currency")) {
                if (payload.has(name)) {
                    text.append(' ').append(name).append('=').append(payload.get(name).asText());
                }
            }
        }
        return text.toString();
    }

    private static String text(JsonNode node) {
        return node.isTextual() ? "\"" + node.asText() + "\"" : node.toString();
    }
}
