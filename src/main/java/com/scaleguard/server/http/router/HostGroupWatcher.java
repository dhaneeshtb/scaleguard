package com.scaleguard.server.http.router;

import com.scaleguard.server.concurrent.VirtualThreads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class HostGroupWatcher {

    private static final Logger logger
            = LoggerFactory.getLogger(HostGroupWatcher.class);

    /** Default active health-check interval; a server can set its own (healthIntervalSeconds). Override with {@code -Dhost.health.interval.seconds=N}. */
    private static final long HEALTH_CHECK_INTERVAL_MS =
            Long.parseLong(System.getProperty("host.health.interval.seconds", "10")) * 1000L;
    /** How often the watcher looks for servers that are due; bounds how late a check can start. */
    private static final long TICK_MS = 500;
    static final int MIN_INTERVAL_S = 1, MAX_INTERVAL_S = 3600;

    /** This server's check interval in ms: its own setting (1 s to 1 h) or the default. */
    static long intervalMs(HostGroup hg) {
        Integer s = hg.getHealthIntervalSeconds();
        if (s == null || s <= 0) return HEALTH_CHECK_INTERVAL_MS;
        return Math.min(MAX_INTERVAL_S, Math.max(MIN_INTERVAL_S, s)) * 1000L;
    }

    private final List<HostGroup> allHosts;

    public HostGroupWatcher(List<HostGroup> allHosts){
        this.allHosts=allHosts;
    }

    /**
     * Checks each host on its own schedule (its health interval, else the default), each probe on its own virtual
     * thread (2 s connect / 5 s read timeout), so a slow backend delays no other. At most one probe per host runs at a
     * time, and an interval change applies from the next tick. Logs only on state changes.
     * Passive health checking ({@link PassiveHealthManager}) reacts to real request failures between polls.
     */
    public void start(){
        VirtualThreads.submit("host-group-watcher", () -> {
            while(true) {
                try {
                    long now = System.currentTimeMillis();
                    for (HostGroup hg : List.copyOf(allHosts)) {
                        if (!due(hg, now) || !hg.healthChecking.compareAndSet(false, true)) continue;
                        hg.lastHealthCheck.set(now);
                        Thread.ofVirtual().name("health-probe").start(() -> {
                            try { probe(hg); } finally { hg.healthChecking.set(false); }
                        });
                    }
                } catch (Exception e) {
                    logger.error("Health check round failed", e);
                }
                try {
                    Thread.sleep(TICK_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        });
    }

    /**
     * The URL to probe: the health setting as is when it's a full URL, otherwise a path on the server itself
     * (scheme://host:port/path), which is what the console asks for ("/healthz"). Null when there's no check.
     */
    static boolean due(HostGroup hg, long now) {
        return now - hg.lastHealthCheck.get() >= intervalMs(hg);
    }

    static String healthUrl(HostGroup hg) {
        String h = hg.getHealth();
        if (h == null || h.isBlank()) return null;
        h = h.trim();
        if (h.regionMatches(true, 0, "http://", 0, 7) || h.regionMatches(true, 0, "https://", 0, 8)) return h;
        String scheme = hg.getScheme() == null || hg.getScheme().isBlank() || "tcp".equalsIgnoreCase(hg.getScheme()) ? "http" : hg.getScheme().toLowerCase(java.util.Locale.ROOT);
        String host = hg.getHost() != null && hg.getHost().contains(":") && !hg.getHost().startsWith("[") ? "[" + hg.getHost() + "]" : hg.getHost();
        String port = hg.getPort() == null || hg.getPort().isBlank() ? "" : ":" + hg.getPort().trim();
        return scheme + "://" + host + port + (h.startsWith("/") ? h : "/" + h);
    }

    private static void probe(HostGroup hg) {
        String url = healthUrl(hg);
        boolean ok;
        String why = null;
        if (url == null || url.isEmpty()) {
            ok = true;
        } else {
            int code = 0;
            long t0 = System.nanoTime();
            try {
                code = statusOf(url);
                ok = statusOk(hg.getHealthStatuses(), code);
                if (!ok) why = "HTTP " + code + ", expected " + (blank(hg.getHealthStatuses()) ? "2xx" : hg.getHealthStatuses().trim());
            } catch (Exception e) {
                ok = false;
                why = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
            }
            com.scaleguard.server.analytics.HealthEvents.check(hg.getHost() + ":" + hg.getPort(), hg.getGroupId(), ok, code,
                    (System.nanoTime() - t0) / 1e6, why);
        }
        boolean was = hg.isActivelyHealthy();
        hg.setReachable(ok);
        if (was && !ok) logger.error("Health check failed for {} ({}) — host taken out of rotation", url, why);
        else if (!was && ok) logger.info("Health check passing again for {} — host back in rotation", url);
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    /**
     * Whether {@code code} is healthy under {@code spec}: comma-separated codes and ranges ("200", "200,204", "200-399").
     * Blank, or nothing valid in it, means any 2xx, so a typo can't take every server out of rotation.
     */
    static boolean statusOk(String spec, int code) {
        boolean any = false;
        if (!blank(spec)) {
            for (String part : spec.split(",")) {
                String[] r = part.trim().split("-", 2);
                try {
                    int lo = Integer.parseInt(r[0].trim()), hi = r.length > 1 ? Integer.parseInt(r[1].trim()) : lo;
                    if (lo < 100 || hi > 599 || lo > hi) continue;
                    any = true;
                    if (code >= lo && code <= hi) return true;
                } catch (NumberFormatException ignored) { }
            }
        }
        return !any && code >= 200 && code < 300;
    }

    /** Status code of a GET, reading at most a little of the body; short timeouts for health probes. */
    static int statusOf(String urlToRead) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlToRead).openConnection();
        try {
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("GET");
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            try (java.io.InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                if (in != null) in.readNBytes(4096);
            }
            return code;
        } finally {
            conn.disconnect();
        }
    }

    public static int getResponse(String urlToRead) throws Exception {
        StringBuilder result = new StringBuilder();
        URL url = new URL(urlToRead);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("GET");
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream()))) {
                for (String line; (line = reader.readLine()) != null; ) {
                    result.append(line);
                }
            }
            return conn.getResponseCode();
        }finally {
            conn.disconnect();
        }
    }

    /**
     * Fetch the body of {@code urlToRead} as a String (silent overload).
     *
     * <p>Exceptions are swallowed and an empty string is returned. Use this for
     * non-critical calls such as health-check probes where a failure is acceptable.</p>
     */
    public static String getResponseData(String urlToRead) {
        try {
            return getResponseDataOrThrow(urlToRead);
        } catch (IOException e) {
            logger.warn("HTTP GET failed for '{}': {}", urlToRead, e.getMessage());
            return "";
        }
    }

    /**
     * FIX #3: Throwing overload of {@link #getResponseData}.
     *
     * <p>Use this variant when the caller <em>must</em> know whether the request
     * succeeded — for example, ACME HTTP-01 challenge verification.  Any network
     * or I/O error is propagated as an {@link IOException} so the caller can wrap
     * it with a meaningful error message instead of silently returning {@code ""}
     * and then falsely reporting a content mismatch.</p>
     */
    public static String getResponseDataOrThrow(String urlToRead) throws IOException {
        StringBuilder result = new StringBuilder();
        URL url = new URL(urlToRead);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("GET");
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream()))) {
                for (String line; (line = reader.readLine()) != null; ) {
                    result.append(line);
                }
            }
        } finally {
            conn.disconnect();
        }
        return result.toString();
    }

    /** Simple load-test harness — run from CLI only; not used by the server. */
    public static void main(String[] args) {
        AtomicInteger ai = new AtomicInteger(0);
        AtomicInteger aiSuccess = new AtomicInteger(0);
        AtomicLong elapsedMs = new AtomicLong(0);
        ExecutorService es = Executors.newFixedThreadPool(200);
        long start = System.currentTimeMillis();
        for (int i = 0; i < 1000; i++) {
            es.submit(() -> {
                for (int j = 0; j < 100; j++) {
                    try {
                        int rs = getResponse("http://localhost:8080/hckeck");
                        if (rs != 200) {
                            ai.incrementAndGet();
                            logger.warn("Unexpected response code: {}", rs);
                        } else {
                            aiSuccess.incrementAndGet();
                        }
                    } catch (Exception e) {
                        ai.incrementAndGet();
                        logger.warn("Request failed: {}", e.getMessage());
                    }
                }
            });
        }
        es.shutdown();
        try {
            es.awaitTermination(10, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
        elapsedMs.set(System.currentTimeMillis() - start);
        logger.info("Failure count -> {}", ai.get());
        logger.info("Success count -> {}", aiSuccess.get());
        logger.info("Time taken    -> {} ms", elapsedMs.get());
    }
}
