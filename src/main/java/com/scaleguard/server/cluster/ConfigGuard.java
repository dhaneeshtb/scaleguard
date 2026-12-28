package com.scaleguard.server.cluster;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.analytics.AccessLogStore;
import com.scaleguard.server.concurrent.VirtualThreads;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Takes back a change to a route, its target or its servers when requests on that route get clearly worse right after it.
 * Off until an admin turns it on. Runs on the cluster's master, reads the changes from the {@link Ledger} and the requests
 * from the request log. It judges the last change of a route, with changes less than a minute apart counting as one,
 * against the ten minutes before it; a route with little traffic is never judged.
 */
public final class ConfigGuard {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigGuard.class);
    static final String PREFIX = "guard.";
    private static final String SETTINGS = "guard.settings", STATE = "guard.state";
    private static final long ROUND_MS = 10_000, WINDOW_MS = 600_000, TOGETHER_US = 60_000_000L;
    static final int MIN_REQUESTS = 50, MIN_FAILED = 5, KEEP = 20;

    private ConfigGuard() {}

    public static void start() {
        VirtualThreads.submit("config-guard", () -> {
            while (true) {
                try {
                    Thread.sleep(ROUND_MS);
                    if (ClusterManager.isLeader() && available() == null && enabled()) round(System.currentTimeMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    LOG.warn("Watching configuration changes failed: {}", e.toString());
                }
            }
        });
    }

    // ------------------------------------------------------------------ settings

    private static ObjectNode read(String id) throws Exception {
        List<SystemProperty> rows = SystemPropertyDB.getInstance().readItems("id", List.of(id));
        return rows.isEmpty() ? JSON.object() : (ObjectNode) JSON.parse(rows.get(0).getValue());
    }

    private static void write(String id, JsonNode value) throws Exception {
        SystemProperty p = new SystemProperty();
        p.setId(id);
        p.setName(id);
        p.setGroupname("guard");
        p.setValue(value.toString());
        p.setMts(System.currentTimeMillis());
        p.setUts(p.getMts());
        SystemPropertyDB.getInstance().save(List.of(p));
    }

    /** Why it can't work here, in words for the admin, or null when it can. */
    static String available() {
        if (!LedgerTables.active()) return "It needs the configuration history, which isn't kept with a shared PostgreSQL database.";
        return AccessLogStore.getInstance().isRecording() ? null : "It needs request analytics, which are off.";
    }

    static boolean enabled() throws Exception {
        return read(SETTINGS).path("enabled").asBoolean();
    }

    static ObjectNode view() throws Exception {
        ObjectNode o = JSON.object().put("enabled", enabled()).put("unavailable", available());
        o.set("undone", recent());
        return o;
    }

    static void enable(boolean on) throws Exception {
        // only what changes from now on is watched
        if (on && !enabled()) write(STATE, read(STATE).put("after", Ledger.get().now()));
        write(SETTINGS, JSON.object().put("enabled", on));
    }

    /** What was taken back, newest first. */
    public static ArrayNode recent() throws Exception {
        return read(STATE).withArrayProperty("undone");
    }

    // ------------------------------------------------------------------ watching

    /** Requests, failures and 95th percentile of the answer time. */
    record Traffic(long total, long failed, double p95) {}

    /** Why the route is clearly worse than before, or null. */
    static String worse(Traffic before, Traffic after) {
        if (before.total < MIN_REQUESTS || after.total < MIN_REQUESTS) return null;
        double b = (double) before.failed / before.total, a = (double) after.failed / after.total;
        if (after.failed >= MIN_FAILED && a >= b + 0.05 && a >= 2 * b)
            return after.failed + " of " + after.total + " requests failed after it, against " + before.failed + " of " + before.total + " before.";
        if (after.p95 >= 3 * before.p95 && after.p95 >= before.p95 + 500)
            return "The slowest 5% of requests took " + Math.round(after.p95) + " ms or more after it, against " + Math.round(before.p95) + " ms before.";
        return null;
    }

    /** The entries of the last change: {@code entries} are newest first; those less than a minute apart belong together. */
    static List<Ledger.Entry> lastChange(List<Ledger.Entry> entries) {
        List<Ledger.Entry> out = new ArrayList<>();
        for (Ledger.Entry e : entries) {
            if (!out.isEmpty() && out.get(out.size() - 1).hlc() - e.hlc() > TOGETHER_US) break;
            out.add(e);
        }
        return out;
    }

    private static void round(long now) throws Exception {
        long after = Math.max(read(STATE).path("after").asLong(), (now - WINDOW_MS) * 1000);
        Map<String, List<Ledger.Entry>> byRoute = new LinkedHashMap<>();
        for (Ledger.Entry e : Ledger.get().entries(ConfigPlan.ROUTING, after, Long.MAX_VALUE, 5000)) {
            JsonNode b = ConfigPlan.normal(e.table(), e.before()), a = ConfigPlan.normal(e.table(), e.after());
            if (java.util.Objects.equals(a, b)) continue;
            for (String route : routesOf(e, b, a)) byRoute.computeIfAbsent(route, r -> new ArrayList<>()).add(e);
        }
        for (var r : byRoute.entrySet()) {
            List<Ledger.Entry> change = lastChange(r.getValue());
            long first = change.get(change.size() - 1).hlc(), last = change.get(0).hlc();
            String why = worse(traffic(r.getKey(), first / 1000 - WINDOW_MS, first / 1000), traffic(r.getKey(), last / 1000 + 1, now + 1000));
            if (why == null) continue;
            undo(r.getKey(), change, first, why, now);
            return;                  // the configuration is different now: look again in the next round
        }
    }

    /** The routes that send traffic through the row that changed. */
    private static Set<String> routesOf(Ledger.Entry e, JsonNode before, JsonNode after) {
        Set<String> out = new HashSet<>();
        if (ConfigPlan.ROUTES.equals(e.table())) {
            out.add(e.key());
            return out;
        }
        Set<String> groups = new HashSet<>();
        for (JsonNode n : new JsonNode[]{before, after}) if (n != null) groups.add(n.path("groupId").asText());
        for (SourceSystem s : RouteTable.getInstance().getSourceSystsems()) {
            boolean uses = ConfigPlan.TARGETS.equals(e.table()) ? groups.contains(s.getTarget())
                    : s.getTargetSystem() != null && groups.contains(s.getTargetSystem().getHostGroupId());
            if (uses) out.add(s.getId());
        }
        return out;
    }

    private static Traffic traffic(String route, long from, long to) throws Exception {
        Map<String, Object> r = AccessLogStore.getInstance().query("SELECT count(*) AS total, count(*) FILTER (WHERE status >= 500"
                + " OR outcome IN ('error', 'timeout', 'circuit_open', 'no_backend')) AS failed, coalesce(quantile_cont(duration_ms, 0.95), 0) AS p95"
                + " FROM access_log_raw WHERE route_id = ? AND ts_ms >= ? AND ts_ms < ?"
                + " AND coalesce(outcome, '') NOT IN ('waf_blocked', 'rate_limited', 'ip_blocked', 'auth_denied', 'redirected', 'bot_check', 'crawler_blocked', 'sign_in')",
                List.of(route, from, to), 1, 15).records().get(0);
        return new Traffic(((Number) r.get("total")).longValue(), ((Number) r.get("failed")).longValue(), ((Number) r.get("p95")).doubleValue());
    }

    private static void undo(String routeId, List<Ledger.Entry> change, long first, String why, long now) throws Exception {
        Set<String> rows = new HashSet<>();
        for (Ledger.Entry e : change) rows.add(Ledger.id(e.table(), e.key()));
        List<ConfigPlan.Change> back = ConfigPlan.goBack(first - 1, rows);
        String name = RouteTable.getInstance().getSourceSystsems().stream().filter(s -> routeId.equals(s.getId())).findFirst()
                .map(s -> s.getName() != null ? s.getName() : s.getHost()).orElse(routeId);
        LOG.warn("Taking back the last change to {}: {}", name, why);
        ConfigPlan.apply(back, "automatic undo");
        ObjectNode state = read(STATE);
        // what was just written is not a change to judge: otherwise a server that broke by itself would make it switch back and forth
        state.put("after", Ledger.get().now());
        ObjectNode u = JSON.object().put("ts", now).put("route", name).put("reason", why);
        ArrayNode changes = u.putArray("changes");
        for (ConfigPlan.Change c : back) changes.add(c.json());
        ArrayNode list = state.withArrayProperty("undone");
        list.insert(0, u);
        while (list.size() > KEEP) list.remove(list.size() - 1);
        write(STATE, state);
    }
}
