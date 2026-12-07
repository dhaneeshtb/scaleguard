package com.scaleguard.server.analytics;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A hash-chained, append-only ledger of a mirror's writes, in delivery order (blockchain style, single writer):
 * {@code hash = sha256(prevHash, seq, method, uri, sha256(body), primaryStatus)}. Every copy carries its entry
 * ({@code X-ScaleGuard-Ledger-Seq/-Hash/-Prev}), so the backup can refuse gaps and keep the same chain; and
 * {@link #verify} recomputes the chain (any edited, missing or reordered entry breaks it) and reports whether every
 * write the primary accepted was accepted by the backup too. Outcomes are kept beside the chain, not in it, so a later
 * recovery can update them. Stored in the analytics DuckDB ({@code mirror_ledger}).
 */
final class MirrorLedger {

    static final String GENESIS = "0".repeat(64);

    private MirrorLedger() {}

    static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b == null ? new byte[0] : b));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hash(String prev, long seq, String method, String uri, String bodySha, int primaryStatus) {
        return sha256((prev + "\n" + seq + "\n" + method + "\n" + uri + "\n" + bodySha + "\n" + primaryStatus).getBytes(StandardCharsets.UTF_8));
    }

    static void createTables(Statement s) throws SQLException {
        s.execute("""
                CREATE TABLE IF NOT EXISTS mirror_ledger (mirror_key VARCHAR, seq BIGINT, ts_ms BIGINT, method VARCHAR, uri VARCHAR,
                  body_sha256 VARCHAR, primary_status SMALLINT, prev_hash VARCHAR, hash VARCHAR, source_ref VARCHAR,
                  outcome VARCHAR, mirror_status SMALLINT, updated_ms BIGINT)""");
    }

    /** One entry; fields as hashed. */
    record Entry(String key, long seq, long ts, String method, String uri, String bodySha, int primaryStatus,
                 String prev, String hash, String sourceRef) {

        static Entry next(String key, long seq, long ts, String method, String uri, byte[] body, int primaryStatus, String prev, String sourceRef) {
            String bodySha = sha256(body);
            return new Entry(key, seq, ts, method, uri, bodySha, primaryStatus, prev, MirrorLedger.hash(prev, seq, method, uri, bodySha, primaryStatus), sourceRef);
        }
    }

    /** {last seq, last hash} per mirror. */
    static Map<String, Object[]> heads() throws SQLException {
        return AccessLogStore.getInstance().withDb(db -> {
            Map<String, Object[]> m = new LinkedHashMap<>();
            try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT mirror_key, seq, hash, source_ref FROM mirror_ledger l WHERE seq = (SELECT max(seq) FROM mirror_ledger x WHERE x.mirror_key = l.mirror_key)")) {
                while (rs.next()) m.put(rs.getString(1), new Object[]{rs.getLong(2), rs.getString(3), rs.getString(4)});
            }
            return m;
        });
    }

    static void append(List<Entry> entries) throws SQLException {
        if (entries.isEmpty()) return;
        AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO mirror_ledger VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', NULL, ?)")) {
                long now = System.currentTimeMillis();
                for (Entry e : entries) {
                    ps.setString(1, e.key());
                    ps.setLong(2, e.seq());
                    ps.setLong(3, e.ts());
                    ps.setString(4, e.method());
                    ps.setString(5, e.uri());
                    ps.setString(6, e.bodySha());
                    ps.setShort(7, (short) e.primaryStatus());
                    ps.setString(8, e.prev());
                    ps.setString(9, e.hash());
                    ps.setString(10, e.sourceRef());
                    ps.setLong(11, now);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
    }

    /** The entry already appended for a Kafka record (consumer restarted before committing), or null. */
    static Entry bySource(String key, String sourceRef) throws SQLException {
        return AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement("SELECT seq, ts_ms, method, uri, body_sha256, primary_status, prev_hash, hash"
                    + " FROM mirror_ledger WHERE mirror_key = ? AND source_ref = ?")) {
                ps.setString(1, key);
                ps.setString(2, sourceRef);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? new Entry(key, rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
                            rs.getInt(6), rs.getString(7), rs.getString(8), sourceRef) : null;
                }
            }
        });
    }

    /** A finished delivery's result for one entry. */
    record Outcome(long seq, String outcome, int mirrorStatus) {}

    /** Records outcomes in one batch (a page of deliveries). */
    static void outcomes(String key, List<Outcome> list) throws SQLException {
        if (list.isEmpty()) return;
        AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement("UPDATE mirror_ledger SET outcome = ?, mirror_status = ?, updated_ms = ? WHERE mirror_key = ? AND seq = ?")) {
                long now = System.currentTimeMillis();
                for (Outcome o : list) {
                    ps.setString(1, o.outcome());
                    ps.setShort(2, (short) o.mirrorStatus());
                    ps.setLong(3, now);
                    ps.setString(4, key);
                    ps.setLong(5, o.seq());
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            return null;
        });
    }

    /**
     * Recomputes the chain and checks outcomes. intact: every hash matches its fields and the previous hash, with no
     * gaps in seq. inSync: intact, and every entry was delivered (accepted by the backup with the primary's status class).
     */
    static Map<String, Object> verify(String key) throws SQLException {
        return AccessLogStore.getInstance().withDb(db -> {
            Map<String, Object> out = new LinkedHashMap<>();
            Map<String, Long> outcomes = new LinkedHashMap<>();
            long n = 0, diverged = 0, lastSeq = 0;
            String prev = GENESIS, broken = null;
            try (PreparedStatement ps = db.prepareStatement("SELECT seq, method, uri, body_sha256, primary_status, prev_hash, hash, outcome, mirror_status"
                    + " FROM mirror_ledger WHERE mirror_key = ? ORDER BY seq")) {
                ps.setString(1, key);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long seq = rs.getLong(1);
                        String p = rs.getString(6), h = rs.getString(7);
                        if (broken == null) {
                            // the first entry may follow a purged prefix: it is trusted as the anchor
                            if (n > 0 && seq != lastSeq + 1) broken = "gap after #" + lastSeq;
                            else if (n > 0 && !p.equals(prev)) broken = "#" + seq + " does not follow #" + lastSeq;
                            else if (!h.equals(hash(p, seq, rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)))) broken = "#" + seq + " was altered";
                        }
                        String o = rs.getString(8);
                        outcomes.merge(o, 1L, Long::sum);
                        int ms = rs.getInt(9);
                        if (("delivered".equals(o) && ms / 100 != rs.getInt(5) / 100) || "rejected".equals(o) || "dead".equals(o)) diverged++;
                        prev = h;
                        lastSeq = seq;
                        n++;
                    }
                }
            }
            out.put("entries", n);
            out.put("intact", broken == null);
            if (broken != null) out.put("brokenAt", broken);
            out.put("headSeq", lastSeq);
            out.put("headHash", n == 0 ? null : prev);
            out.put("outcomes", outcomes);
            out.put("diverged", diverged);
            out.put("inSync", broken == null && diverged == 0 && outcomes.getOrDefault("pending", 0L) == 0);
            return out;
        });
    }

    static List<Map<String, Object>> rows(String key, long after, int limit) throws SQLException {
        return AccessLogStore.getInstance().withDb(db -> {
            List<Map<String, Object>> out = new ArrayList<>();
            try (PreparedStatement ps = db.prepareStatement("SELECT seq, ts_ms, method, uri, primary_status, mirror_status, outcome, prev_hash, hash"
                    + " FROM mirror_ledger WHERE mirror_key = ? AND seq > ? ORDER BY seq LIMIT ?")) {
                ps.setString(1, key);
                ps.setLong(2, after);
                ps.setInt(3, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("seq", rs.getLong(1));
                        m.put("ts", rs.getLong(2));
                        m.put("method", rs.getString(3));
                        m.put("uri", rs.getString(4));
                        m.put("primaryStatus", rs.getInt(5));
                        m.put("mirrorStatus", rs.getInt(6));
                        m.put("outcome", rs.getString(7));
                        m.put("prevHash", rs.getString(8));
                        m.put("hash", rs.getString(9));
                        out.add(m);
                    }
                }
            }
            return out;
        });
    }

    static int purge(String key) throws SQLException {
        return AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement("DELETE FROM mirror_ledger WHERE mirror_key = ?")) {
                ps.setString(1, key);
                return ps.executeUpdate();
            }
        });
    }
}
