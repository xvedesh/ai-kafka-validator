package com.contract;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

/** One HTTP call of the business chain as the test client saw it. Never stores the Authorization header. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record HttpOutcome(String step, String method, String path, String entityType, String entityId, int status,
                          String requestTraceparent, String responseTraceresponse, JsonNode responseBody) {

    public boolean isSuccess() {
        return status >= 200 && status < 300;
    }

    /** Event type the mock API contract promises for this write, e.g. POST + TRANSACTION -> TRANSACTION_CREATED. */
    public String expectedEventType() {
        String suffix = switch (method.toUpperCase(java.util.Locale.ROOT)) {
            case "POST" -> "_CREATED";
            case "PUT" -> "_UPDATED";
            case "PATCH" -> "_PATCHED";
            case "DELETE" -> "_DELETED";
            default -> null;
        };
        return suffix == null ? null : entityType + suffix;
    }
}
