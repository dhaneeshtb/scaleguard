package com.scaleguard.server.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.assistant.AssistantSettings;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.utils.JSON;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

/**
 * A bot check in front of any route or some of its paths: the short puzzle login protection uses, or a CAPTCHA from
 * Turnstile, hCaptcha or reCAPTCHA. Off unless a route turns it on (docs/BOT_CHECK.md).
 *
 * <p>The CAPTCHA keys are one gateway setting, so the secret never appears in a route, its history or an export:
 * <pre>
 * GET    /botcheck   {"provider":"turnstile","siteKey":"...","secretSaved":true}
 * POST   /botcheck   {"provider":"turnstile","siteKey":"...","secret":"..."}   an empty secret keeps the saved one
 * DELETE /botcheck   removes them; routes that ask for a CAPTCHA use the puzzle
 * </pre>
 */
public final class BotCheck implements RequestRoute {
    private static final Logger LOG = LoggerFactory.getLogger(BotCheck.class);
    public static final String OUTCOME = "bot_check";
    static final String COOKIE = "sg_human", ANSWER = "X-ScaleGuard-Check", PROPERTY = "botcheck.captcha";
    private static final int MAX_ANSWER = 16_384;
    private static final long REFRESH_MS = 15_000;

    /** A route's settings; stored in the route's JSON. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Config {
        public boolean enabled;
        /** "puzzle" or "captcha". */
        public String type = "puzzle";
        /** Paths to check, like login protection's; blank = the whole route. */
        public String paths;
        /** Paths that are never checked, for APIs, webhooks and mobile apps. */
        public String except;

        private transient volatile String compiledSrc;
        private transient volatile List<Pattern> on, off;

        boolean covers(String path) {
            String src = paths + "|" + except;
            if (!src.equals(compiledSrc)) {
                on = LoginGuard.patterns(paths);
                off = LoginGuard.patterns(except);
                compiledSrc = src;
            }
            if (path.startsWith("/.well-known/")) return false;      // certificates, app links: only ever read by programs
            if (path.equals("/robots.txt") || path.equals("/llms.txt") || path.equals("/llms-full.txt") || path.equals("/ads.txt") || path.startsWith("/sitemap") && path.endsWith(".xml"))
                return false;      // what crawlers read to find the pages
            for (Pattern p : off) if (p.matcher(path).matches()) return false;
            if (on.isEmpty()) return true;
            for (Pattern p : on) if (p.matcher(path).matches()) return true;
            return false;
        }

        public String problem() {
            if (!enabled) return null;
            if (!"puzzle".equals(type) && !"captcha".equals(type)) return "The bot check must be puzzle or captcha.";
            for (String p : LoginGuard.split(paths + " " + except)) if (p.contains("?") || p.contains("#")) return "Bot check paths are paths only, without ? or #: " + p;
            return null;
        }
    }

    // ------------------------------------------------------------------ providers and keys

    enum Provider {
        TURNSTILE("https://challenges.cloudflare.com/turnstile/v0/api.js", "https://challenges.cloudflare.com/turnstile/v0/siteverify", "cf-turnstile"),
        HCAPTCHA("https://js.hcaptcha.com/1/api.js", "https://api.hcaptcha.com/siteverify", "h-captcha"),
        RECAPTCHA("https://www.google.com/recaptcha/api.js", "https://www.google.com/recaptcha/api/siteverify", "g-recaptcha");

        final String script, verify, css;

        Provider(String script, String verify, String css) {
            this.script = script;
            this.verify = verify;
            this.css = css;
        }

        static Provider of(String s) {
            for (Provider p : values()) if (p.name().equalsIgnoreCase(s)) return p;
            return null;
        }
    }

    /** {@code secret} is encrypted. */
    record Keys(Provider provider, String siteKey, String secret) {}

    private static volatile Keys keys;
    private static volatile long loadedAt;

    /** Read again now and then, so a change made on another node of the cluster arrives here too. */
    /** Whether CAPTCHA keys are saved; without them a route that asks for a CAPTCHA shows the puzzle. */
    public static boolean captchaReady() {
        return keys() != null;
    }

    private static Keys keys() {
        long now = System.currentTimeMillis(), last = loadedAt;
        if (now - last > REFRESH_MS) {
            loadedAt = now;
            if (last == 0) load();
            else Thread.ofVirtual().name("sg-botcheck-keys").start(BotCheck::load);
        }
        return keys;
    }

    private static void load() {
        try {
            List<SystemProperty> rows = SystemPropertyDB.getInstance().readItems("id", List.of(PROPERTY));
            JsonNode n = rows.isEmpty() ? null : JSON.parse(rows.get(0).getValue());
            Provider p = n == null ? null : Provider.of(n.path("provider").asText());
            keys = p == null ? null : new Keys(p, n.path("siteKey").asText(), n.path("secret").asText());
        } catch (Exception e) {
            LOG.warn("Couldn't read the CAPTCHA keys: {}", e.toString());      // the ones already known stay
        }
    }

    // ------------------------------------------------------------------ requests

    /** Checks a request on a route; null when it may go on. Runs after the rate limit, as an answer costs a call to the provider. */
    public static RequestRoutingResponse check(SourceSystem ss, String ip, HttpRequest req) {
        Config c = ss.getBotCheck();
        if (c == null || !c.enabled || HttpMethod.OPTIONS.equals(req.method())      // CORS preflights carry no cookies
                || !c.covers(LoginGuard.pathOf(req.uri())) || AccessLists.get().isExempt(ip)
                || com.scaleguard.server.analytics.Crawlers.verifiedSearchEngine(ip, req.headers().get(HttpHeaderNames.USER_AGENT))) return null;      // a site must not leave search results because of this check
        Keys k = "captcha".equals(c.type) ? keys() : null;
        if (k == null ? LoginGuard.passed(ss, ip, req) : passed(ss, ip, req)) return null;
        boolean secure = "https".equalsIgnoreCase(ss.getScheme());
        if (k != null && HttpMethod.POST.equals(req.method()) && req.headers().contains(ANSWER) && req instanceof FullHttpRequest full)
            return answer(ss, ip, k, full, secure);
        if (HttpMethod.GET.equals(req.method()) && req.headers().get(HttpHeaderNames.ACCEPT, "").contains("text/html"))
            // 403, not 200: a crawler or cache must not take this for the page
            return new RequestRoutingResponse(403, k == null ? LoginGuard.challengePage(ss, ip, secure) : page(k), "text/html; charset=utf-8")
                    .header("Cache-Control", "no-store");
        return LoginGuard.json(403, "Open this site in a browser first (bot check).");
    }

    private static boolean passed(SourceSystem ss, String ip, HttpRequest req) {
        String header = req.headers().get(HttpHeaderNames.COOKIE);
        if (header == null) return false;
        for (Cookie ck : ServerCookieDecoder.LAX.decode(header)) if (COOKIE.equals(ck.name()) && valid(ss, ip, ck.value(), System.currentTimeMillis())) return true;
        return false;
    }

    /** "exp.sig"; signed for its own purpose, so solving the puzzle doesn't count as a CAPTCHA. */
    static String cookie(SourceSystem ss, String ip, long exp) {
        return exp + "." + LoginGuard.sign("captcha|" + ss.getId(), ip, exp);
    }

    static boolean valid(SourceSystem ss, String ip, String value, long now) {
        if (value == null || !value.matches("\\d{1,15}\\..{1,100}")) return false;
        long exp = Long.parseLong(value.substring(0, value.indexOf('.')));
        return exp >= now && MessageDigest.isEqual(cookie(ss, ip, exp).getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8));
    }

    private static final Semaphore VERIFYING = new Semaphore(64);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static RequestRoutingResponse answer(SourceSystem ss, String ip, Keys k, FullHttpRequest req, boolean secure) {
        if (req.content().readableBytes() > MAX_ANSWER || !req.content().isReadable()) return LoginGuard.json(400, "No CAPTCHA answer.");
        String token = req.content().toString(StandardCharsets.UTF_8);
        if (!VERIFYING.tryAcquire()) return LoginGuard.json(503, "Too many checks at once. Try again in a moment.");
        return RequestRoutingResponse.later(() -> {
            try {
                String form = "secret=" + URLEncoder.encode(AssistantSettings.decrypt(k.secret()), StandardCharsets.UTF_8)
                        + "&response=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
                String url = System.getProperty("scaleguard.captcha.verifyUrl", k.provider().verify);
                HttpResponse<String> r = HTTP.send(java.net.http.HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
                JsonNode n = JSON.parse(r.body());
                if (n == null || !n.path("success").asBoolean(false)) {
                    if (n != null && n.path("error-codes").toString().contains("secret")) LOG.warn("{} refused the saved CAPTCHA secret", k.provider());
                    return LoginGuard.json(403, "The check failed. Please try again.");
                }
                long max = LoginGuard.COOKIE_MS;
                return LoginGuard.json(200, "ok").header("Set-Cookie", COOKIE + "=" + cookie(ss, ip, System.currentTimeMillis() + max)
                        + "; Max-Age=" + max / 1000 + "; Path=/; HttpOnly; SameSite=Lax" + (secure ? "; Secure" : ""));
            } catch (Exception e) {
                LOG.warn("Couldn't check a CAPTCHA answer with {}: {}", k.provider(), e.toString());
                return LoginGuard.json(503, "The check isn't available right now. Please try again.");
            } finally {
                VERIFYING.release();
            }
        });
    }

    static String page(Keys k) {
        return PAGE.replace("%SCRIPT%", k.provider().script).replace("%CSS%", k.provider().css).replace("%KEY%", k.siteKey()).replace("%ANSWER%", ANSWER);
    }

    private static final String PAGE = """
            <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta name="robots" content="noindex"><title>Checking you're not a robot…</title>
            <style>body{font-family:system-ui,sans-serif;display:grid;place-items:center;min-height:90vh;margin:0;color:#334155;background:#f8fafc}
            main{text-align:center;padding:16px}p{color:#64748b;font-size:14px}#w{display:grid;place-items:center;min-height:78px}</style></head>
            <body><main><h1 style="font-size:20px">Checking you're not a robot</h1><p id="m" role="status">This keeps the site safe from bots.</p>
            <div id="w"><div class="%CSS%" data-sitekey="%KEY%" data-callback="done"></div></div>
            <noscript><p>Please turn on JavaScript to continue.</p></noscript></main>
            <script>
            function done(t){var m=document.getElementById("m");m.textContent="One moment…";
            fetch(location.href,{method:"POST",credentials:"same-origin",headers:{"%ANSWER%":"captcha","Content-Type":"text/plain"},body:t}).then(function(r){
            if(r.ok){location.reload();return}
            return r.json().then(function(j){fail(j.message)})}).catch(function(){fail("Couldn't reach the site.")})}
            function fail(t){document.getElementById("m").textContent=t;setTimeout(function(){location.reload()},3000)}
            </script><script src="%SCRIPT%" async defer></script></body></html>
            """;

    // ------------------------------------------------------------------ admin API

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        if ("post".equalsIgnoreCase(method)) {
            JsonNode in = JSON.parse(body);
            Provider p = in == null ? null : Provider.of(in.path("provider").asText());
            if (p == null) return LoginGuard.json(400, "The provider must be turnstile, hcaptcha or recaptcha.");
            String site = in.path("siteKey").asText("").trim(), secret = in.path("secret").asText("").trim();
            if (!site.matches("[A-Za-z0-9_-]{10,200}")) return LoginGuard.json(400, "That isn't a site key.");
            load();
            Keys old = keys;
            if (secret.isEmpty() && (old == null || old.provider() != p)) return LoginGuard.json(400, "Enter the secret key.");
            if (secret.length() > 500) return LoginGuard.json(400, "That isn't a secret key.");
            save(JSON.object().put("provider", p.name().toLowerCase(java.util.Locale.ROOT)).put("siteKey", site)
                    .put("secret", secret.isEmpty() ? old.secret() : AssistantSettings.encrypt(secret)));
        } else if ("delete".equalsIgnoreCase(method)) {
            save(JSON.object());
        } else if (!"get".equalsIgnoreCase(method)) return RequestRoutingResponse.response(405, "{}");
        load();
        Keys k = keys;
        return RequestRoutingResponse.succes(JSON.toString(k == null ? Map.of("secretSaved", false)
                : Map.of("provider", k.provider().name().toLowerCase(java.util.Locale.ROOT), "siteKey", k.siteKey(), "secretSaved", true)));
    }

    private static void save(ObjectNode value) throws Exception {
        SystemProperty row = new SystemProperty();
        row.setId(PROPERTY);
        row.setName(PROPERTY);
        row.setGroupname("botcheck");
        row.setValue(value.toString());
        row.setMts(System.currentTimeMillis());
        row.setUts(row.getMts());
        SystemPropertyDB.getInstance().save(List.of(row));
    }
}
