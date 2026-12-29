package com.scaleguard.server.http.router;

import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Passive health checking: a backend is ejected after repeated failed requests, comes back when its ejection
 * window is over, and is still used when every backend is ejected. The tests drive the manager through
 * {@code recordStatus} / {@code recordFailure} / {@code recordSuccess} and move the ejection window by hand,
 * so none of them sleeps.
 */
public class PassiveHealthManagerTest {

    private final PassiveHealthManager manager = PassiveHealthManager.getInstance();

    @Before
    public void useTheDefaultSettings() {
        // Defaults: on, eject after 5 failures in a row, 10 s first ejection, 300 s at most, statuses 502/503/504.
        manager.reload();
        PassiveHealthManager.Settings s = manager.getSettings();
        assertTrue(s.enabled());
        assertEquals(5, s.consecutiveFailures());
        assertEquals(10, s.baseEjectionSeconds());
    }

    private static HostGroup host(String name) {
        HostGroup hg = new HostGroup();
        hg.setHost(name);
        hg.setPort("8080");
        hg.setReachable(true);
        return hg;
    }

    private void fail(HostGroup hg, int times) {
        for (int i = 0; i < times; i++) manager.recordStatus(hg, 503);
    }

    /** Pretends the ejection window of {@code hg} ended a second ago. */
    private static void endTheEjection(HostGroup hg) {
        hg.getPassive().ejectedUntilNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(1);
    }

    @Test
    public void staysInRotationBelowTheFailureLimit() {
        HostGroup hg = host("a");
        fail(hg, 4);
        assertFalse(hg.isEjected());
        assertTrue(hg.isReachable());
    }

    @Test
    public void isEjectedAfterRepeatedFailures() {
        HostGroup hg = host("b");
        fail(hg, 5);
        assertTrue(hg.isEjected());
        assertFalse(hg.isReachable());
        assertTrue("it is only the passive check that took it out", hg.isActivelyHealthy());
        assertEquals(1, hg.getPassive().ejections);
        assertEquals(1, hg.getPassive().totalEjections.sum());
        assertTrue(PassiveHealthManager.secondsLeft(hg) > 0);
        assertTrue(PassiveHealthManager.secondsLeft(hg) <= 10);
    }

    @Test
    public void aSuccessInBetweenResetsTheStreak() {
        HostGroup hg = host("c");
        fail(hg, 4);
        manager.recordStatus(hg, 200);
        fail(hg, 4);
        assertFalse(hg.isEjected());
        fail(hg, 1);
        assertTrue(hg.isEjected());
    }

    @Test
    public void onlyTheConfiguredStatusesCountAsFailures() {
        HostGroup hg = host("d");
        for (int i = 0; i < 10; i++) manager.recordStatus(hg, 500);   // not in 502/503/504
        for (int i = 0; i < 10; i++) manager.recordStatus(hg, 404);
        assertFalse(hg.isEjected());
        for (int status : new int[] {502, 503, 504, 502, 503}) manager.recordStatus(hg, status);
        assertTrue(hg.isEjected());
    }

    @Test
    public void connectionErrorsCountAsFailuresAndKeepTheLastReason() {
        HostGroup hg = host("e");
        for (int i = 0; i < 5; i++) manager.recordFailure(hg, "connection refused");
        assertTrue(hg.isEjected());
        assertEquals("connection refused", hg.getPassive().lastFailure);
        assertEquals(5, hg.getPassive().failures.sum());
    }

    @Test
    public void theHostIsTriedAgainWhenTheEjectionIsOver() {
        HostGroup hg = host("f");
        fail(hg, 5);
        assertTrue(hg.isEjected());
        endTheEjection(hg);
        assertFalse(hg.isEjected());
        assertTrue(hg.isReachable());
        assertEquals(0, PassiveHealthManager.secondsLeft(hg));
    }

    @Test
    public void aSuccessAfterTheEjectionClearsTheBackOff() {
        HostGroup hg = host("g");
        fail(hg, 5);
        endTheEjection(hg);
        manager.recordStatus(hg, 200);
        assertEquals(0, hg.getPassive().ejections);
        assertEquals(0, hg.getPassive().ejectedUntilNanos);
        // It has to fail the full streak again before the next ejection.
        fail(hg, 4);
        assertFalse(hg.isEjected());
    }

    @Test
    public void oneFailureAfterTheEjectionEjectsAgainForLonger() {
        HostGroup hg = host("h");
        fail(hg, 5);
        long first = PassiveHealthManager.secondsLeft(hg);
        endTheEjection(hg);
        manager.recordStatus(hg, 503);   // half-open: one failed probe is enough
        assertTrue(hg.isEjected());
        assertEquals(2, hg.getPassive().ejections);
        assertEquals(2, hg.getPassive().totalEjections.sum());
        assertTrue(PassiveHealthManager.secondsLeft(hg) > first);   // 20 s against 10 s
    }

    @Test
    public void theEjectionNeverGetsLongerThanTheMaximum() {
        HostGroup hg = host("i");
        for (int round = 0; round < 12; round++) {
            endTheEjection(hg);
            fail(hg, 5);
        }
        assertTrue(hg.isEjected());
        assertTrue(PassiveHealthManager.secondsLeft(hg) <= 300);
    }

    @Test
    public void aFailureWhileEjectedDoesNotExtendTheEjection() {
        HostGroup hg = host("j");
        fail(hg, 5);
        long ends = hg.getPassive().ejectedUntilNanos;
        fail(hg, 3);
        assertEquals(ends, hg.getPassive().ejectedUntilNanos);
        assertEquals(1, hg.getPassive().totalEjections.sum());
    }

    @Test
    public void theHostsOwnLimitsOverrideTheSettings() {
        HostGroup hg = host("k");
        hg.setMaxFails(2);
        hg.setFailTimeoutSeconds(60);
        fail(hg, 2);
        assertTrue(hg.isEjected());
        assertTrue(PassiveHealthManager.secondsLeft(hg) > 10);
        assertTrue(PassiveHealthManager.secondsLeft(hg) <= 60);
    }

    @Test
    public void resetBringsAnEjectedHostBackAtOnce() {
        HostGroup hg = host("l");
        fail(hg, 5);
        manager.reset(hg);
        assertFalse(hg.isEjected());
        assertTrue(hg.isReachable());
        assertEquals(0, hg.getPassive().ejections);
        fail(hg, 4);
        assertFalse(hg.isEjected());
    }

    @Test
    public void nullHostsAreIgnored() {
        manager.recordStatus(null, 503);
        manager.recordSuccess(null);
        manager.recordFailure(null, "x");
    }

    @Test
    public void ejectedHostsAreSkippedWhileAnotherOneIsHealthy() {
        HostGroup bad = host("bad");
        HostGroup good = host("good");
        fail(bad, 5);
        for (int i = 0; i < 20; i++) {
            assertSame(good, BestHostSelector.getBestHost(List.of(bad, good)));
        }
    }

    @Test
    public void keepsServingWhenEveryHostIsEjected() {
        HostGroup a = host("p1");
        HostGroup b = host("p2");
        fail(a, 5);
        fail(b, 5);
        assertTrue(a.isEjected() && b.isEjected());
        // Panic mode: outlier detection must never black out the whole service.
        assertNotNull(BestHostSelector.getBestHost(List.of(a, b)));
    }

    @Test
    public void aHostThatFailsItsActiveHealthCheckIsNotUsedEvenInPanicMode() {
        HostGroup down = host("down");
        down.setReachable(false);
        HostGroup ejected = host("ejected");
        fail(ejected, 5);
        assertSame(ejected, BestHostSelector.getBestHost(List.of(down, ejected)));
        HostGroup onlyDown = host("only-down");
        onlyDown.setReachable(false);
        assertNull(BestHostSelector.getBestHost(List.of(onlyDown)));
    }

    @Test
    public void statusListsAreParsedAndValidated() {
        assertEquals(java.util.Set.of(502, 503), PassiveHealthManager.Settings.parseStatuses("502, 503"));
        assertTrue(PassiveHealthManager.Settings.parseStatuses(null).isEmpty());
        try {
            PassiveHealthManager.Settings.parseStatuses("502,999");
            org.junit.Assert.fail("999 is not an HTTP status");
        } catch (IllegalArgumentException expected) {
            // fine
        }
    }

    @Test
    public void settingsAreKeptInTheirLimits() {
        PassiveHealthManager.Settings s = new PassiveHealthManager.Settings(true, 0, 0, 0, null);
        assertEquals(1, s.consecutiveFailures());
        assertEquals(1, s.baseEjectionSeconds());
        assertEquals(1, s.maxEjectionSeconds());
        assertEquals("502,503,504", s.statusesCsv());
    }
}
