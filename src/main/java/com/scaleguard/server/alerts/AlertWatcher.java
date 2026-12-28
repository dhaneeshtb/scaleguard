package com.scaleguard.server.alerts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.alerts.AlertTracker.Event;
import com.scaleguard.server.alerts.AlertTracker.Problem;
import com.scaleguard.server.analytics.AccessLogStore;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.server.concurrent.VirtualThreads;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.server.security.AdminAudit;
import com.scaleguard.utils.JSON;
import io.netty.handler.ssl.CertificateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Looks at the gateway's state every 30 seconds and sends an alert when a problem starts and when it ends. Runs on one
 * node (the cluster's master), away from the request path, and does nothing until a channel is set up.
 */
public final class AlertWatcher {

    private static final Logger LOG = LoggerFactory.getLogger(AlertWatcher.class);
    private static final long ROUND_MS = 30_000, WINDOW_MS = 300_000, SIGNIN_WINDOW_MS = 600_000, DOWN_MS = 60_000;
    private static final int MIN_REQUESTS = 50;   // fewer in 5 minutes: one failure would be a "spike"
    private static final int KEEP_EVENTS = 100;
    private static final long[] RETRY_MS = {0, 15_000, 60_000};
    private static final String BLOCKED = "('waf_blocked', 'rate_limited', 'ip_blocked')";

    private static AlertTracker tracker;      // used by the watcher thread only; null = read the saved state first

    private AlertWatcher() {}

    public static void start() {
        VirtualThreads.submit("alert-watcher", () -> {
            while (true) {
                try {
                    Thread.sleep(ROUND_MS);
                    round();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    LOG.warn("Alert check failed: {}", e.toString());
                }
            }
        });
    }

    private static void round() throws Exception {
        JsonNode s = ClusterManager.isLeader() ? AlertSettings.read(AlertSettings.PROPERTY) : JSON.object();
        if (s.path("channels").isEmpty()) {
            tracker = null;
            return;
        }
        long now = System.currentTimeMillis();
        if (tracker == null) tracker = AlertTracker.restore(AlertSettings.read(AlertSettings.STATE).path("open"), now);
        List<Problem> problems = new ArrayList<>();
        Set<String> unknown = new HashSet<>(), off = new HashSet<>();
        for (String rule : AlertSettings.RULES.keySet()) {
            boolean needsTraffic = "errors".equals(rule) || "attack".equals(rule);
            if (!AlertSettings.on(s, rule) || needsTraffic && !AccessLogStore.getInstance().isRecording()) {
                off.add(rule);
                continue;
            }
            try {
                problems.addAll(check(rule, s, now));
            } catch (Exception e) {
                LOG.warn("Alert check '{}' failed: {}", rule, e.toString());
                unknown.add(rule);
            }
        }
        List<Event> events = tracker.step(problems, unknown, off, now);
        ArrayNode open = tracker.save();
        updateState(state -> {
            if (events.isEmpty() && open.equals(state.path("open"))) return false;
            state.set("open", open);
            ArrayNode recent = JSON.array();
            for (int i = events.size() - 1; i >= 0; i--) recent.add(events.get(i).json());
            for (JsonNode old : state.path("recent")) if (recent.size() < KEEP_EVENTS) recent.add(old);
            state.set("recent", recent);
            return true;
        });
        if (events.isEmpty()) return;
        for (Event e : events) LOG.info("Alert {}: {}", e.kind(), e.headline());
        for (JsonNode c : s.path("channels")) VirtualThreads.submit("alert-send", () -> deliver(c, events));
    }

    private static void deliver(JsonNode channel, List<Event> events) {
        String problem = null;
        for (long wait : RETRY_MS) {
            try {
                Thread.sleep(wait);
                AlertSender.send(channel, events);
                problem = null;
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                problem = AlertSender.explain(e);
                LOG.warn("Alert to '{}' not delivered: {}", channel.path("name").asText(), problem);
            }
        }
        result(channel.path("id").asText(), problem);
    }

    /** Remembers how the last delivery went, so the Alerts page can show a channel that stopped working. */
    static void result(String channelId, String problem) {
        try {
            updateState(state -> {
                state.withObjectProperty("delivery").putObject(channelId).put("ts", System.currentTimeMillis()).put("error", problem);
                return true;
            });
        } catch (Exception e) {
            LOG.warn("Couldn't save the alert delivery result: {}", e.toString());
        }
    }

    private interface Change {
        boolean apply(ObjectNode state);
    }

    private static synchronized void updateState(Change change) throws Exception {
        ObjectNode state = AlertSettings.read(AlertSettings.STATE);
        if (change.apply(state)) AlertSettings.write(AlertSettings.STATE, state);
    }

    // ------------------------------------------------------------------ what counts as a problem

    private static List<Problem> check(String rule, JsonNode s, long now) throws Exception {
        return switch (rule) {
            case "server" -> servers();
            case "certificate" -> certificates(AlertSettings.limit(s, rule), now);
            case "errors" -> errors(AlertSettings.limit(s, rule), now);
            case "attack" -> attack(AlertSettings.limit(s, rule), now);
            case "signin" -> {
                int limit = AlertSettings.limit(s, rule);
                long n = AdminAudit.failuresSince(now - SIGNIN_WINDOW_MS);
                yield n < limit ? List.of() : List.of(new Problem("signin:admin", "Failed sign-ins to the admin console",
                        n + " failed attempts in 10 minutes. See Admin sign-ins for the addresses.", 0));
            }
            default -> nodes();
        };
    }

    private static List<Problem> servers() {
        List<Problem> out = new ArrayList<>();
        List<HostGroup> all = List.copyOf(RouteTable.getInstance().getHostGroups());
        for (HostGroup hg : all) {
            if (!hg.isActive() || !bad(hg)) continue;     // switched off on purpose
            List<String> services = new ArrayList<>();
            for (TargetSystem t : RouteTable.getInstance().getTargetSystems().values())
                if (hg.getGroupId() != null && hg.getGroupId().equals(t.getHostGroupId())) services.add(t.getName() != null ? t.getName() : t.getId());
            if (services.isEmpty()) continue;
            String names = String.join(", ", services), why = hg.getPassive().lastFailure;
            boolean noneLeft = all.stream().noneMatch(o -> o.isActive() && !bad(o) && hg.getGroupId().equals(o.getGroupId()));
            out.add(new Problem("server:" + hg.getId(), "Server " + hg.getHost() + ":" + hg.getPort() + " is down",
                    (noneLeft ? "No working server is left for " + names + "." : "Other servers are still serving " + names + ".")
                            + (!hg.isActivelyHealthy() ? " Its health check is failing." : why != null ? " Last failure: " + why + "." : ""), DOWN_MS));
        }
        return out;
    }

    private static boolean bad(HostGroup hg) {
        return !hg.isActivelyHealthy() || hg.isEjected();
    }

    private static List<Problem> certificates(int days, long now) {
        List<Problem> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (SourceSystem r : RouteTable.getInstance().getSourceSystsems()) {
            if (!"https".equalsIgnoreCase(r.getScheme()) || r.getHost() == null) continue;
            String host = r.getHost().toLowerCase(Locale.ROOT);
            CertificateStore.CertificateInfo c = CertificateStore.get(host);   // the one visitors get, also while a renewal is failing
            if (c == null || c.getKeyCertChain() == null || c.getKeyCertChain().length == 0 || !seen.add(host)) continue;
            long left = c.getKeyCertChain()[0].getNotAfter().getTime() - now;
            if (left > days * 86_400_000L) continue;
            out.add(new Problem("certificate:" + host, "The certificate of " + host + (left <= 0 ? " has expired" : " expires soon"),
                    left <= 0 ? "Visitors see a security warning. Renew it on the Certificates page."
                            : "It expires on " + java.time.Instant.ofEpochMilli(now + left).toString().substring(0, 10) + " and hasn't been renewed. Check it on the Certificates page.", 0));
        }
        return out;
    }

    private static List<Problem> errors(int percent, long now) throws Exception {
        List<Problem> out = new ArrayList<>();
        String served = "coalesce(outcome, '') NOT IN ('waf_blocked', 'rate_limited', 'ip_blocked', 'auth_denied')";
        for (Map<String, Object> r : AccessLogStore.getInstance().query("SELECT route_id, any_value(route_name) AS name, count(*) AS total,"
                + " count(*) FILTER (WHERE status >= 500 OR outcome IN ('error', 'timeout', 'circuit_open', 'no_backend')) AS failed"
                + " FROM access_log_raw WHERE ts_ms >= ? AND route_id IS NOT NULL AND " + served + " GROUP BY route_id",
                List.of(now - WINDOW_MS), 10_000, 15).records()) {
            long total = ((Number) r.get("total")).longValue(), failed = ((Number) r.get("failed")).longValue();
            if (total < MIN_REQUESTS || failed * 100 < total * percent) continue;
            String name = r.get("name") == null ? String.valueOf(r.get("route_id")) : String.valueOf(r.get("name"));
            out.add(new Problem("errors:" + r.get("route_id"), "Many requests are failing on " + name,
                    failed + " of " + total + " requests failed in 5 minutes (" + failed * 100 / total + "%).", 0));
        }
        return out;
    }

    private static List<Problem> attack(int limit, long now) throws Exception {
        List<Map<String, Object>> top = AccessLogStore.getInstance().query("SELECT client_ip, count(*) AS n, sum(count(*)) OVER () AS total"
                + " FROM access_log_raw WHERE ts_ms >= ? AND outcome IN " + BLOCKED + " GROUP BY client_ip ORDER BY n DESC LIMIT 1",
                List.of(now - WINDOW_MS), 1, 15).records();
        long total = top.isEmpty() ? 0 : ((Number) top.get(0).get("total")).longValue();
        if (total < limit) return List.of();
        return List.of(new Problem("attack:blocked", "Possible attack: many requests are being blocked",
                total + " requests blocked in 5 minutes, most from " + top.get(0).get("client_ip") + " (" + top.get(0).get("n") + ").", 0));
    }

    @SuppressWarnings("unchecked")
    private static List<Problem> nodes() {
        List<Problem> out = new ArrayList<>();
        if (!ClusterManager.enabled()) return out;
        for (Map<String, Object> n : (List<Map<String, Object>>) ClusterManager.get().snapshot().get("nodes")) {
            if (Boolean.FALSE.equals(n.get("alive"))) out.add(new Problem("node:" + n.get("node"), "Cluster node " + n.get("node") + " is offline",
                    "The other nodes can't reach it. Check the server and its network.", DOWN_MS));
        }
        return out;
    }
}
