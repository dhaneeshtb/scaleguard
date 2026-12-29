package com.scaleguard.server.security;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.assistant.AssistantSettings;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.utils.JSON;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Sign-in in front of a route (docs/SIGN_IN.md): visitors sign in with an OpenID Connect provider (Google, Microsoft Entra,
 * Okta, Keycloak, …) before they reach the application, which needs no change and gets who it is in two headers.
 * Per route and off by default; a route without it behaves as it always has.
 * <p>
 * Authorization code flow with PKCE. The ID token comes straight from the provider's token endpoint over TLS, which OpenID Connect
 * Core 3.1.3.7 accepts in place of checking its signature; issuer, audience, expiry and nonce are checked. The session is a
 * signed cookie, so nothing is stored and every node of a cluster accepts it.
 */
public final class SignIn {

    private static final Logger LOG = LoggerFactory.getLogger(SignIn.class);
    public static final String OUTCOME = "sign_in";
    static final String PREFIX = "/.scaleguard/signin/", COOKIE = "sg_user", NONCE = "sg_signin";
    private static final String ENC = "enc:";
    private static final long STATE_MS = 600_000, DISCOVERY_MS = 3_600_000;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A route's settings ({@code signIn} on the source system). */
    public static final class Config {
        public boolean enabled;
        /** The provider's issuer URL, as in its discovery document. */
        public String issuer;
        public String clientId;
        /** Encrypted once saved ("enc:…"). Left out of an update, the saved one stays. */
        public String clientSecret;
        /** Who may come in: e-mail addresses and @domains, comma-separated. Blank = anyone the provider signs in. */
        public String allow;
        /** Paths that need a sign-in; blank = the whole route. And paths that never do (webhooks, health checks). */
        public String paths, except;
        public int sessionHours = 12;

        private transient List<Pattern> on, off;
        private transient String compiledSrc;

        boolean covers(String path) {
            String src = paths + "|" + except;
            if (!src.equals(compiledSrc)) {
                on = LoginGuard.patterns(paths);
                off = LoginGuard.patterns(except);
                compiledSrc = src;
            }
            for (Pattern p : off) if (p.matcher(path).matches()) return false;
            if (on.isEmpty()) return true;
            for (Pattern p : on) if (p.matcher(path).matches()) return true;
            return false;
        }

        public String problem() {
            if (!enabled) return null;
            if (issuer == null || !(issuer.startsWith("https://") || issuer.matches("http://(localhost|127\\.0\\.0\\.1)(:\\d+)?(/.*)?"))) return "Sign-in needs the provider's issuer URL, starting with https://.";
            if (clientId == null || clientId.isBlank()) return "Sign-in needs the client ID the provider gave you.";
            if (clientSecret == null || clientSecret.isBlank()) return "Sign-in needs the client secret the provider gave you.";
            if (sessionHours < 1 || sessionHours > 720) return "A sign-in can last 1 to 720 hours.";
            for (String a : allowed()) if (!a.matches("[^@\\s]*@[^@\\s]+\\.[^@\\s]+")) return "Who may sign in is a list of e-mail addresses and @domains; this isn't one: " + a;
            for (String p : LoginGuard.split(paths + " " + except)) if (p.contains("?") || p.contains("#")) return "Sign-in paths are paths only, without ? or #: " + p;
            return null;
        }

        List<String> allowed() {
            return allow == null || allow.isBlank() ? List.of() : List.of(allow.toLowerCase(Locale.ROOT).trim().split("[,\\s]+"));
        }

        boolean allows(String email) {
            List<String> a = allowed();
            if (a.isEmpty()) return true;
            String e = email.toLowerCase(Locale.ROOT);
            for (String x : a) if (x.startsWith("@") ? e.endsWith(x) : e.equals(x)) return true;
            return false;
        }
    }

    private SignIn() {}

    /** Before a route is saved: the secret is encrypted, and one that wasn't sent again is taken from what is saved. */
    public static void seal(SourceSystem incoming) throws Exception {
        Config c = incoming.getSignIn();
        if (c == null) return;
        if (c.clientSecret == null || c.clientSecret.isBlank()) {
            SourceSystem saved = incoming.getId() == null ? null : RouteTable.getInstance().getSourceSystsems().stream().filter(s -> incoming.getId().equalsIgnoreCase(s.getId())).findFirst().orElse(null);
            if (saved != null && saved.getSignIn() != null) c.clientSecret = saved.getSignIn().clientSecret;
        } else if (!c.clientSecret.startsWith(ENC)) {
            c.clientSecret = ENC + AssistantSettings.encrypt(c.clientSecret.trim());
        }
        if (c.issuer != null) c.issuer = Slashes.trimEnd(c.issuer.trim());
    }

    // ------------------------------------------------------------------ requests

    /**
     * Null when the request may go on, with the visitor's identity put in X-Forwarded-Email and X-Forwarded-User (and any the
     * client sent itself removed). Otherwise the answer: a redirect to the provider, the end of a sign-in, or 401.
     */
    public static RequestRoutingResponse check(SourceSystem ss, HttpRequest req) {
        Config c = ss.getSignIn();
        if (c == null || !c.enabled) return null;
        String path = LoginGuard.pathOf(req.uri());
        boolean secure = "https".equalsIgnoreCase(ss.getScheme());
        if (path.equals(PREFIX + "callback")) return callback(ss, c, req, secure);
        if (path.equals(PREFIX + "logout"))
            return new RequestRoutingResponse(200, "<!doctype html><meta charset=utf-8><title>Signed out</title><body style=\"font:16px system-ui;margin:15vh auto;max-width:30em;padding:0 1em\"><h1 style=\"font-size:20px\">You are signed out</h1><p><a href=\"/\">Sign in again</a></p>", "text/html; charset=utf-8")
                    .header("Set-Cookie", COOKIE + "=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : "")).header("Cache-Control", "no-store");
        req.headers().remove("X-Forwarded-Email").remove("X-Forwarded-User");      // only ours count
        if (HttpMethod.OPTIONS.equals(req.method()) || !c.covers(path)) return null;
        String[] who = session(ss, req.headers().get(HttpHeaderNames.COOKIE), System.currentTimeMillis());
        if (who != null) {
            req.headers().set("X-Forwarded-Email", who[0]).set("X-Forwarded-User", who[1]);
            return null;
        }
        if (!HttpMethod.GET.equals(req.method()) || !req.headers().get(HttpHeaderNames.ACCEPT, "").contains("text/html"))
            return LoginGuard.json(401, "Sign in to this site in a browser first.");
        return RequestRoutingResponse.later(() -> {
            try {
                String nonce = random(), verifier = random() + random(), state = state(ss, req.uri(), nonce, System.currentTimeMillis() + STATE_MS);
                String challenge = B64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
                String to = discovery(c.issuer).path("authorization_endpoint").asText() + "?response_type=code&scope=" + enc("openid email profile") + "&client_id=" + enc(c.clientId)
                        + "&redirect_uri=" + enc(redirectUri(ss)) + "&state=" + enc(state) + "&nonce=" + enc(nonce) + "&code_challenge=" + challenge + "&code_challenge_method=S256";
                return new RequestRoutingResponse(302, "", "text/plain").header("Location", to).header("Cache-Control", "no-store")
                        .header("Set-Cookie", NONCE + "=" + nonce + "." + verifier + "; Max-Age=" + STATE_MS / 1000 + "; Path=" + PREFIX + "; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : ""));
            } catch (Exception e) {
                LOG.warn("Sign-in for {}: can't reach the provider {}: {}", ss.getName(), c.issuer, e.toString());
                return page(503, "Sign-in isn't available right now", "The sign-in provider can't be reached. Try again in a moment.");
            }
        });
    }

    private static RequestRoutingResponse callback(SourceSystem ss, Config c, HttpRequest req, boolean secure) {
        Map<String, List<String>> q = new QueryStringDecoder(req.uri()).parameters();
        String code = first(q, "code"), stateParam = first(q, "state"), began = cookie(req.headers().get(HttpHeaderNames.COOKIE), NONCE);
        String nonce = began == null || began.indexOf('.') < 1 ? null : began.substring(0, began.indexOf('.')), verifier = nonce == null ? "" : began.substring(nonce.length() + 1);
        String back = stateParam == null || nonce == null ? null : returnTo(ss, stateParam, nonce, System.currentTimeMillis());
        if (first(q, "error") != null) return page(403, "Sign-in was cancelled", "The provider didn't sign you in. Go back and try again.");
        if (code == null || back == null) return page(400, "This sign-in link is no longer valid", "Open the site again to start over.");
        return RequestRoutingResponse.later(() -> {
            try {
                String form = "grant_type=authorization_code&code=" + enc(code) + "&redirect_uri=" + enc(redirectUri(ss)) + "&client_id=" + enc(c.clientId) + "&code_verifier=" + enc(verifier)
                        + "&client_secret=" + enc(AssistantSettings.decrypt(c.clientSecret.substring(ENC.length())));
                HttpResponse<String> r = HTTP.send(java.net.http.HttpRequest.newBuilder(URI.create(discovery(c.issuer).path("token_endpoint").asText())).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
                JsonNode token = r.statusCode() == 200 ? JSON.parse(r.body()) : null;
                String[] who = token == null ? null : identity(token.path("id_token").asText(""), c, nonce, System.currentTimeMillis());
                if (who == null) {
                    LOG.warn("Sign-in for {}: the provider's answer wasn't accepted (status {})", ss.getName(), r.statusCode());
                    return page(403, "Sign-in failed", "The provider's answer wasn't accepted. Try again; if it keeps failing, tell the site's administrator.");
                }
                if (!c.allows(who[0])) return page(403, "This account has no access", who[0] + " isn't on the list for this site. Sign in with another account, or ask the administrator.");
                long max = c.sessionHours * 3_600_000L;
                return new RequestRoutingResponse(302, "", "text/plain").header("Location", back).header("Cache-Control", "no-store")
                        .header("Set-Cookie", COOKIE + "=" + sessionCookie(ss, who[0], who[1], System.currentTimeMillis() + max) + "; Max-Age=" + max / 1000 + "; Path=/; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : ""));
            } catch (Exception e) {
                LOG.warn("Sign-in for {}: {}", ss.getName(), e.toString());
                return page(503, "Sign-in isn't available right now", "The sign-in provider can't be reached. Try again in a moment.");
            }
        });
    }

    // ------------------------------------------------------------------ the pieces

    /** {email, subject} from an ID token the provider just issued for this sign-in, or null. Its e-mail must be verified. */
    static String[] identity(String idToken, Config c, String nonce, long now) {
        String[] parts = idToken.split("\\.");
        if (parts.length != 3) return null;
        JsonNode t;
        try {
            t = JSON.parse(new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            return null;
        }
        if (t == null || !c.issuer.equals(t.path("iss").asText().replaceAll("/+$", "")) || t.path("exp").asLong() * 1000 < now || !nonce.equals(t.path("nonce").asText())) return null;
        JsonNode aud = t.path("aud");
        boolean ours = aud.isArray() ? aud.toString().contains("\"" + c.clientId + "\"") : c.clientId.equals(aud.asText());
        String email = t.path("email").asText("").trim(), sub = t.path("sub").asText("").trim();
        if (!ours || email.isEmpty() || sub.isEmpty() || t.has("email_verified") && !t.path("email_verified").asBoolean() || !email.matches("[^@\\s,;|]+@[^@\\s,;|]+")) return null;
        return new String[]{email, sub.replaceAll("[\\s|]", "")};
    }

    static String sessionCookie(SourceSystem ss, String email, String sub, long exp) {
        String who = B64.encodeToString((email + "|" + sub).getBytes(StandardCharsets.UTF_8));
        return who + "." + exp + "." + LoginGuard.sign("signin|" + ss.getId(), who, exp);
    }

    /** {email, subject} of a valid session cookie, or null. */
    static String[] session(SourceSystem ss, String cookieHeader, long now) {
        String v = cookie(cookieHeader, COOKIE);
        String[] p = v == null ? new String[0] : v.split("\\.");
        if (p.length != 3 || !p[1].matches("\\d{1,15}") || Long.parseLong(p[1]) < now) return null;
        if (!MessageDigest.isEqual(LoginGuard.sign("signin|" + ss.getId(), p[0], Long.parseLong(p[1])).getBytes(StandardCharsets.UTF_8), p[2].getBytes(StandardCharsets.UTF_8))) return null;
        String[] who = new String(Base64.getUrlDecoder().decode(p[0]), StandardCharsets.UTF_8).split("\\|", 2);
        return who.length == 2 ? who : null;
    }

    static String state(SourceSystem ss, String uri, String nonce, long exp) {
        String body = B64.encodeToString(uri.getBytes(StandardCharsets.UTF_8));
        return body + "." + exp + "." + LoginGuard.sign("signin-state|" + ss.getId() + "|" + nonce, body, exp);
    }

    /** Where to send the visitor after a sign-in that began in this browser, or null. Only ever a path on this site. */
    static String returnTo(SourceSystem ss, String state, String nonce, long now) {
        String[] p = state.split("\\.");
        if (p.length != 3 || !p[1].matches("\\d{1,15}") || Long.parseLong(p[1]) < now) return null;
        if (!MessageDigest.isEqual(LoginGuard.sign("signin-state|" + ss.getId() + "|" + nonce, p[0], Long.parseLong(p[1])).getBytes(StandardCharsets.UTF_8), p[2].getBytes(StandardCharsets.UTF_8))) return null;
        String uri = new String(Base64.getUrlDecoder().decode(p[0]), StandardCharsets.UTF_8);
        return uri.startsWith("/") && !uri.startsWith("//") && !uri.contains("\\") && !uri.startsWith(PREFIX) ? uri : "/";
    }

    static String redirectUri(SourceSystem ss) {
        boolean https = "https".equalsIgnoreCase(ss.getScheme());
        String port = ss.getPort() == null || ss.getPort().isBlank() || ss.getPort().equals(https ? "443" : "80") ? "" : ":" + ss.getPort();
        return (https ? "https://" : "http://") + ss.getHost().split(":")[0] + port + PREFIX + "callback";
    }

    private record Found(JsonNode doc, long at) {}

    private static final Map<String, Found> DISCOVERED = new ConcurrentHashMap<>();

    private static JsonNode discovery(String issuer) throws Exception {
        Found f = DISCOVERED.get(issuer);
        if (f != null && System.currentTimeMillis() - f.at < DISCOVERY_MS) return f.doc;
        HttpResponse<String> r = HTTP.send(java.net.http.HttpRequest.newBuilder(URI.create(issuer + "/.well-known/openid-configuration")).timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        JsonNode doc = r.statusCode() == 200 ? JSON.parse(r.body()) : null;
        if (doc == null || doc.path("authorization_endpoint").asText("").isEmpty() || doc.path("token_endpoint").asText("").isEmpty()) throw new IllegalStateException("no OpenID configuration at " + issuer);
        boolean local = issuer.startsWith("http://");
        for (String e : List.of("authorization_endpoint", "token_endpoint")) if (!local && !doc.path(e).asText().startsWith("https://")) throw new IllegalStateException(e + " isn't https");
        DISCOVERED.put(issuer, new Found(doc, System.currentTimeMillis()));
        return doc;
    }

    private static String cookie(String header, String name) {
        if (header == null) return null;
        for (Cookie ck : ServerCookieDecoder.LAX.decode(header)) if (name.equals(ck.name())) return ck.value();
        return null;
    }

    private static String first(Map<String, List<String>> q, String name) {
        List<String> v = q.get(name);
        return v == null || v.isEmpty() || v.get(0).isEmpty() ? null : v.get(0);
    }

    private static String random() {
        byte[] b = new byte[18];
        RANDOM.nextBytes(b);
        return B64.encodeToString(b);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static RequestRoutingResponse page(int status, String title, String text) {
        String safe = text.replace("&", "&amp;").replace("<", "&lt;");
        return new RequestRoutingResponse(status, "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width\"><title>" + title + "</title><body style=\"font:16px system-ui;margin:15vh auto;max-width:30em;padding:0 1em\"><h1 style=\"font-size:20px\">"
                + title + "</h1><p>" + safe + "</p>", "text/html; charset=utf-8").header("Cache-Control", "no-store");
    }
}
