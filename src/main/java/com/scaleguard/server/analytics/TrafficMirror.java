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
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Request mirroring, built in (Envoy's request_mirror_policies) with store-and-forward: requests a target proxies are
 * also sent to the target's mirrors ({@link MirrorPolicy}). This class is the request path: which mirrors want a
 * request ({@link #copies}), and what happens once the primary has answered ({@link #dispatch}, {@link #sendNow}).
 * <ul>
 *   <li>Fire and forget: sent asynchronously; at most {@code scaleguard.mirror.maxInFlight} in flight per mirror.</li>
 *   <li>Durable: handed to a {@link MirrorTransport} (embedded DuckDB queue or Kafka) and delivered in order, with
 *       retries, by {@link MirrorLane}; optionally recorded in a hash-chained {@link MirrorLedger}.</li>
 *   <li>Modes async / sync / strict decide whether the client's answer waits for the mirror (see MirrorPolicy).</li>
 * </ul>
 * Copies carry {@code X-ScaleGuard-Mirror: <name>} (and are never mirrored again) and {@code X-Forwarded-Host}.
 */
public final class TrafficMirror {

    private static final Logger LOG = LoggerFactory.getLogger(TrafficMirror.class);
    public static final String HEADER = "X-ScaleGuard-Mirror";

    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();

    private static final int MAX_IN_FLIGHT = Integer.getInteger("scaleguard.mirror.maxInFlight", 512);
    private static final Map<String, Set<String>> METHODS = new ConcurrentHashMap<>();
    private static final Map<String, Pattern> PATTERNS = new ConcurrentHashMap<>();
    private static final Pattern INVALID = Pattern.compile("(?!)");

    private TrafficMirror() {}

    /** One request copy for one mirror. Request data is shared between the copies of one request. */
    public static final class Copy {
        final MirrorLane lane;
        final MirrorPolicy p;
        final String method, uri, headers;
        final byte[] body;
        final long ts = System.currentTimeMillis();
        long seq;
        int primaryStatus;
        String ref;   // idempotency key, stable across retries

        Copy(MirrorLane lane, MirrorPolicy p, String method, String uri, String headers, byte[] body) {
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
            if (p.hasTarget() && p.getTarget().trim().equals(t.getId())) continue;   // a target mirrored to itself would apply every write twice
            MirrorLane lane = MirrorLane.of(t.getId(), p.getName());
            if (p.percent() < 100 && ThreadLocalRandom.current().nextInt(100) >= p.percent()) {
                lane.skipped.increment();
                continue;
            }
            if (headers == null) {   // copied once, shared by every mirror of this request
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
            if (!proxied || !c.p.mirrors(r.status)) {
                c.lane.skipped.increment();
                continue;
            }
            c.primaryStatus = r.status;
            if (c.p.durable()) MirrorTransport.of(c.p).publish(c);
            else send(c);
        }
    }

    private static void send(Copy c) {
        MirrorLane l = c.lane;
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
        MirrorLane l = c.lane;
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
     * A failed sync copy is ignored, or handed to its durable transport for retry.
     */
    public static CompletableFuture<String> sendNow(AccessRecord r, int primaryStatus) {
        List<Copy> later = new ArrayList<>();
        List<CompletableFuture<String>> fs = new ArrayList<>();
        for (Copy c : r.mirrors) {
            if (!c.p.waits()) {
                later.add(c);
                continue;
            }
            MirrorLane l = c.lane;
            if (l.paused || !c.p.mirrors(primaryStatus)) {   // paused: never hold or fail clients
                l.skipped.increment();
                continue;
            }
            c.primaryStatus = primaryStatus;
            CompletableFuture<String> f;
            try {
                f = HTTP.sendAsync(request(c.p, c.method, c.uri, c.headers, c.body), HttpResponse.BodyHandlers.discarding())
                        .handle((resp, err) -> outcome(c, resp, err));
            } catch (RuntimeException e) {
                f = CompletableFuture.completedFuture(outcome(c, null, e));
            }
            fs.add(f.thenApply(why -> {
                if (why == null) return null;
                if (c.p.strict()) {
                    l.clientFailures.increment();
                    return c.p.getName() + ": " + why;
                }
                if (c.p.durable()) MirrorTransport.of(c.p).publish(c);   // sync: retried later, the client isn't held up
                return null;
            }));
        }
        r.mirrors = later.isEmpty() ? null : later;
        return CompletableFuture.allOf(fs.toArray(new CompletableFuture[0]))
                .thenApply(v -> fs.stream().map(CompletableFuture::join).filter(Objects::nonNull).findFirst().orElse(null));
    }

    /** The copy as a request to the mirror: same method, path, query, headers and body. */
    static java.net.http.HttpRequest request(MirrorPolicy p, String method, String uri, String headers, byte[] body) {
        return request(p, method, uri, headers, body, Map.of());
    }

    /** With extra headers (idempotency key, ledger entry); a client's own Idempotency-Key is kept. */
    static java.net.http.HttpRequest request(MirrorPolicy p, String method, String uri, String headers, byte[] body, Map<String, String> extra) {
        String base = p.baseUrl();
        java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(URI.create(base + uri))
                .timeout(Duration.ofSeconds(p.timeoutSeconds()))
                .method(method, body == null || body.length == 0 ? java.net.http.HttpRequest.BodyPublishers.noBody()
                        : java.net.http.HttpRequest.BodyPublishers.ofByteArray(body));
        String host = null;
        boolean forwardedHost = false, ownKey = false;
        for (JsonNode h : JSON.parse(headers)) {
            String name = h.get(0).asText();
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("host")) host = h.get(1).asText();
            else if (lower.equals("x-forwarded-host")) forwardedHost = true;
            else if (lower.equals("idempotency-key")) ownKey = true;
            if (TrafficReplayer.skipHeader(lower) || lower.equals("x-scaleguard-mirror") || lower.startsWith("x-scaleguard-ledger-")) continue;
            try {
                b.header(name, h.get(1).asText());
            } catch (IllegalArgumentException ignored) {
                // a header the JDK client refuses: the copy goes without it
            }
        }
        if (host != null && !forwardedHost) b.header("X-Forwarded-Host", host);
        b.header(HEADER, p.getName());
        for (Map.Entry<String, String> e : extra.entrySet()) {
            if (!(ownKey && e.getKey().equals("Idempotency-Key"))) b.header(e.getKey(), e.getValue());
        }
        return b.build();
    }

    // ------------------------------------------------------------------ startup and admin

    /** Durable storage, then this node's Kafka consumers for configured Kafka mirrors. */
    public static void init() {
        MirrorQueueStore.init();
        try {
            configured();
        } catch (RuntimeException e) {
            LOG.warn("Could not start mirror consumers: {}", e.toString());
        }
    }

    /** Configured mirrors by key; makes their lanes and starts Kafka consumers on this node. */
    private static Map<String, MirrorPolicy> configured() {
        Map<String, MirrorPolicy> out = new LinkedHashMap<>();
        for (TargetSystem t : RouteTable.getInstance().getTargetSystems().values()) {
            if (t.getMirrors() == null || t.getId() == null) continue;
            for (MirrorPolicy p : t.getMirrors()) {
                if (p == null || p.getName() == null || p.getName().isBlank()) continue;
                MirrorLane l = MirrorLane.of(t.getId(), p.getName());
                out.put(l.key, p);
                if (p.enabled() && p.kafka()) KafkaMirror.ensure(l, p);
            }
        }
        return out;
    }

    /** Every configured mirror and every mirror with stored copies, with delivery status. */
    static List<Map<String, Object>> overview() throws SQLException {
        Map<String, MirrorPolicy> configured = configured();
        Map<String, Map<String, long[]>> queue = MirrorQueueStore.counts();
        Map<String, TargetSystem> targets = RouteTable.getInstance().getTargetSystems();
        List<Map<String, Object>> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (MirrorLane l : MirrorLane.all()) {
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
                if (p.hasTarget()) {
                    TargetSystem mt = targets.get(p.getTarget().trim());
                    m.put("mirrorTarget", p.getTarget());
                    m.put("mirrorTargetName", mt != null && mt.getName() != null ? mt.getName() : p.getTarget());
                }
                m.put("enabled", p.enabled());
                m.put("durable", p.durable());
                m.put("transport", p.durable() ? (p.kafka() ? "kafka" : "embedded") : "direct");
                if (p.kafka()) m.put("topic", KafkaMirror.topic(l, p));
                m.put("ledger", p.ledger());
                m.put("mode", p.mode());
                m.put("percent", p.percent());
                m.put("methods", p.getMethods());
                m.put("pattern", p.getPattern());
                m.put("onPrimary", p.onPrimary());
                m.put("maxAttempts", p.maxAttempts());
            }
            m.put("paused", l.paused);
            long[] pending = q.getOrDefault("pending", new long[]{0, 0});
            long kafka = Math.max(0, l.kafkaPending);
            m.put("pending", pending[0] + kafka);
            long oldest = pending[0] > 0 ? pending[1] : 0;
            if (kafka > 0 && l.kafkaHeadTs > 0 && (oldest == 0 || l.kafkaHeadTs < oldest)) oldest = l.kafkaHeadTs;
            m.put("lagMs", oldest > 0 ? Math.max(0, now - oldest) : 0);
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
            m.put("ledgerSeq", l.ledgerSeq.get());
            m.put("lastError", l.lastError);
            m.put("lastErrorMs", l.lastErrorMs);
            m.put("lastDeliveredMs", l.lastDeliveredMs);
            m.put("recent", l.recent());
            out.add(m);
        }
        out.sort((a, b) -> ((String) a.get("key")).compareTo((String) b.get("key")));
        return out;
    }

    static Map<String, Object> stats() {
        return Map.of("durableStorage", MirrorQueueStore.isStarted(), "queuedBytes", MirrorQueueStore.queuedBytes());
    }
}
