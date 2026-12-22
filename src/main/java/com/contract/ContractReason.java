package com.contract;

/**
 * Named verdict reasons. Failing reasons are declared in priority order: when several fire, the first one
 * declared becomes the primary reason (a malformed event makes the later semantic checks unreliable).
 */
public enum ContractReason {
    CONTRACT_OK(true, "Every HTTP 2xx produced exactly its contract-valid event, linked by ids and trace context."),
    DUPLICATE_DELIVERY_TOLERATED(true, "At-least-once redelivery of an identical event (same eventId) was deduplicated."),

    SCHEMA_VIOLATION(false, "An event does not match its versioned JSON Schema."),
    MISSING_EVENT(false, "An HTTP 2xx write has no matching event for its key and event type."),
    UNEXPECTED_EVENT(false, "An event for a chain key was published that no HTTP 2xx write of the chain promised."),
    DUPLICATE_CONFLICT(false, "Two records share an eventId but carry different content (not a redelivery)."),
    OUT_OF_ORDER_PER_KEY(false, "Events for one key are not in lifecycle/timestamp order within their partition."),
    CHAIN_LINK_BROKEN(false, "client -> account -> transaction references or currency do not line up."),
    HTTP_EVENT_MISMATCH(false, "The event disagrees with the HTTP write that produced it (payload, or a timestamp outside the"
            + " handling SERVER span), or a rejected request published."),
    TRACE_CONTEXT_BROKEN(false, "W3C trace context does not tie HTTP request, server span, Kafka record and consumer together.");

    private final boolean passing;
    private final String meaning;

    ContractReason(boolean passing, String meaning) {
        this.passing = passing;
        this.meaning = meaning;
    }

    public boolean isPassing() {
        return passing;
    }

    public String meaning() {
        return meaning;
    }
}
