package com.scaleguard.server.sites;

import com.scaleguard.server.http.utils.Slashes;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/** The three S3 calls sites need, signed with AWS Signature V4. Path-style addresses, so R2, MinIO and others work too. */
public final class S3Client {

    /** Connection settings, saved as {@code sites.s3}. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public static class Config {
        public String endpoint = "";
        public String region = "us-east-1";
        public String bucket = "";
        public String prefix = "";
        public String accessKey = "";
        public String secretKey = "";

        /** Same place for the files: only the keys may differ. */
        boolean sameBucket(Config o) {
            return base().equals(o.base()) && bucket.equals(o.bucket) && prefix.equals(o.prefix);
        }

        public String base() {
            return endpoint.isBlank() ? "https://s3." + region + ".amazonaws.com" : endpoint;
        }

        public String validate() {
            endpoint = endpoint == null ? "" : Slashes.trimEnd(endpoint.trim());
            region = region == null || region.isBlank() ? "us-east-1" : region.trim();
            bucket = bucket == null ? "" : bucket.trim();
            prefix = prefix == null ? "" : Slashes.trim(prefix.trim());
            if (!endpoint.isEmpty() && !endpoint.matches("https?://[A-Za-z0-9.\\-\\[\\]:]+")) return "the endpoint must look like https://host, without a path";
            if (!region.matches("[a-z0-9-]+")) return "enter a valid region";
            if (!bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) return "enter a valid bucket name";
            if (!prefix.matches("[A-Za-z0-9_./-]*")) return "the folder may contain letters, digits and _ . / -";
            if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) return "enter the access key and secret key";
            return null;
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    public static final String EMPTY = sha256(new byte[0]);

    private final Config c;

    S3Client(Config c) {
        this.c = c;
    }

    void put(String key, Path file, String sha256) throws IOException, InterruptedException {
        check(send("PUT", key, sha256, HttpRequest.BodyPublishers.ofFile(file), HttpResponse.BodyHandlers.ofByteArray()), key);
    }

    void put(String key, byte[] data) throws IOException, InterruptedException {
        check(send("PUT", key, sha256(data), HttpRequest.BodyPublishers.ofByteArray(data), HttpResponse.BodyHandlers.ofByteArray()), key);
    }

    /** The object, or null when it doesn't exist. */
    byte[] get(String key) throws IOException, InterruptedException {
        HttpResponse<byte[]> r = send("GET", key, EMPTY, HttpRequest.BodyPublishers.noBody(), HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() == 404) return null;
        check(r, key);
        return r.body();
    }

    /** Saves the object to a file. */
    void get(String key, Path to) throws IOException, InterruptedException {
        HttpResponse<Path> r = send("GET", key, EMPTY, HttpRequest.BodyPublishers.noBody(), HttpResponse.BodyHandlers.ofFile(to));
        if (r.statusCode() != 200) throw new IOException("S3 answered " + r.statusCode() + " for " + key);
    }

    void delete(String key) throws IOException, InterruptedException {
        HttpResponse<byte[]> r = send("DELETE", key, EMPTY, HttpRequest.BodyPublishers.noBody(), HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() != 404) check(r, key);
    }

    private static void check(HttpResponse<byte[]> r, String key) throws IOException {
        if (r.statusCode() / 100 == 2) return;
        String b = new String(r.body(), StandardCharsets.UTF_8);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<Code>([^<]*)</Code>(?:\\s*<Message>([^<]*)</Message>)?").matcher(b);
        throw new IOException("S3 answered " + r.statusCode() + (m.find() ? " " + m.group(1) + (m.group(2) == null ? "" : ": " + m.group(2)) : "") + " for " + key);
    }

    private <T> HttpResponse<T> send(String method, String key, String payloadHash, HttpRequest.BodyPublisher body, HttpResponse.BodyHandler<T> h)
            throws IOException, InterruptedException {
        // keys are made of the checked prefix, ids and hashes, so none of them needs percent-encoding
        String path = "/" + c.bucket + "/" + (c.prefix.isEmpty() ? "" : c.prefix + "/") + key;
        URI uri = URI.create(c.base() + path);
        Map<String, String> headers = new TreeMap<>();
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", STAMP.format(Instant.now()));
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).method(method, body)
                .header("Authorization", authorization(c, method, uri.getRawAuthority(), path, headers, payloadHash));
        headers.forEach(b::header);
        return HTTP.send(b.build(), h);
    }

    /** Signature V4 for a request without a query string; {@code headers} must hold x-amz-date. */
    static String authorization(Config c, String method, String host, String path, Map<String, String> headers, String payloadHash) {
        TreeMap<String, String> h = new TreeMap<>(headers);
        h.put("host", host);
        String stamp = h.get("x-amz-date"), day = stamp.substring(0, 8), names = String.join(";", h.keySet());
        StringBuilder req = new StringBuilder(method).append('\n').append(path).append("\n\n");
        h.forEach((k, v) -> req.append(k).append(':').append(v.trim()).append('\n'));
        req.append('\n').append(names).append('\n').append(payloadHash);
        String scope = day + "/" + c.region + "/s3/aws4_request";
        String toSign = "AWS4-HMAC-SHA256\n" + stamp + "\n" + scope + "\n" + sha256(req.toString().getBytes(StandardCharsets.UTF_8));
        byte[] k = hmac(("AWS4" + c.secretKey).getBytes(StandardCharsets.UTF_8), day);
        for (String part : new String[]{c.region, "s3", "aws4_request"}) k = hmac(k, part);
        return "AWS4-HMAC-SHA256 Credential=" + c.accessKey + "/" + scope + ",SignedHeaders=" + names + ",Signature=" + HexFormat.of().formatHex(hmac(k, toSign));
    }

    public static byte[] hmac(byte[] key, String data) {
        return hmac(key, data.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(byte[] b) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
