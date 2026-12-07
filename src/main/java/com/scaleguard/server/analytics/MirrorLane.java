package com.scaleguard.server.analytics;

import com.scaleguard.server.http.router.MirrorPolicy;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.TargetSystem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * One mirror (target id + mirror name) on this node: its counters, recent problems, ledger head, and the delivery rules
 * every durable transport shares ({@link #attempt}). Also runs the worker that delivers the embedded queue in order.
 */
final class MirrorLane {

    private static final Logger LOG = LoggerFactory.getLogger(MirrorLane.class);
    private static final int RECENT = 50;
    private static final Map<String, MirrorLane> LANES = new ConcurrentHashMap<>();

    enum Result { DELIVERED, REJECTED, RETRY, DEAD }

    record Attempt(Result result, int status, String why) {}

    /** A durable copy being delivered (from the embedded queue or a Kafka record). */
    record Row(long seq, long ts, String method, String uri, String headers, byte[] body, int primaryStatus, int attempts,
               String ref, long ledgerSeq, String ledgerHash, String ledgerPrev) {

        Row withAttempts(int n) {
            return new Row(seq, ts, method, uri, headers, body, primaryStatus, n, ref, ledgerSeq, ledgerHash, ledgerPrev);
        }

        /** Idempotency key (the backup can drop a retried duplicate) and, with a ledger, the chain entry. */
        Map<String, String> extraHeaders() {
            Map<String, String> h = new LinkedHashMap<>(4);
            if (ref != null) h.put("Idempotency-Key", ref);
            if (ledgerSeq > 0) {
                h.put("X-ScaleGuard-Ledger-Seq", String.valueOf(ledgerSeq));
                h.put("X-ScaleGuard-Ledger-Hash", ledgerHash);
                h.put("X-ScaleGuard-Ledger-Prev", ledgerPrev);
            }
            return h;
        }
    }

    static MirrorLane of(String targetId, String name) {
        return LANES.computeIfAbsent(targetId + ":" + name, k -> new MirrorLane(k, targetId, name));
    }

    static MirrorLane get(String key) {
        return LANES.get(key);
    }

    static Collection<MirrorLane> all() {
        return LANES.values();
    }

    /** Transient answers a durable mirror retries, holding its queue: connection errors, 408, 429, 5xx. */
    static boolean retryable(int status) {
        return status == 0 || status == 408 || status == 429 || status >= 500;
    }

    final String key, targetId, name;
    final AtomicLong seq = new AtomicLong();          // embedded queue order
    final AtomicLong ledgerSeq = new AtomicLong();
    final AtomicInteger inFlight = new AtomicInteger();
    final LongAdder sent = new LongAdder(), delivered = new LongAdder(), rejected = new LongAdder(), failed = new LongAdder(),
            mismatched = new LongAdder(), dropped = new LongAdder(), skipped = new LongAdder(),
            clientFailures = new LongAdder();   // strict: requests failed because this mirror failed
    final Semaphore signal = new Semaphore(0);
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    volatile String ledgerHead = MirrorLedger.GENESIS;  // written by one thread at a time (the queue writer or the Kafka pump)
    volatile boolean paused;
    volatile long kafkaPending = -1;                    // kafka: records not yet delivered; -1 = not kafka / unknown
    volatile long kafkaHeadTs;
    volatile String lastError;
    volatile long lastErrorMs, lastDeliveredMs;
    private Thread worker;

    private MirrorLane(String key, String targetId, String name) {
        this.key = key;
        this.targetId = targetId;
        this.name = name;
    }

    /** Current settings from the route table (edits apply to the backlog too); null when the mirror was removed. */
    MirrorPolicy policy() {
        TargetSystem t = RouteTable.getInstance().getTargetSystems().get(targetId);
        if (t == null || t.getMirrors() == null) return null;
        for (MirrorPolicy p : t.getMirrors()) if (p != null && name.equals(p.getName())) return p;
        return null;
    }

    void error(String why) {
        lastError = why;
        lastErrorMs = System.currentTimeMillis();
    }

    void event(String method, String uri, int primary, int status, String result, String error) {
        if (error != null) error(error);
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ts", System.currentTimeMillis());
        e.put("method", method);
        e.put("uri", uri);
        e.put("primaryStatus", primary);
        e.put("mirrorStatus", status);
        e.put("result", result);
        if (error != null) e.put("error", error);
        synchronized (recent) {
            recent.addFirst(e);
            while (recent.size() > RECENT) recent.removeLast();
        }
    }

    List<Map<String, Object>> recent() {
        synchronized (recent) {
            return new ArrayList<>(recent);
        }
    }

    /** Counts an answer; a status class other than the primary's is a mismatch (the two systems disagree). */
    void answered(String method, String uri, int primary, int status) {
        sent.increment();
        if (status >= 200 && status < 400) {
            delivered.increment();
            lastDeliveredMs = System.currentTimeMillis();
        } else if (status < 500) {
            rejected.increment();
        } else {
            failed.increment();
        }
        if (status / 100 != primary / 100) {
            mismatched.increment();
            event(method, uri, primary, status, "mismatch", null);
        }
    }

    /**
     * Sends one durable copy and counts it. 2xx/3xx DELIVERED, 4xx REJECTED; 5xx, 408, 429 and connection errors RETRY
     * (the caller keeps it at the head and backs off) until maxAttempts makes it DEAD.
     */
    Attempt attempt(MirrorPolicy p, Row r) throws InterruptedException {
        int status;
        String err = null;
        try {
            status = TrafficMirror.HTTP.send(TrafficMirror.request(p, r.method(), r.uri(), r.headers(), r.body(), r.extraHeaders()),
                    HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            status = 0;
            err = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
        }
        if (!retryable(status)) {
            answered(r.method(), r.uri(), r.primaryStatus(), status);
            if (status < 400) return new Attempt(Result.DELIVERED, status, null);
            event(r.method(), r.uri(), r.primaryStatus(), status, "rejected", "HTTP " + status);
            return new Attempt(Result.REJECTED, status, "HTTP " + status);
        }
        failed.increment();
        int attempts = r.attempts() + 1;
        String why = err != null ? err : "HTTP " + status;
        if (p.maxAttempts() > 0 && attempts >= p.maxAttempts()) {
            event(r.method(), r.uri(), r.primaryStatus(), status, "dead", why + " (after " + attempts + " attempts)");
            return new Attempt(Result.DEAD, status, why);
        }
        error(why + " — retrying " + r.method() + " " + r.uri() + " (attempt " + attempts + ")");
        return new Attempt(Result.RETRY, status, why);
    }

    /** Ledger outcome for a finished attempt, or null (no ledger entry, or still retrying). */
    static MirrorLedger.Outcome outcome(Row r, Attempt a) {
        if (r.ledgerSeq() <= 0 || a.result() == Result.RETRY) return null;
        return new MirrorLedger.Outcome(r.ledgerSeq(), a.result().name().toLowerCase(), a.status());
    }

    /** Waits before the next try; pause / resume / retry / skip from the admin API wake it early. */
    void backoff(int attempts) throws InterruptedException {
        if (signal.tryAcquire(Math.min(30_000L, 500L << Math.min(attempts, 6)), TimeUnit.MILLISECONDS)) signal.drainPermits();
    }

    void wake() {
        signal.release();
    }

    // ------------------------------------------------------------------ embedded queue worker

    synchronized void startWorker() {
        if (worker == null) worker = Thread.ofVirtual().name("sg-mirror-" + key).start(this::deliverLoop);
    }

    private void deliverLoop() {
        while (true) {
            try {
                MirrorPolicy p = paused ? null : policy();
                List<Row> page = p == null || !MirrorQueueStore.isStarted() ? List.of() : MirrorQueueStore.load(key, 100);
                if (page.isEmpty()) {
                    signal.tryAcquire(1, TimeUnit.SECONDS);
                    signal.drainPermits();
                    continue;
                }
                deliver(p, page);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                error(t.toString());
                LOG.warn("Mirror {} delivery failed: {}", key, t.toString());
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** Sends a page in order; stops at the first copy that has to be retried (it stays at the head of the queue). */
    private void deliver(MirrorPolicy p, List<Row> page) throws Exception {
        List<Long> done = new ArrayList<>();
        List<MirrorLedger.Outcome> outcomes = new ArrayList<>();
        try {
            for (Row r : page) {
                if (paused) return;
                Attempt a = attempt(p, r);
                MirrorLedger.Outcome o = outcome(r, a);
                if (o != null) outcomes.add(o);
                switch (a.result()) {
                    case DELIVERED -> done.add(r.seq());
                    case REJECTED -> MirrorQueueStore.mark(key, r.seq(), "rejected", a.status(), a.why(), r.attempts() + 1);
                    case DEAD -> MirrorQueueStore.mark(key, r.seq(), "dead", a.status(), a.why(), r.attempts() + 1);
                    case RETRY -> {
                        MirrorQueueStore.mark(key, r.seq(), "pending", a.status(), a.why(), r.attempts() + 1);
                        flush(done, outcomes);
                        backoff(r.attempts() + 1);
                        return;
                    }
                }
            }
        } finally {
            flush(done, outcomes);
        }
    }

    /** One delete and one ledger update per page, not per copy. */
    private void flush(List<Long> done, List<MirrorLedger.Outcome> outcomes) throws SQLException {
        MirrorQueueStore.delete(key, done);
        MirrorLedger.outcomes(key, outcomes);
        done.clear();
        outcomes.clear();
    }
}
