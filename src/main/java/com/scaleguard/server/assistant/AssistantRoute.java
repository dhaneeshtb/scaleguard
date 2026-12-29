package com.scaleguard.server.assistant;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;

import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Admin API of the AI assistant.
 * <pre>
 * GET  /assistant/settings       provider, model, daily limit, usage; which keys exist (never the keys)
 * POST /assistant/settings       {"provider":"anthropic|openai|gemini","model"?,"apiKey"?,"dailyTokenLimit"?} or {"removeKey":"openai"}
 * POST /assistant/code           {"instruction","code"} → {"code"?,"summary","error"?}: a cloud function's code rewritten for the editor; saves nothing
 * POST /assistant/chat           {"message","conversationId"?,"context"?} → the conversation, answered in the background
 * GET  /assistant/conversations/{id}                       messages, progress and proposed changes; poll while "running"
 * POST /assistant/conversations/{id}/stop
 * POST /assistant/conversations/{id}/changes/{n}/apply     run a proposed change · …/cancel to decline it
 * GET  /assistant/changes        applied changes, newest first
 * POST /assistant/changes/{logId}/undo
 * </pre>
 */
public class AssistantRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        return handle(method, uri, body, new Caller(null, null));
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body, Caller caller) {
        String[] p = Slashes.trim(uri.split("\\?")[0]).split("/");
        boolean get = "get".equalsIgnoreCase(method);
        if (!get && !"post".equalsIgnoreCase(method)) return RequestRoutingResponse.response(405, "{}");
        String area = p.length > 1 ? p[1] : "";
        return RequestRoutingResponse.later(() -> answer(() -> switch (area) {
            case "settings" -> get ? AssistantSettings.view(AssistantSettings.read()) : AssistantSettings.save(json(body));
            case "chat" -> {
                if (get) yield null;
                JsonNode in = json(body);
                Assistant a = Assistant.open(in.path("conversationId").asText(null), caller);
                a.ask(in.path("message").asText(""), in.path("context").asText(null), caller);
                yield a.view();
            }
            case "code" -> get ? null : FunctionCoder.rewrite(json(body));
            case "conversations" -> {
                if (p.length < 3) yield null;
                Assistant a = Assistant.open(p[2], caller);
                if (!get && p.length == 4 && "stop".equals(p[3])) a.stop();
                else if (!get && p.length == 6 && "changes".equals(p[3]) && "apply".equals(p[5])) a.apply(Integer.parseInt(p[4]), caller);
                else if (!get && p.length == 6 && "changes".equals(p[3]) && "cancel".equals(p[5])) a.cancel(Integer.parseInt(p[4]));
                else if (!get || p.length != 3) yield null;
                yield a.view();
            }
            case "changes" -> {
                if (!get && p.length == 4 && "undo".equals(p[3])) {
                    Changes.undo(p[2], caller);
                    Assistant.undone(p[2]);
                } else if (!get || p.length != 2) yield null;
                yield AssistantLog.recent();
            }
            default -> null;
        }));
    }

    private static JsonNode json(String body) {
        JsonNode n = body == null || body.isBlank() ? null : JSON.parse(body);
        if (n == null || !n.isObject()) throw new IllegalArgumentException("Request body must be JSON.");
        return n;
    }

    private static RequestRoutingResponse answer(Callable<JsonNode> work) throws Exception {
        try {
            JsonNode out = work.call();
            return out == null ? RequestRoutingResponse.response(404, JSON.toString(Map.of("message", "Unknown assistant endpoint")))
                    : RequestRoutingResponse.succes(out.toString());
        } catch (IllegalArgumentException | IllegalStateException | Changes.Stale e) {
            return RequestRoutingResponse.response(e instanceof IllegalArgumentException ? 400 : 409, JSON.toString(Map.of("message", String.valueOf(e.getMessage()))));
        }
    }
}
