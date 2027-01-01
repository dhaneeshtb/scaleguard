package com.scaleguard.server.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.utils.Slashes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin API for control agents (docs/CONTROL_AGENT.md).
 * <pre>
 * GET    /agents                   agents (online, the applications each offers), recent instructions
 * POST   /agents/tokens            {"name"} → {"token"}: a one-time enrolment token, shown once
 * POST   /agents/{id}/instruct     {"app", "action"}: start, stop, restart or status of an application the agent offers
 * POST   /agents/{id}              {"enabled"}        DELETE /agents/{id}
 * POST   /agents/groups            {"app", "count", "hostGroup"?, "members": [{"agentId", "address"?}], "paused"?, "auto"?: {"min", "max", "target"}}: an application on several machines
 * POST   /agents/groups/{app}/restart   restart the running copies one machine after another      DELETE /agents/groups/{app}
 * </pre>
 */
public class AgentRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    /** True on a cluster node that is not the master: the agents' state is kept on the master, so their calls and the overview go there. */
    static boolean elsewhere() {
        try {
            return com.scaleguard.server.cluster.ClusterManager.ledgerMode() && com.scaleguard.server.cluster.ClusterManager.enabled()
                    && !com.scaleguard.server.cluster.ClusterManager.isLeader();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The overview as JSON, for the master to hand to another node. */
    public static String overviewJson() throws Exception {
        return AgentStore.JSON.writeValueAsString(overview(AgentStore.get()));
    }

    static RequestRoutingResponse ok(Object o) throws Exception {
        return RequestRoutingResponse.succes(AgentStore.JSON.writeValueAsString(o));
    }

    static RequestRoutingResponse err(int status, String msg) {
        return RequestRoutingResponse.response(status, AgentStore.JSON.createObjectNode().put("message", msg).toString());
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        return handle(method, uri, body, new Caller("", ""));
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body, Caller caller) throws Exception {
        String[] p = Slashes.trim(uri.split("\\?")[0]).split("/");
        String m = method.toUpperCase(), a = p.length > 1 ? p[1] : "", b = p.length > 2 ? p[2] : "";
        AgentStore store = AgentStore.get();
        JsonNode in;
        try {
            in = body == null || body.isBlank() ? AgentStore.JSON.createObjectNode() : AgentStore.JSON.readTree(body);
        } catch (java.io.IOException e) {
            return err(400, "invalid JSON");
        }
        try {
            if (a.isEmpty() && m.equals("GET")) {
                if (!elsewhere()) return ok(overview(store));
                // who is connected is known on the master only
                return RequestRoutingResponse.later(() -> {
                    JsonNode r = com.scaleguard.server.cluster.MasterRouter.callMaster("agentlink", Map.of("op", "overview", "body", "{}"));
                    return r == null ? ok(overview(store)) : RequestRoutingResponse.response(r.path("status").asInt(500), r.path("body").asText("{}"));
                });
            }
            if (a.equals("groups")) {
                String c = p.length > 3 ? p[3] : "";
                if (m.equals("POST") && b.isEmpty()) store.saveGroup(in);
                else if (m.equals("POST") && c.equals("restart")) store.rollingRestart(b);
                else if (m.equals("DELETE") && !b.isEmpty()) store.deleteGroup(b);
                else return err(404, "not found");
                return ok(overview(store));
            }
            if (a.equals("tokens") && m.equals("POST")) {
                String token = store.newToken(in.path("name").asText(""));
                Map<String, Object> o = overview(store);
                o.put("token", token);
                return ok(o);
            }
            if (a.equals("settings") && m.equals("POST")) {
                if (in.has("approval")) store.setApproval(in.path("approval").asBoolean(false));
                return ok(overview(store));
            }
            if (a.equals("instructions") && p.length > 3 && p[3].equals("cancel") && m.equals("POST")) {
                store.cancel(b);
                return ok(overview(store));
            }
            if (!a.isEmpty() && b.equals("rotate") && m.equals("POST")) {
                store.requestRotation(a);
                return ok(overview(store));
            }
            if (!a.isEmpty() && b.equals("instruct") && m.equals("POST")) {
                store.instruct(a, in.path("app").asText(""), in.path("action").asText(""), caller.user(), caller.ip());
                return ok(overview(store));
            }
            if (!a.isEmpty() && b.isEmpty() && m.equals("POST")) {
                store.update(a, in);
                return ok(overview(store));
            }
            if (!a.isEmpty() && b.isEmpty() && m.equals("DELETE")) {
                store.delete(a);
                return ok(overview(store));
            }
        } catch (IllegalArgumentException e) {
            return err(400, e.getMessage());
        }
        return err(404, "not found");
    }

    /**
     * Agents, application groups and tunnels for {@code /metrics}, in the Prometheus text format. Only the node that
     * keeps the agents knows who is connected, so the others add nothing (rather than report every agent as gone).
     */
    public static void metrics(StringBuilder sb) {
        if (elsewhere() || AgentStore.get().state().agents.isEmpty()) return;
        sb.append(metricsText(overview(AgentStore.get())));
    }

    private static String label(Object v) {
        return String.valueOf(v).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    @SuppressWarnings("unchecked")
    static String metricsText(Map<String, Object> o) {
        StringBuilder up = new StringBuilder(), use = new StringBuilder(), copies = new StringBuilder(), tunnels = new StringBuilder();
        Map<String, String> names = new LinkedHashMap<>();
        for (Map<String, Object> a : (List<Map<String, Object>>) o.get("agents")) {
            String l = "{agent=\"" + label(a.get("name")) + "\"}";
            names.put(String.valueOf(a.get("id")), label(a.get("name")));
            up.append("scaleguard_agent_connected").append(l).append(' ').append(Boolean.TRUE.equals(a.get("online")) ? 1 : 0).append('\n');
            Map<String, Object> m = (Map<String, Object>) a.get("metrics");
            for (String[] k : new String[][]{{"cpu", "scaleguard_agent_cpu_percent"}, {"memUsed", "scaleguard_agent_memory_used_bytes"}, {"memTotal", "scaleguard_agent_memory_total_bytes"},
                    {"diskUsed", "scaleguard_agent_disk_used_bytes"}, {"diskTotal", "scaleguard_agent_disk_total_bytes"}})
                if (m.get(k[0]) instanceof Number n) use.append(k[1]).append(l).append(' ').append(n).append('\n');
        }
        for (Map<String, Object> g : (List<Map<String, Object>>) o.get("groups")) {
            String app = label(g.get("app"));
            copies.append("scaleguard_app_copies{app=\"").append(app).append("\",state=\"wanted\"} ").append(g.get("count")).append('\n');
            copies.append("scaleguard_app_copies{app=\"").append(app).append("\",state=\"running\"} ").append(g.get("running")).append('\n');
            for (Map<String, Object> m : (List<Map<String, Object>>) g.get("members"))
                if (Boolean.TRUE.equals(m.get("tunnel"))) tunnels.append("scaleguard_agent_tunnel_connected{agent=\"").append(names.getOrDefault(String.valueOf(m.get("agentId")), "?"))
                        .append("\",app=\"").append(label(m.get("app"))).append("\"} ").append(Boolean.TRUE.equals(m.get("tunnelUp")) ? 1 : 0).append('\n');
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# HELP scaleguard_agent_connected Whether a control agent has called in lately\n# TYPE scaleguard_agent_connected gauge\n").append(up).append('\n');
        if (use.length() > 0) sb.append("# HELP scaleguard_agent_cpu_percent What an agent's machine last reported: CPU percent, memory and disk in bytes\n# TYPE scaleguard_agent_cpu_percent gauge\n").append(use).append('\n');
        if (copies.length() > 0) sb.append("# HELP scaleguard_app_copies Copies of an application kept running across agents\n# TYPE scaleguard_app_copies gauge\n").append(copies).append('\n');
        if (tunnels.length() > 0) sb.append("# HELP scaleguard_agent_tunnel_connected Whether an agent holds its tunnel connections for an application\n# TYPE scaleguard_agent_tunnel_connected gauge\n").append(tunnels).append('\n');
        return sb.toString();
    }

    /** What the agents rule of Alerts reports: an agent that was connected and stopped calling, and a tunnel whose agent connections are gone. */
    public static List<String[]> problems() {
        List<String[]> out = new ArrayList<>();
        if (elsewhere()) return out;
        AgentStore store = AgentStore.get();
        AgentStore.State s = store.state();
        Map<String, String> names = new LinkedHashMap<>();
        for (AgentStore.Agent a : s.agents) {
            names.put(a.id, a.name);
            AgentStore.Live l = store.live(a.id);
            // one that never called since this server started is not reported: it may simply not be in use
            if (a.enabled && a.approved && l != null && l.seen > 0 && !store.online(a.id))
                out.add(new String[]{"agent:" + a.id, "Agent " + a.name + " stopped calling in", "Its machine, its network or the agent program may be down. Applications it runs are not being looked after."});
        }
        for (AgentStore.Group g : s.groups) for (AgentStore.Member m : g.members)
            if (m.tunnel && !g.hostGroup.isEmpty() && store.online(m.agentId) && store.running(m.agentId, AgentStore.app(g, m)) && !AgentTunnels.up(m.agentId, AgentStore.app(g, m)))
                out.add(new String[]{"tunnel:" + m.key() + ":" + g.app, "Tunnel to " + AgentStore.app(g, m) + " on " + names.getOrDefault(m.agentId, "an agent") + " is down",
                        "The agent is connected but holds no tunnel connection, so requests for the application can't reach it. Check that its apps.json allows the tunnel."});
        return out;
    }

    private static Map<String, Object> overview(AgentStore store) {
        store.sweep();
        AgentStore.State s = store.state();
        List<Map<String, Object>> agents = new ArrayList<>();
        for (AgentStore.Agent a : s.agents) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.id);
            m.put("name", a.name);
            m.put("hostname", a.hostname);
            m.put("os", a.os);
            m.put("version", a.version);
            m.put("created", a.created);
            m.put("enabled", a.enabled);
            m.put("zone", a.zone);
            m.put("approved", a.approved);
            m.put("keyChanged", a.keyChanged);
            m.put("rotating", a.rotate || !a.nextKey.isEmpty());
            m.put("online", store.online(a.id));
            AgentStore.Live l = store.live(a.id);
            m.put("seen", l == null ? 0 : l.seen);
            m.put("apps", l == null ? List.of() : l.apps);
            m.put("metrics", l == null || !store.online(a.id) ? Map.of() : l.metrics);
            agents.add(m);
        }
        List<AgentStore.Instruction> log = new ArrayList<>(s.log);
        java.util.Collections.reverse(log);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("agents", agents);
        o.put("activity", log.size() > 100 ? log.subList(0, 100) : log);
        o.put("actions", AgentStore.ACTIONS);
        o.put("approval", s.approval);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (AgentStore.Group g : s.groups) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("app", g.app);
            m.put("count", g.count);
            m.put("hostGroup", g.hostGroup);
            m.put("paused", g.paused);
            m.put("note", g.note);
            m.put("heal", g.heal);
            m.put("healedAt", g.healedAt);
            m.put("rolling", g.rolling.size());
            if (AgentStore.auto(g)) {
                Map<String, Object> auto = new LinkedHashMap<>();
                auto.put("min", g.autoMin);
                auto.put("max", g.autoMax);
                auto.put("target", g.autoTarget);
                auto.put("cpu", g.autoCpu);
                auto.put("memory", g.autoMem);
                auto.put("load", Math.round(AppGroups.LOAD.getOrDefault(g.app, 0.0) * 10) / 10.0);
                m.put("auto", auto);
            }
            List<Map<String, Object>> members = new ArrayList<>();
            int running = 0;
            for (AgentStore.Member x : g.members) {
                boolean on = store.online(x.agentId), up = on && store.running(x.agentId, AgentStore.app(g, x));
                if (up) running++;
                Map<String, Object> mm = new LinkedHashMap<>();
                mm.put("agentId", x.agentId);
                mm.put("app", AgentStore.app(g, x));
                mm.put("address", x.address);
                mm.put("tunnel", x.tunnel);
                if (x.tunnel) mm.put("tunnelUp", AgentTunnels.up(x.agentId, AgentStore.app(g, x)));
                mm.put("online", on);
                mm.put("running", up);
                mm.put("leaving", x.drainUntil > 0 || !x.rolling.isEmpty());
                com.scaleguard.server.http.router.HostGroup h = AppGroups.host(x.hostId);
                mm.put("backend", h == null ? "" : !h.isActive() ? "off" : h.isReachable() ? "healthy" : "unhealthy");
                members.add(mm);
            }
            m.put("running", running);
            m.put("members", members);
            groups.add(m);
        }
        o.put("groups", groups);
        java.util.Set<String> hostGroups = new java.util.TreeSet<>();
        com.scaleguard.server.http.router.RouteTable.getInstance().getTargetSystems().values().forEach(t -> { if (t.getHostGroupId() != null && !t.getHostGroupId().isEmpty()) hostGroups.add(t.getHostGroupId()); });
        o.put("hostGroups", hostGroups);
        try {
            o.put("fingerprint", store.fingerprint());
        } catch (Exception e) {
            o.put("fingerprint", "");
        }
        return o;
    }
}
