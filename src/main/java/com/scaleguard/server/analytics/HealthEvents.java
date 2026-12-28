package com.scaleguard.server.analytics;

import com.scaleguard.server.concurrent.VirtualThreads;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Every active health check result and every passive ejection, kept in the analytics database
 * ({@code health_events}) for the backend failure calendar. Writes are queued and flushed in batches every few seconds
 * on a background thread, so neither probes nor requests wait on the database. Same retention as the access log.
 */
public final class HealthEvents {

    private static final Logger LOG = LoggerFactory.getLogger(HealthEvents.class);
    static final String TABLE = "CREATE TABLE IF NOT EXISTS health_events (ts_ms BIGINT, server VARCHAR, group_id VARCHAR,"
            + " kind VARCHAR, ok BOOLEAN, status SMALLINT, latency_ms DOUBLE, reason VARCHAR)";
    public static final String CHECK = "check", EJECTED = "ejected";
    private static final int MAX_QUEUED = 50_000;   // the database is unavailable for long: drop rather than grow
    private static final long FLUSH_MS = 5_000;

    private record Event(long ts, String server, String group, String kind, boolean ok, int status, double latencyMs, String reason) {}

    private static final ConcurrentLinkedQueue<Event> QUEUE = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger SIZE = new AtomicInteger();
    private static volatile boolean started;

    private HealthEvents() {}

    /** An active health check finished: status 0 = no HTTP answer (connection refused, timeout, …). */
    public static void check(String server, String group, boolean ok, int status, double latencyMs, String reason) {
        add(new Event(System.currentTimeMillis(), server, group, CHECK, ok, status, latencyMs, reason));
    }

    /** Passive health checking took the server out of rotation after failed requests. */
    public static void ejected(String server, String group, String reason) {
        add(new Event(System.currentTimeMillis(), server, group, EJECTED, false, 0, 0, reason));
    }

    private static void add(Event e) {
        if (SIZE.incrementAndGet() > MAX_QUEUED) {
            SIZE.decrementAndGet();
            return;
        }
        QUEUE.add(e);
        if (!started) start();
    }

    private static synchronized void start() {
        if (started) return;
        started = true;
        VirtualThreads.submit("health-events", () -> {
            while (true) {
                try {
                    Thread.sleep(FLUSH_MS);
                    flush();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    LOG.debug("Health events flush failed: {}", e.toString());
                }
            }
        });
    }

    static void flush() throws Exception {
        if (QUEUE.isEmpty()) return;
        AccessLogStore store = AccessLogStore.getInstance();
        if (!store.isAvailable()) return;
        List<Event> batch = new ArrayList<>();
        Event e;
        while ((e = QUEUE.poll()) != null) {
            SIZE.decrementAndGet();
            batch.add(e);
        }
        store.withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO health_events VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (Event x : batch) {
                    ps.setLong(1, x.ts());
                    ps.setString(2, x.server());
                    ps.setString(3, x.group());
                    ps.setString(4, x.kind());
                    ps.setBoolean(5, x.ok());
                    ps.setShort(6, (short) x.status());
                    ps.setDouble(7, x.latencyMs());
                    ps.setString(8, x.reason() == null ? null : x.reason().length() > 300 ? x.reason().substring(0, 300) : x.reason());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
    }
}
