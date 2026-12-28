package com.scaleguard.server.http.cache;

import com.scaleguard.server.analytics.AccessRecord;
import com.scaleguard.server.http.router.RouteTarget;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.FullHttpResponse;

import java.util.List;

/**
 * Last good answer per cache key, for targets with {@code serveLastGood}: every 2xx answer replaces the stored one,
 * and when the circuit is open or the upstream fails, the stored one is served instead of an error, with
 * {@code X-ScaleGuard-Fallback: circuit-open | upstream-error} and {@code X-ScaleGuard-Fallback-Age} (seconds).
 * Kept in the configured response cache (in-memory or DuckDB) under {@code lg:<key>}.
 */
public final class LastGood {

    private LastGood() {}

    private static final String PREFIX = "lg:";
    private static final String STORED_AT = "X-ScaleGuard-Stored-At";

    /** Stores a copy of a 2xx answer (unpooled, so a replaced entry needs no release). */
    public static void save(RouteTarget rt, FullHttpResponse r) {
        if (rt == null || rt.getLastGoodKey() == null) return;
        int s = r.status().code();
        if (s < 200 || s >= 300) return;
        FullHttpResponse copy = r.replace(Unpooled.copiedBuffer(r.content()));
        copy.headers().set(STORED_AT, System.currentTimeMillis());
        CacheManagers.get().saveFresh(rt.getTargetSystem(), PREFIX + rt.getLastGoodKey(), copy, rt.getTargetSystem().lastGoodTtlSeconds());
    }

    /** Writes the last good answer to the client; false when there is none (the caller sends its error). */
    public static boolean serve(Channel client, RouteTarget rt, String reason, AccessRecord rec) {
        if (rt == null || rt.getLastGoodKey() == null || !rt.getTargetSystem().serveLastGood() || !client.isActive()) return false;
        CachedResponse cr = CacheManagers.get().lookup(rt.getTargetSystem(), PREFIX + rt.getLastGoodKey());
        if (cr == null || !(cr.getResponse() instanceof List<?> list) || list.isEmpty() || !(list.get(0) instanceof FullHttpResponse r)) return false;
        String at = r.headers().get(STORED_AT);
        r.headers().remove(STORED_AT);
        r.headers().remove("X-Cache");
        r.headers().set("X-ScaleGuard-Fallback", reason);
        if (at != null) {
            try {
                r.headers().set("X-ScaleGuard-Fallback-Age", Math.max(0, (System.currentTimeMillis() - Long.parseLong(at)) / 1000));
            } catch (NumberFormatException ignored) { }
        }
        if (rec != null) rec.finish(r.status().code(), AccessRecord.FALLBACK);
        client.writeAndFlush(r);
        return true;
    }
}
