package com.scaleguard.server.security;

import com.scaleguard.server.analytics.AccessLogStore;
import com.scaleguard.server.analytics.GeoIp;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.server.concurrent.VirtualThreads;
import com.scaleguard.server.db.ConnectionUtil;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Audit history of admin console sign-ins: who signed in, failed attempts, from which IP, browser and node.
 * Kept in the configuration database (SQLite, or Postgres when configured, where every node shares it), so it is there
 * whether or not analytics is on. Rows older than {@code -Dscaleguard.adminAuditDays} (default 365) are pruned.
 * <pre>
 * GET /audit?scaleguard=true&outcome=success|failure&q=text&range=24h|7d|30d|90d|all&limit=200
 * </pre>
 */
public class AdminAudit implements RequestRoute {

    private static final Logger LOG = LoggerFactory.getLogger(AdminAudit.class);
    static final long KEEP_DAYS = Math.max(1, Long.getLong("scaleguard.adminAuditDays", 365));
    private static volatile boolean ready;

    public record Entry(long ts, String user, boolean ok, String reason, String ip, String userAgent, String node) {}

    /** A sign-in attempt on the admin console. Written in the background so sign-in never waits on the database. */
    public static void signIn(String user, boolean ok, String reason, String ip, String userAgent) {
        Entry e = new Entry(System.currentTimeMillis(), cut(user, 100), ok, cut(reason, 200), cut(ip, 64), cut(userAgent, 300), node());
        if (ok) LOG.info("Admin sign-in: user={} ip={}", e.user(), e.ip());
        else LOG.warn("Admin sign-in failed: user={} ip={} reason={}", e.user(), e.ip(), e.reason());
        VirtualThreads.submit("admin-audit", () -> {
            try {
                save(e);
            } catch (Exception ex) {
                LOG.warn("Could not save admin audit entry: {}", ex.toString());
            }
            try {
                GeoIp.lookupSoon(e.ip());   // so the history can show where it came from
            } catch (Exception ignored) {
            }
        });
    }

    private static String node() {
        try {
            return ClusterManager.get().node();
        } catch (Exception e) {
            return null;
        }
    }

    /** Shortened, and without control characters: a user name with a line break can't forge log lines. */
    static String cut(String s, int max) {
        if (s == null) return null;
        s = s.replaceAll("\\p{Cntrl}", " ");
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static void ensureTable(Connection c) throws Exception {
        if (ready) return;
        try (Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS admin_audit (ts BIGINT NOT NULL, username TEXT, ok INTEGER NOT NULL,"
                    + " reason TEXT, ip TEXT, user_agent TEXT, node TEXT)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS admin_audit_ts ON admin_audit (ts)");
        }
        ready = true;
    }

    static synchronized void save(Entry e) throws Exception {
        try (Connection c = ConnectionUtil.getConnection()) {
            ensureTable(c);
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO admin_audit (ts, username, ok, reason, ip, user_agent, node) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setLong(1, e.ts());
                ps.setString(2, e.user());
                ps.setInt(3, e.ok() ? 1 : 0);
                ps.setString(4, e.reason());
                ps.setString(5, e.ip());
                ps.setString(6, e.userAgent());
                ps.setString(7, e.node());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM admin_audit WHERE ts < ?")) {
                ps.setLong(1, e.ts() - KEEP_DAYS * 86_400_000L);
                ps.executeUpdate();
            }
        }
    }

    static long since(String range, long now) {
        return switch (range == null ? "" : range) {
            case "24h" -> now - 86_400_000L;
            case "7d" -> now - 7 * 86_400_000L;
            case "90d" -> now - 90 * 86_400_000L;
            case "all" -> 0;
            default -> now - 30 * 86_400_000L;
        };
    }

    /** Newest first, with counts of successes and failures in the range. */
    static Map<String, Object> list(String outcome, String q, String range, int limit) throws Exception {
        StringBuilder w = new StringBuilder(" WHERE ts >= ?");
        List<Object> p = new ArrayList<>();
        p.add(since(range, System.currentTimeMillis()));
        if (q != null && !q.isBlank()) {
            w.append(" AND (LOWER(username) LIKE ? OR ip LIKE ? OR LOWER(user_agent) LIKE ? OR LOWER(node) LIKE ?)");
            String like = "%" + q.trim().toLowerCase() + "%";
            p.add(like); p.add(like); p.add(like); p.add(like);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        long okCount = 0, failCount = 0;
        try (Connection c = ConnectionUtil.getConnection()) {
            ensureTable(c);
            try (PreparedStatement ps = c.prepareStatement("SELECT ok, count(*) FROM admin_audit" + w + " GROUP BY ok")) {
                bind(ps, p);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) if (rs.getInt(1) == 1) okCount = rs.getLong(2); else failCount = rs.getLong(2);
                }
            }
            String only = "success".equals(outcome) ? " AND ok = 1" : "failure".equals(outcome) ? " AND ok = 0" : "";
            try (PreparedStatement ps = c.prepareStatement("SELECT ts, username, ok, reason, ip, user_agent, node FROM admin_audit"
                    + w + only + " ORDER BY ts DESC LIMIT " + Math.max(1, Math.min(limit, 1000)))) {
                bind(ps, p);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("ts", rs.getLong(1));
                        r.put("user", rs.getString(2));
                        r.put("ok", rs.getInt(3) == 1);
                        r.put("reason", rs.getString(4));
                        r.put("ip", rs.getString(5));
                        r.put("userAgent", rs.getString(6));
                        r.put("node", rs.getString(7));
                        rows.add(r);
                    }
                }
            }
        }
        addPlaces(rows);
        out.put("rows", rows);
        out.put("success", okCount);
        out.put("failure", failCount);
        out.put("keepDays", KEEP_DAYS);
        return out;
    }

    /** Sign-ins from one address: failures, when they began and ended, and the last success (0 = none). */
    public record Address(String ip, long failed, long firstFailed, long lastFailed, long lastOk) {}

    /** Addresses with at least {@code least} failed sign-ins since {@code ts}, most first; on SQLite, those on this node. */
    public static List<Address> failing(long ts, int least) throws Exception {
        List<Address> out = new ArrayList<>();
        try (Connection c = ConnectionUtil.getConnection()) {
            ensureTable(c);
            try (PreparedStatement ps = c.prepareStatement("SELECT ip, SUM(1 - ok), MIN(CASE WHEN ok = 0 THEN ts END), MAX(CASE WHEN ok = 0 THEN ts END), MAX(CASE WHEN ok = 1 THEN ts END)"
                    + " FROM admin_audit WHERE ts >= ? GROUP BY ip HAVING SUM(1 - ok) >= ? ORDER BY 2 DESC LIMIT 10")) {
                ps.setLong(1, ts);
                ps.setInt(2, least);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(new Address(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
                }
            }
        }
        return out;
    }

    /** Failed sign-ins since {@code ts}; on SQLite, those on this node. */
    public static long failuresSince(long ts) throws Exception {
        try (Connection c = ConnectionUtil.getConnection()) {
            ensureTable(c);
            try (PreparedStatement ps = c.prepareStatement("SELECT count(*) FROM admin_audit WHERE ts >= ? AND ok = 0")) {
                ps.setLong(1, ts);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0;
                }
            }
        }
    }

    private static void bind(PreparedStatement ps, List<Object> p) throws Exception {
        for (int i = 0; i < p.size(); i++) ps.setObject(i + 1, p.get(i));
    }

    /** Adds city/region/country/org from GeoIP when analytics storage has them; otherwise leaves the rows as they are. */
    private static void addPlaces(List<Map<String, Object>> rows) {
        try {
            AccessLogStore store = AccessLogStore.getInstance();
            if (!store.isAvailable() || rows.isEmpty()) return;
            List<Object> ips = new ArrayList<>(rows.stream().map(r -> r.get("ip")).filter(ip -> ip != null).distinct().limit(1000).toList());
            if (ips.isEmpty()) return;
            Map<Object, Map<String, Object>> byIp = new HashMap<>();
            for (Map<String, Object> g : store.query("SELECT ip, city, region, country, country_code, org FROM ip_geo WHERE ip IN ("
                    + String.join(", ", java.util.Collections.nCopies(ips.size(), "?")) + ")", ips, 1000, 15).records()) {
                byIp.put(g.get("ip"), g);
            }
            for (Map<String, Object> r : rows) {
                Map<String, Object> g = byIp.get(r.get("ip"));
                if (g == null) continue;
                for (String k : List.of("city", "region", "country", "country_code", "org")) r.put(k, g.get(k));
            }
        } catch (Exception e) {
            LOG.debug("Admin audit places unavailable: {}", e.toString());
        }
    }

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public boolean receivesQueryString() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        if (!"get".equalsIgnoreCase(method)) throw new RuntimeException("not implemented");
        Map<String, String> q = new HashMap<>();
        String[] parts = uri.split("\\?", 2);
        if (parts.length > 1) {
            for (String kv : parts[1].split("&")) {
                String[] a = kv.split("=", 2);
                if (a.length == 2) q.put(a[0], URLDecoder.decode(a[1], StandardCharsets.UTF_8));
            }
        }
        int limit;
        try {
            limit = Integer.parseInt(q.getOrDefault("limit", "200"));
        } catch (NumberFormatException e) {
            limit = 200;
        }
        return RequestRoutingResponse.succes(JSON.toString(list(q.get("outcome"), q.get("q"), q.get("range"), limit)));
    }
}
