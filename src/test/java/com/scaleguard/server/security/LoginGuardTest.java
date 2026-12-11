package com.scaleguard.server.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.server.http.router.SourceSystem;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;

import static org.junit.Assert.*;

public class LoginGuardTest {

    private static SourceSystem route(LoginGuard.Config c) {
        SourceSystem ss = new SourceSystem();
        ss.setId("r-" + System.nanoTime());
        ss.setHost("shop.test");
        ss.setScheme("https");
        ss.setLoginGuard(c);
        return ss;
    }

    private static LoginGuard.Config config() {
        LoginGuard.Config c = new LoginGuard.Config();
        c.enabled = true;
        c.paths = "/login, /api/*/auth";
        return c;
    }

    private static HttpRequest get(String uri, String accept) {
        HttpRequest r = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        if (accept != null) r.headers().set("Accept", accept);
        return r;
    }

    @Test
    public void matchesLoginPaths() {
        LoginGuard.Config c = config();
        assertTrue(c.isLoginPath("/login"));
        assertTrue(c.isLoginPath("/login/sso"));
        assertTrue(c.isLoginPath("/api/v2/auth"));
        assertFalse(c.isLoginPath("/loginx"));
        assertFalse(c.isLoginPath("/home"));
        assertEquals("/login", LoginGuard.pathOf("/login?next=/a#x"));
        assertEquals("/login", LoginGuard.pathOf("http://shop.test/login?x=1"));
    }

    @Test
    public void offRoutesAndOtherPathsPass() {
        LoginGuard.Config c = config();
        c.enabled = false;
        assertNull(LoginGuard.check(route(c), "203.0.113.5", get("/login", "text/html")));
        assertNull(LoginGuard.check(route(config()), "203.0.113.5", get("/home", "text/html")));
        assertNull(LoginGuard.attempt(route(c), "203.0.113.5", get("/login", null)));
    }

    @Test
    public void slowsAfterFailuresThenBansOnce() {
        LoginGuard.Config c = config();
        c.maxFailures = 3;
        c.banAfter = 0;
        SourceSystem ss = route(c);
        String ip = "203.0.113.6";
        for (int i = 0; i < 2; i++) LoginGuard.failed(ss, c, ip);
        assertNull(LoginGuard.check(ss, ip, get("/login", null)));
        LoginGuard.failed(ss, c, ip);
        LoginGuard.Refusal r = LoginGuard.check(ss, ip, get("/login", null));
        assertNotNull(r);
        assertEquals(429, r.response().getStatus());
        assertNotNull(r.response().getHeaders().get("Retry-After"));
        assertNull("other IPs are unaffected", LoginGuard.check(ss, "203.0.113.7", get("/login", null)));
        assertNull("other paths are unaffected", LoginGuard.check(ss, ip, get("/shop", null)));
    }

    @Test
    public void attemptsWhileSlowedCountTowardTheBlock() {
        LoginGuard.Config c = config();
        c.maxFailures = 2;
        c.banAfter = 0;   // (a real block writes the shared blocklist; the end-to-end check covers it)
        SourceSystem ss = route(c);
        String ip = "198.51.100.77";
        LoginGuard.failed(ss, c, ip);
        LoginGuard.failed(ss, c, ip);
        assertEquals(429, LoginGuard.check(ss, ip, get("/login", null)).response().getStatus());
        assertEquals(429, LoginGuard.check(ss, ip, get("/login", null)).response().getStatus());
        assertEquals(4, LoginGuard.failures(ss, ip));
    }

    @Test
    public void challengeCookieNeedsSignatureAndWork() {
        LoginGuard.Config c = config();
        c.challenge = true;
        c.maxFailures = 0;
        SourceSystem ss = route(c);
        String ip = "203.0.113.8";
        LoginGuard.Refusal page = LoginGuard.check(ss, ip, get("/login", "text/html,application/xhtml+xml"));
        assertEquals(200, page.response().getStatus());
        assertTrue(page.response().getBody().contains("sg_login_ok="));
        assertEquals(403, LoginGuard.check(ss, ip, get("/login", "application/json")).response().getStatus());

        long now = System.currentTimeMillis(), exp = now + 3_600_000;
        String sig = LoginGuard.sign(ss, ip, exp);
        int n = 0;
        while (!LoginGuard.sha256Hex(sig + "." + n).startsWith(LoginGuard.WORK)) n++;
        String cookie = exp + "." + n + "." + sig;
        assertTrue(LoginGuard.valid(ss, ip, cookie, now));
        assertFalse("bound to the IP", LoginGuard.valid(ss, "203.0.113.9", cookie, now));
        int lazy = 0;
        while (LoginGuard.sha256Hex(sig + "." + lazy).startsWith(LoginGuard.WORK)) lazy++;
        assertFalse("work must be done", LoginGuard.valid(ss, ip, exp + "." + lazy + "." + sig, now));
        assertFalse("expired", LoginGuard.valid(ss, ip, cookie, exp + 1));
        assertFalse(LoginGuard.valid(ss, ip, "garbage", now));

        HttpRequest withCookie = get("/login", "text/html");
        withCookie.headers().set("Cookie", "a=b; " + LoginGuard.COOKIE + "=" + cookie);
        assertNull(LoginGuard.check(ss, ip, withCookie));
    }

    @Test
    public void validatesSettings() {
        LoginGuard.Config c = config();
        assertNull(c.problem());
        c.countries = "IN, usa";
        assertNotNull(c.problem());
        c.countries = "IN, US";
        c.alertWebhook = "file:///etc/passwd";
        assertNotNull(c.problem());
        c.alertWebhook = "https://hooks.slack.com/services/x";
        c.failStatuses = "401, 6xx";
        assertNotNull(c.problem());
        c.failStatuses = "401";
        c.paths = "";
        assertNotNull(c.problem());
        c.enabled = false;
        assertNull("off settings are never refused", c.problem());
    }

    @Test
    public void storedWithTheRoute() throws Exception {
        ObjectMapper m = new ObjectMapper();
        SourceSystem ss = route(config());
        String json = m.writeValueAsString(ss);
        assertFalse(json.contains("compiled"));
        SourceSystem back = m.readValue(json, SourceSystem.class);
        assertTrue(back.getLoginGuard().enabled);
        assertEquals("/login, /api/*/auth", back.getLoginGuard().paths);
        assertEquals("401,403", back.getLoginGuard().failStatuses);
    }

    @Test
    public void alertsAreCappedPerRoute() {
        long now = 1_000_000_000L;
        for (int i = 0; i < Alerts.PER_MINUTE; i++) assertTrue(Alerts.allow("route-a", now));
        assertFalse(Alerts.allow("route-a", now));
        assertTrue(Alerts.allow("route-b", now));
        assertTrue(Alerts.allow("route-a", now + 60_000));
    }
}
