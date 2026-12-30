package com.scaleguard.server.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.utils.Slashes;

import java.util.Map;

/**
 * What control agents call (docs/CONTROL_AGENT.md). No admin sign-in: a message counts only with the signature of an
 * enrolled agent's key, and enrolment only with an unused one-time token.
 * <pre>
 * POST /agentlink/enroll   {"token", "publicKey", "hostname", "os", "version"} → {"agentId", "serverKey"}
 * POST /agentlink/poll     {"payload", "sig"}; payload = {"agentId", "ts", "nonce", "apps": [...]} → {"instructions": [...]}
 * POST /agentlink/result   {"payload", "sig"}; payload = {"agentId", "ts", "nonce", "id", "exitCode", "output"}
 * </pre>
 */
public class AgentLinkRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return false;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        String[] p = Slashes.trim(uri.split("\\?")[0]).split("/");
        String a = p.length > 1 ? p[1] : "";
        if (!method.equalsIgnoreCase("POST") || body == null || body.length() > 64 * 1024) return AgentRoute.err(400, "bad request");
        AgentStore store = AgentStore.get();
        try {
            JsonNode in = AgentStore.JSON.readTree(body);
            if (a.equals("enroll")) return AgentRoute.ok(store.enroll(in));
            if (!a.equals("poll") && !a.equals("result")) return AgentRoute.err(404, "not found");
            String payload = in.path("payload").asText("");
            AgentStore.Agent agent = store.verify(payload, in.path("sig").asText(""));
            JsonNode msg = AgentStore.JSON.readTree(payload);
            if (a.equals("poll")) return AgentRoute.ok(Map.of("instructions", store.poll(agent, msg)));
            store.result(agent, msg);
            return AgentRoute.ok(Map.of("ok", true));
        } catch (SecurityException e) {
            // one answer for every reason, so nothing is learned by trying
            return AgentRoute.err(401, a.equals("enroll") ? e.getMessage() : "not accepted");
        } catch (IllegalArgumentException | java.io.IOException e) {
            return AgentRoute.err(400, "bad request");
        }
    }
}
