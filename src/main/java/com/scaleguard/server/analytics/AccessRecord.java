package com.scaleguard.server.analytics;

/**
 * One access-log row. Filled in on the Netty I/O thread (cheap field writes only) and handed to
 * {@link AccessLogStore#submit}, which writes it to DuckDB in batches on a background thread.
 */
public final class AccessRecord {

    /** Why the request ended the way it did. */
    public static final String PROXIED = "proxied", RATE_LIMITED = "rate_limited", WAF_BLOCKED = "waf_blocked",
            AUTH_DENIED = "auth_denied", NO_BACKEND = "no_backend", NO_ROUTE = "no_route", ERROR = "error",
            TIMEOUT = "timeout", MISDIRECTED = "misdirected", IP_BLOCKED = "ip_blocked",
            FALLBACK = "fallback", CIRCUIT_OPEN = "circuit_open", MIRROR_FAILED = "mirror_failed",
            REDIRECTED = "redirected";

    public long tsMillis = System.currentTimeMillis();
    public final long startNanos = System.nanoTime();
    public String traceId;
    public String clientIp;
    public String method;
    public String host;
    public String path;
    public String query;
    public String protocol;      // HTTP/1.1, HTTP/2, gRPC
    public String routeId;
    public String routeName;
    public String backend;       // host:port that served it
    public int status;
    public int grpcStatus = -1;  // -1 = not gRPC / unknown
    public long bytesIn;
    public long bytesOut;
    public double durationMs;
    /*
     * Where the time went, for requests answered by a backend (NaN = not measured). durationMs minus the three is the time
     * it took to pass the answer on to the client.
     */
    public double gatewayMs = Double.NaN;   // our own checks and choice of backend
    public double connectMs = Double.NaN;   // new backend connection incl. TLS; 0 on a kept-alive one
    public double serverMs = Double.NaN;    // request sent until the backend's answer began
    /** Share of its time (0–1) the backend's JVM paused for garbage collection, from its load report; NaN = not reported. */
    public double serverGc = Double.NaN;
    private long handedOn, connected;

    /** The request is about to go to a backend ({@code open}: over a connection that is already there). */
    public void handedOn(boolean open) {
        long now = System.nanoTime();
        if (handedOn == 0) {     // a retry on another backend counts as connecting
            handedOn = now;
            gatewayMs = (now - startNanos) / 1_000_000.0;
        }
        if (open) connected();
    }

    /** The backend connection is ready (called again after the TLS handshake). */
    public void connected() {
        connected = System.nanoTime();
        connectMs = (connected - handedOn) / 1_000_000.0;
    }

    /** The backend's answer began. */
    public void answered() {
        if (connected != 0) serverMs = (System.nanoTime() - connected) / 1_000_000.0;
    }
    public String outcome = PROXIED;
    public String wafRule;
    public String userAgent;
    public String referer;
    public boolean tls;
    /** Set while a traffic recording wants this request (request + response bodies for replay). */
    public TrafficRecorder.Capture capture;
    /** Request copies for the target's mirrors, sent (or queued) once the primary has answered. */
    public java.util.List<TrafficMirror.Copy> mirrors;

    /** Stamps the duration and queues the record. Safe to call once; later calls are ignored. */
    private boolean done;

    public void finish(int status) {
        if (done) return;
        done = true;
        this.status = status;
        this.durationMs = (System.nanoTime() - startNanos) / 1_000_000.0;
        if (capture != null) TrafficRecorder.complete(this);
        if (mirrors != null) TrafficMirror.dispatch(this);
        AccessLogStore.getInstance().submit(this);
    }

    public void finish(int status, String outcome) {
        this.outcome = outcome;
        finish(status);
    }

    public boolean isDone() {
        return done;
    }

    /** Splits "/a/b?x=1" into path and query (query capped, it's for analysis not replay). */
    public void setUri(String uri) {
        if (uri == null) return;
        int q = uri.indexOf('?');
        path = cap(q < 0 ? uri : uri.substring(0, q), 2048);
        query = q < 0 ? null : cap(uri.substring(q + 1), 2048);
    }

    static String cap(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
