package com.scaleguard.server.sites;

import com.scaleguard.server.analytics.AccessRecord;
import com.scaleguard.server.http.router.RouteTarget;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpChunkedInput;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.stream.ChunkedFile;
import io.netty.handler.stream.ChunkedWriteHandler;

import java.io.File;
import java.io.RandomAccessFile;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The site target in the request pipeline: the route has already passed IP lists, rate limiting, the WAF and
 * authentication, as for a proxied route. A request is only ever looked up in the live deploy's file list, so no address
 * can reach another file on the server.
 */
public final class SiteHandler {

    /** Bigger files are streamed instead of read into memory. */
    private static final int IN_MEMORY = 256 * 1024;

    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"), Map.entry("htm", "text/html; charset=utf-8"), Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("js", "text/javascript; charset=utf-8"), Map.entry("mjs", "text/javascript; charset=utf-8"), Map.entry("json", "application/json"),
            Map.entry("map", "application/json"), Map.entry("webmanifest", "application/manifest+json"), Map.entry("xml", "application/xml"),
            Map.entry("txt", "text/plain; charset=utf-8"), Map.entry("md", "text/markdown; charset=utf-8"), Map.entry("csv", "text/csv; charset=utf-8"),
            Map.entry("svg", "image/svg+xml"), Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("avif", "image/avif"), Map.entry("ico", "image/x-icon"),
            Map.entry("woff", "font/woff"), Map.entry("woff2", "font/woff2"), Map.entry("ttf", "font/ttf"), Map.entry("otf", "font/otf"),
            Map.entry("mp4", "video/mp4"), Map.entry("webm", "video/webm"), Map.entry("mp3", "audio/mpeg"), Map.entry("wav", "audio/wav"),
            Map.entry("pdf", "application/pdf"), Map.entry("wasm", "application/wasm"), Map.entry("zip", "application/zip"));

    /** Build tools put a content hash in these names, so browsers may keep them for good. */
    private static final Pattern HASHED = Pattern.compile("(^|.*/)(_next/static|_astro)/.*|.*[.-](?=[0-9a-f]*[0-9])(?=[0-9a-f]*[a-f])[0-9a-f]{8,}(\\.[a-z0-9]+)+"
            + "|(.*/)?assets/[^/]*-(?=[A-Za-z0-9_-]*[0-9A-Z])(?=[0-9_-]*[A-Za-z])[A-Za-z0-9_-]{8}\\.[a-z0-9]+");

    private SiteHandler() {}

    /** What to answer: a file, a redirect, or neither (not found). */
    record Match(String path, int status, String redirect) {}

    /** {@code path} is the request path below the route, decoded, without its first slash. */
    static Match match(Map<String, ?> files, String path, boolean spa, boolean wantsPage) {
        if (path.isEmpty() || path.endsWith("/")) {
            if (files.containsKey(path + "index.html")) return new Match(path + "index.html", 200, null);
        } else {
            if (files.containsKey(path)) return new Match(path, 200, null);
            if (files.containsKey(path + ".html")) return new Match(path + ".html", 200, null);
            if (files.containsKey(path + "/index.html")) return new Match(null, 308, "/");      // relative links on the page need the slash
        }
        // a missing script or image stays a 404: answering a page for it only hides the mistake
        if (spa && files.containsKey("index.html") && (wantsPage || SiteStore.extension(path).isEmpty())) return new Match("index.html", 200, null);
        return new Match(files.containsKey("404.html") ? "404.html" : null, 404, null);
    }

    static boolean longLived(String path, boolean built) {
        return built && HASHED.matcher(path).matches();
    }

    public static void handle(ChannelHandlerContext ctx, HttpRequest req, RouteTarget ts, AccessRecord rec, Map<String, String> extra) {
        boolean keepAlive = HttpUtil.isKeepAlive(req), head = req.method().name().equals("HEAD");
        Reply r = new Reply(ctx, rec, extra, keepAlive, head);
        SiteDef site = Sites.get().find(ts.getTargetSystem().getHost());
        if (site != null && rec != null) rec.backend = "site:" + site.name;
        if (!head && !req.method().name().equals("GET")) {
            r.text(405, "Method not allowed", Map.of("Allow", "GET, HEAD"));
            return;
        }
        Sites.Live live = site == null ? null : Sites.get().live(site.id);
        if (live == null) {
            r.text(503, site == null || site.live == null ? "This site has not been deployed yet." : "This site's files are not on this server yet.", Map.of("Retry-After", "10"));
            return;
        }
        String uri = req.uri(), raw = uri.split("[?#]", 2)[0], path;
        String base = ts.getSourceSystem().getBasePath();
        try {
            path = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            r.text(400, "Bad request", Map.of());
            return;
        }
        if (base != null && path.regionMatches(true, 0, base, 0, base.length())) {
            path = path.substring(base.length());
            if (!base.isEmpty() && !base.endsWith("/") && !path.isEmpty() && !path.startsWith("/")) {      // the route is /docs, the request /docs2
                r.text(404, "Not found", Map.of());
                return;
            }
        }
        if (path.isEmpty() && !raw.endsWith("/")) {        // the route is /docs and so is the request
            r.text(308, "", Map.of("Location", raw.replaceFirst("^/+", "/") + "/" + uri.substring(raw.length())));
            return;
        }
        if (path.startsWith("/")) path = path.substring(1);

        HttpHeaders h = req.headers();
        Match m = match(live.files(), path, site.spa, h.contains(HttpHeaderNames.ACCEPT) && h.get(HttpHeaderNames.ACCEPT).contains("text/html"));
        if (m.redirect() != null) {
            r.text(m.status(), "", Map.of("Location", raw.replaceFirst("^/+", "/") + m.redirect() + uri.substring(raw.length())));
            return;
        }
        if (m.path() == null) {
            r.text(404, "Not found", Map.of());
            return;
        }
        SiteStore.Entry e = live.files().get(m.path());
        boolean gzipOk = SiteStore.compressible(m.path(), e.size());
        String accepts = h.get(HttpHeaderNames.ACCEPT_ENCODING), range = h.get(HttpHeaderNames.RANGE);
        r.gzip = gzipOk && range == null && accepts != null && accepts.contains("gzip") && !accepts.contains("gzip;q=0");
        r.status = m.status();
        r.range = m.status() == 200 && !gzipOk ? range : null;
        r.ifRange = h.get(HttpHeaderNames.IF_RANGE);
        r.ifNoneMatch = m.status() == 200 ? h.get(HttpHeaderNames.IF_NONE_MATCH) : null;
        r.etag = (gzipOk ? "W/\"" : "\"") + e.hash() + "\"";
        r.headers = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK).headers();
        r.headers.set(HttpHeaderNames.CONTENT_TYPE, TYPES.getOrDefault(SiteStore.extension(m.path()), "application/octet-stream"));
        r.headers.set(HttpHeaderNames.ETAG, r.etag);
        r.headers.set(HttpHeaderNames.CACHE_CONTROL, longLived(m.path(), site.build) && m.status() == 200 ? "public, max-age=31536000, immutable" : "public, max-age=0, must-revalidate");
        if (gzipOk) r.headers.set(HttpHeaderNames.VARY, "Accept-Encoding");
        else r.headers.set(HttpHeaderNames.ACCEPT_RANGES, "bytes");

        File f = Sites.get().store.file(site.id, e.hash()).toFile();
        if (f.isFile()) {
            r.file(f);
        } else {
            // first request for this file on this node: bring it from S3, off the I/O thread
            Sites.get().fetch(site, m.path(), e).whenComplete((ok, err) -> ctx.executor().execute(() -> {
                if (err == null) r.file(f);
                else r.text(502, "This file could not be loaded.", Map.of());
            }));
        }
    }

    /** One response, written once. */
    private static final class Reply {
        final ChannelHandlerContext ctx;
        final AccessRecord rec;
        final Map<String, String> extra;
        final boolean keepAlive, head;
        HttpHeaders headers;
        boolean gzip;
        int status;
        String range, ifRange, ifNoneMatch, etag;

        Reply(ChannelHandlerContext ctx, AccessRecord rec, Map<String, String> extra, boolean keepAlive, boolean head) {
            this.ctx = ctx;
            this.rec = rec;
            this.extra = extra;
            this.keepAlive = keepAlive;
            this.head = head;
        }

        void text(int status, String text, Map<String, String> more) {
            HttpHeaders h = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK).headers();
            h.set(HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
            h.set(HttpHeaderNames.CACHE_CONTROL, "no-store");
            more.forEach(h::set);
            full(status, h, Unpooled.copiedBuffer(text, StandardCharsets.UTF_8));
        }

        void full(int status, HttpHeaders h, ByteBuf body) {
            int length = body.readableBytes();
            if (head) {
                body.release();
                body = Unpooled.EMPTY_BUFFER;
            }
            DefaultFullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status), body);
            resp.headers().set(h);
            if (status != 304) resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
            extra.forEach(resp.headers()::set);
            done(status, head ? 0 : length, ctx.writeAndFlush(resp));
        }

        void done(int status, long bytes, ChannelFuture f) {
            if (rec != null) {
                rec.bytesOut = bytes;
                rec.finish(status, "site");
            }
            if (!keepAlive) {
                f.addListener(ChannelFutureListener.CLOSE);
                return;
            }
            f.addListener(x -> {
                if (x.isSuccess()) ctx.channel().read();
                else ctx.close();
            });
        }

        void file(File f) {
            if (ifNoneMatch != null && (ifNoneMatch.contains(etag.replace("W/", "")) || ifNoneMatch.trim().equals("*"))) {
                headers.remove(HttpHeaderNames.CONTENT_TYPE);
                full(304, headers, Unpooled.EMPTY_BUFFER);
                return;
            }
            try {
                File from = f;
                if (gzip) {
                    File gz = new File(f.getPath() + ".gz");
                    if (gz.isFile()) {
                        from = gz;
                        headers.set(HttpHeaderNames.CONTENT_ENCODING, "gzip");
                    }
                }
                long size = from.length(), start = 0, end = size - 1;
                if (range != null && (ifRange == null || ifRange.equals(etag))) {
                    long[] part = range(range, size);
                    if (part != null && part[0] > part[1]) {
                        headers.set(HttpHeaderNames.CONTENT_RANGE, "bytes */" + size);
                        full(416, headers, Unpooled.buffer(0));
                        return;
                    }
                    if (part != null) {
                        start = part[0];
                        end = part[1];
                        status = 206;
                        headers.set(HttpHeaderNames.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + size);
                    }
                }
                long length = end - start + 1;
                if (length <= IN_MEMORY) {
                    byte[] b;
                    if (length == size) {
                        b = Files.readAllBytes(from.toPath());
                    } else {
                        b = new byte[(int) length];
                        try (RandomAccessFile raf = new RandomAccessFile(from, "r")) {
                            raf.seek(start);
                            raf.readFully(b);
                        }
                    }
                    full(status, headers, Unpooled.wrappedBuffer(b));
                    return;
                }
                if (head) {
                    HttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status), Unpooled.EMPTY_BUFFER);
                    resp.headers().set(headers);
                    resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
                    extra.forEach(resp.headers()::set);
                    done(status, 0, ctx.writeAndFlush(resp));
                    return;
                }
                ChunkedFile body = new ChunkedFile(new RandomAccessFile(from, "r"), start, length, 65536);      // closes the file when done
                HttpResponse resp = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
                resp.headers().set(headers);
                resp.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
                extra.forEach(resp.headers()::set);
                if (ctx.pipeline().get(ChunkedWriteHandler.class) == null) {
                    ctx.pipeline().addBefore(ctx.name(), "chunked-writer", new ChunkedWriteHandler());
                }
                ctx.write(resp);
                done(status, length, ctx.writeAndFlush(new HttpChunkedInput(body)));
            } catch (java.io.IOException e) {
                text(500, "This file could not be read.", Map.of());
            }
        }
    }

    /** One byte range: {first, last}; first > last when it lies outside the file; null when it isn't a single range (send it all). */
    static long[] range(String header, long size) {
        java.util.regex.Matcher m = Pattern.compile("bytes=(\\d{0,18})-(\\d{0,18})").matcher(header.trim());
        if (!m.matches() || (m.group(1).isEmpty() && m.group(2).isEmpty())) return null;
        if (m.group(1).isEmpty()) return new long[]{Math.max(0, size - Long.parseLong(m.group(2))), size - 1 - (Long.parseLong(m.group(2)) == 0 ? size : 0)};
        long a = Long.parseLong(m.group(1)), b = m.group(2).isEmpty() ? size - 1 : Math.min(size - 1, Long.parseLong(m.group(2)));
        if (!m.group(2).isEmpty() && Long.parseLong(m.group(2)) < a) return null;
        return a >= size ? new long[]{1, 0} : new long[]{a, b};
    }
}
