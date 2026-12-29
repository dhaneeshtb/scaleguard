package com.scaleguard.server.assistant;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;

import java.util.Locale;
import java.util.Map;

/**
 * Admin API for insights. Every call but {@code plan} answers with the same view.
 * <pre>
 * GET  /insights            what was found, the AI's explanation, what was applied, AI settings and use
 * POST /insights/settings   {"ai"?,"model"?,"everyMinutes"?,"dailyTokens"?,"dailyCheck"?}
 * POST /insights/explain    ask the AI now
 * POST /insights/check      {"range": "24h"|"7d"|"30d"}: look through the logs and servers now; {@code check} in the view has the report
 * POST /insights/plan       {"key"} → the exact change behind a finding's button: {"plan","steps","warnings"}
 * POST /insights/apply      {"plan"}
 * POST /insights/undo       {"id"} of an applied change
 * POST /insights/dismiss    {"key","hide"?: true}: hide a finding for a day, or show it again
 * </pre>
 */
public class InsightsRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) {
        return handle(method, uri, body, new Caller(null, null));
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body, Caller caller) {
        String call = method.toUpperCase(Locale.ROOT) + " " + Slashes.trim(uri.split("\\?")[0]);
        return RequestRoutingResponse.later(() -> {
            try {
                switch (call) {
                    case "GET insights" -> { }
                    case "POST insights/settings" -> Insights.saveSettings(json(body));
                    case "POST insights/explain" -> Insights.explainNow();
                    case "POST insights/check" -> Insights.checkNow(json(body).path("range").asText());
                    case "POST insights/plan" -> { return RequestRoutingResponse.succes(Insights.plan(json(body).path("key").asText(), caller).toString()); }
                    case "POST insights/apply" -> Insights.apply(json(body).path("plan").asText(), caller);
                    case "POST insights/undo" -> Insights.undo(json(body).path("id").asText(), caller);
                    case "POST insights/dismiss" -> {
                        JsonNode in = json(body);
                        Insights.dismiss(in.path("key").asText(), in.path("hide").asBoolean(true));
                    }
                    default -> { return error(404, "Unknown endpoint"); }
                }
                return RequestRoutingResponse.succes(Insights.view().toString());
            } catch (IllegalArgumentException e) {
                return error(400, e.getMessage());
            } catch (IllegalStateException | Changes.Stale e) {
                return error(409, e.getMessage());
            }
        });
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
