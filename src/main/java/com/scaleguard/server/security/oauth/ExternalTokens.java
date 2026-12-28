package com.scaleguard.server.security.oauth;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.concurrent.VirtualThreads;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import org.jose4j.jwa.AlgorithmConstraints;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jws.AlgorithmIdentifiers;
import org.jose4j.jwt.JwtClaims;
import org.jose4j.jwt.consumer.ErrorCodes;
import org.jose4j.jwt.consumer.InvalidJwtException;
import org.jose4j.jwt.consumer.JwtConsumerBuilder;
import org.jose4j.keys.resolvers.JwksVerificationKeyResolver;
import org.jose4j.lang.UnresolvableKeyException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Access tokens from another issuer (Google, Microsoft Entra, Auth0, Keycloak, Okta …) on routes with
 * {@code tokenIssuer}. The issuer's public keys are fetched and refreshed in the background, so a request never waits
 * for them; signature, issuer, audience and expiry are checked here. Only public-key algorithms are accepted.
 */
public final class ExternalTokens {

    private static final Logger LOG = LoggerFactory.getLogger(ExternalTokens.class);
    private static final long REFRESH_MS = 600_000, RETRY_MS = 30_000;
    private static final int MAX_BYTES = 1 << 20, CACHE_MAX = 20_000, SKEW_SECONDS = 60;
    private static final AlgorithmConstraints ALGORITHMS = new AlgorithmConstraints(AlgorithmConstraints.ConstraintType.PERMIT,
            AlgorithmIdentifiers.RSA_USING_SHA256, AlgorithmIdentifiers.RSA_USING_SHA384, AlgorithmIdentifiers.RSA_USING_SHA512,
            AlgorithmIdentifiers.RSA_PSS_USING_SHA256, AlgorithmIdentifiers.RSA_PSS_USING_SHA384, AlgorithmIdentifiers.RSA_PSS_USING_SHA512,
            AlgorithmIdentifiers.ECDSA_USING_P256_CURVE_AND_SHA256, AlgorithmIdentifiers.ECDSA_USING_P384_CURVE_AND_SHA384,
            AlgorithmIdentifiers.ECDSA_USING_P521_CURVE_AND_SHA512, AlgorithmIdentifiers.EDDSA);

    private static final class Keys {
        volatile List<JsonWebKey> keys;      // null until the first successful fetch
        volatile long fetchedAt, triedAt;
        volatile String error;
        final AtomicBoolean loading = new AtomicBoolean();
    }

    private record Checked(String clientId, String subject, Set<String> scopes, long expMs) {}

    private static final Map<String, Keys> KEYS = new ConcurrentHashMap<>();
    private static final Map<String, Checked> CACHE = new ConcurrentHashMap<>();   // signature checks are expensive
    private static HttpClient http;

    private ExternalTokens() {}

    /** Keeps the keys of every configured issuer fresh, from start-up on. */
    public static void start() {
        VirtualThreads.submit("issuer-keys", () -> {
            while (true) {
                try {
                    for (SourceSystem s : RouteTable.getInstance().getSourceSystsems()) if (s.externalTokens()) refreshIfDue(s);
                } catch (Exception e) {
                    LOG.warn("Refreshing issuer keys failed: {}", e.toString());
                }
                try {
                    Thread.sleep(RETRY_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    /** What is wrong with a route's settings, or null. */
    public static String problem(SourceSystem s) {
        if (!s.externalTokens()) return null;
        if (!safeUrl(s.getTokenIssuer())) return "The token issuer must be an https:// address.";
        if (blank(s.getTokenAudience())) return "Enter the audience tokens must be issued for. Without it, a token the issuer gave to any other app would be accepted.";
        if (!blank(s.getTokenJwksUrl()) && !safeUrl(s.getTokenJwksUrl())) return "The key set address must be an https:// address.";
        return null;
    }

    /** Keys that arrive unencrypted could be swapped on the way, so plain http is only for this machine. */
    private static boolean safeUrl(String u) {
        try {
            URI x = URI.create(u.trim());
            return x.getHost() != null && ("https".equalsIgnoreCase(x.getScheme())
                    || "http".equalsIgnoreCase(x.getScheme()) && List.of("localhost", "127.0.0.1", "[::1]").contains(x.getHost()));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** True when the token says it comes from {@code issuer} (not verified: only picks which check applies). */
    static boolean claimsIssuer(String token, String issuer) {
        try {
            String[] p = token.split("\\.", 4);
            return p.length == 3 && issuer.equals(Jwt.MAPPER.readTree(java.util.Base64.getUrlDecoder().decode(p[1])).path("iss").asText(null));
        } catch (Exception e) {
            return false;
        }
    }

    static OAuthGuard.Result check(String token, SourceSystem s) {
        String issuer = s.getTokenIssuer().trim(), audience = s.getTokenAudience(), id = id(s);
        String cacheKey = id + '\n' + audience + '\n' + token;
        long now = System.currentTimeMillis();
        Checked c = CACHE.get(cacheKey);
        if (c == null) {
            Keys k = KEYS.get(id);
            if (k == null || k.keys == null) {
                refreshIfDue(s);
                return new OAuthGuard.Result(OAuthGuard.Outcome.UNAVAILABLE, null, null, "the token issuer's keys can't be read at the moment", null);
            }
            try {
                JwtClaims j = new JwtConsumerBuilder().setRequireExpirationTime().setAllowedClockSkewInSeconds(SKEW_SECONDS)
                        .setExpectedIssuer(issuer).setExpectedAudience(audience.trim().split("[\\s,]+"))
                        .setJwsAlgorithmConstraints(ALGORITHMS)
                        .setVerificationKeyResolver(new JwksVerificationKeyResolver(k.keys)).build().processToClaims(token);
                JsonNode n = Jwt.MAPPER.readTree(j.toJson());
                c = new Checked(clean(first(n, "azp", "client_id", "appid", "sub")), clean(n.path("sub").asText(null)), scopes(n),
                        j.getExpirationTime().getValueInMillis());
            } catch (InvalidJwtException e) {
                if (e.getCause() instanceof UnresolvableKeyException) unknownKey(s, k, now);   // the issuer may have a new key
                return OAuthGuard.invalid(why(e));
            } catch (Exception e) {
                return OAuthGuard.invalid("token is malformed");
            }
            if (CACHE.size() >= CACHE_MAX) CACHE.clear();
            CACHE.put(cacheKey, c);
        }
        if (c.expMs + SKEW_SECONDS * 1000L <= now) {
            CACHE.remove(cacheKey);
            return OAuthGuard.invalid("token has expired");
        }
        return OAuthGuard.scoped(c.clientId, c.subject, c.scopes, s.getOauthScopes());
    }

    private static String why(InvalidJwtException e) {
        if (e.hasExpired()) return "token has expired";
        if (e.hasErrorCode(ErrorCodes.AUDIENCE_INVALID) || e.hasErrorCode(ErrorCodes.AUDIENCE_MISSING)) return "token was issued for a different audience";
        if (e.hasErrorCode(ErrorCodes.ISSUER_INVALID) || e.hasErrorCode(ErrorCodes.ISSUER_MISSING)) return "token comes from a different issuer";
        if (e.hasErrorCode(ErrorCodes.NOT_YET_VALID)) return "token is not valid yet";
        return "token is malformed or its signature is not valid";
    }

    /** "scope" is a space-separated string (RFC 9068); Microsoft and Okta send "scp", as text or as a list. */
    private static Set<String> scopes(JsonNode n) {
        Set<String> out = new LinkedHashSet<>();
        for (String f : List.of("scope", "scp")) {
            JsonNode v = n.path(f);
            if (v.isArray()) v.forEach(x -> out.add(clean(x.asText())));
            else if (v.isTextual()) for (String x : v.asText().split("\\s+")) if (!x.isEmpty()) out.add(clean(x));
        }
        return Collections.unmodifiableSet(out);
    }

    private static String first(JsonNode n, String... names) {
        for (String x : names) if (n.path(x).isTextual()) return n.path(x).asText();
        return null;
    }

    /** These values go into request headers. */
    private static String clean(String v) {
        return v == null ? null : v.replaceAll("[^\\x20-\\x7e]", "?");
    }

    // ------------------------------------------------------------------ keys

    private static String id(SourceSystem s) {
        return s.getTokenIssuer().trim() + ' ' + (blank(s.getTokenJwksUrl()) ? "" : s.getTokenJwksUrl().trim());
    }

    private static void unknownKey(SourceSystem s, Keys k, long now) {
        if (now - k.triedAt >= RETRY_MS) load(s, k);
    }

    /** Starts a background fetch when the keys are missing or old; never blocks. */
    public static void refreshIfDue(SourceSystem s) {
        Keys k = KEYS.computeIfAbsent(id(s), x -> new Keys());
        long now = System.currentTimeMillis();
        if ((k.keys == null || now - k.fetchedAt >= REFRESH_MS) && now - k.triedAt >= RETRY_MS) load(s, k);
    }

    private static void load(SourceSystem s, Keys k) {
        if (!k.loading.compareAndSet(false, true)) return;
        k.triedAt = System.currentTimeMillis();
        String issuer = s.getTokenIssuer().trim(), url = blank(s.getTokenJwksUrl()) ? null : s.getTokenJwksUrl().trim();
        VirtualThreads.submit("issuer-keys-fetch", () -> {
            try {
                List<JsonWebKey> fresh = new JsonWebKeySet(get(url != null ? url : discover(issuer))).getJsonWebKeys();
                if (fresh.isEmpty()) throw new IllegalStateException("the key set is empty");
                boolean changed = k.keys == null || !new JsonWebKeySet(k.keys).toJson().equals(new JsonWebKeySet(fresh).toJson());
                k.keys = fresh;
                k.fetchedAt = System.currentTimeMillis();
                if (changed) CACHE.clear();   // a token signed with a withdrawn key must not live on
                if (k.error != null || changed) LOG.info("Token issuer {}: {} signing keys", issuer, fresh.size());
                k.error = null;
            } catch (Exception e) {
                String why = e.getMessage() == null ? e.toString() : e.getMessage();
                if (!why.equals(k.error)) LOG.warn("Token issuer {}: can't read its keys: {}{}", issuer, why, k.keys == null ? "" : " (using the earlier ones)");
                k.error = why;
            } finally {
                k.loading.set(false);
            }
        });
    }

    private static String discover(String issuer) throws Exception {
        String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        JsonNode d = Jwt.MAPPER.readTree(get(base + "/.well-known/openid-configuration"));
        String says = d.path("issuer").asText(), jwks = d.path("jwks_uri").asText();
        if (!issuer.equals(says)) throw new IllegalStateException("the issuer calls itself " + says + "; enter exactly that");
        if (!safeUrl(jwks)) throw new IllegalStateException("its key set address isn't https");
        return jwks;
    }

    private static String get(String url) throws Exception {
        synchronized (ExternalTokens.class) {
            if (http == null) http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();   // redirects aren't followed
        }
        HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json").build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) throw new IllegalStateException(url + " answered " + r.statusCode());
            byte[] b = in.readNBytes(MAX_BYTES + 1);
            if (b.length > MAX_BYTES) throw new IllegalStateException(url + " is larger than 1 MB");
            return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
