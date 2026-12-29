package com.scaleguard.server.s3proxy;

import com.scaleguard.server.sites.S3Client;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** AWS Signature V4 for S3, both ways: checking what a partner sent and signing what goes to the real bucket. */
final class SigV4 {

    static final String UNSIGNED = "UNSIGNED-PAYLOAD", TRAILER = "STREAMING-UNSIGNED-PAYLOAD-TRAILER";
    private static final Pattern CREDENTIAL = Pattern.compile("Credential=([A-Za-z0-9]+)/(\\d{8}/[a-z0-9-]+/s3/aws4_request)"),
            SIGNED = Pattern.compile("SignedHeaders=([a-z0-9;-]+)"), SIGNATURE = Pattern.compile("Signature=([0-9a-f]{64})");

    private SigV4() {}

    /** What an Authorization header says. */
    record Auth(String keyId, String scope, List<String> signedHeaders, String signature) {}

    /** Null when the header isn't a Signature V4 one for S3. */
    static Auth parse(String header) {
        if (header == null || !header.startsWith("AWS4-HMAC-SHA256 ")) return null;
        Matcher c = CREDENTIAL.matcher(header), h = SIGNED.matcher(header), s = SIGNATURE.matcher(header);
        return c.find() && h.find() && s.find() ? new Auth(c.group(1), c.group(2), List.of(h.group(1).split(";")), s.group(1)) : null;
    }

    /** True when the request was signed with this secret. {@code header} returns a request header by its lower-case name. */
    static boolean verify(Auth a, String secret, String method, String rawPath, String rawQuery, Function<String, String> header, String payloadHash) {
        TreeMap<String, String> signed = new TreeMap<>();
        for (String n : a.signedHeaders()) {
            String v = header.apply(n);
            if (v == null) return false;
            signed.put(n, v);
        }
        String stamp = signed.get("x-amz-date");
        if (stamp == null || !signed.containsKey("host") || !stamp.startsWith(a.scope().substring(0, 8))) return false;
        String want = signature(secret, method, canonicalPath(rawPath), canonicalQuery(rawQuery), signed, payloadHash, stamp, a.scope());
        return MessageDigest.isEqual(want.getBytes(StandardCharsets.US_ASCII), a.signature().getBytes(StandardCharsets.US_ASCII));
    }

    /** The Authorization header for a request to the real bucket; {@code headers} (lower-case names) are all signed and must hold host and x-amz-date. */
    static String authorization(S3Client.Config c, String method, String path, String query, SortedMap<String, String> headers, String payloadHash) {
        String stamp = headers.get("x-amz-date"), scope = stamp.substring(0, 8) + "/" + c.region + "/s3/aws4_request";
        return "AWS4-HMAC-SHA256 Credential=" + c.accessKey + "/" + scope + ",SignedHeaders=" + String.join(";", headers.keySet())
                + ",Signature=" + signature(c.secretKey, method, path, query, headers, payloadHash, stamp, scope);
    }

    static String signature(String secret, String method, String path, String query, SortedMap<String, String> headers, String payloadHash, String stamp, String scope) {
        StringBuilder req = new StringBuilder(method).append('\n').append(path).append('\n').append(query).append('\n');
        headers.forEach((k, v) -> req.append(k).append(':').append(v.trim().replaceAll(" +", " ")).append('\n'));
        req.append('\n').append(String.join(";", headers.keySet())).append('\n').append(payloadHash);
        String toSign = "AWS4-HMAC-SHA256\n" + stamp + "\n" + scope + "\n" + S3Client.sha256(req.toString().getBytes(StandardCharsets.UTF_8));
        String[] parts = scope.split("/");
        byte[] k = S3Client.hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), parts[0]);
        for (int i = 1; i < parts.length; i++) k = S3Client.hmac(k, parts[i]);
        return HexFormat.of().formatHex(S3Client.hmac(k, toSign));
    }

    /** Percent-encoding as AWS does it: everything but letters, digits and - . _ ~ */
    static String encode(String s, boolean keepSlash) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
            int ch = x & 0xff;
            if (ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '-' || ch == '.' || ch == '_' || ch == '~' || ch == '/' && keepSlash) b.append((char) ch);
            else b.append('%').append(Character.toUpperCase(Character.forDigit(ch >> 4, 16))).append(Character.toUpperCase(Character.forDigit(ch & 15, 16)));
        }
        return b.toString();
    }

    /** Undoes percent-encoding only: a plus sign stays a plus sign. */
    static String decode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch != '%') {
                byte[] b = String.valueOf(ch).getBytes(StandardCharsets.UTF_8);
                out.write(b, 0, b.length);
                continue;
            }
            if (i + 2 >= s.length() || Character.digit(s.charAt(i + 1), 16) < 0 || Character.digit(s.charAt(i + 2), 16) < 0) throw new IllegalArgumentException("bad percent-encoding");
            out.write(Character.digit(s.charAt(i + 1), 16) << 4 | Character.digit(s.charAt(i + 2), 16));
            i += 2;
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    static String canonicalPath(String rawPath) {
        return encode(decode(rawPath), true);
    }

    /** Name and value pairs of a query string, decoded, in the order sent. */
    static List<String[]> query(String rawQuery) {
        List<String[]> l = new ArrayList<>();
        if (rawQuery == null) return l;
        for (String p : rawQuery.split("&")) {
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            l.add(new String[]{decode(eq < 0 ? p : p.substring(0, eq)), eq < 0 ? "" : decode(p.substring(eq + 1))});
        }
        return l;
    }

    static String canonicalQuery(String rawQuery) {
        return canonicalQuery(query(rawQuery));
    }

    static String canonicalQuery(List<String[]> pairs) {
        List<String[]> enc = new ArrayList<>();
        for (String[] p : pairs) enc.add(new String[]{encode(p[0], false), encode(p[1], false)});
        enc.sort((a, b) -> a[0].equals(b[0]) ? a[1].compareTo(b[1]) : a[0].compareTo(b[0]));
        StringBuilder b = new StringBuilder();
        for (String[] p : enc) b.append(b.length() == 0 ? "" : "&").append(p[0]).append('=').append(p[1]);
        return b.toString();
    }

    /** The data of an "aws-chunked" body (hex size, data, ... , 0, trailers); trailers are added to the map by lower-case name. */
    static byte[] unchunk(byte[] b, Map<String, String> trailers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(b.length);
        int i = 0;
        while (true) {
            int e = i;
            while (e + 1 < b.length && !(b[e] == '\r' && b[e + 1] == '\n')) e++;
            if (e + 1 >= b.length) throw new IllegalArgumentException("bad chunked body");
            String line = new String(b, i, e - i, StandardCharsets.US_ASCII);
            int n;
            try {
                n = Integer.parseInt(line.split(";", 2)[0].trim(), 16);
            } catch (NumberFormatException x) {
                throw new IllegalArgumentException("bad chunked body");
            }
            i = e + 2;
            if (n == 0) break;
            if (n < 0 || i + n + 2 > b.length || b[i + n] != '\r' || b[i + n + 1] != '\n') throw new IllegalArgumentException("bad chunked body");
            out.write(b, i, n);
            i += n + 2;
        }
        for (String line : new String(b, i, b.length - i, StandardCharsets.US_ASCII).split("\r\n")) {
            int c = line.indexOf(':');
            if (c > 0) trailers.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim());
        }
        return out.toByteArray();
    }
}
