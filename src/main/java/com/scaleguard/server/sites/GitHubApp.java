package com.scaleguard.server.sites;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.server.http.utils.AppProperties;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The user's own private GitHub App. It is registered from the admin UI with GitHub's app manifest flow, so there is no
 * token to paste and no ScaleGuard-wide secret; the user picks the repositories it may see when installing it.
 */
final class GitHubApp {

    /** Saved as {@code sites.github}. Never returned by the admin API. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class Config {
        public long id;
        public String owner;
        public String url;
        public String pem;
        public String webhookSecret;
        public boolean webhook;
    }

    static final class ApiException extends IOException {
        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    // redirects are followed by hand: the download link is on another host, which must not get the token
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

    private record Token(String value, long until) {}

    final Config config;
    private final PrivateKey key;
    private final Map<Long, Token> tokens = new ConcurrentHashMap<>();
    private final Map<String, Long> installations = new ConcurrentHashMap<>();

    GitHubApp(Config c) throws Exception {
        config = c;
        try (org.bouncycastle.openssl.PEMParser p = new org.bouncycastle.openssl.PEMParser(new java.io.StringReader(c.pem))) {
            Object o = p.readObject();
            var conv = new org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter();
            key = o instanceof org.bouncycastle.openssl.PEMKeyPair kp ? conv.getPrivateKey(kp.getPrivateKeyInfo())
                    : conv.getPrivateKey((org.bouncycastle.asn1.pkcs.PrivateKeyInfo) o);
        }
    }

    /** Both can point to GitHub Enterprise Server. */
    private static String prop(String name, String dflt) {
        Object v = AppProperties.get(name);
        return v == null || String.valueOf(v).isBlank() ? dflt : String.valueOf(v).replaceAll("/+$", "");
    }

    static String web() {
        return prop("scaleguard.sites.githubUrl", "https://github.com");
    }

    private static String api() {
        return prop("scaleguard.sites.githubApi", "https://api.github.com");
    }

    // ------------------------------------------------------------------ connecting

    /** What the browser posts to GitHub to register the app. */
    static Map<String, Object> manifest(String returnUrl, String apiUrl, String org) {
        URI back = URI.create(returnUrl), gateway = URI.create(apiUrl);
        if (!isWeb(back) || !isWeb(gateway)) throw new IllegalArgumentException("invalid address");
        if (org != null && !org.isBlank() && !org.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("invalid organization name");
        Map<String, Object> m = new LinkedHashMap<>();
        String name = "ScaleGuard " + back.getHost();
        m.put("name", (name.length() > 28 ? name.substring(0, 28).trim() : name) + " " + UUID.randomUUID().toString().substring(0, 4));   // names are unique on GitHub, 34 characters
        m.put("url", back.getScheme() + "://" + back.getRawAuthority());
        m.put("redirect_url", returnUrl);
        m.put("setup_url", returnUrl);
        m.put("public", false);
        m.put("default_permissions", Map.of("contents", "write", "workflows", "write", "actions", "write", "metadata", "read"));
        if (reachable(gateway.getHost())) {      // GitHub refuses addresses it can't call; without a webhook the regular check finds pushes
            m.put("hook_attributes", Map.of("url", Slashes.trimEnd(apiUrl) + "/sites/github/webhook?scaleguard=true"));
            m.put("default_events", List.of("push", "workflow_run"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("action", web() + (org == null || org.isBlank() ? "" : "/organizations/" + org) + "/settings/apps/new");
        out.put("manifest", m);
        return out;
    }

    private static boolean isWeb(URI u) {
        return u.getHost() != null && ("https".equals(u.getScheme()) || "http".equals(u.getScheme()));
    }

    /** A public host name; not localhost, a private name or a bare IP address. */
    static boolean reachable(String host) {
        return host.contains(".") && !host.matches("[0-9.]+|.*:.*|\\[.*") && !host.matches("(?i).*\\.(local|localhost|internal|lan|home|test|example|invalid)");
    }

    /** Swaps the one-time code GitHub sent back for the app's id and keys. */
    static Config exchange(String code) throws Exception {
        if (code == null || !code.matches("[A-Za-z0-9_-]{1,200}")) throw new IllegalArgumentException("invalid code");
        JsonNode n = json(send("POST", api() + "/app-manifests/" + code + "/conversions", null, null, HttpResponse.BodyHandlers.ofByteArray()));
        Config c = new Config();
        c.id = n.path("id").asLong();
        c.owner = n.path("owner").path("login").asText();
        c.url = n.path("html_url").asText();
        c.pem = n.path("pem").asText();
        c.webhookSecret = n.path("webhook_secret").asText("");
        c.webhook = !c.webhookSecret.isEmpty() && n.path("events").size() > 0;
        return c;
    }

    boolean signed(byte[] body, String signature) {
        if (config.webhookSecret == null || config.webhookSecret.isEmpty() || signature == null) return false;
        String want = "sha256=" + HexFormat.of().formatHex(S3Client.hmac(config.webhookSecret.getBytes(StandardCharsets.UTF_8), body));
        return MessageDigest.isEqual(want.getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ calls

    private String jwt() throws Exception {
        long now = System.currentTimeMillis() / 1000;
        Base64.Encoder b = Base64.getUrlEncoder().withoutPadding();
        String head = b.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b.encodeToString(("{\"iat\":" + (now - 60) + ",\"exp\":" + (now + 540) + ",\"iss\":\"" + config.id + "\"}").getBytes(StandardCharsets.UTF_8));
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(key);
        s.update(head.getBytes(StandardCharsets.UTF_8));
        return head + "." + b.encodeToString(s.sign());
    }

    private String token(long installation) throws Exception {
        Token t = tokens.get(installation);
        if (t != null && t.until > System.currentTimeMillis()) return t.value;
        JsonNode n = json(send("POST", api() + "/app/installations/" + installation + "/access_tokens", jwt(), null, HttpResponse.BodyHandlers.ofByteArray()));
        t = new Token(n.path("token").asText(), System.currentTimeMillis() + 50 * 60_000);       // GitHub's last an hour
        tokens.put(installation, t);
        return t.value;
    }

    private String tokenFor(String repo) throws Exception {
        Long id = installations.get(repo);
        if (id == null) {
            try {
                id = json(send("GET", api() + "/repos/" + repo + "/installation", jwt(), null, HttpResponse.BodyHandlers.ofByteArray())).path("id").asLong();
            } catch (ApiException e) {
                throw e.status == 404 ? new ApiException(404, "ScaleGuard has no access to " + repo + ". Add the repository to the app on GitHub.") : e;
            }
            installations.put(repo, id);
        }
        try {
            return token(id);
        } catch (ApiException e) {
            installations.remove(repo);      // the app was installed again
            throw e;
        }
    }

    /** A call on a repository; {@code path} starts after /repos/owner/name. */
    JsonNode repo(String method, String repo, String path, Object body) throws Exception {
        return json(send(method, api() + "/repos/" + repo + path, tokenFor(repo), body, HttpResponse.BodyHandlers.ofByteArray()));
    }

    /** Downloads a zip that GitHub hands out through a short-lived link. */
    void download(String repo, String path, Path to) throws Exception {
        HttpResponse<byte[]> r = send("GET", api() + "/repos/" + repo + path, tokenFor(repo), null, HttpResponse.BodyHandlers.ofByteArray());
        String link = r.headers().firstValue("Location").orElse(null);
        if (link == null) {
            json(r);
            throw new IOException("GitHub sent no download link");
        }
        HttpResponse<Path> f = HTTP.send(HttpRequest.newBuilder(URI.create(link)).timeout(Duration.ofMinutes(10)).build(), HttpResponse.BodyHandlers.ofFile(to));
        if (f.statusCode() != 200) throw new IOException("the download answered " + f.statusCode());
    }

    /** Repositories the app was given, most recently pushed first. */
    List<Map<String, Object>> repositories() throws Exception {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode i : json(send("GET", api() + "/app/installations?per_page=100", jwt(), null, HttpResponse.BodyHandlers.ofByteArray()))) {
            String t = token(i.path("id").asLong());
            for (int page = 1; page <= 10; page++) {      // shortcut: the first 1000 repositories; the UI also takes a typed name
                JsonNode n = json(send("GET", api() + "/installation/repositories?per_page=100&page=" + page, t, null, HttpResponse.BodyHandlers.ofByteArray()));
                for (JsonNode r : n.path("repositories")) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", r.path("full_name").asText());
                    m.put("branch", r.path("default_branch").asText("main"));
                    m.put("private", r.path("private").asBoolean());
                    m.put("pushed", r.path("pushed_at").asText(""));
                    out.add(m);
                }
                if (n.path("repositories").size() < 100) break;
            }
        }
        out.sort((a, b) -> String.valueOf(b.get("pushed")).compareTo(String.valueOf(a.get("pushed"))));
        return out;
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Encodes each part of a path, keeping the slashes. */
    static String encPath(String p) {
        return enc(p).replace("%2F", "/");
    }

    private static <T> HttpResponse<T> send(String method, String url, String token, Object body, HttpResponse.BodyHandler<T> h) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28").header("User-Agent", "ScaleGuard")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return HTTP.send(b.build(), h);
    }

    private static JsonNode json(HttpResponse<byte[]> r) throws IOException {
        JsonNode n = null;
        try {
            n = r.body().length == 0 ? JSON.createObjectNode() : JSON.readTree(r.body());
        } catch (IOException ignored) {
            // an HTML error page
        }
        if (r.statusCode() / 100 != 2 || n == null) {
            throw new ApiException(r.statusCode(), "GitHub answered " + r.statusCode() + (n == null ? "" : ": " + n.path("message").asText("")));
        }
        return n;
    }
}
