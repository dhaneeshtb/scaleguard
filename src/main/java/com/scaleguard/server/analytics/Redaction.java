package com.scaleguard.server.analytics;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Leaves credentials out of a traffic recording that asks for it ({@code redact}): the values of headers that carry
 * them, and of query parameters, form fields and JSON fields whose name says they are one. The value is replaced by
 * {@link #MARK}; names, structure and everything else stay, so a recording is still readable and replayable (a replay
 * then brings its own credentials with "set headers").
 * <p>
 * shortcut: a compressed body (Content-Encoding) is not looked into; decompress before matching if recordings of
 * compressed sign-in answers have to be covered.
 */
final class Redaction {
    static final String MARK = "[redacted]";

    private static final Set<String> HEADERS = Set.of("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key",
            "x-auth-token", "x-csrf-token", "x-xsrf-token", "x-amz-security-token", "x-goog-api-key");
    /** Part of a name that marks a credential. */
    private static final String NAME = "(?:pass(?:word|wd)?|secret|token|api[_-]?key|authori[sz]ation|credential|session[_-]?id|otp|cvv|card[_-]?number)";
    // "anyNameWithSuchAPart": <a string, a number, true, false or null>
    private static final Pattern JSON = Pattern.compile("(\"[^\"\\\\]{0,80}" + NAME + "[^\"\\\\]{0,80}\"\\s{0,8}:\\s{0,8})(\"(?:[^\"\\\\]|\\\\.)*+\"|[-0-9.eE+]{1,40}|true|false|null)",
            Pattern.CASE_INSENSITIVE);
    // name=value in a query string or a form body
    private static final Pattern PAIR = Pattern.compile("((?:^|[?&])[^=&]{0,80}" + NAME + "[^=&]{0,80}=)[^&#]*", Pattern.CASE_INSENSITIVE);

    private Redaction() {}

    static String header(String name, String value) {
        String n = name.toLowerCase(Locale.ROOT);
        return HEADERS.contains(n) || n.contains("token") || n.contains("secret") || n.contains("password") ? MARK : value;
    }

    static String uri(String uri) {
        int q = uri.indexOf('?');
        return q < 0 ? uri : uri.substring(0, q) + PAIR.matcher(uri.substring(q)).replaceAll("$1" + MARK);
    }

    /** A body with its credentials replaced, by its content type; any other kind of body is returned as it is. */
    static byte[] body(byte[] body, String contentType, String contentEncoding) {
        if (body == null || body.length == 0 || contentType == null || (contentEncoding != null && !contentEncoding.isBlank() && !contentEncoding.equalsIgnoreCase("identity"))) return body;
        String type = contentType.toLowerCase(Locale.ROOT);
        Pattern p = type.contains("json") ? JSON : type.contains("x-www-form-urlencoded") ? PAIR : null;
        if (p == null) return body;
        String text = new String(body, StandardCharsets.UTF_8);
        String out = p == JSON ? p.matcher(text).replaceAll("$1\"" + MARK + "\"") : p.matcher(text).replaceAll("$1" + MARK);
        return out.equals(text) ? body : out.getBytes(StandardCharsets.UTF_8);
    }
}
