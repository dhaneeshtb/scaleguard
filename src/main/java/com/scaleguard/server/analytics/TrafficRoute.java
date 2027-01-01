package com.scaleguard.server.analytics;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Admin API for traffic record &amp; replay (system migrations). Data lives in the analytics DuckDB; these tables are
 * also queryable from the analytics SQL console. Per node: a recording sees the traffic this node proxies.
 * <pre>
 * GET    /traffic                                   recordings (with capture counts), recent replays, recorder stats
 * POST   /traffic/recordings                        {"name","routeId"?,"pattern"? (regex on path),"methods"? "GET,POST","maxBodyBytes"?,"maxRequests"?}
 * POST   /traffic/recordings/{id}/stop
 * DELETE /traffic/recordings/{id}                   with its captures and replays
 * GET    /traffic/recordings/{id}/captures?after=&amp;limit=
 * POST   /traffic/replays                           {"recordingId","target":"http://new:8080","concurrency"?,"ignoreFields"? [],"setHeaders"? {},"methods"?,"timeoutSeconds"?}
 * GET    /traffic/replays/{id}?result=mismatch|error|match&amp;after=&amp;limit=
 * POST   /traffic/replays/{id}/cancel
 * GET    /traffic/mirrors                           request mirrors (configured on targets): queue depth, lag, counters, recent errors
 * POST   /traffic/mirrors/{targetId:name}/pause|resume|retry|skip
 * POST   /traffic/mirrors/{targetId:name}/purge?state=pending|rejected|dead
 * GET    /traffic/mirrors/{targetId:name}/queue?state=&amp;after=&amp;limit=
 * GET    /traffic/mirrors/{targetId:name}/ledger?verify=true|false&amp;after=&amp;limit=&amp;last=   hash-chained ledger and its verification
 * POST   /traffic/mirrors/{targetId:name}/ledger-reset
 * </pre>
 */
public class TrafficRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public boolean receivesQueryString() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) {
        String[] pq = uri.split("\\?", 2);
        String[] p = Slashes.trim(pq[0]).split("/");
        Map<String, String> q = AnalyticsRoute.params(pq.length > 1 ? pq[1] : "");
        String m = method.toUpperCase();
        String area = p.length > 1 ? p[1] : "";
        String id = p.length > 2 ? p[2] : null;
        String action = p.length > 3 ? p[3] : null;
        return RequestRoutingResponse.later(() -> {
            try {
                if (area.equals("mirrors")) return mirrors(m, id == null ? null : java.net.URLDecoder.decode(id, StandardCharsets.UTF_8), action, q);
                TrafficRecorder.requireStarted();
                if (area.isEmpty() && m.equals("GET")) return ok(overview());
                if (area.equals("recordings")) {
                    if (id == null && m.equals("POST")) return startRecording(JSON.parse(body == null || body.isBlank() ? "{}" : body));
                    if (id != null && "stop".equals(action) && m.equals("POST")) return TrafficRecorder.stop(id) ? ok(Map.of("stopped", id)) : notFound();
                    if (id != null && action == null && m.equals("DELETE")) return TrafficRecorder.delete(id) ? ok(Map.of("deleted", id)) : notFound();
                    if (id != null && "captures".equals(action)) {
                        String seq = p.length > 4 ? p[4] : null;
                        if (seq == null && m.equals("GET")) return ok("true".equals(q.get("count")) ? Map.of("total", countCaptures(id, q)) : captures(id, q));
                        if (seq != null && p.length == 5 && m.equals("GET")) {
                            List<Map<String, Object>> one = rows(FULL + " WHERE recording_id = ? AND seq = ?", id, seqParam(seq));
                            if (one.isEmpty()) return notFound();
                            Map<String, Object> c = one.get(0);
                            // captures made before 2.0 have no client_ip: find it in the access log by trace id
                            if (c.get("client_ip") == null) { Map<String, Object> cl = client((String) c.get("trace_id")); if (cl != null) c.putAll(cl); }
                            return ok(one.get(0));
                        }
                        if (seq != null && p.length == 6 && "send".equals(p[5]) && m.equals("POST")) return sendOne(id, seqParam(seq), body);
                    }
                }
                if (area.equals("replays")) {
                    if (id == null && m.equals("POST")) return startReplay(JSON.parse(body == null || body.isBlank() ? "{}" : body));
                    if (id != null && "cancel".equals(action) && m.equals("POST")) {
                        TrafficReplayer.Run run = TrafficReplayer.RUNS.get(id);
                        if (run == null) return notFound();
                        run.cancel = true;
                        return ok(Map.of("cancelling", id));
                    }
                    if (id != null && action == null && m.equals("GET")) return replay(id, q);
                }
                return RequestRoutingResponse.response(404, JSON.toString(Map.of("message", "Unknown traffic endpoint.")));
            } catch (IllegalArgumentException e) {   // includes PatternSyntaxException
                return error(e.getMessage());
            }
        });
    }

    private static RequestRoutingResponse mirrors(String m, String key, String action, Map<String, String> q) throws Exception {
        if (key == null && m.equals("GET")) return ok(Map.of("mirrors", TrafficMirror.overview(), "stats", TrafficMirror.stats()));
        if (key == null) return notFound();
        if ("queue".equals(action) && m.equals("GET")) {
            String state = q.getOrDefault("state", "");
            return ok(rows("SELECT seq, ts_ms, method, uri, primary_status, state, attempts, mirror_status, last_error, headers, body"
                    + " FROM mirror_queue WHERE mirror_key = ? AND seq > ? AND (? = '' OR state = ?) ORDER BY seq LIMIT ?",
                    key, longParam(q, "after", 0), state, state, Math.min(500, longParam(q, "limit", 100))));
        }
        if ("ledger".equals(action) && m.equals("GET")) {
            if (!MirrorQueueStore.isStarted()) return error("The ledger needs analytics storage (DuckDB), which is not available.");
            Map<String, Object> out = new LinkedHashMap<>();
            Map<String, Object> check = "false".equals(q.get("verify")) ? null : MirrorLedger.verify(key);
            if (check != null) out.put("verify", check);
            int limit = (int) Math.min(500, longParam(q, "limit", 100));
            long after = longParam(q, "after", 0);
            if (q.containsKey("last") && check != null) {   // the newest entries
                limit = (int) Math.min(500, longParam(q, "last", 50));
                after = Math.max(0, (long) check.get("headSeq") - limit);
            }
            out.put("entries", MirrorLedger.rows(key, after, limit));
            return ok(out);
        }
        TrafficMirror.overview();   // makes lanes for configured mirrors
        MirrorLane l = MirrorLane.get(key);
        if (l == null || !m.equals("POST") || action == null) return notFound();
        return switch (action) {
            case "pause" -> { MirrorQueueStore.setPaused(l, true); yield ok(Map.of("paused", key)); }
            case "resume" -> { MirrorQueueStore.setPaused(l, false); yield ok(Map.of("resumed", key)); }
            case "retry" -> ok(Map.of("requeued", MirrorQueueStore.retry(l)));
            case "skip" -> ok(Map.of("skipped", MirrorQueueStore.skip(l)));
            case "purge" -> ok(Map.of("deleted", MirrorQueueStore.purge(l, q.get("state"))));
            case "ledger-reset" -> {   // starts a new chain; the old one is gone (audit trail: export it first)
                int n = MirrorLedger.purge(key);
                synchronized (l) {
                    l.ledgerSeq.set(0);
                    l.ledgerHead = MirrorLedger.GENESIS;
                }
                yield ok(Map.of("deleted", n));
            }
            default -> notFound();
        };
    }

    private static RequestRoutingResponse startRecording(JsonNode n) throws Exception {
        String name = n.path("name").asText("").trim();
        if (name.isEmpty()) return error("name is required.");
        int maxBody = n.path("maxBodyBytes").asInt(1 << 20);
        if (maxBody < 0 || maxBody > 16 << 20) return error("maxBodyBytes must be between 0 and 16777216.");
        long maxRequests = n.path("maxRequests").asLong(100_000);
        if (maxRequests < 0) return error("maxRequests must be 0 (no limit) or more.");
        String id = TrafficRecorder.start(name, text(n, "routeId"), text(n, "pattern"), text(n, "methods"), maxBody, maxRequests, n.path("redact").asBoolean(false));
        return ok(Map.of("id", id));
    }

    private static RequestRoutingResponse startReplay(JsonNode n) throws Exception {
        String rec = text(n, "recordingId");
        if (rec == null) return error("recordingId is required.");
        URI target;
        try {
            target = URI.create(n.path("target").asText(""));
        } catch (IllegalArgumentException e) {
            return error("target must be a URL like http://new-server:8080");
        }
        if (target.getHost() == null || !Set.of("http", "https").contains(String.valueOf(target.getScheme()).toLowerCase())) {
            return error("target must be a URL like http://new-server:8080");
        }
        if (!TrafficReplayer.allowed(target, TrafficReplayer.TARGETS)) return error(TrafficReplayer.refusal(target));
        int concurrency = n.path("concurrency").asInt(4);
        if (concurrency < 1 || concurrency > 64) return error("concurrency must be between 1 and 64.");
        int timeout = n.path("timeoutSeconds").asInt(30);
        if (timeout < 1 || timeout > 600) return error("timeoutSeconds must be between 1 and 600.");
        Set<String> ignore = new java.util.HashSet<>();
        n.path("ignoreFields").forEach(f -> ignore.add(f.asText()));
        Map<String, String> set = new LinkedHashMap<>();
        n.path("setHeaders").fields().forEachRemaining(e -> set.put(e.getKey(), e.getValue().asText()));
        long count = (long) one("SELECT count(*) FROM traffic_captures WHERE recording_id = ?", rec);
        if (count == 0) return error("Recording " + rec + " has no captured requests.");
        TrafficReplayer.Run run = TrafficReplayer.start(new TrafficReplayer.Options(rec, target, concurrency, Set.copyOf(ignore),
                set, TrafficRecorder.methodSet(text(n, "methods")), timeout));
        return ok(Map.of("id", run.id, "requests", count));
    }

    private static Map<String, Object> overview() throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("recorder", TrafficRecorder.stats());
        m.put("recordings", rows("SELECT r.id, r.name, r.route_id, r.pattern, r.methods, r.max_body, r.max_requests, r.started_ms, r.stopped_ms, coalesce(r.redact, false) AS redact,"
                + " (SELECT count(*) FROM traffic_captures c WHERE c.recording_id = r.id) AS captures"
                + " FROM traffic_recordings r ORDER BY r.started_ms DESC"));
        List<Map<String, Object>> replays = rows("SELECT * FROM traffic_replays ORDER BY started_ms DESC LIMIT 50");
        for (Map<String, Object> r : replays) live(r);
        m.put("replays", replays);
        return m;
    }

    /** A running replay's totals come from memory (the row is written when it ends). */
    private static void live(Map<String, Object> r) {
        TrafficReplayer.Run run = TrafficReplayer.RUNS.get((String) r.get("id"));
        if (run == null) return;
        r.put("total", run.total.get());
        r.put("matched", run.matched.get());
        r.put("mismatched", run.mismatched.get());
        r.put("errors", run.errors.get());
    }

    /** The client and where it is, from ip_geo (empty until IP location has looked the IP up). */
    private static final String CLIENT = " client_ip, g.city, g.region, g.country, g.country_code, g.org, g.lat, g.lon";
    private static final String GEO = " LEFT JOIN ip_geo g ON g.ip = client_ip";
    private static final String FULL = "SELECT seq, ts_ms, trace_id, method, host, uri, req_headers, req_body, req_truncated, status,"
            + " resp_headers, resp_body, resp_truncated, duration_ms, backend," + CLIENT + " FROM traffic_captures" + GEO;
    /** One row per request without headers or bodies, for tables of many requests. */
    private static final String SUMMARY = "SELECT seq, ts_ms, trace_id, method, host, uri, status, duration_ms, backend,"
            + " octet_length(req_body) AS req_bytes, octet_length(resp_body) AS resp_bytes, req_truncated, resp_truncated,"
            + CLIENT + " FROM traffic_captures" + GEO;

    /**
     * A recording's requests after seq {@code after}, optionally filtered: {@code q} (text in the path), {@code method},
     * {@code status} (a code like 404 or a class like 5xx). {@code summary=true} leaves out headers and bodies.
     */
    private static List<Map<String, Object>> captures(String id, Map<String, String> q) throws Exception {
        // order=desc: newest first, paged with before=<seq> (0 or absent = from the newest); else oldest first after=<seq>
        boolean desc = "desc".equalsIgnoreCase(q.get("order"));
        long before = longParam(q, "before", 0);
        List<Object> args = new ArrayList<>(List.of(id, desc ? (before > 0 ? before : Long.MAX_VALUE) : longParam(q, "after", 0)));
        String where = " WHERE recording_id = ? AND seq " + (desc ? "<" : ">") + " ?" + filters(q, args);
        args.add(Math.min(500, (int) longParam(q, "limit", 50)));
        return rows(("true".equals(q.get("summary")) ? SUMMARY : FULL) + where + " ORDER BY seq" + (desc ? " DESC" : "") + " LIMIT ?", args.toArray());
    }

    private static long countCaptures(String id, Map<String, String> q) throws Exception {
        List<Object> args = new ArrayList<>(List.of(id));
        return (long) one("SELECT count(*) FROM traffic_captures" + GEO + " WHERE recording_id = ?" + filters(q, args), args.toArray());
    }

    static String filters(Map<String, String> q, List<Object> args) {
        StringBuilder w = new StringBuilder();
        String text = q.getOrDefault("q", "").trim();
        if (!text.isEmpty()) {
            w.append(" AND uri ILIKE ? ESCAPE '\\'");
            args.add("%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        String client = q.getOrDefault("client", "").trim();
        if (!client.isEmpty()) {   // an IP, or part of a city, region or country name, or a country code
            w.append(" AND (client_ip LIKE ? ESCAPE '\\' OR g.city ILIKE ? ESCAPE '\\' OR g.region ILIKE ? ESCAPE '\\'"
                    + " OR g.country ILIKE ? ESCAPE '\\' OR g.country_code = upper(?))");
            String like = client.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            args.add(like + "%");
            for (int i = 0; i < 3; i++) args.add("%" + like + "%");
            args.add(client);
        }
        String method = q.getOrDefault("method", "").trim();
        if (!method.isEmpty()) {
            w.append(" AND method = ?");
            args.add(method.toUpperCase(java.util.Locale.ROOT));
        }
        String status = q.getOrDefault("status", "").trim().toLowerCase(java.util.Locale.ROOT);
        if (status.matches("[1-5]xx")) {
            int c = status.charAt(0) - '0';
            w.append(" AND status BETWEEN ? AND ?");
            args.add(c * 100);
            args.add(c * 100 + 99);
        } else if (status.matches("\\d{3}")) {
            w.append(" AND status = ?");
            args.add(Integer.parseInt(status));
        } else if (!status.isEmpty()) {
            throw new IllegalArgumentException("status must be a code like 404 or a class like 5xx.");
        }
        return w.toString();
    }

    private static long seqParam(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Request number must be a number.");
        }
    }

    /** Sends one recorded request, as is or edited, to a server of the caller's choosing. */
    private static RequestRoutingResponse sendOne(String id, long seq, String body) throws Exception {
        JsonNode n = JSON.parse(body == null || body.isBlank() ? "{}" : body);
        URI target = target(n);
        if (target == null) return error("target must be a URL like http://new-server:8080");
        if (!TrafficReplayer.allowed(target, TrafficReplayer.TARGETS)) return error(TrafficReplayer.refusal(target));
        int timeout = n.path("timeoutSeconds").asInt(30);
        if (timeout < 1 || timeout > 600) return error("timeoutSeconds must be between 1 and 600.");
        Map<String, Object> out = TrafficReplayer.sendOne(id, seq, target, n, timeout);
        return out == null ? notFound() : ok(out);
    }

    private static URI target(JsonNode n) {
        try {
            URI t = URI.create(n.path("target").asText("").trim());
            return t.getHost() != null && Set.of("http", "https").contains(String.valueOf(t.getScheme()).toLowerCase()) ? t : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static RequestRoutingResponse replay(String id, Map<String, String> q) throws Exception {
        List<Map<String, Object>> head = rows("SELECT * FROM traffic_replays WHERE id = ?", id);
        if (head.isEmpty()) return notFound();
        Map<String, Object> m = head.get(0);
        live(m);
        String result = q.get("result");
        String sql = "SELECT seq, method, uri, expected_status, actual_status, result, reason, actual_headers, actual_body, duration_ms"
                + " FROM traffic_replay_results WHERE replay_id = ? AND seq > ?" + (result != null ? " AND result = ?" : "")
                + " ORDER BY seq LIMIT ?";
        int limit = Math.min(500, (int) longParam(q, "limit", 100));
        m.put("results", result != null ? rows(sql, id, longParam(q, "after", 0), result, limit) : rows(sql, id, longParam(q, "after", 0), limit));
        return ok(m);
    }

    // ------------------------------------------------------------------ helpers

    private static final Set<String> BODIES = Set.of("req_body", "resp_body", "actual_body", "body");

    /** The client IP of a captured request (from the access log, by trace id) and its location when known. */
    static Map<String, Object> client(String traceId) throws Exception {
        if (traceId == null || !traceId.matches("[0-9a-f]{32}")) return null;
        List<Map<String, Object>> r = rows("SELECT r.client_ip," + CLIENT.replace(" client_ip,", "")
                        + " FROM access_log_rows r LEFT JOIN ip_geo g ON g.ip = r.client_ip WHERE r.trace_hi = ? AND r.trace_lo = ? LIMIT 1",
                Long.parseUnsignedLong(traceId, 0, 16, 16), Long.parseUnsignedLong(traceId, 16, 32, 16));
        return r.isEmpty() ? null : r.get(0);
    }

    private static List<Map<String, Object>> rows(String sql, Object... params) throws Exception {
        return AccessLogStore.getInstance().withDb(db -> {
            try (PreparedStatement ps = db.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) ps.setObject(i + 1, params[i]);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    List<Map<String, Object>> out = new ArrayList<>();
                    while (rs.next()) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        for (int i = 1; i <= md.getColumnCount(); i++) {
                            String col = md.getColumnLabel(i);
                            if (BODIES.contains(col)) r.put(col, bodyView(rs.getBytes(i)));
                            else if (col.endsWith("_headers") && rs.getString(i) != null) r.put(col, JSON.parse(rs.getString(i)));
                            else r.put(col, rs.getObject(i));
                        }
                        out.add(r);
                    }
                    return out;
                }
            }
        });
    }

    private static Object one(String sql, Object... params) throws Exception {
        List<Map<String, Object>> r = rows(sql, params);
        Object v = r.isEmpty() ? null : r.get(0).values().iterator().next();
        return v instanceof Number num ? num.longValue() : v;
    }

    /** Body as text when it is UTF-8, else base64. */
    static Object bodyView(byte[] b) {
        if (b == null) return null;
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            return Map.of("base64", java.util.Base64.getEncoder().encodeToString(b));
        }
    }

    private static String text(JsonNode n, String k) {
        String v = n.path(k).asText("").trim();
        return v.isEmpty() ? null : v;
    }

    private static long longParam(Map<String, String> q, String k, long def) {
        try { return Long.parseLong(q.get(k)); } catch (Exception e) { return def; }
    }

    private static RequestRoutingResponse ok(Object o) {
        return RequestRoutingResponse.succes(JSON.toString(o));
    }

    private static RequestRoutingResponse error(String msg) {
        return RequestRoutingResponse.response(400, JSON.toString(Map.of("message", msg)));
    }

    private static RequestRoutingResponse notFound() {
        return RequestRoutingResponse.response(404, JSON.toString(Map.of("message", "Not found.")));
    }
}
