package com.scaleguard.server.security;

import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.SourceSystem;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;

import static org.junit.Assert.*;

public class BotCheckTest {

    private static final String IP = "203.0.113.5";

    private static SourceSystem route(String paths, String except) {
        SourceSystem ss = new SourceSystem();
        ss.setId("r1");
        ss.setScheme("https");
        BotCheck.Config c = new BotCheck.Config();
        c.enabled = true;
        c.paths = paths;
        c.except = except;
        ss.setBotCheck(c);
        return ss;
    }

    private static HttpRequest req(HttpMethod m, String uri, String accept) {
        HttpRequest r = new DefaultHttpRequest(HttpVersion.HTTP_1_1, m, uri);
        if (accept != null) r.headers().set("Accept", accept);
        return r;
    }

    @Test
    public void coversTheRouteOrOnlyItsPaths() {
        BotCheck.Config all = route("", "/api, /hooks/*").getBotCheck(), some = route("/cart", null).getBotCheck();
        assertTrue(all.covers("/") && all.covers("/apis"));
        assertFalse(all.covers("/api/v1") || all.covers("/hooks/x/y") || all.covers("/.well-known/acme-challenge/x"));
        assertTrue(some.covers("/cart/1"));
        assertFalse(some.covers("/"));
    }

    @Test
    public void browsersGetThePuzzleAndProgramsAreRefused() {
        SourceSystem ss = route("", "");
        RequestRoutingResponse page = BotCheck.check(ss, IP, req(HttpMethod.GET, "/", "text/html"));
        assertEquals(403, page.getStatus());
        assertTrue(page.getBody().contains("<script>"));
        assertFalse(BotCheck.check(ss, IP, req(HttpMethod.POST, "/", "text/html")).getBody().contains("<script>"));
        assertNull("CORS preflight", BotCheck.check(ss, IP, req(HttpMethod.OPTIONS, "/", null)));
        ss.getBotCheck().enabled = false;
        assertNull(BotCheck.check(ss, IP, req(HttpMethod.GET, "/", "text/html")));
    }

    @Test
    public void aCaptchaCookieIsForOneVisitorAndNotReplaceableByThePuzzle() {
        SourceSystem ss = route("", "");
        long now = System.currentTimeMillis(), exp = now + 60_000;
        String good = BotCheck.cookie(ss, IP, exp);
        assertTrue(BotCheck.valid(ss, IP, good, now));
        assertFalse(BotCheck.valid(ss, "203.0.113.6", good, now));
        assertFalse(BotCheck.valid(ss, IP, good, exp + 1));
        assertFalse(BotCheck.valid(ss, IP, exp + "." + LoginGuard.sign(ss, IP, exp), now));
        assertFalse(BotCheck.valid(ss, IP, "9".repeat(30) + ".x", now) || BotCheck.valid(ss, IP, "", now));
    }
}
