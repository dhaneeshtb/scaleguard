package com.scaleguard.server.analytics;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Admin API for request analytics and access logs (DuckDB). Queries run off the I/O thread.
 * <pre>
 * GET  /analytics/summary?range=1h[&route=id]          KPIs, time series, top routes/paths/clients/backends, status codes
 * GET  /analytics/logs?range=&route=&status=&outcome=&ip=&q=&trace=&method=&limit=&before=   newest first
 * GET  /analytics/export?format=csv|ndjson&...same filters   up to 100,000 rows
 * GET  /analytics/seo?range=24h[&route=id][&platform=][&goals=POST /contact,/thanks]  SEO / AEO: crawlers, crawl errors, visits  (only sources with seo=true)
 *      from search and AI, per page/section/platform; with goals, leads by the source visitors came from
 * GET  /analytics/blocked?range=24h[&ips=a,b]  clients refused by IP rules: count, last attempt, routes, place
 * GET  /analytics/seoaudit?host=example.com&range=30d[&route=id]  sitemap coverage and page health for one site
 * POST /analytics/query {"sql":"SELECT ... FROM access_log ..."}   read-only SQL console (1,000 rows, 15 s)
 * GET  /analytics/settings · POST /analytics/settings {"enabled","retentionDays"}
 * GET  /analytics/geoip · POST /analytics/geoip {"enabled","provider","apiKey","dailyLimit"}   IP location service settings
 * GET  /analytics/geo?range=24h[&route=][&...log filters]   requests per located place, with the hosts, APIs and IPs seen there
 * </pre>
 */
public class AnalyticsRoute implements RequestRoute {

    static final Map<String, long[]> RANGES = new LinkedHashMap<>();   // range → {window ms, bucket ms}
    static {
        RANGES.put("15m", new long[]{15 * 60_000L, 15_000L});
        RANGES.put("1h", new long[]{3_600_000L, 60_000L});
        RANGES.put("6h", new long[]{6 * 3_600_000L, 5 * 60_000L});
        RANGES.put("24h", new long[]{24 * 3_600_000L, 20 * 60_000L});
        RANGES.put("7d", new long[]{7 * 24 * 3_600_000L, 3 * 3_600_000L});
        RANGES.put("30d", new long[]{30 * 24 * 3_600_000L, 12 * 3_600_000L});
    }

    private static final Pattern READ_ONLY_START = Pattern.compile(
            "^(select|with|from|summarize|describe|pivot|unpivot|values|show|table)\\b", Pattern.CASE_INSENSITIVE);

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
        String[] parts = Slashes.trim(pq[0]).split("/");
        Map<String, String> q = params(pq.length > 1 ? pq[1] : "");
        String action = parts.length > 1 ? parts[1] : "summary";
        AccessLogStore store = AccessLogStore.getInstance();

        // Peers pull this node's own rows from here (cluster analytics replication).
        if ("replicate".equals(action)) {
            long after = q.containsKey("after") ? Long.parseLong(q.get("after")) : 0;
            int limit = Math.max(1, Math.min(50_000, intParam(q, "limit", 20_000)));
            String origin = q.getOrDefault("origin", store.node());
            return RequestRoutingResponse.later(() -> {
                AccessLogStore.Table t = store.exportRows(origin, after, limit);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("node", origin);
                out.put("servedBy", store.node());
                out.put("latestSeq", store.replicatedUpTo(origin));
                Map<String, Long> cursors = new java.util.TreeMap<>(store.originCursors());
                cursors.put(store.node(), store.replicatedUpTo(store.node()));
                out.put("cursors", cursors);
                out.put("columns", t.columns());
                out.put("rows", t.rows());
                return ok(out);
            });
        }

        // With replication every node holds the whole cluster's access log: ?node=<name> just filters it.
        // Without (replication off), each node keeps only its own and ?node=<name> reads that member's.
        String node = q.get("node");
        boolean replicated = AnalyticsReplicator.active();
        if (!replicated && node != null && !node.isBlank() && !node.equals(store.node())) {
            return com.scaleguard.server.cluster.NodeForwarder.forward(node, method, uri, body);
        }
        if (!replicated) q.remove("node");   // single node / own log only: nothing to filter

        if ("settings".equals(action)) {
            if ("post".equalsIgnoreCase(method)) {
                JsonNode n = JSON.parse(body);
                if (n == null) return error("Request body must be JSON.");
                AccessLogStore.Settings cur = store.getSettings();
                int days = n.has("retentionDays") ? n.get("retentionDays").asInt(-1) : cur.retentionDays();
                if (days < 1 || days > 3650) return error("Retention must be between 1 and 3650 days.");
                try {
                    store.update(new AccessLogStore.Settings(n.has("enabled") ? n.get("enabled").asBoolean() : cur.enabled(), days));
                } catch (Exception e) {
                    return error("Couldn't save the settings: " + e.getMessage());
                }
            }
            return RequestRoutingResponse.succes(JSON.toString(settingsView(store)));
        }
        if ("geoip".equals(action)) {
            if ("post".equalsIgnoreCase(method)) {
                JsonNode n = JSON.parse(body);
                if (n == null) return error("Request body must be JSON.");
                GeoIp.Settings cur = GeoIp.settings();
                try {
                    GeoIp.update(n.has("enabled") ? n.get("enabled").asBoolean() : cur.enabled(),
                            n.hasNonNull("provider") ? n.get("provider").asText() : cur.provider(),
                            n.hasNonNull("apiKey") && !n.get("apiKey").asText().isBlank() ? n.get("apiKey").asText() : null,
                            n.has("dailyLimit") ? n.get("dailyLimit").asInt(-1) : cur.dailyLimit());
                } catch (IllegalArgumentException e) {
                    return error(e.getMessage());
                } catch (Exception e) {
                    return error("Couldn't save the settings: " + e.getMessage());
                }
            }
            return ok(GeoIp.view());
        }
        if ("query".equals(action)) {
            if (!"post".equalsIgnoreCase(method)) return RequestRoutingResponse.response(405, "{}");
            JsonNode n = JSON.parse(body);
            String sql = n != null && n.hasNonNull("sql") ? n.get("sql").asText().trim() : "";
            while (sql.endsWith(";")) sql = sql.substring(0, sql.length() - 1).trim();
            if (sql.isEmpty()) return error("Enter a query.");
            if (sql.contains(";")) return error("Run one statement at a time.");
            if (!READ_ONLY_START.matcher(sql).find())
                return error("Only read queries are allowed (SELECT, WITH, FROM, SUMMARIZE, DESCRIBE, PIVOT).");
            final String stmt = sql;
            return RequestRoutingResponse.later(() -> {
                try {
                    return ok(store.query(stmt, null, 1000, 15).toMap());
                } catch (java.sql.SQLException e) {
                    return error(cleanSqlError(e.getMessage()));
                }
            });
        }
        if (!"get".equalsIgnoreCase(method)) return RequestRoutingResponse.response(405, "{}");

        String range = RANGES.containsKey(q.get("range")) ? q.get("range") : "1h";
        return switch (action) {
            case "summary" -> RequestRoutingResponse.later(() -> ok(summary(store, range, q.get("route"), q.get("node"))));
            case "geo" -> RequestRoutingResponse.later(() -> ok(geo(store, range, q)));
            case "blocked" -> RequestRoutingResponse.later(() -> ok(blocked(store, range, q)));
            case "logs" -> RequestRoutingResponse.later(() -> ok(logs(store, range, q, Math.min(500, Math.max(1, intParam(q, "limit", 100))))));
            case "export" -> RequestRoutingResponse.later(() -> export(store, range, q));
            case "crawlers" -> ok(Map.of("crawlers", Crawlers.list()));
            case "seo" -> notBlank(q.get("platform")) && !SeoAnalytics.PLATFORMS.contains(q.get("platform").trim())
                    ? error("Unknown platform: " + q.get("platform"))
                    : seoOff(q.get("route")) != null ? error(seoOff(q.get("route")))
                    : seoRoutes().isEmpty() ? ok(Map.of("seoRoutes", List.of(), "range", range))
                    : RequestRoutingResponse.later(() -> ok(seo(store, range, q)));
            case "seoaudit" -> !notBlank(q.get("host")) ? error("Choose a site to audit.")
                    : seoOff(q.get("route")) != null ? error(seoOff(q.get("route")))
                    : !routedHost(q.get("host").trim().toLowerCase(Locale.ROOT)) ? error("SEO & AEO is off for " + q.get("host").trim() + ". Turn it on in that source's settings.")
                    : RequestRoutingResponse.later(() -> {
                        try {
                            return ok(seoAudit(store, range, q));
                        } catch (IllegalArgumentException e) {
                            return error(e.getMessage());
                        }
                    });
            default -> RequestRoutingResponse.response(404, JSON.toString(Map.of("message", "Unknown analytics endpoint")));
        };
    }

    // ------------------------------------------------------------------ summary

    static Map<String, Object> summary(AccessLogStore store, String range, String route, String node) throws Exception {
        long[] rb = RANGES.get(range);
        long now = System.currentTimeMillis();
        long from = now - rb[0];
        long bucket = rb[1];
        StringBuilder where = new StringBuilder(" WHERE ts_ms >= ?");
        List<Object> p = new ArrayList<>(List.of(from));
        if (route != null && !route.isBlank()) {
            where.append(" AND route_id = ?");
            p.add(route);
        }
        if (node != null && !node.isBlank()) {
            where.append(" AND node = ?");
            p.add(node);
        }
        String w = where.toString();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("range", range);
        out.put("from", from);
        out.put("to", now);
        out.put("bucketMs", bucket);

        AccessLogStore.Table totals = store.query("""
                SELECT count(*) AS requests,
                       count_if(status >= 500) AS errors5xx,
                       count_if(status >= 400 AND status < 500) AS errors4xx,
                       count_if(outcome = 'waf_blocked') AS wafBlocked,
                       count_if(outcome = 'rate_limited') AS rateLimited,
                       count(DISTINCT client_ip) AS clients,
                       coalesce(sum(bytes_out), 0) AS bytesOut,
                       coalesce(sum(bytes_in), 0) AS bytesIn,
                       avg(duration_ms) AS avgMs,
                       quantile_cont(duration_ms, 0.5) AS p50,
                       quantile_cont(duration_ms, 0.95) AS p95,
                       quantile_cont(duration_ms, 0.99) AS p99
                FROM access_log_raw""" + w, p, 1, 15);
        Map<String, Object> t = totals.records().get(0);
        long requests = ((Number) t.get("requests")).longValue();
        t.put("rps", requests / (rb[0] / 1000.0));
        out.put("totals", t);

        List<Object> sp = new ArrayList<>(p);
        sp.add(0, bucket);
        sp.add(1, bucket);
        out.put("series", store.query("""
                SELECT (ts_ms // ?) * ? AS t, count(*) AS total,
                       count_if(status < 400) AS ok, count_if(status >= 400 AND status < 500) AS c4xx,
                       count_if(status >= 500) AS c5xx, count_if(outcome IN ('waf_blocked', 'rate_limited')) AS blocked,
                       quantile_cont(duration_ms, 0.5) AS p50, quantile_cont(duration_ms, 0.95) AS p95
                FROM access_log_raw""" + w + " GROUP BY 1 ORDER BY 1", sp, 2000, 15).records());

        out.put("routes", store.query("""
                SELECT coalesce(route_name, route_id, '(no route)') AS name, route_id AS id, count(*) AS requests,
                       count_if(status >= 500) AS errors, quantile_cont(duration_ms, 0.95) AS p95
                FROM access_log_raw""" + w + " GROUP BY ALL ORDER BY requests DESC LIMIT 10", p, 10, 15).records());
        out.put("paths", store.query("""
                SELECT host, path, count(*) AS requests, count_if(status >= 400) AS errors,
                       quantile_cont(duration_ms, 0.95) AS p95
                FROM access_log_raw""" + w + " GROUP BY ALL ORDER BY requests DESC LIMIT 10", p, 10, 15).records());
        out.put("clients", store.query("""
                SELECT client_ip AS ip, count(*) AS requests,
                       count_if(outcome IN ('waf_blocked', 'rate_limited')) AS blocked, any_value(user_agent) AS userAgent
                FROM access_log_raw""" + w + " GROUP BY client_ip ORDER BY requests DESC LIMIT 10", p, 10, 15).records());
        out.put("backends", store.query("""
                SELECT backend, count(*) AS requests, count_if(status >= 500) AS errors,
                       quantile_cont(duration_ms, 0.95) AS p95
                FROM access_log_raw""" + w + " AND backend IS NOT NULL GROUP BY backend ORDER BY requests DESC LIMIT 10", p, 10, 15).records());
        out.put("statuses", store.query("SELECT status, count(*) AS requests FROM access_log_raw" + w
                + " GROUP BY status ORDER BY requests DESC LIMIT 12", p, 12, 15).records());
        out.put("outcomes", store.query("SELECT outcome, count(*) AS requests FROM access_log_raw" + w
                + " GROUP BY outcome ORDER BY requests DESC", p, 20, 15).records());
        out.put("protocols", store.query("SELECT protocol, count(*) AS requests FROM access_log_raw" + w
                + " GROUP BY protocol ORDER BY requests DESC", p, 10, 15).records());
        out.put("wafRules", store.query("SELECT waf_rule AS rule, count(*) AS requests FROM access_log_raw" + w
                + " AND waf_rule IS NOT NULL GROUP BY waf_rule ORDER BY requests DESC LIMIT 8", p, 8, 15).records());
        for (String dim : List.of("devices", "platforms", "browsers")) out.put(dim, new ArrayList<Map<String, Object>>());
        for (Map<String, Object> r : store.query(Devices.sql(w.toString()), p, 100, 15).records()) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> list = (List<Map<String, Object>>) out.get(r.remove("dim") + "s");
            list.add(r);
        }
        out.put("status", store.status());
        return out;
    }

    /** SEO / AEO report: search and AI crawlers, what they were served, and visits from search engines and AI assistants. */
    static Map<String, Object> seo(AccessLogStore store, String range, Map<String, String> q) throws Exception {
        List<Object> p = new ArrayList<>();
        String w = filters(range, Map.of("route", q.getOrDefault("route", ""), "node", q.getOrDefault("node", "")), p) + seoOnly(p);
        long now = System.currentTimeMillis(), span = RANGES.get(range)[0], from = (Long) p.get(0);
        p.set(0, from - span);   // read the previous period too, for trends
        String platform = notBlank(q.get("platform")) ? q.get("platform").trim() : null;
        Map<String, Object> out = SeoAnalytics.report((sql, params, max) -> store.query(sql, params, max, 15).records(),
                w, p, from, now, RANGES.get(range)[1], platform);
        List<SeoAnalytics.Goal> goals = new ArrayList<>();
        if (notBlank(q.get("goals"))) {
            for (String g : q.get("goals").split("[,\n]")) {
                SeoAnalytics.Goal x = g.isBlank() ? null : SeoAnalytics.Goal.parse(g);
                if (x != null && goals.size() < 10) goals.add(x);
            }
        }
        out.put("leads", SeoAnalytics.leads((sql, params, max) -> store.query(sql, params, max, 15).records(), w, p, from, platform, goals));
        List<String> own = new ArrayList<>();      // links between our own sites aren't backlinks
        for (com.scaleguard.server.http.router.SourceSystem s : com.scaleguard.server.http.router.RouteTable.getInstance().getSourceSystsems())
            if (s.getHost() != null) own.add(s.getHost().split(":")[0].trim().toLowerCase(Locale.ROOT).replaceFirst("^www\\.", ""));
        out.put("backlinks", platform != null ? List.of() : SeoAnalytics.backlinks((sql, params, max) -> store.query(sql, params, max, 15).records(), w, p, from, own));
        out.put("range", range);
        out.put("status", store.status());
        out.put("seoRoutes", seoRoutes());
        return out;
    }

    /** Sitemap coverage and page health for one site (fetches its robots.txt, sitemaps and top pages). */
    static Map<String, Object> seoAudit(AccessLogStore store, String range, Map<String, String> q) throws Exception {
        List<Object> p = new ArrayList<>();
        String w = filters(range, Map.of("route", q.getOrDefault("route", ""), "node", q.getOrDefault("node", "")), p) + seoOnly(p);
        Map<String, Object> out = SeoAudit.run((sql, params, max) -> store.query(sql, params, max, 15).records(),
                w, p, (Long) p.get(0), q.get("host"), SeoAudit.HTTP_FETCHER, SeoAudit.local(q.get("host").trim().toLowerCase(Locale.ROOT)),
                AnalyticsRoute::routedHost);
        out.put("range", range);
        return out;
    }

    /** A host one of this proxy's routes serves (its own sites may be audited before any traffic arrives). */
    /** Sources with SEO &amp; AEO switched on: {id, name, host}. SEO reports and audits read only their traffic. */
    static List<Map<String, String>> seoRoutes() {
        List<Map<String, String>> out = new ArrayList<>();
        for (com.scaleguard.server.http.router.SourceSystem s : com.scaleguard.server.http.router.RouteTable.getInstance().getSourceSystsems()) {
            if (!s.seoEnabled() || s.getId() == null) continue;
            Map<String, String> m = new LinkedHashMap<>();
            m.put("id", s.getId());
            m.put("name", s.getName() != null ? s.getName() : String.valueOf(s.getHost()));
            m.put("host", s.getHost() == null ? "" : s.getHost().split(":")[0].trim().toLowerCase(Locale.ROOT));
            out.add(m);
        }
        return out;
    }

    /** " AND route_id IN (…)" for the SEO-enabled sources (adds their ids to p); never matches when there are none. */
    static String seoOnly(List<Object> p) {
        List<Map<String, String>> r = seoRoutes();
        if (r.isEmpty()) return " AND false";
        r.forEach(m -> p.add(m.get("id")));
        return " AND route_id IN (" + String.join(", ", java.util.Collections.nCopies(r.size(), "?")) + ")";
    }

    /** Why a chosen route can't be analysed, or null. */
    static String seoOff(String route) {
        if (!notBlank(route)) return null;
        return seoRoutes().stream().anyMatch(m -> m.get("id").equals(route.trim())) ? null
                : "SEO & AEO is off for this source. Turn it on in the source's settings.";
    }

    /** True when the host belongs to a source with SEO &amp; AEO switched on (only those sites can be audited). */
    static boolean routedHost(String host) {
        for (com.scaleguard.server.http.router.SourceSystem s : com.scaleguard.server.http.router.RouteTable.getInstance().getSourceSystsems()) {
            if (!s.seoEnabled()) continue;
            String h = s.getHost();
            if (h == null) continue;
            int colon = h.indexOf(':');
            if ((colon >= 0 ? h.substring(0, colon) : h).trim().equalsIgnoreCase(host)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ logs & export

    private static final String LOG_COLUMNS = "ts_ms AS ts, trace_id, client_ip, method, host, path, query, protocol, route_id, route_name, "
            + "backend, status, grpc_status, bytes_in, bytes_out, round(duration_ms, 3) AS duration_ms, outcome, waf_rule, user_agent, referer, tls, node, "
            + "round(gateway_ms, 3) AS gateway_ms, round(connect_ms, 3) AS connect_ms, round(server_ms, 3) AS server_ms, server_gc";

    /** The matching log rows (newest first, at most limit) with the client's location from the IP table, when it has one. */
    private static String logSql(String where) {
        return "SELECT l.*, g.city, g.region, g.country, g.country_code, g.org, g.lat, g.lon FROM (SELECT " + LOG_COLUMNS
                + " FROM access_log_raw" + where + " ORDER BY ts_ms DESC LIMIT ?) l LEFT JOIN ip_geo g ON g.ip = l.client_ip ORDER BY l.ts DESC";
    }

    /** WHERE clause + params for the log filters. */
    static String filters(String range, Map<String, String> q, List<Object> p) {
        StringBuilder w = new StringBuilder(" WHERE ts_ms >= ?");
        p.add(System.currentTimeMillis() - RANGES.get(range)[0]);
        if (notBlank(q.get("before"))) { w.append(" AND ts_ms < ?"); p.add(Long.parseLong(q.get("before"))); }
        if (notBlank(q.get("route"))) { w.append(" AND route_id = ?"); p.add(q.get("route")); }
        if (notBlank(q.get("node"))) { w.append(" AND node = ?"); p.add(q.get("node")); }
        if (notBlank(q.get("ip"))) {   // an exact IP, or a city, region or country name (part of it), or a country code
            String ip = q.get("ip").trim(), like = "%" + ip.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            w.append(" AND (client_ip = ? OR client_ip IN (SELECT ip FROM ip_geo WHERE city ILIKE ? ESCAPE '\\' OR region ILIKE ? ESCAPE '\\'"
                    + " OR country ILIKE ? ESCAPE '\\' OR country_code = upper(?)))");
            p.add(ip); p.add(like); p.add(like); p.add(like); p.add(ip);
        }
        if (notBlank(q.get("trace"))) { w.append(" AND trace_id = ?"); p.add(q.get("trace").trim().toLowerCase(Locale.ROOT)); }
        if (notBlank(q.get("method"))) { w.append(" AND method = ?"); p.add(q.get("method").trim().toUpperCase(Locale.ROOT)); }
        if (notBlank(q.get("outcome"))) { w.append(" AND outcome = ?"); p.add(q.get("outcome").trim()); }
        if (notBlank(q.get("q"))) { w.append(" AND (path ILIKE ? OR host ILIKE ?)"); String like = "%" + q.get("q").trim() + "%"; p.add(like); p.add(like); }
        String status = q.get("status");
        if (notBlank(status)) {
            status = status.trim().toLowerCase(Locale.ROOT);
            if (status.matches("[1-5]xx")) {
                int c = status.charAt(0) - '0';
                w.append(" AND status >= ? AND status < ?");
                p.add(c * 100);
                p.add(c * 100 + 100);
            } else if (status.matches("\\d{3}")) {
                w.append(" AND status = ?");
                p.add(Integer.parseInt(status));
            }
        }
        return w.toString();
    }

    /**
     * Clients refused by an IP rule (outcome ip_blocked) in the range: requests refused, last attempt, routes tried, place.
     * {@code ips=a,b} also returns the place of each listed IP (the blocklist's entries), refused or not.
     */
    static Map<String, Object> blocked(AccessLogStore store, String range, Map<String, String> q) throws Exception {
        List<Object> p = new ArrayList<>();
        String w = filters(range, Map.of("node", q.getOrDefault("node", "")), p);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clients", store.query("SELECT b.*, g.city, g.region, g.country, g.country_code, g.org FROM (SELECT client_ip AS ip, count(*) AS refused,"
                + " max(ts_ms) AS last_ms, list(DISTINCT coalesce(route_name, host)) AS routes FROM access_log_raw" + w
                + " AND outcome = 'ip_blocked' AND client_ip IS NOT NULL GROUP BY client_ip ORDER BY refused DESC LIMIT 1000) b"
                + " LEFT JOIN ip_geo g ON g.ip = b.ip ORDER BY b.refused DESC", p, 1000, 15).records());
        List<Object> ips = new ArrayList<>();
        for (String ip : q.getOrDefault("ips", "").split(",")) if (!ip.isBlank() && ips.size() < 1000) ips.add(ip.trim());
        List<Map<String, Object>> places = ips.isEmpty() ? List.of() : store.query("SELECT ip, city, region, country, country_code, org FROM ip_geo WHERE ip IN ("
                + String.join(", ", java.util.Collections.nCopies(ips.size(), "?")) + ")", ips, 1000, 15).records();
        out.put("places", places);
        // A block added from the console may be for an IP never seen in traffic: look it up now so its place shows next time.
        java.util.Set<Object> found = new java.util.HashSet<>();
        for (Map<String, Object> g : places) found.add(g.get("ip"));
        for (Object ip : ips) if (!found.contains(ip)) GeoIp.lookupSoon((String) ip);
        out.put("range", range);
        return out;
    }

    /** Requests per located place (one row per lat/lon), for the map. */
    static Map<String, Object> geo(AccessLogStore store, String range, Map<String, String> q) throws Exception {
        List<Object> p = new ArrayList<>();
        String w = filters(range, q, p);   // access_log_raw and ip_geo share no column names
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("places", store.query("""
                SELECT g.lat, g.lon, any_value(g.city) AS city, any_value(g.region) AS region, any_value(g.country) AS country,
                       any_value(g.country_code) AS countryCode, count(*) AS requests, count(DISTINCT r.client_ip) AS ips,
                       count_if(r.status >= 400 AND r.status < 500) AS errors4xx, count_if(r.status >= 500) AS errors5xx,
                       count_if(r.outcome IN ('waf_blocked', 'rate_limited', 'ip_blocked')) AS blocked, max(r.ts_ms) AS lastSeen,
                       approx_top_k(r.host, 5) AS hosts, approx_top_k(r.method || ' ' || r.path, 5) AS apis,
                       approx_top_k(r.client_ip, 5) AS topIps, approx_top_k(g.org, 3) AS orgs,
                       list_slice(list(DISTINCT r.client_ip), 1, 200) AS allIps
                FROM access_log_raw r JOIN ip_geo g ON g.ip = r.client_ip""" + w + """
                 AND g.lat IS NOT NULL GROUP BY g.lat, g.lon ORDER BY requests DESC LIMIT 5000""", p, 5000, 20).records());
        Map<String, Object> t = store.query("SELECT count(*) AS requests, count(g.lat) AS located, count(DISTINCT r.client_ip) AS ips,"
                + " count(DISTINCT g.country_code) AS countries FROM access_log_raw r LEFT JOIN ip_geo g ON g.ip = r.client_ip" + w, p, 1, 20).records().get(0);
        out.put("totals", t);
        out.put("geoip", GeoIp.view());
        return out;
    }

    static Map<String, Object> logs(AccessLogStore store, String range, Map<String, String> q, int limit) throws Exception {
        List<Object> p = new ArrayList<>();
        String w = filters(range, q, p);
        p.add(limit);
        AccessLogStore.Table t = store.query(logSql(w), p, limit, 15);
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> rows = t.records();
        out.put("rows", rows);
        out.put("ms", t.millis());
        out.put("next", rows.size() == limit ? rows.get(rows.size() - 1).get("ts") : null);
        return out;
    }

    static RequestRoutingResponse export(AccessLogStore store, String range, Map<String, String> q) throws Exception {
        List<Object> p = new ArrayList<>();
        String w = filters(range, q, p);
        p.add(100_000);
        AccessLogStore.Table t = store.query(logSql(w), p, 100_000, 60);
        boolean csv = !"ndjson".equalsIgnoreCase(q.get("format"));
        StringBuilder sb = new StringBuilder(t.rows().size() * 200);
        if (csv) {
            sb.append(String.join(",", t.columns())).append('\n');
            for (List<Object> r : t.rows()) {
                for (int i = 0; i < r.size(); i++) {
                    if (i > 0) sb.append(',');
                    Object v = r.get(i);
                    if (v != null) {
                        String s = String.valueOf(v);
                        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0) sb.append('"').append(s.replace("\"", "\"\"")).append('"');
                        else sb.append(s);
                    }
                }
                sb.append('\n');
            }
        } else {
            for (Map<String, Object> r : t.records()) sb.append(JSON.toString(r)).append('\n');
        }
        return new RequestRoutingResponse(200, sb.toString(), csv ? "text/csv; charset=UTF-8" : "application/x-ndjson");
    }

    // ------------------------------------------------------------------ helpers

    static Map<String, Object> settingsView(AccessLogStore store) {
        Map<String, Object> m = new LinkedHashMap<>();
        AccessLogStore.Settings s = store.getSettings();
        m.put("enabled", s.enabled());
        m.put("retentionDays", s.retentionDays());
        m.put("status", store.status());
        m.put("node", store.node());
        m.put("replication", AnalyticsReplicator.status());
        return m;
    }

    private static final Set<String> NOISE = Set.of("java.sql.SQLException: ", "Binder Error: ", "Parser Error: ", "Catalog Error: ");

    static String cleanSqlError(String msg) {
        if (msg == null) return "Query failed.";
        String m = msg;
        for (String n : NOISE) m = m.replace(n, "");
        return m.length() > 600 ? m.substring(0, 600) + "…" : m;
    }

    private static RequestRoutingResponse ok(Object o) {
        return RequestRoutingResponse.succes(JSON.toString(o));
    }

    private static RequestRoutingResponse error(String message) {
        return RequestRoutingResponse.response(400, JSON.toString(Map.of("message", message)));
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static int intParam(Map<String, String> q, String k, int def) {
        try { return Integer.parseInt(q.get(k)); } catch (Exception e) { return def; }
    }

    static Map<String, String> params(String query) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String kv : query.split("&")) {
            if (kv.isEmpty()) continue;
            int i = kv.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
            m.put(k, v);
        }
        return m;
    }
}
