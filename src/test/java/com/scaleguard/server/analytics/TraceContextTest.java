package com.scaleguard.server.analytics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/** The trace id joins the log lines of one request in the client, the gateway and the backend. */
public class TraceContextTest {

    private static final String ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN = "00f067aa0ba902b7";

    private static void assertNewId(String message, String traceparent) {
        String id = TraceContext.traceId(traceparent);
        assertTrue(message + ": " + id, id.matches("[0-9a-f]{32}"));
        assertNotEquals(message, ID, id);
        assertNotEquals(message, "0".repeat(32), id);
    }

    @Test
    public void validTraceparentKeepsItsTraceId() {
        assertEquals(ID, TraceContext.traceId("00-" + ID + "-" + SPAN + "-01"));
        assertEquals("not sampled", ID, TraceContext.traceId("00-" + ID + "-" + SPAN + "-00"));
    }

    @Test
    public void laterVersionWithMoreFieldsKeepsItsTraceId() {
        assertEquals(ID, TraceContext.traceId("01-" + ID + "-" + SPAN + "-01-extra"));
    }

    @Test
    public void missingTraceparentGetsANewId() {
        assertNewId("null", null);
        assertNewId("empty", "");
    }

    @Test
    public void malformedTraceparentGetsANewId() {
        assertNewId("no dashes", "00" + ID + SPAN + "01" + "-----");
        assertNewId("too short", "00-" + ID + "-" + SPAN);
        assertNewId("short trace id", "00-" + ID.substring(1) + "-" + SPAN + "-01-");
        assertNewId("not hex", "00-" + ID.replace('4', 'g') + "-" + SPAN + "-01");
        assertNewId("upper case", "00-" + ID.toUpperCase() + "-" + SPAN + "-01");
    }

    @Test
    public void allZeroTraceIdGetsANewId() {
        assertNewId("all zero", "00-" + "0".repeat(32) + "-" + SPAN + "-01");
    }

    @Test
    public void newIdsDiffer() {
        assertNotEquals(TraceContext.traceId(null), TraceContext.traceId(null));
    }

    @Test
    public void traceparentKeepsTheTraceAndStartsANewSpan() {
        String first = TraceContext.traceparent(ID);
        String second = TraceContext.traceparent(ID);
        assertTrue(first, first.matches("00-" + ID + "-[0-9a-f]{16}-01"));
        assertNotEquals("each hop has its own span", first, second);
        assertEquals("the next gateway reads the same trace", ID, TraceContext.traceId(first));
    }
}
