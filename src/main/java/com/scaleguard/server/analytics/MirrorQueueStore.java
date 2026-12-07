package com.scaleguard.server.analytics;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The embedded transport: durable copies are queued in the analytics DuckDB ({@code mirror_queue}) and delivered in
 * order by each mirror's worker ({@link MirrorLane}). Also keeps rejected and dead copies from every transport, so
 * they can be inspected and retried later, and which mirrors are paused ({@code mirror_paused}).
 *
 * <p>The I/O thread only assigns the order and queues the copy in memory; one writer thread inserts batches and, for
 * mirrors with a ledger, chains the entries (hashing off the I/O thread, in queue order).
 */
final class MirrorQueueStore implements MirrorTransport {

    static final MirrorQueueStore INSTANCE = new MirrorQueueStore();
    private static final Logger LOG = LoggerFactory.getLogger(MirrorQueueStore.class);
    private static final long QUEUE_BYTES = Long.getLong("scaleguard.mirror.queueBytes", 256L << 20);
    private static final String COLUMNS = "mirror_key, seq, ts_ms, method, uri, headers, body, primary_status, state, attempts,"
            + " mirror_status, last_error, ref, ledger_seq, ledger_hash, ledger_prev";

    private static final ConcurrentLinkedQueue<TrafficMirror.Copy> QUEUE = new ConcurrentLinkedQueue<>();
    private static final AtomicLong queuedBytes = new AtomicLong();
    private static volatile boolean started;

    private MirrorQueueStore() {}

    static boolean isStarted() {
        return started;
    }

    static long queuedBytes() {
        return Math.max(0, queuedBytes.get());
    }

    /** Creates the tables and restores every mirror's order, ledger head and pause; resumes delivery. */
    static synchronized void init() {
        if (started || !AccessLogStore.getInstance().isAvailable()) return;
        try {
            Map<String, Long> maxSeq = new LinkedHashMap<>();
            Set<String> paused = new HashSet<>();
            AccessLogStore.getInstance().withDb(db -> {
                try (Statement s = db.createStatement()) {
                    s.execute("""
                            CREATE TABLE IF NOT EXISTS mirror_queue (mirror_key VARCHAR, seq BIGINT, ts_ms BIGINT, method VARCHAR,
                              uri VARCHAR, headers VARCHAR, body BLOB, primary_status SMALLINT, state VARCHAR, attempts INTEGER,
                              mirror_status SMALLINT, last_error VARCHAR)""");
                    for (String c : new String[]{"ref VARCHAR", "ledger_seq BIGINT", "ledger_hash VARCHAR", "ledger_prev VARCHAR"}) {
                        s.execute("ALTER TABLE mirror_queue ADD COLUMN IF NOT EXISTS " + c);
                    }
                    s.execute("CREATE TABLE IF NOT EXISTS mirror_paused (mirror_key VARCHAR)");
                    MirrorLedger.createTables(s);
                    try (ResultSet rs = s.executeQuery("SELECT mirror_key, max(seq) FROM mirror_queue GROUP BY 1")) {
                        while (rs.next()) maxSeq.put(rs.getString(1), rs.getLong(2));
                    }
                    try (ResultSet rs = s.executeQuery("SELECT mirror_key FROM mirror_paused")) {
                        while (rs.next()) paused.add(rs.getString(1));
                    }
                }
                return null;
            });
            Map<String, Object[]> heads = MirrorLedger.heads();
            Set<String> keys = new HashSet<>(maxSeq.keySet());
            keys.addAll(paused);
            keys.addAll(heads.keySet());
            started = true;
            for (String k : keys) {
                int i = k.indexOf(':');
                if (i < 0) continue;
                MirrorLane l = MirrorLane.of(k.substring(0, i), k.substring(i + 1));
                l.seq.set(Math.max(l.seq.get(), maxSeq.getOrDefault(k, 0L)));
                Object[] h = heads.get(k);
                if (h != null) {
                    l.ledgerSeq.set((Long) h[0]);
                    l.ledgerHead = (String) h[1];
                }
                l.paused = paused.contains(k);
                if (maxSeq.containsKey(k)) l.startWorker();   // resumes what was queued before the restart
            }
            Thread t = new Thread(MirrorQueueStore::writerLoop, "sg-mirror-writer");
            t.setDaemon(true);
            t.start();
            Runtime.getRuntime().addShutdownHook(new Thread(MirrorQueueStore::drain, "sg-mirror-flush"));
        } catch (SQLException e) {
            LOG.warn("Durable mirroring unavailable: {}", e.toString());
        }
    }

    // ------------------------------------------------------------------ transport

    @Override
    public void publish(TrafficMirror.Copy c) {
        MirrorLane l = c.lane;
        if (!started) {
            l.dropped.increment();
            l.error("Durable mirroring needs analytics storage (DuckDB), which is not available; copy dropped");
            return;
        }
        long size = c.size();
        if (queuedBytes.addAndGet(size) > QUEUE_BYTES) {
            queuedBytes.addAndGet(-size);
            l.dropped.increment();
            l.error("Write queue full (" + (QUEUE_BYTES >> 20) + " MB); copy dropped");
            return;
        }
        synchronized (l) {   // order and queue position agree, so the writer sees each mirror's copies in order
            c.seq = l.seq.incrementAndGet();
            c.ref = l.key + "#" + c.seq;
            QUEUE.offer(c);
        }
        l.startWorker();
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
        List<TrafficMirror.Copy> batch = new ArrayList<>();
        TrafficMirror.Copy c;
        long bytes = 0;
        while (batch.size() < 1000 && (c = QUEUE.poll()) != null) {
            batch.add(c);
            bytes += c.size();
        }
        if (batch.isEmpty()) return;
        // the ledger is chained here, in queue order, by this single writer
        List<MirrorLedger.Entry> ledger = new ArrayList<>();
        MirrorLedger.Entry[] entries = new MirrorLedger.Entry[batch.size()];
        for (int i = 0; i < batch.size(); i++) {
            TrafficMirror.Copy x = batch.get(i);
            if (!x.p.ledger()) continue;
            MirrorLane l = x.lane;
            entries[i] = MirrorLedger.Entry.next(l.key, l.ledgerSeq.incrementAndGet(), x.ts, x.method, x.uri, x.body, x.primaryStatus, l.ledgerHead, x.ref);
            l.ledgerHead = entries[i].hash();
            ledger.add(entries[i]);
        }
        try {
            MirrorLedger.append(ledger);
            AccessLogStore.getInstance().withDb(db -> {
                try (PreparedStatement ps = db.prepareStatement("INSERT INTO mirror_queue (" + COLUMNS + ")"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', 0, NULL, NULL, ?, ?, ?, ?)")) {
                    for (int i = 0; i < batch.size(); i++) {
                        TrafficMirror.Copy x = batch.get(i);
                        MirrorLedger.Entry e = entries[i];
                        ps.setString(1, x.lane.key);
                        ps.setLong(2, x.seq);
                        ps.setLong(3, x.ts);
                        ps.setString(4, x.method);
                        ps.setString(5, x.uri);
                        ps.setString(6, x.headers);
                        ps.setBytes(7, x.body);
                        ps.setShort(8, (short) x.primaryStatus);
                        ps.setString(9, x.ref);
                        ps.setObject(10, e == null ? null : e.seq());
                        ps.setString(11, e == null ? null : e.hash());
                        ps.setString(12, e == null ? null : e.prev());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                return null;
            });
            for (TrafficMirror.Copy x : batch) x.lane.wake();
        } catch (SQLException e) {
            for (TrafficMirror.Copy x : batch) {
                x.lane.dropped.increment();
                x.lane.error("Queue write failed: " + e.getMessage());
            }
            LOG.warn("Mirror queue write failed ({} copies lost): {}", batch.size(), e.toString());
        } finally {
            queuedBytes.addAndGet(-bytes);
        }
    }

    // ------------------------------------------------------------------ delivery

    static List<MirrorLane.Row> load(String key, int limit) throws SQLException {
        return AccessLogStore.getInstance().withDb(db -> {
            List<MirrorLane.Row> out = new ArrayList<>();
            try (PreparedStatement ps = db.prepareStatement("SELECT seq, ts_ms, method, uri, headers, body, primary_status, attempts,"
                    + " ref, coalesce(ledger_seq, 0), ledger_hash, ledger_prev"
                    + " FROM mirror_queue WHERE mirror_key = ? AND state = 'pending' ORDER BY seq LIMIT ?")) {
                ps.setString(1, key);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new MirrorLane.Row(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                                rs.getBytes(6), rs.getInt(7), rs.getInt(8), rs.getString(9), rs.getLong(10), rs.getString(11), rs.getString(12)));
                    }
                }
            }
            return out;
        });
    }

    /** Removes delivered copies (one statement for a page). */
    static void delete(String key, List<Long> seqs) throws SQLException {
        if (seqs.isEmpty()) return;
        StringBuilder in = new StringBuilder();
        for (Long s : seqs) in.append(in.isEmpty() ? "" : ",").append(s);   // longs only: safe to inline
        AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement("DELETE FROM mirror_queue WHERE mirror_key = ? AND seq IN (" + in + ")")) {
                ps.setString(1, key);
                return ps.executeUpdate();
            }
        });
    }

    static void mark(String key, long seq, String state, int status, String error, int attempts) throws SQLException {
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

    /** Keeps a copy another transport could not deliver (rejected / dead), for inspection and a later retry. */
    static void keepFailed(MirrorLane l, List<MirrorLane.Row> rows, List<String> states, List<Integer> statuses, List<String> errors) throws SQLException {
        if (rows.isEmpty()) return;
        if (!started) {   // nowhere to keep them: counted and reported rather than blocking delivery forever
            l.dropped.add(rows.size());
            l.error(rows.size() + " rejected/dead copies could not be kept: analytics storage (DuckDB) is not available");
            return;
        }
        AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO mirror_queue (" + COLUMNS + ")"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (int i = 0; i < rows.size(); i++) {
                    MirrorLane.Row r = rows.get(i);
                    ps.setString(1, l.key);
                    ps.setLong(2, l.seq.incrementAndGet());
                    ps.setLong(3, r.ts());
                    ps.setString(4, r.method());
                    ps.setString(5, r.uri());
                    ps.setString(6, r.headers());
                    ps.setBytes(7, r.body());
                    ps.setShort(8, (short) r.primaryStatus());
                    ps.setString(9, states.get(i));
                    ps.setInt(10, r.attempts() + 1);
                    ps.setShort(11, (short) (int) statuses.get(i));
                    ps.setString(12, errors.get(i));
                    ps.setString(13, r.ref());
                    ps.setObject(14, r.ledgerSeq() > 0 ? r.ledgerSeq() : null);
                    ps.setString(15, r.ledgerHash());
                    ps.setString(16, r.ledgerPrev());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ admin

    /** key → state → {count, oldest ts}. */
    static Map<String, Map<String, long[]>> counts() throws SQLException {
        Map<String, Map<String, long[]>> out = new LinkedHashMap<>();
        if (!started) return out;
        AccessLogStore.getInstance().withDb(db -> {
            try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT mirror_key, state, count(*), min(ts_ms) FROM mirror_queue GROUP BY 1, 2")) {
                while (rs.next()) {
                    out.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>()).put(rs.getString(2), new long[]{rs.getLong(3), rs.getLong(4)});
                }
            }
            return null;
        });
        return out;
    }

    static void setPaused(MirrorLane l, boolean paused) throws SQLException {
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
        l.wake();
    }

    /** Puts rejected and dead copies back in the queue (in their original order, ahead of newer ones). */
    static int retry(MirrorLane l) throws SQLException {
        int n = update(l, "UPDATE mirror_queue SET state = 'pending', attempts = 0 WHERE mirror_key = ? AND state IN ('rejected', 'dead')");
        l.startWorker();
        l.wake();
        return n;
    }

    /** Sets the copy at the head of the queue aside as dead (one that keeps failing and holds the rest back). */
    static int skip(MirrorLane l) throws SQLException {
        int n = update(l, "UPDATE mirror_queue SET state = 'dead', last_error = coalesce(last_error, '') || ' (skipped)'"
                + " WHERE mirror_key = ? AND seq = (SELECT min(seq) FROM mirror_queue WHERE mirror_key = ? AND state = 'pending')");
        l.wake();
        return n;
    }

    /** Deletes queued copies: all, or one state (pending, rejected, dead). */
    static int purge(MirrorLane l, String state) throws SQLException {
        if (state != null && !Set.of("pending", "rejected", "dead").contains(state)) throw new IllegalArgumentException("state must be pending, rejected or dead.");
        int n = state == null ? update(l, "DELETE FROM mirror_queue WHERE mirror_key = ?")
                : AccessLogStore.getInstance().withDb(db -> {
                    try (PreparedStatement ps = db.prepareStatement("DELETE FROM mirror_queue WHERE mirror_key = ? AND state = ?")) {
                        ps.setString(1, l.key);
                        ps.setString(2, state);
                        return ps.executeUpdate();
                    }
                });
        l.wake();
        return n;
    }

    private static int update(MirrorLane l, String sql) throws SQLException {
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
