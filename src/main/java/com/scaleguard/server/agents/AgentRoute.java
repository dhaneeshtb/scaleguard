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
            if (a.equals("tokens") && m.equals("POST")) {
                String token = store.newToken(in.path("name").asText(""));
                Map<String, Object> o = overview(store);
                o.put("token", token);
                return ok(o);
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
            m.put("online", store.online(a.id));
            AgentStore.Live l = store.live(a.id);
            m.put("seen", l == null ? 0 : l.seen);
            m.put("apps", l == null ? List.of() : l.apps);
            agents.add(m);
        }
        List<AgentStore.Instruction> log = new ArrayList<>(s.log);
        java.util.Collections.reverse(log);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("agents", agents);
        o.put("activity", log.size() > 100 ? log.subList(0, 100) : log);
        o.put("actions", AgentStore.ACTIONS);
        try {
            o.put("fingerprint", store.fingerprint());
        } catch (Exception e) {
            o.put("fingerprint", "");
        }
        return o;
    }
}
