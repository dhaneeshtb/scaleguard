package com.scaleguard.server.http.router;

import org.junit.Test;

import static org.junit.Assert.*;

public class CircuitBreakerTest {

    private static TargetSystem target(String id, int openSeconds) {
        TargetSystem t = new TargetSystem();
        t.setId(id);
        t.setCircuitBreaker(true);
        t.setCbMinRequests(4);
        t.setCbErrorPercent(50);
        t.setCbOpenSeconds(openSeconds);
        return t;
    }

    @Test
    public void offWhenNotEnabled() {
        TargetSystem t = new TargetSystem();
        t.setId("off");
        assertNull(CircuitBreaker.of(t));
    }

    @Test
    public void staysClosedBelowMinimumRequests() {
        TargetSystem t = target("min", 30);
        CircuitBreaker cb = CircuitBreaker.of(t);
        for (int i = 0; i < 3; i++) { assertTrue(cb.allow(t)); cb.record(false); }
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
    }

    @Test
    public void opensAtErrorRateThenShortCircuits() {
        TargetSystem t = target("open", 30);
        CircuitBreaker cb = CircuitBreaker.of(t);
        cb.record(true);
        cb.record(true);
        cb.record(false);
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        cb.record(false);   // 2 of 4 failed = 50%
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        assertFalse(cb.allow(t));
    }

    @Test
    public void halfOpenTrialClosesOrReopens() throws Exception {
        TargetSystem t = target("half", 1);
        CircuitBreaker cb = CircuitBreaker.of(t);
        for (int i = 0; i < 4; i++) cb.record(false);
        assertFalse(cb.allow(t));
        Thread.sleep(1100);
        assertTrue(cb.allow(t));    // the trial
        assertFalse(cb.allow(t));   // only one at a time
        cb.record(false);
        assertEquals(CircuitBreaker.State.OPEN, cb.state());
        Thread.sleep(1100);
        assertTrue(cb.allow(t));
        cb.record(true);
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
        assertTrue(cb.allow(t));
    }

    @Test
    public void resetCloses() {
        TargetSystem t = target("reset", 30);
        CircuitBreaker cb = CircuitBreaker.of(t);
        for (int i = 0; i < 4; i++) cb.record(false);
        cb.reset();
        assertTrue(cb.allow(t));
        assertEquals(CircuitBreaker.State.CLOSED, cb.state());
    }
}
