package com.scaleguard.server.analytics;

import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The backend failure calendar: for each server, per time slot, the requests it served, how many failed (5xx,
 * errors, timeouts, open circuits) and how slow they were (p95), plus its active health checks (how many failed, how
 * long they took, why) and passive ejections. Requests a route couldn't send anywhere ("no server available") are
 * counted on the host group. Real traffic comes from the access log; checks and ejections from {@link HealthEvents}.
 */
public final class BackendTimeline {

    /** Slot lengths to choose from; the smallest that fits the range in at most {@link #MAX_SLOTS} columns wins. */
    private static final long[] SLOTS = {60_000, 300_000, 600_000, 900_000, 1_800_000, 3_600_000, 7_200_000, 21_600_000, 43_200_000};
    static final int MAX_SLOTS = 96;
    private static final String FAILED = "(status >= 500 OR outcome IN ('error', 'timeout', 'circuit_open'))";

    private BackendTimeline() {}

    static long slotFor(long rangeMs) {
        for (long s : SLOTS) if (rangeMs / s <= MAX_SLOTS) return s;
        return SLOTS[SLOTS.length - 1];
    }

    public static Map<String, Object> build(int hours) throws Exception {
        hours = Math.max(1, Math.min(24 * 30, hours));
        long range = hours * 3_600_000L, slot = slotFor(range);
        long to = (System.currentTimeMillis() / slot + 1) * slot;   // the current, still-filling slot is the last column
        long from = to - (range / slot) * slot;
        int slots = (int) ((to - from) / slot);
        AccessLogStore store = AccessLogStore.getInstance();
        List<Object> p = List.of(from, slot, from);

        Map<String, Map<String, Object>> servers = new LinkedHashMap<>();
        for (HostGroup hg : RouteTable.getInstance().getHostGroups()) {
            Map<String, Object> s = server(servers, hg.getHost() + ":" + hg.getPort(), hg.getGroupId());
            s.put("id", hg.getId());
            s.put("configured", true);
            s.put("address", hg.getScheme() + "://" + hg.getHost() + ":" + hg.getPort());
            s.put("backup", hg.isBackup());
            s.put("enabled", hg.isActive());
            s.put("healthCheck", hg.getHealth() != null && !hg.getHealth().isBlank());
        }
        Map<String, Map<Integer, Map<String, Object>>> cells = new LinkedHashMap<>();

        for (Map<String, Object> r : store.query("""
                SELECT backend AS server, CAST((ts_ms - ?) // ? AS INTEGER) AS slot, count(*) AS requests,
                       count_if(""" + FAILED + """
                ) AS failures, count_if(outcome = 'timeout') AS timeouts, count_if(status >= 500) AS errors5xx,
                       round(quantile_cont(duration_ms, 0.95), 1) AS p95, round(avg(duration_ms), 1) AS avgMs
                FROM access_log_raw WHERE ts_ms >= ? AND backend IS NOT NULL AND backend <> '' AND NOT starts_with(backend, ':') GROUP BY ALL""", p, 200_000, 20).records()) {
            String key = String.valueOf(r.get("server"));
            server(servers, key, null);
            cell(cells, key, r).putAll(pick(r, "requests", "failures", "timeouts", "errors5xx", "p95", "avgMs"));
        }

        for (Map<String, Object> r : store.query("""
                SELECT server, any_value(group_id) AS grp, CAST((ts_ms - ?) // ? AS INTEGER) AS slot,
                       count_if(kind = 'check') AS checks, count_if(kind = 'check' AND NOT ok) AS checkFailures,
                       count_if(kind = 'ejected') AS ejections, round(avg(latency_ms) FILTER (kind = 'check'), 1) AS checkMs,
                       arg_max(reason, ts_ms) FILTER (NOT ok) AS lastReason
                FROM health_events WHERE ts_ms >= ? GROUP BY server, slot""", p, 200_000, 20).records()) {
            String key = String.valueOf(r.get("server"));
            server(servers, key, (String) r.get("grp"));
            cell(cells, key, r).putAll(pick(r, "checks", "checkFailures", "ejections", "checkMs", "lastReason"));
        }

        // requests that had no server to go to (all out or down; logged without a host), counted on the route's host group
        Map<String, String> groupOfRoute = new java.util.HashMap<>();
        Map<String, TargetSystem> targets = RouteTable.getInstance().getTargetSystems();
        for (SourceSystem s : RouteTable.getInstance().getSourceSystsems()) {
            TargetSystem t = s.getTarget() == null ? null : targets.get(s.getTarget());
            if (t != null && t.getHostGroupId() != null) groupOfRoute.put(s.getId(), t.getHostGroupId());
        }
        Map<String, Map<Integer, Long>> unavailable = new TreeMap<>();
        for (Map<String, Object> r : store.query("""
                SELECT route_id, CAST((ts_ms - ?) // ? AS INTEGER) AS slot, count(*) AS n
                FROM access_log_raw WHERE ts_ms >= ? AND outcome = 'no_backend'
                  AND (backend IS NULL OR backend = '' OR starts_with(backend, ':')) GROUP BY ALL""", p, 200_000, 20).records()) {
            String g = groupOfRoute.get(String.valueOf(r.get("route_id")));
            if (g == null) continue;
            unavailable.computeIfAbsent(g, k -> new TreeMap<>()).merge(((Number) r.get("slot")).intValue(), ((Number) r.get("n")).longValue(), Long::sum);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : servers.values()) {
            Map<Integer, Map<String, Object>> c = cells.getOrDefault((String) s.get("server"), Map.of());
            List<Map<String, Object>> list = new ArrayList<>(c.values());
            list.removeIf(x -> ((Number) x.get("slot")).intValue() < 0 || ((Number) x.get("slot")).intValue() >= slots);
            s.put("cells", list);
            out.add(s);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("from", from);
        res.put("to", to);
        res.put("slotMs", slot);
        res.put("slots", slots);
        res.put("servers", out);
        List<Map<String, Object>> groups = new ArrayList<>();
        unavailable.forEach((g, bySlot) -> {
            List<Map<String, Object>> list = new ArrayList<>();
            bySlot.forEach((i, n) -> { if (i >= 0 && i < slots) list.add(Map.of("slot", i, "unavailable", n)); });
            groups.add(Map.of("groupId", g, "cells", list));
        });
        res.put("groups", groups);
        return res;
    }

    private static Map<String, Object> server(Map<String, Map<String, Object>> servers, String key, String group) {
        Map<String, Object> s = servers.computeIfAbsent(key, k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("server", k);
            m.put("groupId", null);
            m.put("configured", false);   // seen in the data but not configured now (removed or renamed)
            return m;
        });
        if (group != null && s.get("groupId") == null) s.put("groupId", group);
        return s;
    }

    private static Map<String, Object> cell(Map<String, Map<Integer, Map<String, Object>>> cells, String server, Map<String, Object> r) {
        int slot = ((Number) r.get("slot")).intValue();
        return cells.computeIfAbsent(server, k -> new TreeMap<>()).computeIfAbsent(slot, k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("slot", k);
            return m;
        });
    }

    private static Map<String, Object> pick(Map<String, Object> r, String... keys) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String k : keys) if (r.get(k) != null) m.put(k, r.get(k));
        return m;
    }
}
