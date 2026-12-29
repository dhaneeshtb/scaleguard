package com.scaleguard.server.alerts;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.analytics.AccessLogStore;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;

import java.util.Map;

/**
 * Admin API for alerts. Every call answers with the same view.
 * <pre>
 * GET    /alerts                      channels (never their secrets), rules, open problems, recent alerts
 * POST   /alerts/rules                {"certificate":{"on":true,"days":14},"server":{"on":false},…}: only what is given changes
 * POST   /alerts/channels             {"id"?,"type":"webhook","name","secret":url} or
 *                                     {"id"?,"type":"email","name","host","port","security","user"?,"secret"?,"from","to"}; saved if a test message goes through
 * POST   /alerts/channels/{id}/test   send a test message
 * DELETE /alerts/channels/{id}
 * </pre>
 */
public class AlertsRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) {
        String[] p = Slashes.trim(uri.split("\\?")[0]).split("/");
        String call = method.toUpperCase(java.util.Locale.ROOT) + " " + (p.length > 1 ? p[1] : "") + "/" + p.length;
        return RequestRoutingResponse.later(() -> {
            try {
                switch (call) {
                    case "GET /1" -> { }
                    case "POST rules/2" -> AlertSettings.saveRules(json(body));
                    case "POST channels/2" -> {
                        JsonNode in = json(body);
                        AlertSettings.saveChannel(in);
                        if (in.hasNonNull("id")) AlertWatcher.result(in.get("id").asText(), null);
                    }
                    case "DELETE channels/3" -> AlertSettings.removeChannel(p[2]);
                    case "POST channels/4" -> {
                        if (!"test".equals(p[3])) return error(404, "Unknown endpoint");
                        String problem = null;
                        try {
                            AlertSender.test(AlertSettings.channel(AlertSettings.read(AlertSettings.PROPERTY), p[2]));
                        } catch (IllegalArgumentException e) {
                            problem = e.getMessage();
                        }
                        AlertWatcher.result(p[2], problem);
                        if (problem != null) return error(400, problem);
                    }
                    default -> { return error(404, "Unknown endpoint"); }
                }
                return RequestRoutingResponse.succes(view().toString());
            } catch (IllegalArgumentException e) {
                return error(400, e.getMessage());
            }
        });
    }

    private static ObjectNode view() throws Exception {
        ObjectNode out = AlertSettings.view(AlertSettings.read(AlertSettings.PROPERTY)), state = AlertSettings.read(AlertSettings.STATE);
        for (JsonNode c : out.path("channels")) ((ObjectNode) c).set("delivery", state.path("delivery").get(c.path("id").asText()));
        boolean on = !out.path("channels").isEmpty();     // without a channel nothing is watched, so what was open is out of date
        out.set("open", on && state.has("open") ? state.get("open") : JSON.array());
        out.set("recent", state.has("recent") ? state.get("recent") : JSON.array());
        return out.put("analytics", AccessLogStore.getInstance().isRecording());
    }

    private static JsonNode json(String body) {
        JsonNode n;
        try {
            n = body == null || body.isBlank() ? null : JSON.parse(body);
        } catch (RuntimeException e) {
            n = null;
        }
        if (n == null || !n.isObject()) throw new IllegalArgumentException("Request body must be JSON.");
        return n;
    }

    private static RequestRoutingResponse error(int status, String message) {
        return RequestRoutingResponse.response(status, JSON.toString(Map.of("message", String.valueOf(message))));
    }
}
