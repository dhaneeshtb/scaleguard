package com.scaleguard.server.security;

import com.scaleguard.server.http.router.SourceSystem;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.Assert.*;

public class SignInTest {

    private static SourceSystem route(String id) {
        SourceSystem s = new SourceSystem();
        s.setId(id);
        s.setHost("app.example.com");
        s.setScheme("https");
        s.setPort("443");
        return s;
    }

    private static SignIn.Config config() {
        SignIn.Config c = new SignIn.Config();
        c.enabled = true;
        c.issuer = "https://accounts.example";
        c.clientId = "client-1";
        c.clientSecret = "enc:x";
        return c;
    }

    private static String token(String payload) {
        return "e30." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    public void anIdTokenMustBeForThisSignIn() {
        SignIn.Config c = config();
        long now = 1_000_000_000L;
        String good = "{\"iss\":\"https://accounts.example/\",\"aud\":\"client-1\",\"exp\":2000000,\"nonce\":\"n1\",\"email\":\"Ann@Example.com\",\"email_verified\":true,\"sub\":\"u 1\"}";
        assertArrayEquals(new String[]{"Ann@Example.com", "u1"}, SignIn.identity(token(good), c, "n1", now));
        assertNotNull("several audiences", SignIn.identity(token(good.replace("\"client-1\"", "[\"other\",\"client-1\"]")), c, "n1", now));
        assertNull("another sign-in's nonce", SignIn.identity(token(good), c, "n2", now));
        assertNull("another provider", SignIn.identity(token(good.replace("accounts.example", "evil.example")), c, "n1", now));
        assertNull("another application", SignIn.identity(token(good.replace("client-1", "client-2")), c, "n1", now));
        assertNull("expired", SignIn.identity(token(good.replace("2000000", "900000")), c, "n1", now));
        assertNull("an address nobody confirmed", SignIn.identity(token(good.replace("true", "false")), c, "n1", now));
        assertNull("no e-mail", SignIn.identity(token(good.replace("Ann@Example.com", "")), c, "n1", now));
        assertNull(SignIn.identity("not.a.token", c, "n1", now));
        assertNull(SignIn.identity("", c, "n1", now));
    }

    @Test
    public void aSessionIsForOneRouteAndEnds() {
        SourceSystem a = route("a"), b = route("b");
        String cookie = "other=1; sg_user=" + SignIn.sessionCookie(a, "ann@example.com", "u1", 5000);
        assertArrayEquals(new String[]{"ann@example.com", "u1"}, SignIn.session(a, cookie, 4000));
        assertNull("over", SignIn.session(a, cookie, 6000));
        assertNull("another route's cookie", SignIn.session(b, cookie, 4000));
        assertNull("a longer life written in", SignIn.session(a, cookie.replace(".5000.", ".9000."), 4000));
        String forged = "sg_user=" + Base64.getUrlEncoder().withoutPadding().encodeToString("boss@example.com|u9".getBytes(StandardCharsets.UTF_8)) + cookie.substring(cookie.indexOf('.', cookie.indexOf("sg_user")));
        assertNull("another name written in", SignIn.session(a, forged, 4000));
        assertNull(SignIn.session(a, null, 4000));
        assertNull(SignIn.session(a, "sg_user=garbage", 4000));
    }

    @Test
    public void aSignInReturnsOnlyToWhereItBeganInThatBrowser() {
        SourceSystem a = route("a");
        String state = SignIn.state(a, "/orders?id=7", "n1", 5000);
        assertEquals("/orders?id=7", SignIn.returnTo(a, state, "n1", 4000));
        assertNull("a link made in another browser", SignIn.returnTo(a, state, "n2", 4000));
        assertNull("too old", SignIn.returnTo(a, state, "n1", 6000));
        assertNull(SignIn.returnTo(route("b"), state, "n1", 4000));
        assertNull(SignIn.returnTo(a, "x.y", "n1", 4000));
        assertEquals("never to another site", "/", SignIn.returnTo(a, SignIn.state(a, "//evil.example/x", "n1", 5000), "n1", 4000));
        assertEquals("/", SignIn.returnTo(a, SignIn.state(a, "/.scaleguard/signin/callback?x", "n1", 5000), "n1", 4000));
        assertEquals("https://app.example.com/.scaleguard/signin/callback", SignIn.redirectUri(a));
        SourceSystem dev = route("d");
        dev.setScheme("http");
        dev.setPort("8090");
        assertEquals("http://app.example.com:8090/.scaleguard/signin/callback", SignIn.redirectUri(dev));
    }

    @Test
    public void whoMayComeInAndWhatIsRefusedOnSaving() {
        SignIn.Config c = config();
        assertTrue("blank: anyone the provider signs in", c.allows("x@anywhere.test"));
        c.allow = "ann@example.com, @Team.example";
        assertTrue(c.allows("Ann@example.com"));
        assertTrue(c.allows("bob@team.example"));
        assertFalse(c.allows("bob@example.com"));
        assertFalse("not a domain that merely ends the same", c.allows("bob@notteam.example"));
        assertFalse(c.allows("x@evil-team.example"));
        assertNull(c.problem());
        c.allow = "ann";
        assertNotNull(c.problem());
        c.allow = "";
        c.issuer = "http://accounts.example";
        assertNotNull("plain http only for a provider on this machine", c.problem());
        c.issuer = "http://127.0.0.1:9960";
        assertNull(c.problem());
        c.clientSecret = "";
        assertNotNull(c.problem());
        c.enabled = false;
        assertNull("switched off: nothing to check", c.problem());
        assertTrue(config().covers("/anything"));
        SignIn.Config p = config();
        p.paths = "/admin";
        p.except = "/admin/health";
        assertTrue(p.covers("/admin/users"));
        assertFalse(p.covers("/admin/health"));
        assertFalse(p.covers("/"));
    }
}
