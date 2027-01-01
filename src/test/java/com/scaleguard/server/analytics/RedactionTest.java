package com.scaleguard.server.analytics;

import org.junit.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RedactionTest {
    private static String body(String text, String type) {
        return new String(Redaction.body(text.getBytes(StandardCharsets.UTF_8), type, null), StandardCharsets.UTF_8);
    }

    @Test
    public void credentialsAreLeftOutAndEverythingElseStays() {
        assertEquals(Redaction.MARK, Redaction.header("Authorization", "Bearer abc"));
        assertEquals(Redaction.MARK, Redaction.header("cookie", "sid=1"));
        assertEquals(Redaction.MARK, Redaction.header("X-Upstream-Token", "t"));
        assertEquals("application/json", Redaction.header("Content-Type", "application/json"));

        assertEquals("/login?user=ann&password=[redacted]&next=%2F", Redaction.uri("/login?user=ann&password=hunter2&next=%2F"));
        assertEquals("/a?access_token=[redacted]", Redaction.uri("/a?access_token=xyz"));
        assertEquals("a path is not a query", "/token/list", Redaction.uri("/token/list"));

        String json = body("{\"user\":\"ann\",\"password\":\"hun\\\"ter2\",\"nested\":{\"apiKey\":\"k\",\"refresh_token\":\"r\",\"pin\":1234,\"otp\":123456},\"note\":\"my password is x\"}", "application/json; charset=utf-8");
        assertFalse(json, json.contains("hun") || json.contains("\"k\"") || json.contains("\"r\"") || json.contains("123456"));
        assertTrue("names, structure and ordinary values stay", json.contains("\"user\":\"ann\"") && json.contains("\"nested\":{") && json.contains("\"pin\":1234") && json.contains("my password is x"));
        assertEquals("a body cut short still has what it had removed", "{\"token\":\"[redacted]\",\"list\":[1,2", body("{\"token\":\"abc\",\"list\":[1,2", "application/json"));

        assertEquals("user=ann&client_secret=[redacted]&grant_type=x", body("user=ann&client_secret=s3&grant_type=x", "application/x-www-form-urlencoded"));
        byte[] png = {1, 2, 3};
        assertArrayEquals("other kinds of body are left as they are", png, Redaction.body(png, "image/png", null));
        byte[] gz = "{\"token\":\"abc\"}".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals("a compressed body is not looked into", gz, Redaction.body(gz, "application/json", "gzip"));
    }

    @Test
    public void recordedRequestsGoOnlyWhereTheListAllows() {
        assertTrue("no list: anywhere, as before", TrafficReplayer.allowed(URI.create("http://anything:1"), ""));
        String list = "staging.example.com, 10.0.0.9:8080";
        assertTrue(TrafficReplayer.allowed(URI.create("https://staging.example.com/x"), list));
        assertTrue(TrafficReplayer.allowed(URI.create("http://10.0.0.9:8080"), list));
        assertFalse("another port of a listed host:port", TrafficReplayer.allowed(URI.create("http://10.0.0.9:9090"), list));
        assertFalse(TrafficReplayer.allowed(URI.create("https://live.example.com"), list));
        assertFalse("a name that only contains a listed one", TrafficReplayer.allowed(URI.create("https://staging.example.com.evil.test"), list));
    }
}
