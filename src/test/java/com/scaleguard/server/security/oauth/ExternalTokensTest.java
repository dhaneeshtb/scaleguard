package com.scaleguard.server.security.oauth;

import com.scaleguard.server.http.router.RouteTarget;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.sun.net.httpserver.HttpServer;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import org.jose4j.jwk.EcJwkGenerator;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.PublicJsonWebKey;
import org.jose4j.jwk.RsaJwkGenerator;
import org.jose4j.jws.JsonWebSignature;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.NumericDate;
import org.jose4j.keys.EllipticCurves;
import org.jose4j.keys.HmacKey;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

/** Tokens of another issuer, against a local OpenID provider. */
public class ExternalTokensTest {

    private HttpServer idp;
    private String issuer;
    private PublicJsonWebKey rsa, ec;
    private SourceSystem route;

    @Before
    public void setUp() throws Exception {
        rsa = RsaJwkGenerator.generateJwk(2048);
        rsa.setKeyId("rsa-1");
        ec = EcJwkGenerator.generateJwk(EllipticCurves.P256);
        ec.setKeyId("ec-1");
        idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + idp.getAddress().getPort() + "/";
        serve("/.well-known/openid-configuration", "{\"issuer\":\"" + issuer + "\",\"jwks_uri\":\"" + issuer + "keys\"}");
        serve("/keys", new JsonWebKeySet(rsa, ec).toJson(JsonWebKey.OutputControlLevel.PUBLIC_ONLY));
        idp.start();
        route = new SourceSystem();
        route.setTokenIssuer(issuer);
        route.setTokenAudience("orders-api");
    }

    @After
    public void tearDown() {
        idp.stop(0);
    }

    private void serve(String path, String json) {
        idp.createContext(path, x -> {
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
    }

    private JwtClaims claims() {
        JwtClaims c = new JwtClaims();
        c.setIssuer(issuer);
        c.setAudience("orders-api");
        c.setSubject("user-7");
        c.setStringClaim("azp", "web-app");
        c.setStringClaim("scope", "orders:read orders:write");
        c.setExpirationTimeMinutesInTheFuture(5);
        return c;
    }

    private static String sign(JwtClaims c, PublicJsonWebKey k, String alg) throws Exception {
        JsonWebSignature s = new JsonWebSignature();
        s.setPayload(c.toJson());
        s.setKey(k.getPrivateKey());
        s.setKeyIdHeaderValue(k.getKeyId());
        s.setAlgorithmHeaderValue(alg);
        return s.getCompactSerialization();
    }

    private OAuthGuard.Result check(String token) throws Exception {
        OAuthGuard.Result r = ExternalTokens.check(token, route);
        for (int i = 0; i < 100 && r.outcome() == OAuthGuard.Outcome.UNAVAILABLE; i++) {
            Thread.sleep(50);
            r = ExternalTokens.check(token, route);
        }
        return r;
    }

    @Test
    public void acceptsRsaAndEcTokens() throws Exception {
        assertEquals(OAuthGuard.Outcome.UNAVAILABLE, ExternalTokens.check(sign(claims(), rsa, "RS256"), route).outcome());   // keys load in the background
        OAuthGuard.Result r = check(sign(claims(), rsa, "RS256"));
        assertTrue(r.description(), r.ok());
        assertEquals("web-app", r.clientId());
        assertEquals("user-7", r.subject());
        assertEquals("orders:read orders:write", r.scope());
        assertTrue(check(sign(claims(), ec, "ES256")).ok());
    }

    @Test
    public void refusesWhatItShould() throws Exception {
        assertTrue(check(sign(claims(), rsa, "RS256")).ok());
        JwtClaims c = claims();
        c.setAudience("another-app");
        assertEquals("token was issued for a different audience", check(sign(c, rsa, "RS256")).description());
        c = claims();
        c.setIssuer("https://evil.example.com");
        assertEquals("token comes from a different issuer", check(sign(c, rsa, "RS256")).description());
        c = claims();
        c.setExpirationTime(NumericDate.fromSeconds(System.currentTimeMillis() / 1000 - 3600));
        assertEquals("token has expired", check(sign(c, rsa, "RS256")).description());
        c = claims();
        c.unsetClaim("exp");
        assertFalse(check(sign(c, rsa, "RS256")).ok());
        PublicJsonWebKey stranger = RsaJwkGenerator.generateJwk(2048);
        stranger.setKeyId("rsa-1");
        assertEquals(401, check(sign(claims(), stranger, "RS256")).httpStatus());
        // the public key used as an HMAC secret, and no signature at all
        JsonWebSignature hs = new JsonWebSignature();
        hs.setPayload(claims().toJson());
        hs.setKeyIdHeaderValue("rsa-1");
        hs.setAlgorithmHeaderValue("HS256");
        hs.setKey(new HmacKey(rsa.getPublicKey().getEncoded()));
        assertFalse(check(hs.getCompactSerialization()).ok());
        String[] p = sign(claims(), rsa, "RS256").split("\\.");
        assertFalse(check(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"none\"}".getBytes()) + "." + p[1] + ".").ok());
        assertFalse(check("not a token").ok());
    }

    @Test
    public void scopesAndHeadersOnTheRoute() throws Exception {
        check(sign(claims(), rsa, "RS256"));
        route.setOauthScopes("orders:admin");
        RouteTarget rt = new RouteTarget(route, new TargetSystem());
        DefaultHttpHeaders h = new DefaultHttpHeaders();
        rt.setHeaders(h);
        assertEquals(401, OAuthGuard.check(rt).httpStatus());
        h.set("Authorization", "Bearer " + sign(claims(), rsa, "RS256"));
        assertEquals(403, OAuthGuard.check(rt).httpStatus());
        route.setOauthScopes("orders:read");
        h.set(OAuthGuard.SUBJECT_HEADER, "forged");
        assertTrue(OAuthGuard.check(rt).ok());
        assertEquals("user-7", h.get(OAuthGuard.SUBJECT_HEADER));
    }

    @Test
    public void settingsAreChecked() {
        assertNull(route.problem());
        route.setTokenAudience(" ");
        assertTrue(route.problem().contains("audience"));
        route.setTokenAudience("a");
        route.setTokenIssuer("http://idp.example.com");
        assertTrue(route.problem().contains("https"));
        route.setTokenIssuer("");
        assertNull(route.problem());
        route.setSloTarget(100.0);
        assertNotNull(route.problem());
        route.setSloTarget(99.9);
        assertNull(route.problem());
    }
}
