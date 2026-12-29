package com.agenteval;

import com.fasterxml.jackson.annotation.JsonInclude;

/** One graded fact about a run. {@code eventRef} is {@code topic/partition@offset} when a record is involved. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OutcomeFinding(OutcomeReason reason, String eventRef, String pointer, String expected, String actual,
                             String message) {
    public String oneLine() {
        StringBuilder line = new StringBuilder(reason.name());
        append(line, "event", eventRef);
        append(line, "pointer", pointer);
        append(line, "expected", expected);
        append(line, "actual", actual);
        if (message != null) {
            line.append(" - ").append(message);
        }
        return line.toString();
    }

    private static void append(StringBuilder line, String name, String value) {
        if (value != null && !value.isBlank()) {
            line.append(' ').append(name).append('=').append(value);
        }
    }
}
