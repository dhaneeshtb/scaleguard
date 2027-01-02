package com.scaleguard.server.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.ClientIpResolver;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Protection against floods of requests, all of it off unless switched on (Rate limiting page, {@code /ratelimit/protect}):
 * <ul>
 *   <li><b>Automatic blocking.</b> An address refused again and again (rate limit or firewall) within a short time is
 *       put on the blocked list for a while, longer each time it comes back. From then on it is turned away at the
 *       first step, before any route, limit or firewall work is done for it. The block is an ordinary, expiring entry
 *       of the blocked list: visible there with its reason, removable by hand, shared by a cluster.</li>
 *   <li><b>Slow clients and connection caps</b> ({@link com.scaleguard.server.http.reverse.SlowClientGuard}).</li>
 * </ul>
 * It does not help against a flood bigger than the network line: that has to be absorbed before it reaches this server.
 * Nothing here is on the path of a request that is served: strikes are only counted when a request is refused.
 */
public final class Protection {
    private static final Logger LOG = LoggerFactory.getLogger(Protection.class);
    static final String PROPERTY = "ratelimit.protect";

    /** Settings as stored. Plain fields: read on refusals and when a connection opens, never per served request. */
    public static final class Settings {
        public boolean autoBlock;
        public int strikes = 30, windowSeconds = 60, blockSeconds = 300, maxBlockSeconds = 86_400;
        public boolean slowClients;
        public int headerSeconds = 30, bodySeconds = 60;
        /** Open connections one address may hold; 0 = no cap. */
        public int maxConnsPerIp;
        /** A connection with no request under way is closed after this many seconds (nginx keepalive_timeout); 0 = never. */
        public int idleSeconds;
        /** Open connections in all; further ones are refused. 0 = no limit. */
        public int maxConns;
    }

    private static volatile Settings settings = new Settings();
    static {
        try {
            reload();       // first used when a connection opens or a request is refused: the configuration store is up by then
        } catch (Throwable e) {
            LOG.debug("Protection settings not loaded: {}", e.toString());
        }
    }
    private static final Map<String, long[]> STRIKES = new ConcurrentHashMap<>();       // address -> {count, window start}
    private static final Map<String, long[]> OFFENCES = new ConcurrentHashMap<>();      // address -> {times blocked, last}
    private static final LinkedBlockingQueue<String> TO_BLOCK = new LinkedBlockingQueue<>(10_000);
    /** Addresses on their way onto the blocked list: refusals that arrive in that instant are the same flood, not a new offence. */
    private static final java.util.Set<String> PENDING = ConcurrentHashMap.newKeySet();
    private static final LongAdder blocks = new LongAdder();
    private static volatile boolean started;

    private Protection() {}

    public static Settings settings() {
        return settings;
    }

    // ------------------------------------------------------------------ automatic blocking

    /** How long the n-th block of an address lasts: doubling from {@code base}, never over {@code max}. */
    static long blockSeconds(long offence, long base, long max) {
        return Math.min(max, base << Math.min(Math.max(offence, 1) - 1, 20));
    }

    /** Counts one refusal in {@code s} = {count, window start}; true when that makes {@code limit} within the window. */
    static boolean strike(long[] s, long now, long windowMs, int limit) {
        if (now - s[1] > windowMs) {
            s[0] = 0;
            s[1] = now;
        }
        if (++s[0] < limit) return false;
        s[0] = 0;
        s[1] = now;
        return true;
    }

    /**
     * A request from this address was refused (rate limit, firewall). Called on refusals of routed traffic only.
     * Never blocks an exempt address, a trusted proxy (that would block everyone behind it) or this machine.
     */
    public static void refused(String ip) {
        Settings s = settings;
        if (!s.autoBlock || ip == null || ip.isEmpty() || "unknown".equals(ip)) return;
        if (ip.startsWith("127.") || ip.equals("::1") || ip.equals("0:0:0:0:0:0:0:1") || ClientIpResolver.isTrusted(ip) || AccessLists.get().isExempt(ip)) return;
        if (STRIKES.size() > 100_000) STRIKES.clear();          // a flood from very many addresses: start counting afresh, don't grow
        long[] c = STRIKES.computeIfAbsent(ip, k -> new long[2]);
        boolean over;
        synchronized (c) {
            over = strike(c, System.currentTimeMillis(), s.windowSeconds * 1000L, s.strikes);
        }
        if (over && PENDING.add(ip)) {
            if (TO_BLOCK.offer(ip)) start();
            else PENDING.remove(ip);
        }
    }

    private static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    block(TO_BLOCK.take());
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    LOG.warn("Automatic blocking: {}", e.toString());
                }
            }
        }, "sg-auto-block");     // the blocked list is saved to the database: not on an I/O thread
        t.setDaemon(true);
        t.start();
    }

    private static void block(String ip) throws Exception {
        Settings s = settings;
        long now = System.currentTimeMillis();
        OFFENCES.entrySet().removeIf(e -> now - e.getValue()[1] > 86_400_000L);
        long[] o = OFFENCES.computeIfAbsent(ip, k -> new long[2]);
        o[0]++;
        o[1] = now;
        long seconds = blockSeconds(o[0], s.blockSeconds, s.maxBlockSeconds);
        try {
            AccessLists.get().add(AccessLists.BLOCKED, ip, "Automatic: refused " + s.strikes + " times within " + s.windowSeconds + " s"
                    + (o[0] > 1 ? " (time " + o[0] + ")" : ""), seconds);
            blocks.increment();
            LOG.warn("Automatic blocking: {} is blocked for {} s after {} refusals within {} s", ip, seconds, s.strikes, s.windowSeconds);
        } catch (IllegalArgumentException e) {
            LOG.warn("Automatic blocking: {} could not be added: {}", ip, e.getMessage());     // the list is full
        } finally {
            STRIKES.remove(ip);
            PENDING.remove(ip);
        }
    }

    // ------------------------------------------------------------------ connections per address

    private static final Map<String, AtomicInteger> OPEN = new ConcurrentHashMap<>();
    private static final LongAdder refusedConnections = new LongAdder(), slowClosed = new LongAdder();

    /** A connection from this address opens: false when it already holds as many as allowed. Trusted proxies are not capped. */
    public static boolean opened(String ip, int max) {
        AtomicInteger n = OPEN.computeIfAbsent(ip, k -> new AtomicInteger());
        if (n.incrementAndGet() <= max || ClientIpResolver.isTrusted(ip)) return true;
        refusedConnections.increment();
        return false;
    }

    public static void closed(String ip) {
        AtomicInteger n = OPEN.get(ip);
        if (n != null && n.decrementAndGet() <= 0) OPEN.remove(ip, n);
    }

    public static void slowClosed() {
        slowClosed.increment();
    }

    private static final AtomicInteger ALL = new AtomicInteger();
    private static final LongAdder idleClosed = new LongAdder();

    /** A connection opens (counted while any connection setting is on): false when that is one more than allowed in all. */
    public static boolean openedOne(int max) {
        if (ALL.incrementAndGet() <= max || max <= 0) return true;
        refusedConnections.increment();
        return false;
    }

    public static void closedOne() {
        ALL.decrementAndGet();
    }

    public static void idleClosed() {
        idleClosed.increment();
    }

    // ------------------------------------------------------------------ settings

    public static synchronized void reload() {
        try {
            List<SystemProperty> rows = SystemPropertyDB.getInstance().readItems("id", List.of(PROPERTY));
            settings = rows.isEmpty() ? new Settings() : read(JSON.parse(rows.get(0).getValue()), new Settings());
        } catch (Exception e) {
            LOG.warn("Protection settings could not be read, keeping the current ones: {}", e.toString());
        }
    }

    private static int num(JsonNode n, String key, int current, int min, int max, String what) {
        if (!n.has(key)) return current;
        int v = n.path(key).asInt(Integer.MIN_VALUE);
        if (v < min || v > max) throw new IllegalArgumentException(what + " must be between " + min + " and " + max + ".");
        return v;
    }

    /** {@code from} with what {@code n} changes; throws IllegalArgumentException for a value out of range. */
    static Settings read(JsonNode n, Settings from) {
        Settings s = new Settings();
        s.autoBlock = n.has("autoBlock") ? n.path("autoBlock").asBoolean(false) : from.autoBlock;
        s.strikes = num(n, "strikes", from.strikes, 3, 100_000, "The number of refusals");
        s.windowSeconds = num(n, "windowSeconds", from.windowSeconds, 5, 3600, "The time they are counted over (seconds)");
        s.blockSeconds = num(n, "blockSeconds", from.blockSeconds, 10, 86_400, "The first block (seconds)");
        s.maxBlockSeconds = num(n, "maxBlockSeconds", from.maxBlockSeconds, 60, 30 * 86_400, "The longest block (seconds)");
        if (s.maxBlockSeconds < s.blockSeconds) throw new IllegalArgumentException("The longest block can't be shorter than the first.");
        s.slowClients = n.has("slowClients") ? n.path("slowClients").asBoolean(false) : from.slowClients;
        s.headerSeconds = num(n, "headerSeconds", from.headerSeconds, 5, 600, "The time to send a request's headers (seconds)");
        s.bodySeconds = num(n, "bodySeconds", from.bodySeconds, 5, 3600, "The pause allowed inside a request body (seconds)");
        s.maxConnsPerIp = num(n, "maxConnsPerIp", from.maxConnsPerIp, 0, 1_000_000, "Connections per address");
        s.idleSeconds = num(n, "idleSeconds", from.idleSeconds, 0, 86_400, "The idle time (seconds)");
        if (s.idleSeconds != 0 && s.idleSeconds < 5) throw new IllegalArgumentException("The idle time is 5 seconds or more, or 0 for never.");
        s.maxConns = num(n, "maxConns", from.maxConns, 0, 10_000_000, "Connections in all");
        return s;
    }

    public static synchronized void update(JsonNode n) throws Exception {
        Settings s = read(n, settings);
        long now = System.currentTimeMillis();
        SystemProperty p = new SystemProperty();
        p.setId(PROPERTY);
        p.setName(PROPERTY);
        p.setGroupname("ratelimit");
        p.setValue(((ObjectNode) JSON.parse(JSON.toString(view(s)))).without(List.of("automaticBlocks", "connectionsRefused", "slowClientsClosed", "openConnections", "idleClosed")).toString());
        p.setMts(now);
        p.setUts(now);
        SystemPropertyDB.getInstance().save(List.of(p));
        settings = s;
    }

    public static Map<String, Object> view() {
        return view(settings);
    }

    private static Map<String, Object> view(Settings s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("autoBlock", s.autoBlock);
        m.put("strikes", s.strikes);
        m.put("windowSeconds", s.windowSeconds);
        m.put("blockSeconds", s.blockSeconds);
        m.put("maxBlockSeconds", s.maxBlockSeconds);
        m.put("slowClients", s.slowClients);
        m.put("headerSeconds", s.headerSeconds);
        m.put("bodySeconds", s.bodySeconds);
        m.put("maxConnsPerIp", s.maxConnsPerIp);
        m.put("idleSeconds", s.idleSeconds);
        m.put("maxConns", s.maxConns);
        m.put("openConnections", ALL.get());
        m.put("idleClosed", idleClosed.sum());
        m.put("automaticBlocks", blocks.sum());
        m.put("connectionsRefused", refusedConnections.sum());
        m.put("slowClientsClosed", slowClosed.sum());
        return m;
    }
}
