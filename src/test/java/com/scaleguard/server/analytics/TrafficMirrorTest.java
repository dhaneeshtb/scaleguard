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
        for (int s : new int[]{0, 408, 429, 500, 503}) assertTrue(String.valueOf(s), MirrorLane.retryable(s));
        for (int s : new int[]{200, 204, 301, 400, 404, 409}) assertFalse(String.valueOf(s), MirrorLane.retryable(s));
    }

    @Test
    public void strictFailsTheRequestSyncIgnoresAsyncWaits() throws Exception {
        com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            int code = ex.getRequestURI().getPath().contains("fail") ? 503 : 200;
            ex.sendResponseHeaders(code, -1);
            ex.close();
        });
        srv.start();
        try {
            String url = "http://127.0.0.1:" + srv.getAddress().getPort();
            MirrorPolicy strict = mirror("strict-b", null, null), sync = mirror("sync-b", null, null), async = mirror("async-b", null, null);
            strict.setMode("strict");
            sync.setMode("SYNC");
            for (MirrorPolicy p : List.of(strict, sync, async)) p.setUrl(url);
            TargetSystem t = new TargetSystem();
            t.setId("t-modes");
            t.setMirrors(List.of(strict, sync, async));
            assertTrue(TrafficMirror.hasWaiting(t));

            AccessRecord ok = new AccessRecord();
            ok.mirrors = TrafficMirror.copies(t, req(HttpMethod.POST, "/api/x", "{}"));
            assertTrue(TrafficMirror.waitsFor(ok));
            assertNull(TrafficMirror.sendNow(ok, 200).get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("the async copy is left for after the answer", List.of("async-b"), ok.mirrors.stream().map(c -> c.p.getName()).toList());

            AccessRecord bad = new AccessRecord();
            bad.mirrors = TrafficMirror.copies(t, req(HttpMethod.POST, "/api/fail", "{}"));
            assertEquals("strict-b: HTTP 503", TrafficMirror.sendNow(bad, 200).get(5, java.util.concurrent.TimeUnit.SECONDS));

            AccessRecord refused = new AccessRecord();
            refused.mirrors = TrafficMirror.copies(t, req(HttpMethod.POST, "/api/fail", "{}"));
            assertNull("the primary refused it: not mirrored, nothing to fail", TrafficMirror.sendNow(refused, 400).get(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            srv.stop(0);
        }
    }

    @Test
    public void ledgerHashCoversEveryFieldAndTheChain() {
        MirrorLedger.Entry a = MirrorLedger.Entry.next("k", 1, 10, "POST", "/x", "b".getBytes(StandardCharsets.UTF_8), 200, MirrorLedger.GENESIS, "r1");
        MirrorLedger.Entry b = MirrorLedger.Entry.next("k", 2, 11, "PUT", "/y", new byte[0], 201, a.hash(), "r2");
        assertEquals(64, a.hash().length());
        assertEquals(a.hash(), MirrorLedger.hash(MirrorLedger.GENESIS, 1, "POST", "/x", MirrorLedger.sha256("b".getBytes(StandardCharsets.UTF_8)), 200));
        assertEquals(a.hash(), b.prev());
        assertNotEquals("body changes the hash", a.hash(), MirrorLedger.Entry.next("k", 1, 10, "POST", "/x", "c".getBytes(StandardCharsets.UTF_8), 200, MirrorLedger.GENESIS, "r1").hash());
        assertNotEquals("order changes the hash", a.hash(), MirrorLedger.Entry.next("k", 2, 10, "POST", "/x", "b".getBytes(StandardCharsets.UTF_8), 200, MirrorLedger.GENESIS, "r1").hash());
        assertNotEquals("the chain changes the hash", b.hash(), MirrorLedger.Entry.next("k", 2, 11, "PUT", "/y", new byte[0], 201, MirrorLedger.GENESIS, "r2").hash());
    }

    @Test
    public void copiesCarryIdempotencyAndLedgerHeadersButKeepTheClientsKey() {
        MirrorPolicy p = mirror("m1", null, null);
        MirrorLane.Row row = new MirrorLane.Row(5, 0, "POST", "/a", "[]", new byte[0], 200, 0, "t:m1#5", 7, "h7", "h6");
        java.net.http.HttpRequest r = TrafficMirror.request(p, "POST", "/a", "[]", new byte[0], row.extraHeaders());
        assertEquals("t:m1#5", r.headers().firstValue("Idempotency-Key").orElse(null));
        assertEquals("7", r.headers().firstValue("X-ScaleGuard-Ledger-Seq").orElse(null));
        assertEquals("h6", r.headers().firstValue("X-ScaleGuard-Ledger-Prev").orElse(null));
        java.net.http.HttpRequest own = TrafficMirror.request(p, "POST", "/a", "[[\"Idempotency-Key\",\"client-1\"]]", new byte[0], row.extraHeaders());
        assertEquals(List.of("client-1"), own.headers().allValues("Idempotency-Key"));
    }

    @Test
    public void onPrimaryDecidesWhichAnswersAreMirrored() {
        MirrorPolicy p = new MirrorPolicy();
        assertEquals("accepted", p.onPrimary());
        assertTrue(p.mirrors(201));
        assertTrue(p.mirrors(302));
        assertFalse(p.mirrors(409));
        p.setOnPrimary("success");   // pure backup: committed writes only
        assertTrue(p.mirrors(200));
        assertFalse(p.mirrors(302));
        assertFalse(p.mirrors(500));
        p.setOnPrimary(null);
        p.setOnlyIfPrimaryOk(false);   // legacy config still means "any"
        assertEquals("any", p.onPrimary());
        assertTrue(p.mirrors(503));
    }

    @Test
    public void mirrorToAnExistingTargetUsesItsHealthyHost() {
        com.scaleguard.server.http.router.RouteTable.setLoader(new com.scaleguard.server.http.router.SystemLoader() {
            public List<com.scaleguard.server.http.router.HostGroup> loadHostGroups() { return new java.util.ArrayList<>(); }
            public List<TargetSystem> loadTargets(List<com.scaleguard.server.http.router.HostGroup> hgs) { return new java.util.ArrayList<>(); }
            public List<com.scaleguard.server.http.router.SourceSystem> loadSources() { return new java.util.ArrayList<>(); }
        });
        com.scaleguard.server.http.router.HostGroup down = new com.scaleguard.server.http.router.HostGroup();
        down.setHost("10.0.0.1"); down.setPort("8080"); down.setScheme("http"); down.setActive(false);
        com.scaleguard.server.http.router.HostGroup up = new com.scaleguard.server.http.router.HostGroup();
        up.setHost("10.0.0.2"); up.setPort("8081"); up.setScheme("http"); up.setActive(true); up.setReachable(true);
        TargetSystem backup = new TargetSystem();
        backup.setId("t-backup"); backup.setGroupId("g-backup"); backup.setScheme("http"); backup.setBasePath("/v2/");
        backup.setHostGroups(new java.util.ArrayList<>(List.of(down, up)));
        com.scaleguard.server.http.router.RouteTable.getInstance().getTargetSystems().put("g-backup", backup);   // the live table is keyed by groupId

        MirrorPolicy p = new MirrorPolicy();
        p.setName("b");
        p.setTarget("t-backup");
        assertTrue(p.enabled());
        assertEquals("http://10.0.0.2:8081/v2", p.baseUrl());
        assertEquals("http://10.0.0.2:8081/v2/orders?x=1", TrafficMirror.request(p, "POST", "/orders?x=1", "[]", new byte[0]).uri().toString());

        p.setTarget("g-backup");
        assertEquals("http://10.0.0.2:8081/v2", p.baseUrl());
        assertTrue(p.pointsAt(backup));
        p.setTarget("t-gone");
        try { p.baseUrl(); fail("a missing target must not resolve"); } catch (IllegalStateException expected) { }
    }
}
