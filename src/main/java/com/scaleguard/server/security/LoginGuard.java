package com.scaleguard.server.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.scaleguard.server.analytics.GeoIp;
import com.scaleguard.server.http.auth.AuthUtils;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.SourceSystem;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.cookie.Cookie;
import io.netty.handler.codec.http.cookie.ServerCookieDecoder;
import io.netty.util.AttributeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Per-route login protection, for apps that keep their own sign-in: brute-force slow-down, automatic bans, a bot
 * check and country rules on the login paths, and webhook alerts. Off unless a route turns it on (docs/LOGIN_PROTECTION.md).
 * Counters live on each node; bans go on the gateway blocklist, which every node shares.
 */
public final class LoginGuard {
    private static final Logger LOG = LoggerFactory.getLogger(LoginGuard.class);
    public static final String OUTCOME = "login_guard";
    static final String COOKIE = "sg_login_ok";
    static final String WORK = "0000";                 // leading hex zeros the browser's proof of work must find (16 bits)
    static final long COOKIE_MS = 12 * 3600_000L;
    private static final int MAX_TRACKED = 100_000;

    private LoginGuard() {}

    /** A route's settings; stored in the route's JSON. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Config {
        public boolean enabled;
        /** Login paths, comma or space separated: "/login" covers /login and /login/…; "*" matches anything ("/api/*&#47;auth"). */
        public String paths;
        /** Backend answers that count as a failed sign-in. */
        public String failStatuses = "401,403";
        /** Failures from one IP within the window before its sign-ins get 429 until the window ends; 0 = off. */
        public int maxFailures = 5;
        public int windowMinutes = 10;
        /** Failures from one IP within the window before it's blocked on every route; 0 = off. */
        public int banAfter = 20;
        public int banMinutes = 60;
        /** Firewall blocks from one IP on this route within the window before it's blocked; 0 = off. */
        public int wafBanAfter = 0;
        /** Browser check (a short proof of work) before the login paths. */
        public boolean challenge;
        /** ISO country codes for the login paths, e.g. "IN, AE"; blank = any country. */
        public String countries;
        /** "allow": only those countries; "deny": all but those. */
        public String countryMode = "allow";
        /** Slack, Teams, Discord or any URL taking a JSON POST; blank = no alerts. */
        public String alertWebhook;

        private transient volatile String compiledSrc;
        private transient volatile List<Pattern> compiledPaths;
        private transient volatile Set<Integer> compiledStatuses;
        private transient volatile Set<String> compiledCountries;

        private void compile() {
            String src = paths + "|" + failStatuses + "|" + countries;
            if (src.equals(compiledSrc)) return;
            List<Pattern> ps = patterns(paths);
            Set<Integer> st = new HashSet<>();
            for (String s : split(failStatuses)) try { st.add(Integer.parseInt(s)); } catch (NumberFormatException ignored) { }
            Set<String> cc = new HashSet<>();
            for (String c : split(countries)) cc.add(c.toUpperCase(Locale.ROOT));
            compiledPaths = ps; compiledStatuses = st; compiledCountries = cc; compiledSrc = src;
        }

        boolean isLoginPath(String path) {
            compile();
            for (Pattern p : compiledPaths) if (p.matcher(path).matches()) return true;
            return false;
        }

        boolean failedStatus(int status) { compile(); return compiledStatuses.contains(status); }

        Set<String> countrySet() { compile(); return compiledCountries; }

        long windowMs() { return Math.max(1, windowMinutes) * 60_000L; }

        /** A reason the settings can't be saved, or null. */
        public String problem() {
            if (!enabled) return null;
            if (split(paths).isEmpty() && wafBanAfter <= 0) return "Enter the login paths to protect, like /login.";
            for (String p : split(paths)) if (p.contains("?") || p.contains("#")) return "Login paths are paths only, without ? or #: " + p;
            for (String s : split(failStatuses)) if (!s.matches("[1-5]\\d\\d")) return "Not an HTTP status: " + s;
            for (String c : split(countries)) if (!c.matches("[A-Za-z]{2}")) return "Use two-letter country codes (IN, US, AE): " + c;
            if (!"allow".equals(countryMode) && !"deny".equals(countryMode)) return "Country rule must be allow or deny.";
            if (maxFailures < 0 || banAfter < 0 || wafBanAfter < 0) return "Limits can't be negative.";
            if (windowMinutes < 1 || windowMinutes > 1440) return "The window must be 1 to 1440 minutes.";
            if (banMinutes < 1 || banMinutes > 43_200) return "A ban must last 1 minute to 30 days.";
            if (alertWebhook != null && !alertWebhook.isBlank() && !alertWebhook.trim().matches("(?i)https?://\\S+"))
                return "The alert webhook must be an http:// or https:// URL.";
            return null;
        }
    }

    /** "/login" covers /login and /login/…; "*" matches anything. */
    static List<Pattern> patterns(String paths) {
        List<Pattern> out = new ArrayList<>();
        for (String p : split(paths)) {
            String path = p.startsWith("/") ? p : "/" + p;
            String re = Pattern.quote(path).replace("*", "\\E.*\\Q");
            out.add(Pattern.compile(path.contains("*") ? re : re + "(/.*)?"));
        }
        return out;
    }

    static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) for (String p : s.split("[,\\s]+")) if (!p.isBlank()) out.add(p.trim());
        return out;
    }

    static Config of(SourceSystem ss) {
        Config c = ss == null ? null : ss.getLoginGuard();
        return c != null && c.enabled ? c : null;
    }

    /** What the gateway does with a request: null = let it through. */
    public record Refusal(RequestRoutingResponse response, String reason) {}

    // ------------------------------------------------------------------ counters

    private static final class Counter {
        long windowStart, bannedUntil;
        int failures, wafHits;
    }

    private static final Map<String, Counter> counters = new ConcurrentHashMap<>();

    private static Counter counter(SourceSystem ss, String ip, long now, long windowMs) {
        if (counters.size() > MAX_TRACKED) counters.values().removeIf(c -> now - c.windowStart > 24 * 3600_000L);
        Counter c = counters.computeIfAbsent(ss.getId() + "|" + ip, k -> new Counter());
        synchronized (c) {
            if (now - c.windowStart > windowMs) { c.windowStart = now; c.failures = 0; c.wafHits = 0; }
        }
        return c;
    }

    static int failures(SourceSystem ss, String ip) {
        Counter c = counters.get(ss.getId() + "|" + ip);
        if (c == null) return 0;
        synchronized (c) { return c.failures; }
    }

    // ------------------------------------------------------------------ request side

    /** Checks a request on a protected route; null when it may go on. */
    public static Refusal check(SourceSystem ss, String ip, HttpRequest req) {
        Config c = of(ss);
        if (c == null) return null;
        String path = pathOf(req.uri());
        if (!c.isLoginPath(path)) return null;

        Set<String> cc = c.countrySet();
        if (!cc.isEmpty()) {
            String country = GeoIp.countryOf(ip);   // null until looked up: let through rather than lock people out
            if (country != null && cc.contains(country) != "allow".equals(c.countryMode)) {
                return new Refusal(json(403, "Signing in from your country (" + country + ") isn't allowed here."), "country " + country);
            }
        }

        if (c.maxFailures > 0) {
            long now = System.currentTimeMillis();
            Counter k = counter(ss, ip, now, c.windowMs());
            int failures; long start;
            synchronized (k) { failures = k.failures; start = k.windowStart; }
            if (failures >= c.maxFailures) {
                failed(ss, c, ip);   // still trying while slowed down: counts toward the block
                long wait = Math.max(1, (start + c.windowMs() - now) / 1000);
                return new Refusal(json(429, "Too many failed sign-ins. Try again in " + minutes(wait) + ".")
                        .header("Retry-After", String.valueOf(wait)), "slowed");
            }
        }

        if (c.challenge && !passed(ss, ip, req)) {
            String accept = req.headers().get(HttpHeaderNames.ACCEPT, "");
            if (HttpMethod.GET.equals(req.method()) && accept.contains("text/html")) {
                boolean secure = "https".equalsIgnoreCase(ss.getScheme());
                RequestRoutingResponse r = new RequestRoutingResponse(200, challengePage(ss, ip, secure), "text/html; charset=utf-8");
                return new Refusal(r.header("Cache-Control", "no-store"), "challenge");
            }
            return new Refusal(json(403, "Open this sign-in page in a browser first (bot check)."), "challenge");
        }
        return null;
    }

    static String pathOf(String uri) {
        if (uri == null) return "/";
        int i = uri.indexOf("://");
        if (i >= 0) { int s = uri.indexOf('/', i + 3); uri = s < 0 ? "/" : uri.substring(s); }
        int q = uri.indexOf('?');
        if (q >= 0) uri = uri.substring(0, q);
        int h = uri.indexOf('#');
        return h >= 0 ? uri.substring(0, h) : uri;
    }

    private static String minutes(long s) {
        long m = (s + 59) / 60;
        return m <= 1 ? "a minute" : m + " minutes";
    }

    static RequestRoutingResponse json(int status, String message) {
        String safe = new String(com.fasterxml.jackson.core.io.JsonStringEncoder.getInstance().quoteAsString(message));
        return new RequestRoutingResponse(status, "{\"message\":\"" + safe + "\"}").header("Cache-Control", "no-store");
    }

    // ------------------------------------------------------------------ response side

    /** A proxied request on a protected route; queued so its response can be matched to it (HTTP/1.1 answers in order). */
    public record Attempt(SourceSystem route, String ip, boolean login) {}

    private static final AttributeKey<ArrayDeque<Attempt>> PENDING = AttributeKey.valueOf("sg.login.pending");

    /** The attempt for a request on a protected route, or null for routes without login protection. */
    public static Attempt attempt(SourceSystem ss, String ip, Object msg) {
        Config c = of(ss);
        if (c == null) return null;
        return new Attempt(ss, ip, msg instanceof HttpRequest r && c.isLoginPath(pathOf(r.uri())));
    }

    public static void expect(Channel outbound, Attempt a) {
        if (a == null || outbound == null) return;
        ArrayDeque<Attempt> q = outbound.attr(PENDING).get();
        if (q == null) outbound.attr(PENDING).set(q = new ArrayDeque<>(2));
        q.add(a);
    }

    public static void withdraw(Channel outbound, Attempt a) {
        ArrayDeque<Attempt> q = a == null || outbound == null ? null : outbound.attr(PENDING).get();
        if (q != null) q.remove(a);
    }

    /** The backend answered; counts a failed sign-in. */
    public static void response(Channel outbound, int status) {
        ArrayDeque<Attempt> q = outbound.attr(PENDING).get();
        Attempt a = q == null ? null : q.poll();
        if (a == null || !a.login()) return;
        Config c = of(a.route());
        if (c != null && c.failedStatus(status)) failed(a.route(), c, a.ip());
    }

    static void failed(SourceSystem ss, Config c, String ip) {
        long now = System.currentTimeMillis();
        Counter k = counter(ss, ip, now, c.windowMs());
        int n;
        synchronized (k) { n = ++k.failures; }
        if (c.maxFailures > 0 && n == c.maxFailures)
            alert(ss, c, "slowed", ip, n + " failed sign-ins from " + ip + " on " + label(ss) + "; its sign-ins get 429 for up to "
                    + c.windowMinutes + " min.");
        if (c.banAfter > 0 && n >= c.banAfter) ban(ss, c, k, ip, n + " failed sign-ins");
    }

    /** The firewall refused a request on this route. */
    public static void wafBlocked(SourceSystem ss, String ip) {
        Config c = of(ss);
        if (c == null || c.wafBanAfter <= 0) return;
        Counter k = counter(ss, ip, System.currentTimeMillis(), c.windowMs());
        int n;
        synchronized (k) { n = ++k.wafHits; }
        if (n >= c.wafBanAfter) ban(ss, c, k, ip, n + " firewall blocks");
    }

    private static void ban(SourceSystem ss, Config c, Counter k, String ip, String why) {
        long now = System.currentTimeMillis();
        synchronized (k) {
            if (k.bannedUntil > now) return;   // once per ban
            k.bannedUntil = now + c.banMinutes * 60_000L;
        }
        if (AccessLists.get().isExempt(ip)) return;   // never ban an address on the exempt list
        String note = "Auto-banned: " + why + " in " + c.windowMinutes + " min on " + label(ss);
        Thread.ofVirtual().name("sg-login-ban").start(() -> {
            try {
                AccessLists.get().add(AccessLists.BLOCKED, ip, note, c.banMinutes * 60L);
                LOG.info("{} ({}), blocked for {} min", ip, note, c.banMinutes);
            } catch (Exception e) {
                LOG.warn("Couldn't auto-ban {}: {}", ip, e.toString());
                return;
            }
            alert(ss, c, "banned", ip, ip + " blocked on every route for " + c.banMinutes + " min: " + why + " in "
                    + c.windowMinutes + " min on " + label(ss) + ".");
        });
    }

    static String label(SourceSystem ss) {
        return ss.getName() != null && !ss.getName().isBlank() ? ss.getName() : ss.getHost();
    }

    private static void alert(SourceSystem ss, Config c, String event, String ip, String text) {
        if (c.alertWebhook == null || c.alertWebhook.isBlank()) return;
        String country = GeoIp.countryOf(ip);
        Map<String, String> fields = new java.util.LinkedHashMap<>(Map.of("event", "login." + event, "route", label(ss), "ip", ip));
        if (country != null) fields.put("country", country);
        Alerts.send(c.alertWebhook.trim(), ss.getId(), fields, "ScaleGuard: " + text);
    }

    // ------------------------------------------------------------------ bot check

    private static volatile byte[] key;

    private static byte[] key() {
        byte[] k = key;
        return k != null ? k : (key = AuthUtils.derivedKey("login-guard-challenge"));
    }

    static String sign(SourceSystem ss, String ip, long exp) {
        return sign(ss.getId(), ip, exp);
    }

    static String sign(String purpose, String ip, long exp) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key(), "HmacSHA256"));
            byte[] s = m.doFinal((purpose + "|" + ip + "|" + exp).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String sha256Hex(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(64);
            for (byte x : d) b.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
            return b.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The cookie value is "exp.nonce.sig": signed for this route and IP, and sha256(sig.nonce) starts with WORK. */
    static boolean valid(SourceSystem ss, String ip, String value, long now) {
        if (value == null) return false;
        String[] p = value.split("\\.");
        if (p.length != 3 || p[1].length() > 20) return false;
        long exp;
        try { exp = Long.parseLong(p[0]); } catch (NumberFormatException e) { return false; }
        if (exp < now || exp > now + COOKIE_MS + 60_000) return false;
        if (!MessageDigest.isEqual(sign(ss, ip, exp).getBytes(StandardCharsets.UTF_8), p[2].getBytes(StandardCharsets.UTF_8))) return false;
        return sha256Hex(p[2] + "." + p[1]).startsWith(WORK);
    }

    static boolean passed(SourceSystem ss, String ip, HttpRequest req) {
        String header = req.headers().get(HttpHeaderNames.COOKIE);
        if (header == null) return false;
        long now = System.currentTimeMillis();
        for (Cookie ck : ServerCookieDecoder.LAX.decode(header)) if (COOKIE.equals(ck.name()) && valid(ss, ip, ck.value(), now)) return true;
        return false;
    }

    static String challengePage(SourceSystem ss, String ip, boolean secure) {
        long exp = System.currentTimeMillis() + COOKIE_MS;
        String sig = sign(ss, ip, exp);
        return CHALLENGE_HTML.replace("%EXP%", String.valueOf(exp)).replace("%SIG%", sig).replace("%WORK%", WORK)
                .replace("%MAXAGE%", String.valueOf(COOKIE_MS / 1000)).replace("%SECURE%", secure ? "; Secure" : "");
    }

    // A self-contained SHA-256 (crypto.subtle is missing on plain-http pages) and a nonce search; then the page reloads.
    private static final String CHALLENGE_HTML = """
            <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta name="robots" content="noindex"><title>Checking your browser…</title>
            <style>body{font-family:system-ui,sans-serif;display:grid;place-items:center;min-height:90vh;color:#334155;background:#f8fafc}
            div{text-align:center}p{color:#64748b;font-size:14px}</style></head>
            <body><div><h1 style="font-size:20px">Checking your browser…</h1><p>This takes a moment and keeps the site safe from bots.</p>
            <noscript><p>Please turn on JavaScript to continue.</p></noscript></div>
            <script>
            (function(){
            var K=[1116352408,1899447441,3049323471,3921009573,961987163,1508970993,2453635748,2870763221,3624381080,310598401,607225278,1426881987,1925078388,2162078206,2614888103,3248222580,3835390401,4022224774,264347078,604807628,770255983,1249150122,1555081692,1996064986,2554220882,2821834349,2952996808,3210313671,3336571891,3584528711,113926993,338241895,666307205,773529912,1294757372,1396182291,1695183700,1986661051,2177026350,2456956037,2730485921,2820302411,3259730800,3345764771,3516065817,3600352804,4094571909,275423344,430227734,506948616,659060556,883997877,958139571,1322822218,1537002063,1747873779,1955562222,2024104815,2227730452,2361852424,2428436474,2756734187,3204031479,3329325298];
            function sha(s){var b=unescape(encodeURIComponent(s)),l=b.length,w=[],i,j,H=[1779033703,3144134277,1013904242,2773480762,1359893119,2600822924,528734635,1541459225];
            for(i=0;i<l;i++)w[i>>2]|=b.charCodeAt(i)<<(24-(i%4)*8);w[l>>2]|=0x80<<(24-(l%4)*8);var n=((l+8)>>6)*16+16;for(i=(l>>2)+1;i<n;i++)w[i]=w[i]|0;w[n-1]=l*8;
            function r(x,y){return(x>>>y)|(x<<(32-y))}
            for(i=0;i<n;i+=16){var W=w.slice(i,i+16),a=H[0],c=H[1],d=H[2],e=H[3],f=H[4],g=H[5],h=H[6],k=H[7];
            for(j=0;j<64;j++){if(j>=16){var x=W[j-15],y=W[j-2];W[j]=(W[j-16]+(r(x,7)^r(x,18)^(x>>>3))+W[j-7]+(r(y,17)^r(y,19)^(y>>>10)))|0}
            var t1=(k+(r(f,6)^r(f,11)^r(f,25))+((f&g)^(~f&h))+K[j]+W[j])|0,t2=((r(a,2)^r(a,13)^r(a,22))+((a&c)^(a&d)^(c&d)))|0;
            k=h;h=g;g=f;f=(e+t1)|0;e=d;d=c;c=a;a=(t1+t2)|0}
            H[0]=(H[0]+a)|0;H[1]=(H[1]+c)|0;H[2]=(H[2]+d)|0;H[3]=(H[3]+e)|0;H[4]=(H[4]+f)|0;H[5]=(H[5]+g)|0;H[6]=(H[6]+h)|0;H[7]=(H[7]+k)|0}
            var o="";for(i=0;i<8;i++)o+=("00000000"+(H[i]>>>0).toString(16)).slice(-8);return o}
            var sig="%SIG%",n=0;
            function step(){for(var i=0;i<5000;i++,n++){if(sha(sig+"."+n).indexOf("%WORK%")===0){
            document.cookie="sg_login_ok=%EXP%."+n+"."+sig+"; Max-Age=%MAXAGE%; Path=/; SameSite=Lax%SECURE%";location.reload();return}}setTimeout(step,0)}
            step()})();
            </script></body></html>
            """;
}
