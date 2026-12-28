package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.alerts.AlertTracker.Problem;
import com.scaleguard.server.alerts.AlertSettings;
import com.scaleguard.server.alerts.AlertWatcher;
import com.scaleguard.server.analytics.AccessLogStore;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.LoadReport;
import com.scaleguard.server.http.router.RateLimitManager;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.server.http.utils.CidrSet;
import com.scaleguard.server.security.AdminAudit;
import com.scaleguard.server.security.waf.WafEngine;
import com.scaleguard.server.security.waf.WafPolicy;
import com.scaleguard.utils.JSON;
import io.netty.handler.ssl.CertificateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Finds attacks, unusual load and likely failures with fixed rules, without any AI. Used by one thread ({@link Insights}), but for {@link #lastHour}.
 * Text a visitor controls (paths, user agents) never becomes part of a finding, because findings are shown to an AI.
 */
final class InsightFinder {

    /**
     * {@code severity}: 1 = act now, 2 = look at it soon, 3 = good to know. {@code client}: the visitor's address, written as
     * {@link #CLIENT} in the texts. {@code tool} and {@code args}: the assistant tool that prepares the suggested change, or null;
     * {@code args.each} holds the arguments of several calls.
     */
    record Finding(String key, String kind, int severity, String title, String detail, String client, String tool, ObjectNode args, String action) {

        ObjectNode json() {
            ObjectNode n = JSON.object().put("key", key).put("kind", kind).put("severity", severity).put("client", client)
                    .put("title", shown(title)).put("detail", shown(detail)).put("aiTitle", title).put("aiDetail", detail);
            if (tool != null) n.put("tool", tool).put("action", action).set("args", args);
            return n;
        }

        private String shown(String s) {
            return client == null ? s : s.replace(CLIENT, client);
        }
    }

    static final String CLIENT = "{client}";
    static final int WINDOW_MIN = 10;
    private static final long WINDOW_MS = WINDOW_MIN * 60_000L, HOUR_MS = 3_600_000L, DAY_MS = 86_400_000L, SETUP_MS = Math.min(300, 5 * Long.getLong("scaleguard.insights.seconds", 60)) * 1000L;
    private static final int SAMPLES = 60, MIN_SAMPLES = 15, TIMEOUT_S = 15;
    private static final Logger LOG = LoggerFactory.getLogger(InsightFinder.class);
    private static final String REFUSED = "('waf_blocked', 'rate_limited', 'ip_blocked')";
    /** Addresses that stand for many people or for our own network. */
    private static final CidrSet PRIVATE = CidrSet.parse("10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10,127.0.0.0/8,169.254.0.0/16,::1/128,fc00::/7,fe80::/10");

    private final Map<String, ArrayDeque<double[]>> memory = new HashMap<>(), cpu = new HashMap<>();   // server id → {minute, share}
    private Map<String, Long> usual = Map.of();     // route id → most requests in 10 minutes at this hour on earlier days
    private long usualHour = -1;
    private List<Finding> setup = List.of();
    private volatile long setupAt;

    /** The configuration was changed on the page: look at the setup again in the next round. */
    void configurationChanged() {
        setupAt = 0;
    }

    private interface Check {
        void run(List<Finding> out, long now) throws Exception;
    }

    List<Finding> find(long now) {
        List<Finding> out = new ArrayList<>();
        List<Check> checks = new ArrayList<>(List.of(this::servers, this::load, InsightFinder::certificates, InsightFinder::adminSignIns, InsightFinder::cluster, this::setup));
        if (AccessLogStore.getInstance().isRecording()) checks.addAll(List.of(InsightFinder::clients, InsightFinder::floods, this::spikes, InsightFinder::trends, InsightFinder::objectives));
        for (Check c : checks) {
            try {
                c.run(out, now);
            } catch (Exception e) {      // one failing check must not hide what the others found
                LOG.warn("A check for insights failed: {}", e.toString());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ visitors

    private static void clients(List<Finding> out, long now) throws Exception {
        Set<String> skip = listed();
        for (Map<String, Object> r : rows("SELECT client_ip, count(*) AS n, count(*) FILTER (WHERE waf_rule IS NOT NULL) AS attacks,"
                + " count(*) FILTER (WHERE status = 404) AS missing, count(DISTINCT path) FILTER (WHERE status = 404) AS paths,"
                + " count(*) FILTER (WHERE method = 'POST' AND status IN (401, 403) AND coalesce(outcome, '') NOT IN " + REFUSED
                + "  AND regexp_matches(lower(path), 'log-?in|sign-?in|logon|auth|token|session|password')) AS guesses,"
                + " coalesce(bool_or(regexp_matches(lower(user_agent), 'googlebot|bingbot|duckduckbot|applebot|yandex|baiduspider')), false) AS crawler"
                + " FROM access_log_raw WHERE ts_ms >= ? AND client_ip IS NOT NULL AND coalesce(outcome, '') <> 'ip_blocked' GROUP BY client_ip"
                + " HAVING attacks >= 20 OR guesses >= 30 OR (paths >= 30 AND missing * 2 >= n) ORDER BY attacks + guesses + paths DESC LIMIT 10", now - WINDOW_MS)) {
            String ip = String.valueOf(r.get("client_ip"));
            if (inAny(skip, ip)) continue;
            long attacks = num(r, "attacks"), guesses = num(r, "guesses"), paths = num(r, "paths");
            String title, detail;
            int severity = 1;
            if (guesses >= 30) {
                title = CLIENT + " may be guessing passwords";
                detail = guesses + " refused sign-in attempts in " + WINDOW_MIN + " minutes.";
            } else if (attacks >= 20) {
                title = CLIENT + " is sending attacks";
                detail = "The firewall recognised " + attacks + " of its " + num(r, "n") + " requests in " + WINDOW_MIN + " minutes as attacks.";
            } else {
                title = CLIENT + " is searching for weak pages";
                detail = "It asked for " + paths + " different pages that don't exist in " + WINDOW_MIN + " minutes.";
                severity = 2;
            }
            boolean crawler = Boolean.TRUE.equals(r.get("crawler"));
            if (crawler) detail += " It says it is a search engine, which can be false. Check the address before you block it.";
            out.add(visitor("client:" + ip, crawler ? 3 : severity, title, detail, ip, crawler));
        }
    }

    private static Finding visitor(String key, int severity, String title, String detail, String ip, boolean keep) {
        if (keep || !blockable(ip)) return new Finding(key, "attack", severity, title,
                keep ? detail : detail + " This address belongs to a private network or a trusted proxy, so blocking it isn't suggested.", ip, null, null, null);
        ObjectNode args = JSON.object().put("hours", 1).put("note", "Suggested by Insights");
        args.putArray("ips").add(ip);
        return new Finding(key, "attack", severity, title, detail, ip, "block_ips", args, "Block for 1 hour");
    }

    /** One visitor who sends far more than everyone else on a route. */
    private static void floods(List<Finding> out, long now) throws Exception {
        Set<String> skip = listed();
        for (Map<String, Object> r : rows("SELECT * FROM (SELECT route_id, name, client_ip, n, sum(n) OVER w AS total, count(*) OVER w AS clients,"
                + " lead(n) OVER (PARTITION BY route_id ORDER BY n DESC) AS next, row_number() OVER (PARTITION BY route_id ORDER BY n DESC) AS place"
                + " FROM (SELECT route_id, any_value(route_name) AS name, client_ip, count(*) AS n FROM access_log_raw WHERE ts_ms >= ? AND route_id IS NOT NULL"
                + "  AND client_ip IS NOT NULL AND coalesce(outcome, '') NOT IN ('waf_blocked', 'ip_blocked') GROUP BY route_id, client_ip) WINDOW w AS (PARTITION BY route_id))"
                + " WHERE place = 1 AND n >= 3000 AND clients >= 6 AND n * 100 >= total * 40 AND n >= next * 10", now - WINDOW_MS)) {
            String ip = String.valueOf(r.get("client_ip")), route = String.valueOf(r.get("route_id"));
            if (inAny(skip, ip)) continue;
            long n = num(r, "n"), next = num(r, "next");
            int limit = (int) Math.max(120, next * 5 / WINDOW_MIN);     // room for five times the busiest other visitor
            boolean can = !PRIVATE.contains(ip) && !trusted(ip) && source(route) != null && !limited(route, limit);
            out.add(new Finding("flood:" + route + ":" + ip, "traffic", 1, CLIENT + " is taking most of the capacity of " + name(r),
                    n + " requests in " + WINDOW_MIN + " minutes, " + n * 100 / num(r, "total") + "% of all. The next busiest visitor sent " + next + ".", ip,
                    can ? "update_route_protection" : null, can ? JSON.object().put("route", route).put("rate_limit_per_minute", limit) : null,
                    can ? "Limit each visitor to " + limit + " a minute" : null));
        }
    }

    private static boolean limited(String route, int limit) {
        Integer own = source(route).getRateLimit();
        if (own != null && own >= 0) return own > 0 && own <= limit;
        RateLimitManager.Settings all = RateLimitManager.getInstance().getSettings();
        return all.enabled() && all.perMinute() <= limit;
    }

    /** Far more requests than on earlier days at the same hour. Needs three days of history. */
    private void spikes(List<Finding> out, long now) throws Exception {
        long hour = now / HOUR_MS;
        if (hour != usualHour) {
            Map<String, long[]> days = new HashMap<>();     // route → {days with traffic, most in this hour}
            for (Map<String, Object> r : rows("SELECT route_id, ts_ms // " + DAY_MS + " AS day, count(*) FILTER (WHERE (ts_ms // " + HOUR_MS + ") % 24 = " + hour % 24 + ") AS n"
                    + " FROM access_log_raw WHERE ts_ms >= ? AND ts_ms < " + now / DAY_MS * DAY_MS + " AND route_id IS NOT NULL GROUP BY 1, 2", (now / DAY_MS - 7) * DAY_MS)) {
                long[] d = days.computeIfAbsent(String.valueOf(r.get("route_id")), k -> new long[2]);
                d[0]++;
                d[1] = Math.max(d[1], num(r, "n"));
            }
            usual = days.entrySet().stream().filter(e -> e.getValue()[0] >= 3).collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue()[1] * WINDOW_MIN / 60));
            usualHour = hour;
        }
        if (usual.isEmpty()) return;
        for (Map<String, Object> r : rows("SELECT route_id, any_value(route_name) AS name, count(*) AS n, count(DISTINCT client_ip) AS clients FROM access_log_raw"
                + " WHERE ts_ms >= ? AND route_id IS NOT NULL GROUP BY route_id HAVING n >= 1000", now - WINDOW_MS)) {
            Long before = usual.get(String.valueOf(r.get("route_id")));
            long n = num(r, "n");
            if (before == null || n < 3 * before) continue;
            out.add(new Finding("spike:" + r.get("route_id"), "traffic", 2, "Far more traffic than usual on " + name(r),
                    n + " requests from " + num(r, "clients") + " visitors in " + WINDOW_MIN + " minutes. On earlier days at this hour it was at most " + before + ".", null, null, null, null));
        }
    }

    // ------------------------------------------------------------------ routes getting worse

    private static void trends(List<Finding> out, long now) throws Exception {
        Map<String, Map<Integer, Map<String, Object>>> routes = new HashMap<>();
        for (Map<String, Object> r : rows("SELECT route_id, (" + now + " - ts_ms) // " + WINDOW_MS + " AS b, any_value(route_name) AS name, count(*) AS n,"
                + " count(*) FILTER (WHERE " + AlertWatcher.FAILED + ") AS failed, quantile_cont(duration_ms, 0.95) FILTER (WHERE status BETWEEN 200 AND 499) AS p95"
                + " FROM access_log_raw WHERE ts_ms > ? AND ts_ms <= " + now + " AND route_id IS NOT NULL AND " + AlertWatcher.SERVED + " GROUP BY 1, 2", now - 6 * WINDOW_MS)) {
            routes.computeIfAbsent(String.valueOf(r.get("route_id")), k -> new HashMap<>()).put((int) num(r, "b"), r);
        }
        for (var e : routes.entrySet()) {
            Map<String, Object> last = e.getValue().get(0);
            if (last == null || num(last, "n") < 50) continue;
            long n = num(last, "n"), failed = num(last, "failed"), before = 0, failedBefore = 0;
            double[] p95 = new double[6];
            for (int b = 0; b < 6; b++) {
                Map<String, Object> r = e.getValue().get(b);
                p95[b] = r == null || num(r, "n") < 50 || r.get("p95") == null ? Double.NaN : ((Number) r.get("p95")).doubleValue();
                if (b > 0 && r != null) {
                    before += num(r, "n");
                    failedBefore += num(r, "failed");
                }
            }
            if (failing(n, failed, before, failedBefore)) {
                Finding weak = weakServer(e.getKey(), now, name(last), failed, n);
                out.add(weak != null ? weak : new Finding("errors:" + e.getKey(), "risk", failed * 4 >= n ? 1 : 2, "More requests are failing on " + name(last),
                        failed + " of " + n + " requests failed in " + WINDOW_MIN + " minutes (" + failed * 100 / n + "%)"
                                + (before >= 50 ? ", up from " + failedBefore * 100 / before + "% in the 50 minutes before." : "."), null, null, null, null));
            }
            double usually = slower(p95);
            if (usually >= 0) out.add(new Finding("slow:" + e.getKey(), "risk", 2, name(last) + " is getting slower",
                    "The slowest 5% of answers now take over " + ms(p95[0]) + ", up from " + ms(usually) + " earlier this hour. A server may be running out of capacity.", null, null, null, null));
        }
    }

    static boolean failing(long n, long failed, long before, long failedBefore) {
        if (n < 50 || failed < 10 || failed * 20 < n) return false;
        if (before < 50) return failed * 10 >= n;            // nothing to compare with
        return (double) failed / n >= 3.0 * failedBefore / before;
    }

    /** What the slowest answers took before they began to climb, or -1 when they didn't. Newest first; NaN = too few requests. */
    static double slower(double[] p95) {
        double[] old = Arrays.stream(p95, 3, 6).filter(v -> !Double.isNaN(v)).sorted().toArray();
        if (old.length == 0) return -1;
        double base = old[old.length / 2];
        return p95[0] >= 2 * base && p95[0] - base >= 200 && p95[1] >= 1.3 * base ? base : -1;     // NaN compares as false
    }

    private static String ms(double v) {
        return v >= 1000 ? String.format(java.util.Locale.ROOT, "%.1f s", v / 1000) : Math.round(v) + " ms";
    }

    /** The one server behind most of a route's failures, when the others are fine. */
    private static Finding weakServer(String route, long now, String name, long failed, long n) throws Exception {
        List<Map<String, Object>> all = rows("SELECT backend, count(*) AS n, count(*) FILTER (WHERE " + AlertWatcher.FAILED + ") AS failed FROM access_log_raw WHERE ts_ms >= ? AND route_id = '"
                + route.replace("'", "''") + "' AND backend IS NOT NULL AND " + AlertWatcher.SERVED + " GROUP BY backend ORDER BY failed DESC", now - WINDOW_MS);
        if (all.size() < 2) return null;
        long total = all.stream().mapToLong(r -> num(r, "n")).sum(), f = num(all.get(0), "failed"), here = num(all.get(0), "n");
        if (f * 10 < failed * 7 || total == here || (double) f / here < 3.0 * (failed - f) / (total - here)) return null;
        String address = String.valueOf(all.get(0).get("backend"));
        HostGroup h = server(route, address);
        if (h == null || !h.isActive() || AlertWatcher.bad(h) || othersFine(h) == 0) return null;
        return new Finding("weak:" + h.getId(), "server", f * 4 >= here ? 1 : 2, "Server " + address + " is failing requests on " + name,
                f + " of its " + here + " requests failed in " + WINDOW_MIN + " minutes, while the other servers are fine.", null,
                "update_server", JSON.object().put("server_id", h.getId()).put("enabled", false), "Take it out of rotation");
    }

    // ------------------------------------------------------------------ servers

    private void servers(List<Finding> out, long now) throws Exception {
        Set<String> down = new HashSet<>();
        for (Problem p : AlertWatcher.servers()) {
            down.add(p.key().substring("server:".length()));
            boolean noneLeft = p.detail().startsWith("No working");
            out.add(new Finding(p.key(), "server", noneLeft ? 1 : 2, p.title(), p.detail() + (noneLeft ? "" : " It gets no traffic until it answers again."), null, null, null, null));
        }
        if (!AccessLogStore.getInstance().isRecording()) return;
        Map<String, Long> drops = new HashMap<>();
        for (Map<String, Object> r : rows("SELECT server, group_id, count(*) AS n FROM (SELECT server, group_id, kind, ok, lag(ok) OVER (PARTITION BY server, group_id, kind ORDER BY ts_ms) AS was"
                + " FROM health_events WHERE ts_ms >= ?) WHERE NOT ok AND (kind = 'ejected' OR was) GROUP BY server, group_id HAVING n >= 3", now - HOUR_MS)) {
            drops.put(r.get("group_id") + "|" + r.get("server"), num(r, "n"));
        }
        for (HostGroup h : List.copyOf(RouteTable.getInstance().getHostGroups())) {
            Long n = drops.get(h.getGroupId() + "|" + h.getHost() + ":" + h.getPort());
            if (n == null || !h.isActive() || down.contains(h.getId())) continue;
            boolean spare = othersFine(h) > 0;
            out.add(new Finding("flapping:" + h.getId(), "server", 2, "Server " + h.getHost() + ":" + h.getPort() + " keeps failing and coming back",
                    "It stopped working " + n + " times in the last hour. Check its network, memory and restarts.", null,
                    spare ? "update_server" : null, spare ? JSON.object().put("server_id", h.getId()).put("enabled", false) : null, spare ? "Take it out of rotation" : null));
        }
    }

    /** Memory and CPU, from the load reports of the ScaleGuard agent or the application. */
    private synchronized void load(List<Finding> out, long now) {
        Set<String> known = new HashSet<>();
        double minute = now / 60_000.0;
        for (HostGroup h : List.copyOf(RouteTable.getInstance().getHostGroups())) {
            if (h.getId() == null) continue;
            known.add(h.getId());
            LoadReport r = h.getLoadReport();
            if (r == null || !h.isActive()) continue;
            String name = "Server " + h.getHost() + ":" + h.getPort();
            if (r.memory() >= 0) {
                ArrayDeque<double[]> m = sample(memory, h.getId(), minute, r.memory());
                double left = minutesToFull(List.copyOf(m));
                if (average(m, 3) >= 0.95) out.add(new Finding("memory:" + h.getId(), "risk", 1, name + " is almost out of memory",
                        "It uses " + percent(r.memory()) + " of its memory. It may slow down or stop soon.", null, null, null, null));
                else if (left >= 0 && left <= 120) out.add(new Finding("memory:" + h.getId(), "risk", 2, name + " may run out of memory",
                        "Its memory has been growing steadily and is at " + percent(r.memory()) + ". At this pace it is full in about " + Math.max(5, Math.round(left / 5) * 5) + " minutes.", null, null, null, null));
            }
            if (r.cpu() >= 0 && average(sample(cpu, h.getId(), minute, r.cpu()), 5) >= 0.9) out.add(new Finding("cpu:" + h.getId(), "risk", 2, name + " is working at its limit",
                    "Its processor has been at " + percent(r.cpu()) + " or close to it for 5 minutes. More traffic will make it slow. Add a server or find what is using it.", null, null, null, null));
        }
        memory.keySet().retainAll(known);
        cpu.keySet().retainAll(known);
    }

    /** A server's average processor or memory use in the last hour, or -1 when it doesn't report. */
    synchronized double lastHour(String server, boolean processor) {
        ArrayDeque<double[]> d = (processor ? cpu : memory).get(server);
        return d == null ? -1 : average(d, d.size());
    }

    private static ArrayDeque<double[]> sample(Map<String, ArrayDeque<double[]>> all, String id, double minute, double value) {
        ArrayDeque<double[]> d = all.computeIfAbsent(id, k -> new ArrayDeque<>());
        d.addLast(new double[]{minute, value});
        while (d.size() > SAMPLES || d.getFirst()[0] < minute - SAMPLES) d.removeFirst();
        return d;
    }

    /** Average of the last {@code n} samples, or -1 when there are fewer. */
    private static double average(ArrayDeque<double[]> d, int n) {
        return d.size() < n ? -1 : d.stream().skip(d.size() - n).mapToDouble(v -> v[1]).average().orElse(-1);
    }

    private static String percent(double share) {
        return Math.round(share * 100) + "%";
    }

    /** Minutes until a steadily growing share reaches 1, by linear regression; -1 when it isn't clearly growing. */
    static double minutesToFull(List<double[]> samples) {
        int n = samples.size();
        if (n < MIN_SAMPLES) return -1;
        double x = 0, y = 0, xx = 0, xy = 0, yy = 0;
        for (double[] s : samples) {
            x += s[0] / n;
            y += s[1] / n;
        }
        for (double[] s : samples) {
            xx += (s[0] - x) * (s[0] - x);
            xy += (s[0] - x) * (s[1] - y);
            yy += (s[1] - y) * (s[1] - y);
        }
        if (xx == 0 || yy == 0 || xy <= 0) return -1;
        double slope = xy / xx, fit = xy * xy / (xx * yy), end = samples.get(n - 1)[0], grown = slope * (end - samples.get(0)[0]);
        if (fit < 0.8 || grown < 0.05) return -1;
        return Math.max(0, (1 - (y + slope * (end - x))) / slope);
    }

    // ------------------------------------------------------------------ certificates and admin sign-ins

    private static void certificates(List<Finding> out, long now) {
        for (Problem p : AlertWatcher.certificates(14, now))
            out.add(new Finding(p.key(), "risk", p.title().endsWith("expired") ? 1 : 2, p.title(), p.detail(), null, null, null, null));
    }

    private static void adminSignIns(List<Finding> out, long now) throws Exception {
        long n = AdminAudit.failuresSince(now - WINDOW_MS);
        if (n >= 5) out.add(new Finding("signin:admin", "attack", 2, "Failed sign-ins to the admin console",
                n + " failed attempts in " + WINDOW_MIN + " minutes. See Admin sign-ins for the addresses.", null, null, null, null));
    }

    private static void cluster(List<Finding> out, long now) throws Exception {
        for (Problem p : AlertWatcher.nodes()) out.add(new Finding(p.key(), "server", 1, p.title(), p.detail(), null, null, null, null));
        for (Problem p : AlertWatcher.undone(now)) out.add(new Finding(p.key(), "risk", 2, p.title(), p.detail(), null, null, null, null));
    }

    private static void objectives(List<Finding> out, long now) throws Exception {
        for (Problem p : AlertWatcher.objectives(now)) out.add(new Finding(p.key(), "risk", 1, p.title(), p.detail(), null, null, null, null));
    }

    // ------------------------------------------------------------------ setup

    /** What could be set up better. Changes rarely, so it is worked out every five minutes or when the last answer was applied. */
    private void setup(List<Finding> out, long now) throws Exception {
        if (now - setupAt >= SETUP_MS) {
            List<Finding> fresh = new ArrayList<>();
            gaps(fresh, now);
            setup = fresh;
            setupAt = now;
        }
        out.addAll(setup);
    }

    private static void gaps(List<Finding> out, long now) throws Exception {
        List<SourceSystem> open = new ArrayList<>(), plain = new ArrayList<>();
        List<String> single = new ArrayList<>(), unchecked = new ArrayList<>();
        for (SourceSystem s : RouteTable.getInstance().getSourceSystsems()) {
            if (s.getId() == null || s.getHost() == null || s.getTarget() == null) continue;
            WafPolicy waf = WafEngine.getInstance().policy(s.getId());
            if (!waf.enabled) open.add(s);
            if ("https".equalsIgnoreCase(s.getScheme()) && !s.isAutoProcure() && CertificateStore.get(s.getHost().toLowerCase(java.util.Locale.ROOT)) == null) plain.add(s);
            TargetSystem t = AssistantTools.targetOf(s);
            List<HostGroup> servers = t == null || t.getHostGroupId() == null ? List.of() : AssistantTools.serversOf(t).stream().filter(HostGroup::isActive).toList();
            if (servers.size() == 1) single.add(label(s));
            if (servers.stream().anyMatch(h -> h.getHealth() == null || h.getHealth().isBlank())) unchecked.add(label(s));
        }
        if (!plain.isEmpty()) out.add(gap("certificate", 2, "No certificate for " + names(plain.stream().map(InsightFinder::label).toList()), "Visitors see a security warning. A free certificate can be requested; the DNS name must point to this server.",
                "enable_https", each(plain, a -> a), "Request a certificate"));
        if (!open.isEmpty()) out.add(gap("firewall", 3, "No firewall on " + names(open.stream().map(InsightFinder::label).toList()), "Start in detect mode: it only records attacks, so you can check for false alarms before you let it block.",
                "update_route_protection", each(open, a -> a.put("firewall", "detect")), "Turn on in detect mode"));
        if (!single.isEmpty()) out.add(gap("spare", 3, "Only one server behind " + names(single), "When it fails, visitors get errors. A second server keeps the site up.", null, null, null));
        if (!unchecked.isEmpty()) out.add(gap("health", 3, "No health check on servers of " + names(unchecked), "With a health check path, ScaleGuard notices a broken server before visitors do.", null, null, null));
        RateLimitManager.Settings limit = RateLimitManager.getInstance().getSettings();
        if (!limit.enabled()) out.add(gap("ratelimit", 3, "The global rate limit is off", "One visitor can send as many requests as they like to routes without a limit of their own.",
                "update_global_rate_limit", JSON.object().put("enabled", true), "Turn on at " + limit.perMinute() + " a minute"));
        if (!AlertSettings.hasChannel()) out.add(gap("alerts", 3, "Nobody is told when something breaks", "Add an email address, Slack or Discord on the Alerts page.", null, null, null));
        if (!AccessLogStore.getInstance().isRecording()) {
            out.add(gap("analytics", 2, "Request analytics is off", "Attacks, heavy traffic and failing or slow routes can't be found without it.", null, null, null));
            return;
        }
        for (Map<String, Object> r : rows("SELECT count(DISTINCT host || path) AS pages FROM access_log_raw WHERE ts_ms >= ? AND (status = 404 OR status >= 500)"
                + " AND regexp_matches(lower(user_agent), 'googlebot|bingbot')", now - DAY_MS)) {
            if (num(r, "pages") >= 10) out.add(gap("crawl", 3, "Search engines run into broken pages", num(r, "pages") + " addresses failed for Google or Bing in the last day. SEO & AEO lists them.", null, null, null));
        }
    }

    private static Finding gap(String key, int severity, String title, String detail, String tool, ObjectNode args, String action) {
        return new Finding("setup:" + key, "setup", severity, title, detail, null, tool, args, action);
    }

    private static ObjectNode each(List<SourceSystem> routes, java.util.function.UnaryOperator<ObjectNode> more) {
        ObjectNode out = JSON.object();
        for (SourceSystem s : routes) out.withArrayProperty("each").add(more.apply(JSON.object().put("route", s.getId())));
        return out;
    }

    static String label(SourceSystem s) {
        return s.getName() != null && !s.getName().isBlank() ? s.getName() : s.getHost();
    }

    static String names(List<String> all) {
        List<String> n = all.stream().distinct().toList();
        return n.size() <= 3 ? String.join(", ", n) : String.join(", ", n.subList(0, 3)) + " and " + (n.size() - 3) + " more";
    }

    // ------------------------------------------------------------------ helpers

    private static List<Map<String, Object>> rows(String sql, long since) throws Exception {
        return AccessLogStore.getInstance().query(sql, List.of(since), 10_000, TIMEOUT_S).records();
    }

    static long num(Map<String, Object> r, String field) {
        return r.get(field) instanceof Number n ? n.longValue() : 0;
    }

    static String name(Map<String, Object> r) {
        return String.valueOf(r.get("name") == null ? r.get("route_id") : r.get("name"));
    }

    static boolean blockable(String ip) {
        return AccessLists.normalise(ip) != null && !PRIVATE.contains(ip) && !trusted(ip);
    }

    private static boolean trusted(String ip) {
        return CidrSet.parse(RateLimitManager.getInstance().getSettings().trustedProxies()).contains(ip);
    }

    /** What is blocked or exempt already: nothing to suggest there. */
    static Set<String> listed() {
        Set<String> out = new HashSet<>();
        JsonNode v = JSON.toJson(AccessLists.get().view());
        for (String list : List.of(AccessLists.BLOCKED, AccessLists.EXEMPT)) for (JsonNode e : v.path(list)) out.add(e.path("value").asText());
        return out;
    }

    static boolean inAny(Set<String> ranges, String ip) {
        return !ranges.isEmpty() && CidrSet.parse(String.join(",", ranges)).contains(ip);
    }

    private static SourceSystem source(String id) {
        return RouteTable.getInstance().getSourceSystsems().stream().filter(s -> id.equals(s.getId())).findFirst().orElse(null);
    }

    private static HostGroup server(String route, String address) {
        SourceSystem s = source(route);
        if (s == null) return null;
        TargetSystem t = AssistantTools.targetOf(s);
        return t == null ? null : AssistantTools.serversOf(t).stream().filter(h -> address.equals(h.getHost() + ":" + h.getPort())).findFirst().orElse(null);
    }

    private static long othersFine(HostGroup h) {
        return RouteTable.getInstance().getHostGroups().stream().filter(o -> o != h && h.getGroupId().equals(o.getGroupId()) && o.isActive() && !AlertWatcher.bad(o)).count();
    }
}
