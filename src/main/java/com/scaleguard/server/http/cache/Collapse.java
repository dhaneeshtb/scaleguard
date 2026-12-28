package com.scaleguard.server.http.cache;

import io.netty.channel.ChannelHandlerContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Request collapsing (nginx proxy_cache_lock) for cache rules with {@code collapse}: of the identical requests that miss
 * the cache at the same time, one goes to the backend and the others wait for its answer, for at most {@link #WAIT_MS}.
 * Per node. Whoever leads must call {@link #done}; waiters then look in the cache once more.
 */
public final class Collapse {

    static final long WAIT_MS = 5_000;

    private static final Map<String, List<Runnable>> FLIGHTS = new ConcurrentHashMap<>();

    private Collapse() {}

    /** True when this request should go to the backend; false when {@code resume} will run (on its event loop) later. */
    public static boolean lead(ChannelHandlerContext ctx, String key, Runnable resume) {
        List<Runnable> mine = new ArrayList<>(2);
        boolean[] lead = {false};
        FLIGHTS.compute(key, (k, waiting) -> {
            if (waiting == null) {
                lead[0] = true;
                return mine;
            }
            waiting.add(() -> ctx.executor().execute(resume));
            return waiting;
        });
        if (lead[0]) ctx.executor().schedule(() -> {
            if (FLIGHTS.remove(key, mine)) run(mine);
        }, WAIT_MS, TimeUnit.MILLISECONDS);
        return lead[0];
    }

    /** The answer for {@code key} is in the cache, or there won't be one. */
    public static void done(String key) {
        List<Runnable> waiting = key == null ? null : FLIGHTS.remove(key);
        if (waiting != null) run(waiting);
    }

    private static void run(List<Runnable> waiting) {
        waiting.forEach(Runnable::run);
    }
}
