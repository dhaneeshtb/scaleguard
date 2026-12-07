package com.scaleguard.server.analytics;

import com.scaleguard.server.http.router.MirrorPolicy;
import com.scaleguard.server.http.router.TargetSystem;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.*;

public class TrafficMirrorTest {

    private static MirrorPolicy mirror(String name, String methods, String pattern) {
        MirrorPolicy p = new MirrorPolicy();
        p.setName(name);
        p.setUrl("http://new-system:9000/");
        p.setMethods(methods);
        p.setPattern(pattern);
        return p;
    }

    private static DefaultFullHttpRequest req(HttpMethod m, String uri, String body) {
        DefaultFullHttpRequest r = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, m, uri,
                Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        r.headers().set("Host", "old.example.com").set("Content-Type", "application/json").set("Connection", "keep-alive");
        return r;
    }

    @Test
    public void copiesOnlyMatchingMirrors() {
        TargetSystem t = new TargetSystem();
        t.setId("t-copy");
        MirrorPolicy off = mirror("off", null, null);
        off.setDisabled(true);
        t.setMirrors(List.of(mirror("writes", "POST,PUT", "^/api/"), mirror("all", null, null), off, mirror("bad", null, "(")));

        List<TrafficMirror.Copy> c = TrafficMirror.copies(t, req(HttpMethod.POST, "/api/orders?x=1", "{\"a\":1}"));
        assertEquals(List.of("writes", "all"), c.stream().map(x -> x.p.getName()).toList());
        assertSame("request data is copied once and shared", c.get(0).body, c.get(1).body);
        assertEquals("{\"a\":1}", new String(c.get(0).body, StandardCharsets.UTF_8));

        assertEquals(1, TrafficMirror.copies(t, req(HttpMethod.GET, "/api/orders", "")).size());
        DefaultFullHttpRequest again = req(HttpMethod.POST, "/api/x", "");
        again.headers().set(TrafficMirror.HEADER, "writes");
        assertNull("a mirrored request is never mirrored again", TrafficMirror.copies(t, again));
    }

    @Test
    public void copyKeepsPathHeadersAndBody() {
        MirrorPolicy p = mirror("m1", null, null);
        java.net.http.HttpRequest r = TrafficMirror.request(p, "PUT", "/api/a?b=1",
                "[[\"Host\",\"old.example.com\"],[\"Content-Type\",\"application/json\"],[\"Connection\",\"keep-alive\"]]", new byte[]{1, 2});
        assertEquals("http://new-system:9000/api/a?b=1", r.uri().toString());
        assertEquals("PUT", r.method());
        assertEquals(2L, r.bodyPublisher().orElseThrow().contentLength());
        assertEquals("application/json", r.headers().firstValue("Content-Type").orElse(null));
        assertEquals("old.example.com", r.headers().firstValue("X-Forwarded-Host").orElse(null));
        assertEquals("m1", r.headers().firstValue(TrafficMirror.HEADER).orElse(null));
        assertTrue(r.headers().firstValue("Connection").isEmpty());
    }

    @Test
    public void retriesOnlyTransientAnswers() {
        for (int s : new int[]{0, 408, 429, 500, 503}) assertTrue(String.valueOf(s), TrafficMirror.retryable(s));
        for (int s : new int[]{200, 204, 301, 400, 404, 409}) assertFalse(String.valueOf(s), TrafficMirror.retryable(s));
    }
}
