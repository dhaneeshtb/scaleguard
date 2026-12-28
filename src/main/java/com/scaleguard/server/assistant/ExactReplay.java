package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.utils.JSON;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Sends the model's earlier replies back exactly as the provider returned them. All three providers sign or encrypt
 * the model's reasoning and expect it back unchanged, in place; LangChain4j merges those blocks into one, which the
 * newest models refuse. One instance per conversation: it keeps each reply's original JSON and puts it back into the
 * next request where LangChain4j wrote its own version.
 */
final class ExactReplay implements HttpClient {

    private final HttpClient real;
    private final AssistantSettings.Provider provider;
    private final List<JsonNode> replies = new ArrayList<>();
    private volatile JsonNode last;

    ExactReplay(HttpClient real, AssistantSettings.Provider provider) {
        this.real = real;
        this.provider = provider;
    }

    /** The provider's last response, whole: LangChain4j drops why an answer was refused. */
    JsonNode last() {
        return last;
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) {
        ObjectNode body = (ObjectNode) JSON.parse(request.body());
        int turns = restore(body);
        SuccessfulHttpResponse response = real.execute(HttpRequest.builder().method(request.method()).url(request.url())
                .headers(request.headers()).body(body.toString()).build());
        last = JSON.parse(response.body());
        while (replies.size() > turns) replies.removeLast();   // a retried or withdrawn turn
        replies.add(switch (provider) {
            case ANTHROPIC -> last.path("content");
            case OPENAI -> last.path("output");
            case GEMINI -> last.path("candidates").path(0).path("content").path("parts");
        });
        return response;
    }

    /** Puts the originals back; returns how many replies the request holds. */
    int restore(ObjectNode body) {
        return switch (provider) {
            case ANTHROPIC -> restoreField(body.path("messages"), "assistant", "content");
            case GEMINI -> {
                body.set("contents", joinResults(body.path("contents")));
                yield restoreField(body.path("contents"), "model", "parts");
            }
            case OPENAI -> restoreItems(body);
        };
    }

    private int restoreField(JsonNode messages, String role, String field) {
        int turn = 0;
        for (JsonNode m : messages) if (role.equals(m.path("role").asText())) ((ObjectNode) m).set(field, reply(turn++));
        return turn;
    }

    /** Gemini wants the results of all function calls of one reply in one message; LangChain4j sends a message for each. */
    private static ArrayNode joinResults(JsonNode contents) {
        ArrayNode out = JSON.array();
        for (JsonNode c : contents) {
            JsonNode previous = out.isEmpty() ? null : out.get(out.size() - 1);
            if (previous != null && c.at("/parts/0").has("functionResponse") && previous.at("/parts/0").has("functionResponse"))
                ((ArrayNode) previous.get("parts")).addAll((ArrayNode) c.get("parts"));
            else out.add(c);
        }
        return out;
    }

    /** OpenAI's input is one flat list: a reply is a run of reasoning, message and function_call items. */
    private int restoreItems(ObjectNode body) {
        int turn = 0;
        boolean inReply = false;
        ArrayNode out = JSON.array();
        for (JsonNode item : body.path("input")) {
            String type = item.path("type").asText();
            boolean fromModel = "reasoning".equals(type) || "function_call".equals(type) || "assistant".equals(item.path("role").asText());
            if (!fromModel) out.add(item);
            else if (!inReply) out.addAll((ArrayNode) reply(turn++));
            inReply = fromModel;
        }
        body.set("input", out);
        return turn;
    }

    private JsonNode reply(int turn) {
        if (turn >= replies.size()) throw new IllegalStateException("The conversation's history is incomplete. Start a new chat.");
        return replies.get(turn);
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        throw new UnsupportedOperationException();   // the assistant doesn't stream
    }

    /** Hands this client to a LangChain4j model builder, which insists on building its own. */
    HttpClientBuilder asBuilder() {
        return new HttpClientBuilder() {
            private Duration connect, read;
            @Override public Duration connectTimeout() { return connect; }
            @Override public HttpClientBuilder connectTimeout(Duration t) { connect = t; return this; }
            @Override public Duration readTimeout() { return read; }
            @Override public HttpClientBuilder readTimeout(Duration t) { read = t; return this; }
            @Override public HttpClient build() { return ExactReplay.this; }
        };
    }
}
