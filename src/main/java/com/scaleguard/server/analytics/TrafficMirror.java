package com.scaleguard.server.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.router.MirrorPolicy;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.utils.JSON;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Request mirroring, built in (Envoy's request_mirror_policies) with store-and-forward: requests a target proxies are
 * also sent to the target's mirrors ({@link MirrorPolicy}). The client only ever gets the primary's answer.
 * <ul>
 *   <li>Fire and forget (default): the copy is sent asynchronously once the primary has answered; at most
 *       {@code scaleguard.mirror.maxInFlight} copies per mirror are in flight, the rest are dropped (counted).</li>
 *   <li>Durable: copies are queued in the analytics DuckDB ({@code mirror_queue}) and delivered one at a time in arrival
 *       order. 2xx/3xx = delivered (row removed); 4xx = rejected (kept, delivery goes on); 5xx, 408, 429 and connection
 *       errors are retried with backoff and hold the queue, so order is kept and a secondary that is down catches up when
 *       it is back. Pausing a mirror keeps queueing and delivers later. Survives restarts (at-least-once).</li>
 * </ul>
 * Copies carry {@code X-ScaleGuard-Mirror: <name>} (and are never mirrored again) and {@code X-Forwarded-Host}.
 * Per node: each node mirrors the traffic it proxies.
 */
public final class TrafficMirror {

    private static final Logger LOG = LoggerFactory.getLogger(TrafficMirror.class);
    public static final String HEADER = "X-ScaleGuard-Mirror";

    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();

    private static final int MAX_IN_FLIGHT = Integer.getInteger("scaleguard.mirror.maxInFlight", 512);
    private static final long QUEUE_BYTES = Long.getLong("scaleguard.mirror.queueBytes", 256L << 20);
    private static final int RECENT = 50;

    static final Map<String, Lane> LANES = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedQueue<Copy> QUEUE = new ConcurrentLinkedQueue<>();
    private static final AtomicLong queuedBytes = new AtomicLong();
    private static final Map<String, Set<String>> METHODS = new ConcurrentHashMap<>();
    private static final Map<String, Pattern> PATTERNS = new ConcurrentHashMap<>();
    private static final Pattern INVALID = Pattern.compile("(?!)");
    private static volatile boolean started;   // durable storage ready

    private TrafficMirror() {}

    /** One request copy for one mirror. Request data is shared between the copies of one request. */
    public static final class Copy {
        final Lane lane;
        final MirrorPolicy p;
        final String method, uri, headers;
        final byte[] body;
        final long ts = System.currentTimeMillis();
        long seq;
        int primaryStatus;

        Copy(Lane lane, MirrorPolicy p, String method, String uri, String headers, byte[] body) {
            this.lane = lane;
            this.p = p;
            this.method = method;
            this.uri = uri;
            this.headers = headers;
            this.body = body;
        }

        long size() {
            return body.length + headers.length() + uri.length() + 128;
        }
    }

    /** A mirror's delivery state on this node (target id + mirror name). */
    static final class Lane {
        final String key, targetId, name;
        final AtomicLong seq = new AtomicLong();
        final AtomicInteger inFlight = new AtomicInteger();
        final LongAdder sent = new LongAdder(), delivered = new LongAdder(), rejected = new LongAdder(), failed = new LongAdder(),
                mismatched = new LongAdder(), dropped = new LongAdder(), skipped = new LongAdder(),
                clientFailures = new LongAdder();   // strict: requests failed because this mirror failed
        final Deque<Map<String, Object>> recent = new ArrayDeque<>();
        final Semaphore signal = new Semaphore(0);
        volatile boolean paused;
        volatile String lastError;
        volatile long lastErrorMs, lastDeliveredMs;
        private Thread worker;

        Lane(String key, String targetId, String name) {
            this.key = key;
            this.targetId = targetId;
            this.name = name;
        }

        /** Current settings from the route table (edits apply to the backlog too); null when the mirror was removed. */
        MirrorPolicy policy() {
            TargetSystem t = RouteTable.getInstance().getTargetSystems().get(targetId);
            if (t == null || t.getMirrors() == null) return null;
            for (MirrorPolicy p : t.getMirrors()) if (name.equals(p.getName())) return p;
            return null;
        }

        void event(String method, String uri, int primary, int status, String result, String error) {
            if (error != null) {
                lastError = error;
                lastErrorMs = System.currentTimeMillis();
            }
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

        synchronized void startWorker() {
            if (worker == null) worker = Thread.ofVirtual().name("sg-mirror-" + key).start(this::deliverLoop);
        }

        private void deliverLoop() {
            while (true) {
                try {
                    MirrorPolicy p = paused ? null : policy();
                    List<Row> page = p == null || !started ? List.of() : load(key, 100);
                    if (page.isEmpty()) {
                        signal.tryAcquire(1, TimeUnit.SECONDS);
                        signal.drainPermits();
                        continue;
                    }
                    deliver(p, page);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable t) {
                    lastError = t.toString();
                    lastErrorMs = System.currentTimeMillis();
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
            try {
                for (Row r : page) {
                    if (paused) return;
                    int status;
                    String err = null;
                    try {
                        status = HTTP.send(request(p, r.method, r.uri, r.headers, r.body), HttpResponse.BodyHandlers.discarding()).statusCode();
                    } catch (InterruptedException e) {
                        throw e;
                    } catch (Exception e) {
                        status = 0;
                        err = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
                    }
                    if (!retryable(status)) {
                        answered(r.method, r.uri, r.primaryStatus, status);
                        if (status < 400) {
                            done.add(r.seq);
                        } else {
                            event(r.method, r.uri, r.primaryStatus, status, "rejected", "HTTP " + status);
                            mark(r.seq, "rejected", status, "HTTP " + status, r.attempts + 1);
                        }
                        continue;
                    }
                    failed.increment();
                    int attempts = r.attempts + 1;
                    String why = err != null ? err : "HTTP " + status;
                    flush(done);
                    if (p.maxAttempts() > 0 && attempts >= p.maxAttempts()) {
                        event(r.method, r.uri, r.primaryStatus, status, "dead", why + " (after " + attempts + " attempts)");
                        mark(r.seq, "dead", status, why, attempts);
                        continue;
                    }
                    lastError = why + " — retrying " + r.method + " " + r.uri + " (attempt " + attempts + ")";
                    lastErrorMs = System.currentTimeMillis();
                    mark(r.seq, "pending", status, why, attempts);
                    // backoff; pause / resume / retry / skip from the admin API wake it early
                    if (signal.tryAcquire(Math.min(30_000L, 500L << Math.min(attempts, 6)), TimeUnit.MILLISECONDS)) signal.drainPermits();
                    return;
                }
            } finally {
                flush(done);
            }
        }

        private void flush(List<Long> done) throws SQLException {
            if (done.isEmpty()) return;
            StringBuilder in = new StringBuilder();
            for (Long s : done) in.append(in.isEmpty() ? "" : ",").append(s);
            done.clear();
            AccessLogStore.getInstance().withDb(db -> {
                try (PreparedStatement ps = db.prepareStatement("DELETE FROM mirror_queue WHERE mirror_key = ? AND seq IN (" + in + ")")) {
                    ps.setString(1, key);
                    return ps.executeUpdate();
                }
            });
        }

        private void mark(long seq, String state, int status, String error, int attempts) throws SQLException {
            AccessLogStore.getInstance().withDb(db -> {
                try (PreparedStatement ps = db.prepareStatement(
                        // only while still pending: a skip or purge from the admin API during the send wins
                        "UPDATE mirror_queue SET state = ?, mirror_status = ?, last_error = ?, attempts = ? WHERE mirror_key = ? AND seq = ? AND state = 'pending'")) {
                    ps.setString(1, state);
                    ps.setShort(2, (short) status);
                    ps.setString(3, error);
                    ps.setInt(4, attempts);
                    ps.setString(5, key);
                    ps.setLong(6, seq);
                    return ps.executeUpdate();
                }
            });
        }
    }

    record Row(long seq, String method, String uri, String headers, byte[] body, int primaryStatus, int attempts) {}

    /** Transient answers that a durable mirror retries (holding the queue): connection errors, 408, 429, 5xx. */
    static boolean retryable(int status) {
        return status == 0 || status == 408 || status == 429 || status >= 500;
    }

    private static Lane lane(String targetId, String name) {
        return LANES.computeIfAbsent(targetId + ":" + name, k -> new Lane(k, targetId, name));
    }

    // ------------------------------------------------------------------ hot path

    /** Copies for the target's mirrors that want this request, or null. Called on the I/O thread for every routed request. */
    public static List<Copy> copies(TargetSystem t, HttpRequest req) {
        List<MirrorPolicy> ms = t == null ? null : t.getMirrors();
        if (ms == null || ms.isEmpty() || t.getId() == null || req.headers().contains(HEADER)) return null;
        String uri = req.uri();
        int q = uri.indexOf('?');
        String path = q < 0 ? uri : uri.substring(0, q);
        String method = req.method().name();
        List<Copy> out = null;
        String headers = null;
        byte[] body = null;
        for (MirrorPolicy p : ms) {
            if (p == null || !p.enabled() || !matches(p, method, path)) continue;
            Lane lane = lane(t.getId(), p.getName());
            if (p.percent() < 100 && ThreadLocalRandom.current().nextInt(100) >= p.percent()) {
                lane.skipped.increment();
                continue;
            }
            if (headers == null) {
                headers = TrafficRecorder.headersJson(req.headers());
                ByteBuf b = req instanceof FullHttpRequest f ? f.content() : null;
                body = new byte[b == null ? 0 : b.readableBytes()];
                if (b != null) b.getBytes(b.readerIndex(), body);
            }
            if (out == null) out = new ArrayList<>(2);
            out.add(new Copy(lane, p, method, uri, headers, body));
        }
        return out;
    }

    static boolean matches(MirrorPolicy p, String method, String path) {
        String m = p.getMethods();
        if (m != null && !m.isBlank()) {
            Set<String> set = METHODS.computeIfAbsent(m, TrafficRecorder::methodSet);
            if (!set.isEmpty() && !set.contains(method)) return false;
        }
        String re = p.getPattern();
        if (re == null || re.isEmpty()) return true;
        Pattern pat = PATTERNS.computeIfAbsent(re, r -> {
            try {
                return Pattern.compile(r);
            } catch (PatternSyntaxException e) {
                LOG.warn("Mirror {}: invalid path pattern {} — nothing is mirrored", p.getName(), r);
                return INVALID;
            }
        });
        return pat.matcher(path).find();
    }

    /** From {@link AccessRecord#finish}: the primary has answered; send or queue the copies. */
    static void dispatch(AccessRecord r) {
        List<Copy> cs = r.mirrors;
        r.mirrors = null;
        boolean proxied = AccessRecord.PROXIED.equals(r.outcome);
        for (Copy c : cs) {
            // primary failed or never reached (blocked, cached, circuit open): the secondary must not get what the primary didn't
            if (!proxied || (c.p.onlyIfPrimaryOk() && r.status >= 400)) {
                c.lane.skipped.increment();
                continue;
            }
            c.primaryStatus = r.status;
            if (c.p.durable()) enqueue(c);
            else send(c);
        }
    }

    private static void send(Copy c) {
        Lane l = c.lane;
        if (l.paused) {
            l.skipped.increment();
            return;
        }
        if (l.inFlight.incrementAndGet() > MAX_IN_FLIGHT) {
            l.inFlight.decrementAndGet();
            l.dropped.increment();
            return;
        }
        java.net.http.HttpRequest req;
        try {
            req = request(c.p, c.method, c.uri, c.headers, c.body);
        } catch (RuntimeException e) {
            l.inFlight.decrementAndGet();
            l.failed.increment();
            l.event(c.method, c.uri, c.primaryStatus, 0, "error", e.toString());
            return;
        }
        HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding()).whenComplete((resp, err) -> {
            l.inFlight.decrementAndGet();
            outcome(c, resp, err);
        });
    }

    /** Counts a sent copy's answer; returns why it failed (error, 5xx, or 4xx where the primary succeeded), or null. */
    private static String outcome(Copy c, HttpResponse<?> resp, Throwable err) {
        Lane l = c.lane;
        if (err != null) {
            l.sent.increment();
            l.failed.increment();
            Throwable e = err.getCause() != null ? err.getCause() : err;
            String why = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
            l.event(c.method, c.uri, c.primaryStatus, 0, "error", why);
            return why;
        }
        int st = resp.statusCode();
        l.answered(c.method, c.uri, c.primaryStatus, st);
        return st >= 500 || (st >= 400 && c.primaryStatus < 400) ? "HTTP " + st : null;
    }

    /** Whether the target has a mirror its clients wait for (its backend responses must then be aggregated). */
    public static boolean hasWaiting(TargetSystem t) {
        if (t == null || t.getMirrors() == null) return false;
        for (MirrorPolicy p : t.getMirrors()) if (p != null && p.enabled() && p.waits()) return true;
        return false;
    }

    /** Whether this request has copies the client's answer must wait for. */
    public static boolean waitsFor(AccessRecord r) {
        if (r == null || r.mirrors == null || !AccessRecord.PROXIED.equals(r.outcome)) return false;
        for (Copy c : r.mirrors) if (c.p.waits()) return true;
        return false;
    }

    /**
     * Sync and strict mirrors, called with the primary's answer held: sends those copies now (async copies stay on the
     * record for {@link #dispatch}). Completes with why a strict mirror failed (the request then fails), or null.
     * A failed sync copy is ignored, or queued for retry when the mirror is durable.
     */
    public static java.util.concurrent.CompletableFuture<String> sendNow(AccessRecord r, int primaryStatus) {
        List<Copy> later = new ArrayList<>();
        List<java.util.concurrent.CompletableFuture<String>> fs = new ArrayList<>();
        for (Copy c : r.mirrors) {
            if (!c.p.waits()) { later.add(c); continue; }
            Lane l = c.lane;
            if (l.paused || (c.p.onlyIfPrimaryOk() && primaryStatus >= 400)) {   // paused: never hold or fail clients
                l.skipped.increment();
                continue;
            }
            c.primaryStatus = primaryStatus;
            java.util.concurrent.CompletableFuture<String> f;
            try {
                f = HTTP.sendAsync(request(c.p, c.method, c.uri, c.headers, c.body), HttpResponse.BodyHandlers.discarding())
                        .handle((resp, err) -> outcome(c, resp, err));
            } catch (RuntimeException e) {
                f = java.util.concurrent.CompletableFuture.completedFuture(outcome(c, null, e));
            }
            fs.add(f.thenApply(why -> {
                if (why == null) return null;
                if (c.p.strict()) {
                    l.clientFailures.increment();
                    return c.p.getName() + ": " + why;
                }
                if (c.p.durable()) enqueue(c);   // sync: the client isn't held up; the copy is retried from the queue
                return null;
            }));
        }
        r.mirrors = later.isEmpty() ? null : later;
        return java.util.concurrent.CompletableFuture.allOf(fs.toArray(new java.util.concurrent.CompletableFuture[0]))
                .thenApply(v -> fs.stream().map(java.util.concurrent.CompletableFuture::join).filter(java.util.Objects::nonNull).findFirst().orElse(null));
    }

    private static void enqueue(Copy c) {
        Lane l = c.lane;
        if (!started) {
            l.dropped.increment();
            l.lastError = "Durable mirroring needs analytics storage (DuckDB), which is not available; copy dropped";
            l.lastErrorMs = System.currentTimeMillis();
            return;
        }
        long size = c.size();
        if (queuedBytes.addAndGet(size) > QUEUE_BYTES) {
            queuedBytes.addAndGet(-size);
            l.dropped.increment();
            l.lastError = "Write queue full (" + (QUEUE_BYTES >> 20) + " MB); copy dropped";
            l.lastErrorMs = System.currentTimeMillis();
            return;
        }
        synchronized (l) {   // sequence and queue order agree, so rows are written in arrival order
            c.seq = l.seq.incrementAndGet();
            QUEUE.offer(c);
        }
        l.startWorker();
    }

    /** The copy as a request to the mirror: same method, path, query, headers and body. */
    static java.net.http.HttpRequest request(MirrorPolicy p, String method, String uri, String headers, byte[] body) {
        String base = p.getUrl().trim().replaceAll("/+$", "");
        java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(URI.create(base + uri))
                .timeout(Duration.ofSeconds(p.timeoutSeconds()))
                .method(method, body == null || body.length == 0 ? java.net.http.HttpRequest.BodyPublishers.noBody()
                        : java.net.http.HttpRequest.BodyPublishers.ofByteArray(body));
        String host = null;
        boolean forwardedHost = false;
        for (JsonNode h : JSON.parse(headers)) {
            String name = h.get(0).asText();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("host")) host = h.get(1).asText();
            if (lower.equals("x-forwarded-host")) forwardedHost = true;
            if (TrafficReplayer.skipHeader(lower) || lower.equals("x-scaleguard-mirror")) continue;
            try {
                b.header(name, h.get(1).asText());
            } catch (IllegalArgumentException ignored) {
                // a header the JDK client refuses: the copy goes without it
            }
        }
        if (host != null && !forwardedHost) b.header("X-Forwarded-Host", host);
        b.header(HEADER, p.getName());
        return b.build();
    }

    // ------------------------------------------------------------------ storage

    public static synchronized void init() {
        if (started || !AccessLogStore.getInstance().isAvailable()) return;
        try {
            Map<String, Long> maxSeq = AccessLogStore.getInstance().withDb(db -> {
                Map<String, Long> m = new LinkedHashMap<>();
                try (Statement s = db.createStatement()) {
                    s.execute("""
                            CREATE TABLE IF NOT EXISTS mirror_queue (mirror_key VARCHAR, seq BIGINT, ts_ms BIGINT, method VARCHAR,
                              uri VARCHAR, headers VARCHAR, body BLOB, primary_status SMALLINT, state VARCHAR, attempts INTEGER,
                              mirror_status SMALLINT, last_error VARCHAR)""");
                    s.execute("CREATE TABLE IF NOT EXISTS mirror_paused (mirror_key VARCHAR)");
                    try (ResultSet rs = s.executeQuery("SELECT mirror_key, max(seq) FROM mirror_queue GROUP BY 1")) {
                        while (rs.next()) m.put(rs.getString(1), rs.getLong(2));
                    }
                    try (ResultSet rs = s.executeQuery("SELECT mirror_key FROM mirror_paused")) {
                        while (rs.next()) m.putIfAbsent(rs.getString(1), 0L);
                        // paused keys are marked below
                    }
                }
                return m;
            });
            Set<String> paused = AccessLogStore.getInstance().withDb(db -> {
                Set<String> p = new java.util.HashSet<>();
                try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery("SELECT mirror_key FROM mirror_paused")) {
                    while (rs.next()) p.add(rs.getString(1));
                }
                return p;
            });
            started = true;
            for (Map.Entry<String, Long> e : maxSeq.entrySet()) {
                int i = e.getKey().indexOf(':');
                if (i < 0) continue;
                Lane l = lane(e.getKey().substring(0, i), e.getKey().substring(i + 1));
                l.seq.set(Math.max(l.seq.get(), e.getValue()));
                l.paused = paused.contains(e.getKey());
                l.startWorker();   // resumes delivering what was queued before the restart
            }
            Thread t = new Thread(TrafficMirror::writerLoop, "sg-mirror-writer");
            t.setDaemon(true);
            t.start();
            Runtime.getRuntime().addShutdownHook(new Thread(TrafficMirror::drain, "sg-mirror-flush"));
        } catch (SQLException e) {
            LOG.warn("Durable mirroring unavailable: {}", e.toString());
        }
    }

    static boolean isStarted() {
        return started;
    }

    private static List<Row> load(String key, int limit) throws SQLException {
        return AccessLogStore.getInstance().withDb(db -> {
            List<Row> out = new ArrayList<>();
            try (PreparedStatement ps = db.prepareStatement("SELECT seq, method, uri, headers, body, primary_status, attempts"
                    + " FROM mirror_queue WHERE mirror_key = ? AND state = 'pending' ORDER BY seq LIMIT ?")) {
                ps.setString(1, key);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBytes(5),
                                rs.getInt(6), rs.getInt(7)));
                    }
                }
            }
            return out;
        });
    }

    private static void writerLoop() {
        while (true) {
            try {
                drain();
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            } catch (Throwable t) {
                LOG.warn("Mirror queue write failed: {}", t.toString());
            }
        }
    }

    private static synchronized void drain() {
        List<Copy> batch = new ArrayList<>();
        Copy c;
        long bytes = 0;
        while (batch.size() < 1000 && (c = QUEUE.poll()) != null) {
            batch.add(c);
            bytes += c.size();
        }
        if (batch.isEmpty()) return;
        try {
            AccessLogStore.getInstance().withDb(db -> {
                try (PreparedStatement ps = db.prepareStatement(
                        "INSERT INTO mirror_queue VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', 0, NULL, NULL)")) {
                    for (Copy x : batch) {
                        ps.setString(1, x.lane.key);
                        ps.setLong(2, x.seq);
                        ps.setLong(3, x.ts);
                        ps.setString(4, x.method);
                        ps.setString(5, x.uri);
                        ps.setString(6, x.headers);
                        ps.setBytes(7, x.body);
                        ps.setShort(8, (short) x.primaryStatus);
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
            for (Copy x : batch) x.lane.signal.release();
        } catch (SQLException e) {
            for (Copy x : batch) {
                x.lane.dropped.increment();
                x.lane.lastError = "Queue write failed: " + e.getMessage();
                x.lane.lastErrorMs = System.currentTimeMillis();
            }
            LOG.warn("Mirror queue write failed ({} copies lost): {}", batch.size(), e.toString());
        } finally {
            queuedBytes.addAndGet(-bytes);
        }
    }

    // ------------------------------------------------------------------ admin

    /** Every configured mirror and every mirror with queued copies, with delivery status. */
    static List<Map<String, Object>> overview() throws SQLException {
        Map<String, MirrorPolicy> configured = new LinkedHashMap<>();
        Map<String, TargetSystem> targets = RouteTable.getInstance().getTargetSystems();
        for (TargetSystem t : targets.values()) {
            if (t.getMirrors() == null || t.getId() == null) continue;
            for (MirrorPolicy p : t.getMirrors()) {
                if (p == null || p.getName() == null || p.getName().isBlank()) continue;
                configured.put(t.getId() + ":" + p.getName(), p);
                lane(t.getId(), p.getName());
            }
        }
        Map<String, Map<String, long[]>> queue = new LinkedHashMap<>();   // key → state → {count, oldest ts}
        if (started) {
            AccessLogStore.getInstance().withDb(db -> {
                try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery(
                        "SELECT mirror_key, state, count(*), min(ts_ms) FROM mirror_queue GROUP BY 1, 2")) {
                    while (rs.next()) {
                        queue.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>()).put(rs.getString(2), new long[]{rs.getLong(3), rs.getLong(4)});
                    }
                }
                return null;
            });
        }
        List<Map<String, Object>> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Lane l : LANES.values()) {
            MirrorPolicy p = configured.get(l.key);
            Map<String, long[]> q = queue.getOrDefault(l.key, Map.of());
            if (p == null && q.isEmpty()) continue;
            TargetSystem t = targets.get(l.targetId);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", l.key);
            m.put("targetId", l.targetId);
            m.put("targetName", t != null && t.getName() != null ? t.getName() : l.targetId);
            m.put("name", l.name);
            m.put("configured", p != null);
            if (p != null) {
                m.put("url", p.getUrl());
                m.put("enabled", p.enabled());
                m.put("durable", p.durable());
                m.put("mode", p.mode());
                m.put("percent", p.percent());
                m.put("methods", p.getMethods());
                m.put("pattern", p.getPattern());
                m.put("onlyIfPrimaryOk", p.onlyIfPrimaryOk());
                m.put("maxAttempts", p.maxAttempts());
            }
            m.put("paused", l.paused);
            long[] pending = q.getOrDefault("pending", new long[]{0, 0});
            m.put("pending", pending[0]);
            m.put("lagMs", pending[0] > 0 ? Math.max(0, now - pending[1]) : 0);
            m.put("rejectedQueued", q.getOrDefault("rejected", new long[]{0})[0]);
            m.put("dead", q.getOrDefault("dead", new long[]{0})[0]);
            m.put("sent", l.sent.sum());
            m.put("delivered", l.delivered.sum());
            m.put("rejected", l.rejected.sum());
            m.put("failed", l.failed.sum());
            m.put("mismatched", l.mismatched.sum());
            m.put("dropped", l.dropped.sum());
            m.put("skipped", l.skipped.sum());
            m.put("clientFailures", l.clientFailures.sum());
            m.put("inFlight", l.inFlight.get());
            m.put("lastError", l.lastError);
            m.put("lastErrorMs", l.lastErrorMs);
            m.put("lastDeliveredMs", l.lastDeliveredMs);
            synchronized (l.recent) {
                m.put("recent", new ArrayList<>(l.recent));
            }
            out.add(m);
        }
        out.sort((a, b) -> ((String) a.get("key")).compareTo((String) b.get("key")));
        return out;
    }

    static Map<String, Object> stats() {
        return Map.of("durableStorage", started, "queuedBytes", Math.max(0, queuedBytes.get()));
    }

    static Lane existing(String key) {
        return LANES.get(key);
    }

    static void setPaused(Lane l, boolean paused) throws SQLException {
        l.paused = paused;
        if (started) {
            AccessLogStore.getInstance().withDb(db -> {
                try (PreparedStatement ps = db.prepareStatement(paused ? "INSERT INTO mirror_paused SELECT ? WHERE NOT EXISTS"
                        + " (SELECT 1 FROM mirror_paused WHERE mirror_key = ?)" : "DELETE FROM mirror_paused WHERE mirror_key = ? OR mirror_key = ?")) {
                    ps.setString(1, l.key);
                    ps.setString(2, l.key);
                    return ps.executeUpdate();
                }
            });
        }
        l.signal.release();
    }

    /** Puts rejected and dead copies back in the queue (in their original order, ahead of newer ones). */
    static int retry(Lane l) throws SQLException {
        int n = update(l, "UPDATE mirror_queue SET state = 'pending', attempts = 0 WHERE mirror_key = ? AND state IN ('rejected', 'dead')");
        l.startWorker();
        l.signal.release();
        return n;
    }

    /** Sets the copy at the head of the queue aside as dead (one that keeps failing and holds the rest back). */
    static int skip(Lane l) throws SQLException {
        int n = update(l, "UPDATE mirror_queue SET state = 'dead', last_error = coalesce(last_error, '') || ' (skipped)'"
                + " WHERE mirror_key = ? AND seq = (SELECT min(seq) FROM mirror_queue WHERE mirror_key = ? AND state = 'pending')");
        l.signal.release();
        return n;
    }

    /** Deletes queued copies: all, or one state (pending, rejected, dead). */
    static int purge(Lane l, String state) throws SQLException {
        if (state != null && !Set.of("pending", "rejected", "dead").contains(state)) throw new IllegalArgumentException("state must be pending, rejected or dead.");
        int n = state == null ? update(l, "DELETE FROM mirror_queue WHERE mirror_key = ?")
                : AccessLogStore.getInstance().withDb(db -> {
                    try (PreparedStatement ps = db.prepareStatement("DELETE FROM mirror_queue WHERE mirror_key = ? AND state = ?")) {
                        ps.setString(1, l.key);
                        ps.setString(2, state);
                        return ps.executeUpdate();
                    }
                });
        l.signal.release();
        return n;
    }

    private static int update(Lane l, String sql) throws SQLException {
        if (!started) throw new SQLException("Durable mirroring needs analytics storage (DuckDB), which is not available.");
        return AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                int params = (int) sql.chars().filter(ch -> ch == '?').count();
                for (int i = 1; i <= params; i++) ps.setString(i, l.key);
                return ps.executeUpdate();
            }
        });
    }
}
