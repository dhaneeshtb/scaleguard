package com.scaleguard.server.s3proxy;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Wrong passwords from one address, over SFTP or HTTP alike: after a few, the address is refused for a while. */
final class Lockout {

    static final int MAX_FAILURES = 5;
    static final long LOCK_MS = 15 * 60_000;
    private static final Map<String, long[]> FAILURES = new ConcurrentHashMap<>();     // address → {failures, first failure, locked until}

    private Lockout() {}

    static boolean locked(String ip, long now) {
        long[] f = FAILURES.get(ip);
        return f != null && f[2] > now;
    }

    static void failed(String ip, long now) {
        if (FAILURES.size() > 50_000) FAILURES.values().removeIf(f -> f[2] < now && now - f[1] > LOCK_MS);
        FAILURES.compute(ip, (k, f) -> {
            if (f == null || now - f[1] > LOCK_MS) f = new long[]{0, now, 0};
            if (++f[0] >= MAX_FAILURES) f[2] = now + LOCK_MS;
            return f;
        });
    }
}
