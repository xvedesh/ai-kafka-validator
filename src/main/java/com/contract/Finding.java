package com.contract;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One contract check result. {@code eventRef} is {@code topic/partition@offset} for an observed record or
 * {@code topic#key:EVENT_TYPE} for a record that should exist but does not.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Finding(ContractReason reason, String eventRef, String eventId, String key, String pointer,
                      String expected, String actual, String message) {

    public String oneLine() {
        StringBuilder line = new StringBuilder(reason.name());
        append(line, "event", eventRef);
        append(line, "eventId", eventId);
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
