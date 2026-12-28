package com.scaleguard.server.alerts;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

public class ObjectiveTest {

    private static AlertTracker.Problem at(long[] h1, long[] m5, long[] h6, long[] m30) {
        return AlertWatcher.objective("r", "shop", 99.9, Map.of(60, h1, 5, m5, 360, h6, 30, m30));
    }

    private static long[] n(long total, long failed) {
        return new long[]{total, failed};
    }

    @Test
    public void burnRate() {
        assertEquals(14.4, AlertWatcher.burnRate(144, 10_000, 99.9), 1e-6);
        assertEquals(0, AlertWatcher.burnRate(0, 0, 99.9), 0);
    }

    @Test
    public void alertsOnlyWhenBothWindowsBurn() {
        long[] ok = n(100_000, 10);
        assertNull(at(ok, n(1000, 0), ok, ok));
        assertNotNull(at(n(10_000, 200), n(1000, 20), ok, ok));             // fast burn, still going on
        assertNull(at(n(10_000, 200), n(1000, 0), ok, ok));                 // over: the short window is clean again
        assertNotNull(at(n(10_000, 70), n(1000, 7), n(60_000, 400), n(5000, 35)));   // slower burn over 6 hours
        assertNull(at(n(10_000, 70), n(1000, 7), ok, n(5000, 35)));
    }

    @Test
    public void aFewFailuresAreNoTrend() {
        assertNull(at(n(100, 3), n(10, 3), n(100, 3), n(20, 3)));
        assertNull(at(n(30, 30), n(30, 30), n(30, 30), n(30, 30)));
    }
}
