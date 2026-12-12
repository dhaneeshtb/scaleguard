package com.scaleguard.server.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Locates client IPs with an IP location service (ipgeolocation.io by default; see {@link GeoIpProviders}) and keeps the answers in the analytics database (table {@code ip_geo}),
 * so each public IP is looked up once, ever. Off unless enabled with an API key in the admin UI.
 * <p>
 * Calls are kept to a minimum: private, loopback and other non-public addresses are never sent; an IP already in
 * {@code ip_geo} (or already queued) is never sent again; lookups run one at a time on a background thread at a
 * capped rate and stop for the day at the daily limit; a rejected key pauses lookups until the settings change,
 * and "too many requests" pauses them for an hour. Nothing here runs on the request path: the access-log writer
 * only hands over IPs it has just written.
 */
public final class GeoIp {
    private static final Logger LOG = LoggerFactory.getLogger(GeoIp.class);
    static final String P_ENABLED = "geoip.enabled", P_KEY = "geoip.apiKey", P_DAILY = "geoip.dailyLimit", P_PROVIDER = "geoip.provider";
    public static final String GROUP = "geoip";
    private static final Integer PER_MINUTE = Integer.getInteger("scaleguard.geoip.perMinute");   // overrides the service's own pace
    private static final int QUEUE = 10_000;

    public record Settings(boolean enabled, String provider, String apiKey, int dailyLimit) {
        GeoIpProviders.Provider service() { return GeoIpProviders.get(provider); }
    }

    /** One stored answer; {@code error} is set (and the rest empty) when the service can't place the IP. */
    record Geo(String ip, String countryCode, String country, String region, String city, Double lat, Double lon, String org, String error) { }

    private static volatile Settings settings = load();
    private static final Set<String> known = ConcurrentHashMap.newKeySet();      // IPs already in ip_geo
    private static final Set<String> pending = ConcurrentHashMap.newKeySet();    // queued, not yet looked up
    private static final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>(QUEUE);
    private static final AtomicInteger today = new AtomicInteger();
    private static final LongAdder lookups = new LongAdder();
    private static volatile LocalDate day = LocalDate.now(ZoneOffset.UTC);
    private static volatile long pausedUntil;
    private static volatile String lastError;
    private static volatile boolean started;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private GeoIp() {}

    public static Settings settings() {
        return settings;
    }

    /** Called by the access-log writer with the client IPs it just stored. Cheap: set lookups only. */
    static void seen(List<AccessRecord> rows) {
        if (!settings.enabled()) return;
        if (!started) start();
        for (AccessRecord r : rows) offer(r.clientIp);
    }

    private static final Map<String, String> countries = new ConcurrentHashMap<>();   // ip -> country code, filled as asked
    private static final String NONE = "";
    private static final int MAX_COUNTRIES = 100_000;

    /**
     * The IP's two-letter country code, or null when it isn't known yet. An unknown IP is read from ip_geo (or looked
     * up, when IP location is on) in the background, so a later request has it. Never blocks the caller.
     */
    public static String countryOf(String ip) {
        if (ip == null) return null;
        String c = countries.get(ip);
        if (c != null) return c.isEmpty() ? null : c;
        if (!isPublic(ip)) return null;
        if (countries.size() > MAX_COUNTRIES) countries.clear();
        if (countries.putIfAbsent(ip, NONE) != null) return null;   // already being read
        Thread.ofVirtual().name("sg-geoip-country").start(() -> {
            try {
                String found = AccessLogStore.getInstance().withDb(db -> {
                    try (var ps = db.prepareStatement("SELECT country_code FROM ip_geo WHERE ip = ?")) {
                        ps.setString(1, ip);
                        try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
                    }
                });
                if (found != null && !found.isBlank()) countries.put(ip, found.toUpperCase(java.util.Locale.ROOT));
                else { countries.remove(ip); lookupSoon(ip); }
            } catch (Exception e) {
                // analytics storage is off: the IP stays unknown (let through) until the cache is next cleared
            }
        });
        return null;
    }

    /** Queue one IP for a lookup (when GeoIP is on), e.g. a blocked IP that never reached the access log. */
    public static void lookupSoon(String ip) {
        if (!settings.enabled()) return;
        if (!started) start();
        offer(ip);
    }

    static void offer(String ip) {
        if (ip == null || known.contains(ip) || !isPublic(ip) || !pending.add(ip)) return;
        if (!queue.offer(ip)) pending.remove(ip);   // full: it'll be offered again the next time it's seen
    }

    /** True for addresses worth a lookup: literal IPs that are not private, loopback, link-local, CGNAT, ULA or multicast. */
    static boolean isPublic(String ip) {
        if (ip.isEmpty() || ip.length() > 45 || !ip.matches("[0-9A-Fa-f:.]+")) return false;   // literals only: never a DNS lookup
        try {
            InetAddress a = InetAddress.ofLiteral(ip);
            if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress())
                return false;
            byte[] b = a.getAddress();
            if (b.length == 4) {
                int b0 = b[0] & 0xff, b1 = b[1] & 0xff;
                return !(b0 == 0 || b0 >= 240 || (b0 == 100 && b1 >= 64 && b1 < 128) || (b0 == 192 && b1 == 0 && (b[2] & 0xff) == 2)
                        || (b0 == 198 && b1 == 51 && (b[2] & 0xff) == 100) || (b0 == 203 && b1 == 0 && (b[2] & 0xff) == 113)
                        || (b0 == 198 && (b1 == 18 || b1 == 19)));
            }
            return (b[0] & 0xfe) != 0xfc && !(b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && (b[3] & 0xff) == 0xb8);   // ULA, documentation
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ worker

    private static synchronized void start() {
        if (started) return;
        started = true;
        Thread.ofVirtual().name("sg-geoip").start(GeoIp::run);
    }

    private static void run() {
        AccessLogStore store = AccessLogStore.getInstance();
        try {
            store.withDb(db -> {
                try (Statement s = db.createStatement(); ResultSet rs = s.executeQuery("SELECT ip FROM ip_geo")) {
                    while (rs.next()) known.add(rs.getString(1));
                }
                // the daily limit holds across restarts: every lookup made today is a row stamped today
                long dayStart = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
                try (var ps = db.prepareStatement("SELECT count(*) FROM ip_geo WHERE looked_up_ms >= ?")) {
                    ps.setLong(1, dayStart);
                    try (ResultSet rs = ps.executeQuery()) { if (rs.next()) today.set(rs.getInt(1)); }
                }
                return null;
            });
        } catch (Exception e) {
            lastError = "Analytics storage isn't available: " + e.getMessage();
            started = false;
            return;
        }
        backfill(store);
        while (true) {
            try {
                String ip = queue.take();
                while (!ready()) Thread.sleep(5_000);
                Geo g;
                try {
                    g = lookup(ip);
                } catch (Retry r) {
                    pending.remove(ip);   // offered again the next time it's seen
                    continue;
                }
                save(store, g);
                known.add(ip);
                pending.remove(ip);
                Thread.sleep(60_000L / Math.max(1, PER_MINUTE != null ? PER_MINUTE : settings.service().perMinute()));
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                LOG.warn("IP location: {}", e.toString());
            }
        }
    }

    /** Queues the busiest unknown IPs of the last week, so the map fills in right after IP location is turned on. */
    private static void backfill(AccessLogStore store) {
        try {
            AccessLogStore.Table t = store.query("SELECT client_ip FROM access_log_rows WHERE ts_ms >= ? AND client_ip IS NOT NULL"
                    + " AND client_ip NOT IN (SELECT ip FROM ip_geo) GROUP BY client_ip ORDER BY count(*) DESC LIMIT " + QUEUE,
                    List.of(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7)), QUEUE, 30);
            for (List<Object> r : t.rows()) offer(String.valueOf(r.get(0)));
        } catch (Exception e) {
            LOG.debug("IP location backfill: {}", e.toString());
        }
    }

    /** Waits out a pause, a disabled setting or a spent daily limit. */
    private static boolean ready() {
        Settings s = settings;
        if (!s.enabled() || (s.service().keyRequired() && s.apiKey().isBlank()) || System.currentTimeMillis() < pausedUntil) return false;
        LocalDate d = LocalDate.now(ZoneOffset.UTC);
        if (!d.equals(day)) { day = d; today.set(0); }
        return s.dailyLimit() <= 0 || today.get() < s.dailyLimit();
    }

    static final class Retry extends Exception {
        Retry() { super(null, null, false, false); }
    }

    private static Geo lookup(String ip) throws Retry, InterruptedException {
        GeoIpProviders.Provider p = settings.service();
        String key = settings.apiKey();
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(p.url().apply(key, ip))).timeout(Duration.ofSeconds(10)).GET()
                .header("Accept", "application/json");
        String auth = key.isBlank() ? null : p.auth().apply(key);
        if (auth != null) rb.header("Authorization", auth);
        HttpResponse<String> r;
        try {
            r = HTTP.send(rb.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            pause(TimeUnit.MINUTES.toMillis(5), "Couldn't reach " + p.label() + ": " + e.getMessage());
            throw new Retry();
        }
        today.incrementAndGet();
        lookups.increment();
        return answer(p, ip, r.statusCode(), r.body());
    }

    /** Reads a service's answer: a location, an IP it can't place (kept, never asked again), or a pause and retry. */
    static Geo answer(GeoIpProviders.Provider p, String ip, int sc, String body) throws Retry {
        JsonNode n = JSON.parse(body);
        String msg = message(n);
        if (sc == 401 || sc == 403) { pause(Long.MAX_VALUE, p.label() + " rejected the key" + (msg.isEmpty() ? "" : ": " + msg)); throw new Retry(); }
        if (sc == 429) { pause(TimeUnit.HOURS.toMillis(1), p.label() + " limit reached; trying again in an hour" + (msg.isEmpty() ? "" : ": " + msg)); throw new Retry(); }
        if (sc >= 500) { pause(TimeUnit.MINUTES.toMillis(5), p.label() + " answered " + sc); throw new Retry(); }
        if (sc != 200 || n == null) return new Geo(ip, null, null, null, null, null, null, null, msg.isEmpty() ? "HTTP " + sc : msg);
        GeoIpProviders.Problem problem = p.problem().apply(n);
        if (problem != null) {
            if (problem.keyOrQuota()) { pause(TimeUnit.HOURS.toMillis(1), p.label() + ": " + problem.message()); throw new Retry(); }
            return new Geo(ip, null, null, null, null, null, null, null, problem.message());
        }
        lastError = null;
        Geo g = p.parse().apply(ip, n);
        return g.lat() == null && g.country() == null ? new Geo(ip, null, null, null, null, null, null, null, "No location in the answer") : g;
    }

    private static void pause(long ms, String why) {
        pausedUntil = ms == Long.MAX_VALUE ? Long.MAX_VALUE : System.currentTimeMillis() + ms;
        lastError = why;
        LOG.warn("IP location paused: {}", why);
    }

    private static String message(JsonNode n) {
        if (n == null) return "";
        String m = GeoIpProviders.text(n.path("message"));
        if (m == null) m = GeoIpProviders.text(n.path("error"));
        if (m == null) m = GeoIpProviders.text(n.path("error").path("message"));
        if (m == null) m = GeoIpProviders.text(n.path("error").path("info"));
        if (m == null) m = GeoIpProviders.text(n.path("reason"));
        return m == null ? "" : m.length() > 200 ? m.substring(0, 200) : m;
    }

    private static void save(AccessLogStore store, Geo g) throws Exception {
        if (g.countryCode() != null && !g.countryCode().isBlank()) countries.put(g.ip(), g.countryCode().toUpperCase(java.util.Locale.ROOT));
        else countries.remove(g.ip());
        store.withDb(db -> {
            try (var ps = db.prepareStatement("INSERT OR REPLACE INTO ip_geo VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                ps.setString(1, g.ip()); ps.setString(2, g.countryCode()); ps.setString(3, g.country()); ps.setString(4, g.region());
                ps.setString(5, g.city()); ps.setObject(6, g.lat()); ps.setObject(7, g.lon()); ps.setString(8, g.org());
                ps.setLong(9, System.currentTimeMillis()); ps.setString(10, g.error());
                ps.executeUpdate();
            }
            return null;
        });
    }

    static final String TABLE = "CREATE TABLE IF NOT EXISTS ip_geo (ip VARCHAR PRIMARY KEY, country_code VARCHAR, country VARCHAR,"
            + " region VARCHAR, city VARCHAR, lat DOUBLE, lon DOUBLE, org VARCHAR, looked_up_ms BIGINT, error VARCHAR)";

    // ------------------------------------------------------------------ settings

    public static void update(boolean enabled, String provider, String apiKey, int dailyLimit) throws Exception {
        if (!GeoIpProviders.exists(provider)) throw new IllegalArgumentException("Unknown IP location service: " + provider);
        GeoIpProviders.Provider p = GeoIpProviders.get(provider);
        // a key belongs to one service: switching services without a new key clears it
        String key = apiKey != null ? apiKey.trim() : provider.equals(settings.provider()) ? settings.apiKey() : "";
        if (enabled && p.keyRequired() && key.isBlank()) throw new IllegalArgumentException("Enter your " + p.label() + " " + p.keyHint() + " to turn IP location on.");
        if (p.id().startsWith("maxmind") && !key.isBlank() && !key.matches("[^:\\s]+:\\S+"))
            throw new IllegalArgumentException("For MaxMind, enter accountId:licenseKey.");
        if (dailyLimit < 0 || dailyLimit > 10_000_000) throw new IllegalArgumentException("Daily limit must be between 0 (no limit) and 10000000.");
        long now = System.currentTimeMillis();
        List<SystemProperty> props = new ArrayList<>();
        props.add(prop(P_ENABLED, String.valueOf(enabled), now));
        props.add(prop(P_PROVIDER, provider, now));
        props.add(prop(P_KEY, key, now));
        props.add(prop(P_DAILY, String.valueOf(dailyLimit), now));
        SystemPropertyDB.getInstance().save(props);
        reload();
    }

    /** Re-reads the settings (saved here or on another cluster node); a changed key or limit lifts a pause. */
    public static void reload() {
        settings = load();
        pausedUntil = 0;
        lastError = null;
        if (settings.enabled()) start();
    }

    private static Settings load() {
        boolean enabled = false;
        String key = "", provider = GeoIpProviders.ALL.get(0).id();
        Integer daily = null;
        try {
            for (SystemProperty p : SystemPropertyDB.getInstance().readAll()) {
                if (p.getName() == null || p.getValue() == null) continue;
                switch (p.getName()) {
                    case P_ENABLED -> enabled = Boolean.parseBoolean(p.getValue());
                    case P_KEY -> key = p.getValue();
                    case P_DAILY -> daily = Integer.parseInt(p.getValue());
                    case P_PROVIDER -> provider = GeoIpProviders.exists(p.getValue()) ? p.getValue() : provider;
                    default -> { }
                }
            }
        } catch (Exception e) {
            LOG.debug("IP location settings: using defaults ({})", e.toString());
        }
        return new Settings(enabled, provider, key, daily != null ? daily : GeoIpProviders.get(provider).defaultDaily());
    }

    private static SystemProperty prop(String name, String value, long now) {
        SystemProperty p = new SystemProperty();
        p.setId(name);
        p.setName(name);
        p.setGroupname(GROUP);
        p.setValue(value);
        p.setMts(now);
        p.setUts(now);
        return p;
    }

    /** Settings and counters for the admin UI; the key itself is never sent back, only its last four characters. */
    static Map<String, Object> view() {
        Settings s = settings;
        if (s.enabled() && !started) start();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", s.enabled());
        m.put("provider", s.provider());
        m.put("providers", GeoIpProviders.ALL.stream().map(GeoIpProviders.Provider::view).toList());
        m.put("apiKeySet", !s.apiKey().isBlank());
        m.put("apiKeyHint", s.apiKey().length() > 4 ? "…" + s.apiKey().substring(s.apiKey().length() - 4) : "");
        m.put("dailyLimit", s.dailyLimit());
        m.put("located", known.size());
        m.put("queued", pending.size());
        m.put("lookupsToday", today.get());
        m.put("lookupsSinceStart", lookups.sum());
        m.put("paused", System.currentTimeMillis() < pausedUntil);
        m.put("lastError", lastError);
        return m;
    }
}
