package com.scaleguard.server.s3proxy;

import com.scaleguard.server.analytics.AccessRecord;
import com.scaleguard.server.http.router.RouteTarget;
import com.scaleguard.server.http.utils.Slashes;
import com.scaleguard.server.sites.S3Client;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The s3 target in the request pipeline (docs/S3_PROXY.md). A partner talks the S3 API with a key ScaleGuard issued; the
 * request is checked against that key, mapped to the real bucket and folder, signed again with the real credentials
 * and the answer is streamed back. Runs on a virtual thread: the calls to the bucket block.
 */
public final class S3ProxyHandler {

    private static final Logger LOG = LoggerFactory.getLogger(S3ProxyHandler.class);
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10)).build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final long SKEW_MS = 15 * 60_000;
    private static final Set<String> LIST_PARAMS = Set.of("list-type", "prefix", "delimiter", "max-keys", "continuation-token", "start-after", "marker", "encoding-type", "fetch-owner", "x-id");
    private static final List<String> TO_BUCKET = List.of("range", "if-match", "if-none-match", "if-modified-since", "if-unmodified-since", "content-type", "content-md5",
            "cache-control", "content-disposition", "content-language", "expires");
    private static final List<String> TO_CLIENT = List.of("content-type", "content-length", "content-range", "accept-ranges", "etag", "last-modified", "cache-control",
            "content-disposition", "content-encoding", "content-language", "expires");
    private static final String XMLNS = " xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"";

    private S3ProxyHandler() {}

    /** True for a request to an s3 target that carries an S3 signature or a key and its secret: the handler checks those, so the route's OAuth check steps aside. */
    public static boolean signed(RouteTarget ts, Object msg) {
        if (ts == null || ts.getTargetSystem() == null || !"s3".equalsIgnoreCase(ts.getTargetSystem().getScheme()) || !(msg instanceof io.netty.handler.codec.http.HttpRequest req)) return false;
        String a = req.headers().get(HttpHeaderNames.AUTHORIZATION);
        return a != null && (a.startsWith("AWS4-HMAC-SHA256 ") || a.regionMatches(true, 0, "Basic ", 0, 6));
    }

    /**
     * {@code oauthClient}: the client id of a ScaleGuard OAuth token the gateway has already verified for this route
     * (OAuthGuard), or null. Never taken from a request header.
     */
    public static void handle(ChannelHandlerContext ctx, FullHttpRequest req, RouteTarget ts, AccessRecord rec, Map<String, String> extra, String oauthClient, String clientIp) {
        // the request is released when this method returns, so everything the virtual thread needs is copied here
        Call c = new Call(ctx, rec, extra, HttpUtil.isKeepAlive(req), req.method().name(), req.uri(), new DefaultHttpHeaders().set(req.headers()),
                ByteBufUtil.getBytes(req.content()), ts.getSourceSystem().getBasePath(),
                oauthClient, com.scaleguard.server.http.h2.ProtocolPipelines.isTls(ctx.channel()), clientIp, ts.getTargetSystem().getHost());
        Thread.startVirtualThread(() -> {
            try {
                c.run();
            } catch (Refused r) {
                c.error(r.status, r.code, r.getMessage());
            } catch (IllegalArgumentException e) {
                c.error(400, "InvalidRequest", e.getMessage());
            } catch (java.nio.file.NoSuchFileException e) {
                c.error(404, "NotFound", "There is nothing by that name.");
            } catch (java.nio.file.AccessDeniedException e) {
                c.error(403, "AccessDenied", "That name is not allowed here.");
            } catch (java.nio.file.DirectoryNotEmptyException e) {
                c.error(409, "FolderNotEmpty", "The folder is not empty. Add ?recursive=true to delete it with everything in it.");
            } catch (IOException e) {
                LOG.debug("S3 proxy: {}", e.toString());
                if (c.rest) c.error(502, "StorageError", "The storage could not complete the request.");
                else c.error(503, "ServiceUnavailable", "The storage could not be reached. Try again.");
            } catch (Throwable e) {
                LOG.warn("S3 proxy request failed", e);
                c.error(500, "InternalError", "The request failed.");
            }
        });
    }

    /** An answer in S3's error format. */
    static final class Refused extends RuntimeException {
        final int status;
        final String code;

        Refused(int status, String code, String message) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
        }
    }

    /** What a request asks for, once its address is read. */
    record Target(String share, String key) {}

    /** {@code path} is the decoded path below the route. */
    static Target target(String path) {
        if (path.startsWith("/")) path = path.substring(1);
        int s = path.indexOf('/');
        String key = s < 0 ? "" : path.substring(s + 1);
        // S3 itself takes these names as they are, but servers and clients in between may not
        for (String part : key.split("/", -1)) if (part.equals(".") || part.equals("..")) throw new Refused(400, "InvalidArgument", "Object names can't contain . or .. as a folder.");
        return new Target(s < 0 ? path : path.substring(0, s), key);
    }

    /** A list answer as the partner should see it: the share's name, and names without the real folder in front. */
    static String rewriteList(String xml, String shareName, String realPrefix) {
        xml = xml.replaceFirst("<Name>[^<]*</Name>", "<Name>" + Matcher.quoteReplacement(shareName) + "</Name>");
        if (realPrefix.isEmpty()) return xml;
        // with encoding-type=url the slash may come back encoded
        String p = "(?:" + Pattern.quote(realPrefix) + "|" + Pattern.quote(realPrefix.replace("/", "%2F")) + ")";
        return xml.replaceAll("<(Key|Prefix|StartAfter|Marker|NextMarker)>" + p, "<$1>");
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** One signed request to the real bucket. {@code key} is the real object name, empty for the bucket itself. */
    static HttpResponse<InputStream> send(S3Client.Config c, String method, String key, List<String[]> query, TreeMap<String, String> headers, byte[] body) throws IOException, InterruptedException {
        return send(c, method, key, query, headers, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body),
                body == null ? S3Client.EMPTY : S3Client.sha256(body), Duration.ofMinutes(5));
    }

    /** As above, with the body given as a publisher and its SHA-256. {@code headers} gains the signing headers. */
    static HttpResponse<InputStream> send(S3Client.Config c, String method, String key, List<String[]> query, TreeMap<String, String> headers, HttpRequest.BodyPublisher body,
                                          String hash, Duration timeout) throws IOException, InterruptedException {
        String path = "/" + c.bucket + (key.isEmpty() ? "" : "/" + SigV4.encode(key, true)), qs = SigV4.canonicalQuery(query);
        URI uri = URI.create(c.base() + path + (qs.isEmpty() ? "" : "?" + qs));
        headers.put("x-amz-content-sha256", hash);
        headers.put("x-amz-date", STAMP.format(Instant.now()));
        headers.put("host", uri.getRawAuthority());
        String authorization = SigV4.authorization(c, method, path, qs, headers, hash);
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout).method(method, body).header("Authorization", authorization);
        headers.forEach((n, v) -> { if (!n.equals("host")) b.header(n, v); });
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    /** Asks the real bucket for one name in the share's folder: null when that works, else what it answered. */
    static String test(S3Client.Config c) throws IOException, InterruptedException {
        List<String[]> q = new ArrayList<>(List.of(new String[]{"list-type", "2"}, new String[]{"max-keys", "1"}));
        if (!c.prefix.isEmpty()) q.add(new String[]{"prefix", c.prefix + "/"});
        HttpResponse<InputStream> r = send(c, "GET", "", q, new TreeMap<>(), null);
        try (InputStream s = r.body()) {
            if (r.statusCode() == 200) return null;
            Matcher m = Pattern.compile("<Code>([^<]*)</Code>(?:\\s*<Message>([^<]*)</Message>)?").matcher(new String(s.readNBytes(65536), StandardCharsets.UTF_8));
            return "the storage answered " + r.statusCode() + (m.find() ? " " + m.group(1) + (m.group(2) == null ? "" : ": " + m.group(2)) : "");
        }
    }

    /** Deletes everything inside a folder, deepest first; stops when it turns out to be more than the budget. */
    static void empty(Store files, String dir, int[] budget) throws IOException {
        for (Store.Item i : files.list(dir)) {
            if (i.name().isEmpty() || i.name().contains("/") || i.name().equals(".") || i.name().equals("..")) continue;
            if (--budget[0] < 0) throw new Refused(409, "TooMany", "The folder holds too much to delete in one call. Delete parts of it first.");
            String child = dir + "/" + i.name();
            if (i.dir()) {
                empty(files, child, budget);
                files.rmdir(child);
            } else {
                files.delete(child);
            }
        }
    }

    private static final class Call {
        final ChannelHandlerContext ctx;
        final AccessRecord rec;
        final Map<String, String> extra;
        final boolean keepAlive, head;
        final String method, uri, basePath, oauthClient, clientIp, fixedShare;
        final boolean tls;
        /** The plain REST calls (token or key and secret) and not the S3 API: answers are JSON. */
        boolean rest;
        final HttpHeaders in;
        byte[] body;
        boolean answered;
        String resource = "/";

        Call(ChannelHandlerContext ctx, AccessRecord rec, Map<String, String> extra, boolean keepAlive, String method, String uri, HttpHeaders in, byte[] body, String basePath, String oauthClient, boolean tls, String clientIp, String targetHost) {
            // a route can serve every share ("/{share}/…", target host s3proxy) or be tied to one, whose files then start at "/"
            this.fixedShare = targetHost == null || targetHost.isBlank() || targetHost.equals(S3ProxyStore.ALL) ? null : targetHost;
            this.clientIp = clientIp == null ? "" : clientIp;
            this.oauthClient = oauthClient;
            this.tls = tls;
            this.ctx = ctx;
            this.rec = rec;
            this.extra = extra;
            this.keepAlive = keepAlive;
            this.method = method;
            this.head = method.equals("HEAD");
            this.uri = uri;
            this.in = in;
            this.body = body;
            this.basePath = basePath;
        }

        String header(String name) {
            List<String> all = in.getAll(name);
            return all.isEmpty() ? null : String.join(",", all);
        }

        void run() throws Exception {
            if (rec != null) rec.backend = "s3";
            int q = uri.indexOf('?');
            String rawPath = q < 0 ? uri : uri.substring(0, q), rawQuery = q < 0 ? "" : uri.substring(q + 1);
            List<String[]> query = SigV4.query(rawQuery);
            Map<String, String> params = new LinkedHashMap<>();
            query.forEach(p -> params.put(p[0], p[1]));

            // ---- who is asking
            S3ProxyStore store = S3ProxyStore.get();
            S3ProxyStore.Key key;
            Map<String, String> trailers = new TreeMap<>();
            String authorization = in.get(HttpHeaderNames.AUTHORIZATION);
            boolean basic = authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6);
            rest = oauthClient != null || basic;
            if (basic && oauthClient == null) {
                // the key id and its secret, as curl -u sends them: like a token, only ever over HTTPS
                if (!tls && !Boolean.getBoolean("scaleguard.s3proxy.bearerOverHttp")) throw new Refused(403, "AccessDenied", "Passwords are accepted over HTTPS only.");
                long now = System.currentTimeMillis();
                if (Lockout.locked(clientIp, now)) throw new Refused(429, "TooManyAttempts", "Too many wrong passwords from this address. Try again later.");
                String user = "", password = "";
                try {
                    String[] up = new String(java.util.Base64.getDecoder().decode(authorization.substring(6).trim()), StandardCharsets.UTF_8).split(":", 2);
                    user = up[0];
                    password = up.length > 1 ? up[1] : "";
                } catch (IllegalArgumentException e) {
                    // not base64: fails below like any wrong password
                }
                key = store.key(user);
                String secret = store.keySecret(user);
                boolean ok = java.security.MessageDigest.isEqual(password.getBytes(StandardCharsets.UTF_8), (secret == null ? "no such key" : secret).getBytes(StandardCharsets.UTF_8)) && secret != null && key != null;
                if (!ok) {
                    Lockout.failed(clientIp, now);
                    throw new Refused(401, "InvalidCredentials", "The key or its secret is not right.");
                }
                if (rec != null) rec.backend = "s3:- " + key.id;
                if (!key.usable()) throw new Refused(403, "AccessDenied", "This access is switched off or has expired.");
            } else if (oauthClient != null) {
                // a bearer token is the whole secret, unlike a signature: it must not travel unencrypted
                if (!tls && !Boolean.getBoolean("scaleguard.s3proxy.bearerOverHttp")) throw new Refused(403, "AccessDenied", "Tokens are accepted over HTTPS only.");
                key = store.keyOfClient(oauthClient);
                if (key == null) throw new Refused(403, "AccessDenied", "This OAuth client has no access to shared data.");
                if (rec != null) rec.backend = "s3:- " + key.id;
                if (!key.usable()) throw new Refused(403, "AccessDenied", "This access is switched off or has expired.");
            } else {
                if (params.containsKey("X-Amz-Signature") || params.containsKey("Signature")) throw new Refused(501, "NotImplemented", "Presigned links are not supported.");
                SigV4.Auth auth = SigV4.parse(in.get(HttpHeaderNames.AUTHORIZATION));
                if (auth == null) throw new Refused(403, "AccessDenied", "Sign the request with your access key (AWS Signature Version 4).");
                key = store.key(auth.keyId());
                String secret = store.keySecret(auth.keyId());
                if (key == null || secret == null) throw new Refused(403, "InvalidAccessKeyId", "This access key is not known here.");
                String stamp = in.get("x-amz-date"), sha = in.get("x-amz-content-sha256");
                if (stamp == null || sha == null) throw new Refused(400, "InvalidRequest", "The x-amz-date and x-amz-content-sha256 headers are required.");
                long sent;
                try {
                    sent = LocalDateTime.parse(stamp, STAMP).toInstant(ZoneOffset.UTC).toEpochMilli();
                } catch (java.time.DateTimeException e) {
                    throw new Refused(400, "InvalidRequest", "x-amz-date is not a valid time.");
                }
                if (!SigV4.verify(auth, secret, method, rawPath, rawQuery, this::header, sha)) throw new Refused(403, "SignatureDoesNotMatch", "The signature does not match. Check the secret key.");
                if (Math.abs(System.currentTimeMillis() - sent) > SKEW_MS) throw new Refused(403, "RequestTimeTooSkewed", "The request's time is too far from the server's time.");
                if (rec != null) rec.backend = "s3:- " + key.id;       // refusals from here on show in this key's activity
                if (!key.usable()) throw new Refused(403, "AccessDenied", "This access key is switched off or has expired.");

                // ---- the body is what was signed
                if (sha.equals(SigV4.TRAILER)) body = SigV4.unchunk(body, trailers);
                else if (sha.startsWith("STREAMING-")) throw new Refused(501, "NotImplemented", "Uploads with signed chunks are not supported. Send them over HTTPS, where clients skip chunk signing.");
                else if (!sha.equals(SigV4.UNSIGNED) && !sha.equals(S3Client.sha256(body))) throw new Refused(400, "XAmzContentSHA256Mismatch", "The body does not match x-amz-content-sha256.");
            }

            // ---- what for
            String below = rawPath;
            if (basePath != null && basePath.length() > 1 && rawPath.startsWith(basePath)) below = rawPath.substring(Slashes.trimEnd(basePath).length());
            String asked = SigV4.decode(below);
            if (fixedShare != null && !rest) throw new Refused(400, "InvalidRequest", "This address serves one storage with the REST calls. S3 tools use the address that serves all shares.");
            Target t = fixedShare == null ? target(asked) : target("/" + fixedShare + (asked.startsWith("/") ? "" : "/") + asked);
            resource = "/" + t.share() + (t.key().isEmpty() ? "" : "/" + t.key());
            if (t.share().isEmpty()) {
                if (!method.equals("GET")) throw new Refused(405, "MethodNotAllowed", "Only listing is possible here.");
                if (rest) {
                    List<Map<String, Object>> shares = new ArrayList<>();
                    key.grants.forEach((name, r) -> { if (!r.isEmpty() && store.share(name) != null) shares.add(Map.of("name", name, "rights", r)); });
                    json(200, Map.of("shares", shares));
                } else {
                    listShares(key);
                }
                return;
            }
            S3ProxyStore.Share share = store.share(t.share());
            List<String> rights = key.grants.get(t.share());
            // a share the key has nothing to do with looks the same as one that doesn't exist
            if (share == null || rights == null || rights.isEmpty()) throw new Refused(404, "NoSuchBucket", "The bucket does not exist.");
            if (rec != null) rec.backend = "s3:" + share.name + " " + key.id;
            if (rest) {
                Store files = store.files(share);
                if (files == null) throw new Refused(503, "ServiceUnavailable", "This share is not set up completely.");
                rest(t, files, rights, params);
                return;
            }
            S3Client.Config cfg = store.backend(share);
            if (cfg == null) throw store.files(share) != null ? new Refused(501, "NotImplemented", "This share is not in an S3 bucket. Use the REST calls, or SFTP.")
                    : new Refused(503, "ServiceUnavailable", "This bucket is not set up completely.");
            String folder = cfg.prefix.isEmpty() ? "" : cfg.prefix + "/";

            if (t.key().isEmpty()) {
                if (head) {
                    full(200, null, new byte[0], Map.of("x-amz-bucket-region", cfg.region));
                } else if (method.equals("GET") && params.containsKey("location")) {
                    full(200, "application/xml", xml("<LocationConstraint" + XMLNS + ">" + escape(cfg.region) + "</LocationConstraint>"), Map.of());
                } else if (method.equals("GET") && LIST_PARAMS.containsAll(params.keySet())) {
                    need(rights, "list");
                    List<String[]> out = new ArrayList<>();
                    boolean prefixed = false;
                    for (String[] p : query) {
                        if (p[0].equals("x-id")) continue;
                        boolean name = p[0].equals("prefix") || p[0].equals("start-after") || p[0].equals("marker");
                        prefixed |= p[0].equals("prefix");
                        out.add(new String[]{p[0], name ? folder + p[1] : p[1]});
                    }
                    if (!prefixed && !folder.isEmpty()) out.add(new String[]{"prefix", folder});
                    HttpResponse<InputStream> r = send(cfg, "GET", "", out, new TreeMap<>(), null);
                    byte[] b;
                    try (InputStream s = r.body()) {
                        b = s.readAllBytes();
                    }
                    if (r.statusCode() != 200) throw refused(r.statusCode(), b, false);
                    full(200, "application/xml", rewriteList(new String(b, StandardCharsets.UTF_8), share.name, folder).getBytes(StandardCharsets.UTF_8), Map.of());
                } else if (method.equals("GET") || method.equals("POST")) {
                    throw new Refused(501, "NotImplemented", "This bucket operation is not supported.");
                } else {
                    throw new Refused(403, "AccessDenied", "Buckets can't be created, changed or deleted here.");
                }
                return;
            }

            if (in.contains("x-amz-copy-source")) throw new Refused(501, "NotImplemented", "Copying is not supported.");
            for (String p : params.keySet()) if (!p.equals("x-id")) throw new Refused(501, "NotImplemented", "This object operation is not supported (" + p + ").");
            TreeMap<String, String> out = new TreeMap<>();
            for (String n : TO_BUCKET) if (in.contains(n)) out.put(n, header(n));
            switch (method) {
                case "GET", "HEAD" -> {
                    need(rights, "read");
                    if (in.contains("x-amz-checksum-mode")) out.put("x-amz-checksum-mode", in.get("x-amz-checksum-mode"));
                    stream(send(cfg, method, folder + t.key(), List.of(), out, null));
                }
                case "PUT" -> {
                    need(rights, "write");
                    for (Map.Entry<String, String> e : in) {
                        String n = e.getKey().toLowerCase();
                        if (n.startsWith("x-amz-meta-") || n.startsWith("x-amz-checksum-")) out.put(n, header(n));
                    }
                    trailers.forEach((n, v) -> { if (n.startsWith("x-amz-checksum-")) out.put(n, v); });
                    // "aws-chunked" described the wrapping taken off above; anything else describes the object itself
                    String enc = in.get(HttpHeaderNames.CONTENT_ENCODING);
                    if (enc != null) {
                        enc = String.join(",", List.of(enc.split("\\s*,\\s*")).stream().filter(x -> !x.equalsIgnoreCase("aws-chunked") && !x.isBlank()).toList());
                        if (!enc.isEmpty()) out.put("content-encoding", enc);
                    }
                    stream(send(cfg, "PUT", folder + t.key(), List.of(), out, body));
                }
                case "DELETE" -> {
                    need(rights, "delete");
                    stream(send(cfg, "DELETE", folder + t.key(), List.of(), new TreeMap<>(), null));
                }
                default -> throw new Refused(501, "NotImplemented", "This operation is not supported. Large (multipart) uploads are not available yet.");
            }
        }

        // ------------------------------------------------------------------ the same calls for every kind of storage

        /** GET a folder lists it, GET a file downloads it, PUT uploads (or makes a folder: name ending in /), POST saves what is posted as a file, DELETE removes. */
        void rest(Target t, Store files, List<String> rights, Map<String, String> params) throws IOException {
            String path = Slashes.trimEnd(t.key());
            boolean folder = t.key().isEmpty() || t.key().endsWith("/");
            for (String part : path.split("/", -1)) if (part.isEmpty() && !path.isEmpty()) throw new Refused(400, "InvalidName", "Names can't contain an empty folder (//).");
            switch (method) {
                case "GET", "HEAD" -> {
                    Store.Item item = folder ? null : files.stat(path);
                    if (!folder && item == null) throw new java.nio.file.NoSuchFileException(path);
                    if (folder || item.dir()) {
                        need(rights, "list");
                        List<Store.Item> items = new ArrayList<>(files.list(path));
                        if (items.isEmpty() && !path.isEmpty() && (item == null ? files.stat(path) : item) == null) throw new java.nio.file.NoSuchFileException(path);
                        items.sort(java.util.Comparator.comparing(Store.Item::name));
                        List<Map<String, Object>> out = new ArrayList<>();
                        for (Store.Item i : items) {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("name", i.name());
                            m.put("type", i.dir() ? "folder" : "file");
                            if (!i.dir()) m.put("size", i.size());
                            if (i.modified() > 0) m.put("modified", Instant.ofEpochMilli(i.modified()).toString());
                            out.add(m);
                        }
                        Map<String, Object> o = new LinkedHashMap<>();
                        o.put("path", root(t) + (path.isEmpty() ? "" : path + "/"));
                        o.put("items", out);
                        json(200, o);
                        return;
                    }
                    need(rights, "read");
                    long from = 0, end = item.size() - 1;
                    String range = in.get(HttpHeaderNames.RANGE);
                    boolean part = false;
                    if (range != null) {
                        Matcher m = Pattern.compile("bytes=(\\d{1,18})-(\\d{0,18})").matcher(range.trim());
                        if (m.matches()) {
                            from = Long.parseLong(m.group(1));
                            if (!m.group(2).isEmpty()) end = Math.min(end, Long.parseLong(m.group(2)));
                            if (from > end) throw new Refused(416, "InvalidRange", "The requested range is not available.");
                            part = true;
                        }
                    }
                    DefaultHttpHeaders h = new DefaultHttpHeaders();
                    h.set(HttpHeaderNames.CONTENT_TYPE, "application/octet-stream");
                    h.set(HttpHeaderNames.CONTENT_LENGTH, end - from + 1);
                    h.set(HttpHeaderNames.ACCEPT_RANGES, "bytes");
                    if (item.modified() > 0) h.set(HttpHeaderNames.LAST_MODIFIED, DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(item.modified()).atZone(ZoneOffset.UTC)));
                    if (part) h.set(HttpHeaderNames.CONTENT_RANGE, "bytes " + from + "-" + end + "/" + item.size());
                    pass(part ? 206 : 200, h, head ? null : files.read(path, from), end - from + 1);
                }
                case "PUT" -> {
                    need(rights, "write");
                    if (path.isEmpty()) throw new Refused(400, "InvalidName", "Give the file a name.");
                    if (folder) files.mkdir(path);
                    else files.write(path, body);
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("path", root(t) + path + (folder ? "/" : ""));
                    if (!folder) o.put("size", body.length);
                    json(201, o);
                }
                case "POST" -> {
                    // what is posted is kept as a file: under the name given, or under a new name when the address is a folder
                    need(rights, "write");
                    if (body.length == 0) throw new Refused(400, "EmptyBody", "There is nothing to save.");
                    String type = String.valueOf(in.get(HttpHeaderNames.CONTENT_TYPE)).toLowerCase();
                    if (type.contains("json")) {
                        try {
                            S3ProxyStore.JSON.readTree(body);
                        } catch (IOException e) {
                            throw new Refused(400, "InvalidJson", "The body is not valid JSON.");
                        }
                    }
                    Store.Item at = folder ? null : files.stat(path);
                    String name = path;
                    if (folder || at != null && at.dir()) {
                        if (folder && !path.isEmpty() && files.stat(path) == null) files.mkdir(path);
                        String ext = type.contains("json") ? ".json" : type.contains("csv") ? ".csv" : type.contains("xml") ? ".xml" : type.startsWith("text/") ? ".txt" : ".bin";
                        byte[] r = new byte[4];
                        new java.security.SecureRandom().nextBytes(r);
                        name = (path.isEmpty() ? "" : path + "/") + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC).format(Instant.now())
                                + "-" + java.util.HexFormat.of().formatHex(r) + ext;
                    }
                    files.write(name, body);
                    Map<String, Object> o = new LinkedHashMap<>();
                    o.put("path", root(t) + name);
                    o.put("size", body.length);
                    json(201, o);
                }
                case "DELETE" -> {
                    need(rights, "delete");
                    if (path.isEmpty()) throw new Refused(403, "AccessDenied", "A share can't be deleted here.");
                    Store.Item item = files.stat(path);
                    if (item == null) throw new java.nio.file.NoSuchFileException(path);
                    if (!item.dir()) {
                        files.delete(path);
                    } else {
                        if ("true".equals(params.get("recursive"))) empty(files, path, new int[]{10_000});
                        files.rmdir(path);
                    }
                    full(204, null, new byte[0], Map.of());
                }
                default -> throw new Refused(405, "MethodNotAllowed", "Use GET, PUT, POST or DELETE.");
            }
        }

        /** Where a share's files start in the paths this address answers with. */
        String root(Target t) {
            return fixedShare == null ? "/" + t.share() + "/" : "/";
        }

        void json(int status, Object o) throws IOException {
            full(status, "application/json", S3ProxyStore.JSON.writeValueAsBytes(o), Map.of());
        }

        /** Headers, then exactly {@code length} bytes of the stream, each part sent only after the client took the one before. */
        void pass(int status, HttpHeaders headers, InputStream s, long length) throws IOException {
            DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
            resp.headers().set(headers);
            extra.forEach(resp.headers()::set);
            answered = true;
            ctx.write(resp);
            long total = 0;
            if (s != null) {
                try (s) {
                    byte[] buf = new byte[65536];
                    for (int n; total < length && (n = s.read(buf, 0, (int) Math.min(buf.length, length - total))) > 0; total += n)
                        ctx.writeAndFlush(new DefaultHttpContent(Unpooled.copiedBuffer(buf, 0, n))).sync();
                } catch (Exception e) {
                    finish(status, total);
                    ctx.close();
                    return;
                }
                if (total < length) {       // the storage stopped early: the client must not take this for the whole file
                    finish(status, total);
                    ctx.close();
                    return;
                }
            }
            done(status, total, ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT));
        }

        static void need(List<String> rights, String right) {
            if (!rights.contains(right)) throw new Refused(403, "AccessDenied", "This access key may not " + right + " here.");
        }

        /** What the partner hears when the real bucket said no: its error code, never its names. */
        Refused refused(int status, byte[] answer, boolean object) {
            Matcher m = Pattern.compile("<Code>([A-Za-z0-9]+)</Code>").matcher(new String(answer, StandardCharsets.UTF_8));
            String code = m.find() ? m.group(1) : "";
            LOG.debug("S3 proxy: the storage answered {} {} for {}", status, code, resource);
            if (status == 404) return object ? new Refused(404, "NoSuchKey", "The object does not exist.") : new Refused(404, "NoSuchBucket", "The bucket does not exist.");
            if (status == 403) return new Refused(403, "AccessDenied", "The storage refused the request" + (code.isEmpty() ? "." : " (" + code + ")."));
            if (status == 412) return new Refused(412, "PreconditionFailed", "A condition of the request did not hold.");
            if (status == 416) return new Refused(416, "InvalidRange", "The requested range is not available.");
            if (status >= 500) return new Refused(503, "ServiceUnavailable", "The storage is not available. Try again.");
            return new Refused(status, code.isEmpty() ? "InvalidRequest" : code, "The storage did not accept the request.");
        }

        /** Passes the bucket's answer on as it arrives; the next part is read only after the client took the last one. */
        void stream(HttpResponse<InputStream> r) throws IOException {
            int status = r.statusCode();
            InputStream s = r.body();
            if (status / 100 != 2 && status != 304) {
                byte[] b;
                try (s) {
                    b = head ? new byte[0] : s.readNBytes(65536);
                }
                throw refused(status, b, true);
            }
            DefaultHttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
            r.headers().map().forEach((n, v) -> {
                String name = n.toLowerCase();
                if (TO_CLIENT.contains(name) || name.startsWith("x-amz-meta-") || name.startsWith("x-amz-checksum-")) resp.headers().set(name, v.get(0));
            });
            extra.forEach(resp.headers()::set);
            boolean empty = head || status == 304 || status == 204;
            if (!empty && !resp.headers().contains(HttpHeaderNames.CONTENT_LENGTH)) HttpUtil.setTransferEncodingChunked(resp, true);
            answered = true;
            ctx.write(resp);
            long total = 0;
            try (s) {
                byte[] buf = new byte[65536];
                for (int n; !empty && (n = s.read(buf)) > 0; total += n) ctx.writeAndFlush(new DefaultHttpContent(Unpooled.copiedBuffer(buf, 0, n))).sync();
            } catch (Exception e) {
                // the client left, or the bucket stopped half-way: the answer has begun, so the connection is all that can still be closed
                finish(status, total);
                ctx.close();
                return;
            }
            done(status, total, ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT));
        }

        void listShares(S3ProxyStore.Key key) {
            StringBuilder b = new StringBuilder("<ListAllMyBucketsResult" + XMLNS + "><Owner><ID>" + key.id + "</ID><DisplayName>" + escape(key.label) + "</DisplayName></Owner><Buckets>");
            String created = Instant.ofEpochMilli(key.created).toString();
            key.grants.forEach((name, rights) -> {
                if (!rights.isEmpty() && S3ProxyStore.get().share(name) != null) b.append("<Bucket><Name>").append(name).append("</Name><CreationDate>").append(created).append("</CreationDate></Bucket>");
            });
            full(200, "application/xml", xml(b.append("</Buckets></ListAllMyBucketsResult>").toString()), Map.of());
        }

        static byte[] xml(String body) {
            return ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + body).getBytes(StandardCharsets.UTF_8);
        }

        void error(int status, String code, String message) {
            if (answered) {
                ctx.close();
                return;
            }
            if (rest) {
                byte[] b = ("{\"error\":\"" + code + "\",\"message\":\"" + String.valueOf(message).replace("\\", "\\\\").replace("\"", "\\\"") + "\"}").getBytes(StandardCharsets.UTF_8);
                full(status, "application/json", b, status == 401 ? Map.of("WWW-Authenticate", "Basic realm=\"files\"") : Map.of());
                return;
            }
            String id = rec == null || rec.traceId == null ? "" : rec.traceId;
            full(status, "application/xml", xml("<Error><Code>" + code + "</Code><Message>" + escape(String.valueOf(message)) + "</Message><Resource>" + escape(resource)
                    + "</Resource><RequestId>" + escape(id) + "</RequestId></Error>"), Map.of());
        }

        void full(int status, String type, byte[] body, Map<String, String> more) {
            answered = true;
            DefaultFullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status), head ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(body));
            if (type != null) resp.headers().set(HttpHeaderNames.CONTENT_TYPE, type);
            resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, body.length);
            more.forEach(resp.headers()::set);
            extra.forEach(resp.headers()::set);
            done(status, head ? 0 : body.length, ctx.writeAndFlush(resp));
        }

        void finish(int status, long bytes) {
            if (rec == null) return;
            rec.bytesOut = bytes;
            rec.finish(status, "s3");
        }

        void done(int status, long bytes, ChannelFuture f) {
            finish(status, bytes);
            if (!keepAlive) {
                f.addListener(ChannelFutureListener.CLOSE);
                return;
            }
            f.addListener(x -> {
                if (x.isSuccess()) ctx.channel().read();
                else ctx.close();
            });
        }
    }
}
