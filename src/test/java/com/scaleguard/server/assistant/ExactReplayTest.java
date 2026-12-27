package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.utils.JSON;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.After;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.Assert.*;

/** Each provider must get its earlier replies back byte for byte (as JSON), signatures and block order included. */
public class ExactReplayTest {

    private final Deque<String> answers = new ArrayDeque<>();
    private final List<JsonNode> requests = new ArrayList<>();
    private HttpServer server;

    @After
    public void stop() {
        System.clearProperty("scaleguard.assistant.baseUrl");
        if (server != null) server.stop(0);
    }

    private void provider() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            requests.add(JSON.parse(new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            byte[] b = answers.removeFirst().getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        server.start();
        System.setProperty("scaleguard.assistant.baseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** Asks, runs the tool calls of the first reply, asks again, then drops nothing and asks a new question. */
    private void loop(AssistantSettings.Provider p) throws Exception {
        provider();
        AssistantSettings.Connection c = AssistantSettings.replay(p, null);
        ChatModel m = c.model(p.defaultModel, "test-key");
        List<ChatMessage> h = new ArrayList<>(List.of(SystemMessage.from("s"), UserMessage.from("q1")));
        ChatResponse r = m.chat(ChatRequest.builder().messages(h).toolSpecifications(AssistantTools.SPECS).build());
        assertEquals(2, r.aiMessage().toolExecutionRequests().size());
        h.add(r.aiMessage());
        r.aiMessage().toolExecutionRequests().forEach(t -> h.add(ToolExecutionResultMessage.from(t, "result")));
        r = m.chat(ChatRequest.builder().messages(h).toolSpecifications(AssistantTools.SPECS).build());
        assertEquals("done", r.aiMessage().text());
        h.add(r.aiMessage());
        h.add(UserMessage.from("q2"));
        m.chat(ChatRequest.builder().messages(h).toolSpecifications(AssistantTools.SPECS).build());
        assertEquals(3, requests.size());
    }

    @Test
    public void claude() throws Exception {
        String first = """
                [{"type":"thinking","thinking":"","signature":"sigA"},{"type":"text","text":"Let me look."},
                 {"type":"thinking","thinking":"","signature":"sigB"},{"type":"tool_use","id":"t1","name":"list_routes","input":{}},
                 {"type":"tool_use","id":"t2","name":"get_traffic","input":{"range":"1h"}}]""";
        String second = "[{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"sigC\"},{\"type\":\"fallback\",\"from\":{\"model\":\"a\"},\"to\":{\"model\":\"b\"}},{\"type\":\"text\",\"text\":\"done\"}]";
        String reply = "{\"id\":\"m\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"x\",\"content\":%s,\"stop_reason\":\"%s\",\"usage\":{\"input_tokens\":1,\"output_tokens\":1}}";
        answers.addAll(List.of(reply.formatted(first, "tool_use"), reply.formatted(second, "end_turn"), reply.formatted(second, "end_turn")));
        loop(AssistantSettings.Provider.ANTHROPIC);
        assertEquals(JSON.parse(first), requests.get(1).at("/messages/1/content"));
        assertEquals(JSON.parse(first), requests.get(2).at("/messages/1/content"));
        assertEquals(JSON.parse(second), requests.get(2).at("/messages/3/content"));
        assertEquals("default", requests.get(0).path("fallbacks").asText());
        for (String f : List.of("temperature", "top_p", "tool_choice")) assertFalse(f, requests.get(0).has(f));
    }

    @Test
    public void openai() throws Exception {
        String first = """
                [{"type":"reasoning","id":"rs1","summary":[],"encrypted_content":"encA"},
                 {"type":"function_call","id":"f1","call_id":"c1","name":"list_routes","arguments":"{}","status":"completed"},
                 {"type":"reasoning","id":"rs2","summary":[],"encrypted_content":"encB"},
                 {"type":"function_call","id":"f2","call_id":"c2","name":"get_traffic","arguments":"{\\"range\\":\\"1h\\"}","status":"completed"}]""";
        String second = "[{\"type\":\"reasoning\",\"id\":\"rs3\",\"summary\":[],\"encrypted_content\":\"encC\"},{\"type\":\"message\",\"id\":\"m1\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"done\",\"annotations\":[]}]}]";
        String reply = "{\"id\":\"r\",\"object\":\"response\",\"status\":\"completed\",\"model\":\"x\",\"output\":%s,\"usage\":{\"input_tokens\":1,\"output_tokens\":1,\"total_tokens\":2}}";
        answers.addAll(List.of(reply.formatted(first), reply.formatted(second), reply.formatted(second)));
        loop(AssistantSettings.Provider.OPENAI);
        JsonNode input = requests.get(2).path("input");
        List<String> kinds = new ArrayList<>();
        input.forEach(i -> kinds.add(i.path("encrypted_content").asText(i.path("type").asText() + i.path("role").asText())));
        assertEquals(List.of("encA", "function_call", "encB", "function_call", "function_call_output", "function_call_output", "encC", "messageassistant"),
                kinds.subList(kinds.indexOf("encA"), kinds.size() - 1));
        assertFalse(requests.get(0).path("store").asBoolean(true));
    }

    @Test
    public void gemini() throws Exception {
        String first = """
                [{"thoughtSignature":"sigA","functionCall":{"name":"list_routes","args":{}}},
                 {"thoughtSignature":"sigB","functionCall":{"name":"get_traffic","args":{"range":"1h"}}}]""";
        String second = "[{\"text\":\"done\",\"thoughtSignature\":\"sigC\"}]";
        String reply = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":%s},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":1,\"candidatesTokenCount\":1,\"totalTokenCount\":2}}";
        answers.addAll(List.of(reply.formatted(first), reply.formatted(second), reply.formatted(second)));
        loop(AssistantSettings.Provider.GEMINI);
        assertEquals(JSON.parse(first), requests.get(2).at("/contents/1/parts"));
        assertEquals("both results in one message", 2, requests.get(2).at("/contents/2/parts").size());
        assertEquals(JSON.parse(second), requests.get(2).at("/contents/3/parts"));
    }

    @Test
    public void keysAreEncrypted() throws Exception {
        String a = AssistantSettings.encrypt("sk-test-123456789"), b = AssistantSettings.encrypt("sk-test-123456789");
        assertNotEquals(a, b);
        assertFalse(a.contains("sk-test"));
        assertEquals("sk-test-123456789", AssistantSettings.decrypt(a));
        char[] damaged = a.toCharArray();
        damaged[50] = damaged[50] == 'A' ? 'B' : 'A';
        assertThrows(IllegalArgumentException.class, () -> AssistantSettings.decrypt(new String(damaged)));
    }
}
