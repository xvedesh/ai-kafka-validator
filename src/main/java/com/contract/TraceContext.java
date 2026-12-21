package com.contract;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * W3C Trace Context {@code traceparent} value (version 00). Only identifiers and flags; no baggage.
 */
public record TraceContext(String traceId, String spanId, String traceFlags) {
    private static final Pattern TRACEPARENT = Pattern.compile("^00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})$");
    private static final String ZERO_TRACE_ID = "0".repeat(32);
    private static final String ZERO_SPAN_ID = "0".repeat(16);
    private static final SecureRandom RANDOM = new SecureRandom();

    public static Optional<TraceContext> parse(String traceparent) {
        if (traceparent == null) {
            return Optional.empty();
        }
        // W3C Trace Context level 1: version 00, lowercase hex only, no surrounding whitespace. Uppercase or padded
        // values are invalid and must be ignored (the receiver then starts a new trace), so they are rejected here.
        Matcher matcher = TRACEPARENT.matcher(traceparent);
        if (!matcher.matches() || ZERO_TRACE_ID.equals(matcher.group(1)) || ZERO_SPAN_ID.equals(matcher.group(2))) {
            return Optional.empty();
        }
        return Optional.of(new TraceContext(matcher.group(1), matcher.group(2), matcher.group(3)));
    }

    public static TraceContext newRoot() {
        return new TraceContext(randomHex(16), randomHex(8), "01");
    }

    /** A new span in the same trace. */
    public TraceContext child() {
        return new TraceContext(traceId, randomHex(8), traceFlags);
    }

    public String toTraceparent() {
        return "00-" + traceId + "-" + spanId + "-" + traceFlags;
    }

    private static String randomHex(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return HexFormat.of().formatHex(buffer);
    }
}
