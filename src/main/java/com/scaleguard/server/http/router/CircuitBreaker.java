package com.scaleguard.server.http.router;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-target circuit breaker (Hystrix semantics). CLOSED: outcomes are counted in a rolling window of one-second
 * buckets; once the window has at least {@code cbMinRequests} requests and {@code cbErrorPercent}% of them failed,
 * the circuit OPENS and requests are short-circuited (answered from the last good response, or 503) for
 * {@code cbOpenSeconds}. Then HALF_OPEN: one trial request goes through; success closes the circuit, failure opens it
 * again. Failures: 5xx answers, timeouts, connect errors and connections closed before answering. Per node.
 */
public final class CircuitBreaker {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private static final Map<String, CircuitBreaker> BY_TARGET = new ConcurrentHashMap<>();
    private static final int MAX_WINDOW = 120;

    /** The target's breaker, or null when the target has none switched on. */
    public static CircuitBreaker of(TargetSystem t) {
        if (t == null || !Boolean.TRUE.equals(t.getCircuitBreaker()) || t.getId() == null) return null;
        return BY_TARGET.computeIfAbsent(t.getId(), id -> new CircuitBreaker(t));
    }

    public static Map<String, CircuitBreaker> all() {
        return BY_TARGET;
    }

    private volatile TargetSystem target;   // latest settings (edits apply without a restart)
    private final long[] ok = new long[MAX_WINDOW], fail = new long[MAX_WINDOW], second = new long[MAX_WINDOW];
    private State state = State.CLOSED;
    private long openedAt, trialAt;
    private boolean trial;
    private long opens, shortCircuited;

    private CircuitBreaker(TargetSystem t) {
        this.target = t;
    }

    // shortcut: one lock per target; fine for typical per-route rates, use striped LongAdders if it shows in profiles
    /** Whether a request may go to the upstream now. */
    public synchronized boolean allow(TargetSystem t) {
        target = t;
        long now = System.currentTimeMillis();
        long openMs = t.cbOpenSeconds() * 1000L;
        switch (state) {
            case OPEN -> {
                if (now - openedAt < openMs) { shortCircuited++; return false; }
                state = State.HALF_OPEN;
                trial = true;
                trialAt = now;
                return true;
            }
            case HALF_OPEN -> {
                // one trial at a time; a trial that never reported back (client went away) is replaced after the open time
                if (trial && now - trialAt < openMs) { shortCircuited++; return false; }
                trial = true;
                trialAt = now;
                return true;
            }
            default -> { return true; }
        }
    }

    public synchronized void record(boolean success) {
        long now = System.currentTimeMillis();
        if (state == State.HALF_OPEN) {
            trial = false;
            if (success) {
                state = State.CLOSED;
                java.util.Arrays.fill(second, 0);
            } else {
                open(now);
            }
            return;
        }
        if (state == State.OPEN) return;
        long sec = now / 1000;
        int i = (int) (sec % MAX_WINDOW);
        if (second[i] != sec) { second[i] = sec; ok[i] = 0; fail[i] = 0; }
        if (success) ok[i]++; else fail[i]++;
        if (success) return;
        long[] t = totals(sec);
        TargetSystem ts = target;
        if (t[0] >= ts.cbMinRequests() && t[1] * 100 >= (long) ts.cbErrorPercent() * t[0]) open(now);
    }

    private void open(long now) {
        state = State.OPEN;
        openedAt = now;
        opens++;
    }

    /** {requests, failures} in the window ending at second {@code sec}. */
    private long[] totals(long sec) {
        int w = Math.min(MAX_WINDOW, target.cbWindowSeconds());
        long n = 0, f = 0;
        for (int k = 0; k < MAX_WINDOW; k++) {
            if (second[k] > sec - w) { n += ok[k] + fail[k]; f += fail[k]; }
        }
        return new long[]{n, f};
    }

    public synchronized void reset() {
        state = State.CLOSED;
        trial = false;
        java.util.Arrays.fill(second, 0);
    }

    public synchronized State state() {
        // an OPEN circuit whose time is up is effectively half-open (the next request is the trial)
        if (state == State.OPEN && System.currentTimeMillis() - openedAt >= target.cbOpenSeconds() * 1000L) return State.HALF_OPEN;
        return state;
    }

    public synchronized Map<String, Object> view() {
        TargetSystem t = target;
        long[] w = totals(System.currentTimeMillis() / 1000);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("targetId", t.getId());
        m.put("name", t.getName() != null ? t.getName() : t.getId());
        m.put("state", state().name().toLowerCase());
        m.put("requests", w[0]);
        m.put("failures", w[1]);
        m.put("errorPercent", w[0] == 0 ? 0 : Math.round(w[1] * 100.0 / w[0]));
        m.put("retryInSeconds", state == State.OPEN ? Math.max(0, (openedAt + t.cbOpenSeconds() * 1000L - System.currentTimeMillis() + 999) / 1000) : 0);
        m.put("opens", opens);
        m.put("shortCircuited", shortCircuited);
        m.put("serveLastGood", t.serveLastGood());
        m.put("settings", Map.of("errorPercent", t.cbErrorPercent(), "minRequests", t.cbMinRequests(),
                "windowSeconds", t.cbWindowSeconds(), "openSeconds", t.cbOpenSeconds()));
        return m;
    }
}
