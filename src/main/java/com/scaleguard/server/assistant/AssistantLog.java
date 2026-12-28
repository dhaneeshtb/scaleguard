package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.server.db.ConnectionUtil;
import com.scaleguard.server.http.reverse.RequestRoute.Caller;
import com.scaleguard.utils.JSON;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;

/** What the assistant changed, who approved it and how to undo it; and how many AI tokens were used each day. */
final class AssistantLog {

    private static final long KEEP_MS = Math.max(1, Long.getLong("scaleguard.adminAuditDays", 365)) * 86_400_000L;
    private static volatile boolean ready;

    private AssistantLog() {}

    private static Connection open() throws Exception {
        Connection c = ConnectionUtil.getConnection();
        if (!ready) {
            try (Statement st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE IF NOT EXISTS assistant_changes (id TEXT PRIMARY KEY, ts BIGINT NOT NULL, username TEXT, ip TEXT,"
                        + " node TEXT, request TEXT, steps TEXT NOT NULL, status TEXT NOT NULL, error TEXT, undone_ts BIGINT, undone_by TEXT)");
                st.executeUpdate("CREATE TABLE IF NOT EXISTS assistant_usage (day TEXT PRIMARY KEY, tokens BIGINT NOT NULL)");
            } catch (Exception e) {
                c.close();
                throw e;
            }
            ready = true;
        }
        return c;
    }

    private static int run(String sql, Object... args) throws Exception {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps.executeUpdate();
        }
    }

    /** Written before the first step runs, so nothing is ever changed without a record of it. */
    static void begin(String id, Caller who, String request, ArrayNode steps) throws Exception {
        long now = System.currentTimeMillis();
        run("INSERT INTO assistant_changes (id, ts, username, ip, node, request, steps, status) VALUES (?, ?, ?, ?, ?, ?, ?, 'applying')",
                id, now, who.user(), who.ip(), ClusterManager.get().node(), request, steps.toString());
        run("DELETE FROM assistant_changes WHERE ts < ?", now - KEEP_MS);
    }

    static void finish(String id, String status, String error, ArrayNode steps) throws Exception {
        run("UPDATE assistant_changes SET status = ?, error = ?, steps = ? WHERE id = ?", status, error, steps.toString(), id);
    }

    static void undone(String id, Caller who) throws Exception {
        run("UPDATE assistant_changes SET status = 'undone', undone_ts = ?, undone_by = ? WHERE id = ?", System.currentTimeMillis(), who.user(), id);
    }

    static ObjectNode get(String id) throws Exception {
        ArrayNode rows = rows(" WHERE id = ?", id);
        return rows.isEmpty() ? null : (ObjectNode) rows.get(0);
    }

    static ArrayNode recent() throws Exception {
        return rows(" WHERE ts > ? ORDER BY ts DESC LIMIT 200", 0L);
    }

    private static ArrayNode rows(String where, Object arg) throws Exception {
        ArrayNode out = JSON.array();
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, ts, username, ip, node, request, steps, status, error, undone_ts, undone_by FROM assistant_changes" + where)) {
            ps.setObject(1, arg);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode r = out.addObject();
                    r.put("id", rs.getString(1)).put("ts", rs.getLong(2)).put("user", rs.getString(3)).put("ip", rs.getString(4))
                            .put("node", rs.getString(5)).put("request", rs.getString(6)).put("status", rs.getString(8))
                            .put("error", rs.getString(9)).put("undoneAt", rs.getLong(10)).put("undoneBy", rs.getString(11));
                    JsonNode steps = JSON.parse(rs.getString(7));
                    r.set("steps", steps);
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ usage

    private static String today() {
        return LocalDate.now(ZoneOffset.UTC).toString();
    }

    static long tokensToday() throws Exception {
        try (Connection c = open(); PreparedStatement ps = c.prepareStatement("SELECT tokens FROM assistant_usage WHERE day = ?")) {
            ps.setString(1, today());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    static void addTokens(long n) throws Exception {
        run("INSERT INTO assistant_usage (day, tokens) VALUES (?, ?) ON CONFLICT (day) DO UPDATE SET tokens = assistant_usage.tokens + excluded.tokens", today(), n);
    }
}
