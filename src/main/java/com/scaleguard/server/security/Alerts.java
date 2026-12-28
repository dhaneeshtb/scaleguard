package com.scaleguard.server.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Webhook alerts: a JSON POST with "text" (Slack, Teams) and "content" (Discord) plus the event's fields.
 * At most {@value #PER_MINUTE} per route a minute, so an attack can't flood a channel; sent off the I/O threads.
 */
public final class Alerts {
    private static final Logger LOG = LoggerFactory.getLogger(Alerts.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    static final int PER_MINUTE = 20;
    private static final Map<String, long[]> sent = new ConcurrentHashMap<>();   // route -> {minute, count}

    private Alerts() {}

    static boolean allow(String routeId, long now) {
        long minute = now / 60_000;
        long[] c = sent.computeIfAbsent(routeId, k -> new long[2]);
        synchronized (c) {
            if (c[0] != minute) { c[0] = minute; c[1] = 0; }
            return ++c[1] <= PER_MINUTE;
        }
    }

    public static void send(String url, String routeId, Map<String, String> fields, String text) {
        if (!allow(routeId, System.currentTimeMillis())) return;
        Thread.ofVirtual().name("sg-alert").start(() -> {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("text", text);
                body.put("content", text);
                body.putAll(fields);
                body.put("time", System.currentTimeMillis());
                HttpResponse<Void> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build(),
                        HttpResponse.BodyHandlers.discarding());
                if (r.statusCode() >= 300) LOG.warn("Alert webhook answered {}", r.statusCode());
            } catch (Exception e) {
                LOG.warn("Alert webhook failed: {}", e.toString());
            }
        });
    }
}
