package com.contract;

import org.testng.Assert;
import org.testng.annotations.Test;

public class TraceContextTest {

    @Test
    public void parsesAValidLowercaseTraceparent() {
        TraceContext context = TraceContext.parse("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01").orElseThrow();
        Assert.assertEquals(context.traceId(), "4bf92f3577b34da6a3ce929d0e0e4736");
        Assert.assertEquals(context.spanId(), "00f067aa0ba902b7");
        Assert.assertEquals(context.toTraceparent(), "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
    }

    @Test
    public void rejectsInvalidValuesIncludingUppercaseAndPadding() {
        // W3C Trace Context level 1: trace-id and parent-id are lowercase hex; a receiver must ignore anything else.
        for (String invalid : new String[]{null, "", "garbage", "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
                "00-4bf92f3577b34da6a3ce929d0e0e473-00f067aa0ba902b7-01",
                "00-4BF92F3577B34DA6A3CE929D0E0E4736-00F067AA0BA902B7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00F067AA0BA902B7-01",
                " 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01 "}) {
            Assert.assertTrue(TraceContext.parse(invalid).isEmpty(), "accepted: [" + invalid + "]");
        }
    }

    @Test
    public void childSpansStayInTheTrace() {
        TraceContext root = TraceContext.newRoot();
        TraceContext child = root.child();
        Assert.assertEquals(child.traceId(), root.traceId());
        Assert.assertNotEquals(child.spanId(), root.spanId());
        Assert.assertTrue(TraceContext.parse(child.toTraceparent()).isPresent());
    }
}
