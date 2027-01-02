package com.scaleguard.server.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.ClientIpResolver;
import com.scaleguard.server.http.router.IpRanges;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Reputation lists: published lists of addresses that many others have seen attacking. ScaleGuard's own protection
 * blocks an address after it has misbehaved here; a list refuses it on its first request. None is used until an
 * admin adds one (Rate limiting page, {@code /ratelimit/feeds}).
 * <p>
 * Each list is fetched on its own schedule, on a thread of its own, and kept in a file so a restart does not need
 * the network; a fetch that fails keeps the last good copy. All lists together are one {@link IpRanges}, swapped in
 * whole. Asking it costs one field read while no list is set, and one binary search otherwise. Exempt addresses and
 * trusted proxies are never refused, and private and reserved ranges are dropped when a list is read. Each node of a
 * cluster fetches for itself; which lists to use is shared.
 */
public final class ReputationLists {
    private static final Logger LOG = LoggerFactory.getLogger(ReputationLists.class);
    static final String PROPERTY = "ratelimit.feeds";
    static final int MAX_LISTS = 10, MAX_LINES = 2_000_000;
    static final long MAX_BYTES = 64L << 20;

    /** One list as an admin set it. */
    public static final class Feed {
        public String name = "", url = "";
        public int hours = 24;
        /** Off = kept, with its saved copy, but not fetched and not used. */
        public boolean on = true;
    }

    /** What this node knows about a list. */
    private static final class Status {
        volatile IpRanges ranges = IpRanges.EMPTY;
        volatile long fetchedAt, triedAt;
        volatile String error = "";
        volatile boolean wanted;        // an admin asked for it to be fetched now
        final LongAdder refused = new LongAdder();
    }

    private static volatile List<Feed> feeds = List.of();
    private static volatile IpRanges all = IpRanges.EMPTY;
    private static final Map<String, Status> STATUS = new ConcurrentHashMap<>();
    private static final LongAdder refused = new LongAdder();
    private static volatile boolean started;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();

    static {
        try {
            reload();
        } catch (Throwable e) {
            LOG.debug("Reputation lists not loaded: {}", e.toString());
        }
    }

    private ReputationLists() {}

    /** True when the client is on a reputation list (and is neither exempt nor a trusted proxy). Routed traffic only. */
    public static boolean listed(String clientIp) {
        IpRanges r = all;
        if (r.isEmpty() || !r.contains(clientIp)) return false;
        if (AccessLists.get().isExempt(clientIp) || ClientIpResolver.isTrusted(clientIp)) return false;
        refused.increment();
        for (Feed f : feeds) {          // which list it was, for the admin: only on a refusal, never for a request that is served
            Status s = STATUS.get(f.url);
            if (f.on && s != null && s.ranges.contains(clientIp)) {
                s.refused.increment();
                break;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ settings

    public static synchronized void reload() {
        try {
            List<SystemProperty> rows = SystemPropertyDB.getInstance().readItems("id", List.of(PROPERTY));
            List<Feed> next = new ArrayList<>();
            if (!rows.isEmpty()) for (JsonNode n : JSON.parse(rows.get(0).getValue())) next.add(feed(n));
            apply(next);
        } catch (Exception e) {
            LOG.warn("Reputation lists: settings could not be read, keeping the current ones: {}", e.toString());
        }
    }

    private static Feed feed(JsonNode n) {
        Feed f = new Feed();
        f.name = n.path("name").asText("");
        f.url = n.path("url").asText("");
        f.hours = n.path("hours").asInt(24);
        f.on = n.path("on").asBoolean(true);
        return f;
    }

    private static void apply(List<Feed> next) {
        feeds = List.copyOf(next);
        STATUS.keySet().removeIf(url -> next.stream().noneMatch(f -> f.url.equals(url)));
        for (Feed f : next) {
            Status s = STATUS.computeIfAbsent(f.url, k -> new Status());
            if (s.ranges.isEmpty() && s.fetchedAt == 0) fromFile(f, s);         // what was fetched before the restart
        }
        rebuild();
        if (!next.isEmpty()) start();
    }

    private static void rebuild() {
        IpRanges.Builder b = new IpRanges.Builder();
        for (Feed f : feeds) {
            Status s = STATUS.get(f.url);
            if (f.on && s != null) b.addAll(s.ranges);
        }
        all = b.build();
    }

    private static void save(List<Feed> next) throws Exception {
        ArrayNode a = JSON.array();
        for (Feed f : next) a.addObject().put("name", f.name).put("url", f.url).put("hours", f.hours).put("on", f.on);
        long now = System.currentTimeMillis();
        SystemProperty p = new SystemProperty();
        p.setId(PROPERTY);
        p.setName(PROPERTY);
        p.setGroupname("ratelimit");
        p.setValue(a.toString());
        p.setMts(now);
        p.setUts(now);
        SystemPropertyDB.getInstance().save(List.of(p));
        apply(next);
    }

    /**
     * Adds a list, or changes one already there (found by its address): only what is given changes, so
     * {@code {"url", "on": false}} pauses a list and {@code {"url", "hours": 6}} changes how often it is fetched.
     */
    public static synchronized void add(JsonNode n) throws Exception {
        Feed f = feed(n);
        Feed had = feeds.stream().filter(x -> x.url.equals(n.path("url").asText("").trim())).findFirst().orElse(null);
        if (had != null) {
            if (!n.has("name") || n.path("name").asText("").isBlank()) f.name = had.name;
            if (!n.has("hours")) f.hours = had.hours;
            if (!n.has("on")) f.on = had.on;
        }
        f.url = f.url.trim();
        f.name = f.name.trim();
        URI u;
        try {
            u = URI.create(f.url);
        } catch (IllegalArgumentException e) {
            u = null;
        }
        if (u == null || u.getHost() == null || !("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme())))
            throw new IllegalArgumentException("A list's address looks like https://example.org/list.txt");
        if (f.name.isEmpty()) f.name = u.getHost();
        if (f.name.length() > 60) throw new IllegalArgumentException("Give the list a shorter name.");
        if (f.hours < 1 || f.hours > 720) throw new IllegalArgumentException("A list is fetched every 1 to 720 hours.");
        List<Feed> next = new ArrayList<>(feeds);
        int at = -1;
        for (int i = 0; i < next.size(); i++) if (next.get(i).url.equals(f.url)) at = i;
        if (at >= 0) next.set(at, f);           // a changed list keeps its place
        else {
            if (next.size() >= MAX_LISTS) throw new IllegalArgumentException("At most " + MAX_LISTS + " lists.");
            next.add(f);
        }
        save(next);
        if (had == null) refresh(f.url);
    }

    public static synchronized boolean remove(String url) throws Exception {
        List<Feed> next = new ArrayList<>(feeds);
        if (!next.removeIf(x -> x.url.equals(url))) return false;
        try {
            Files.deleteIfExists(file(url));
        } catch (Exception ignored) {
        }
        save(next);
        return true;
    }

    // ------------------------------------------------------------------ fetching

    private static Path file(String url) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
        return Path.of(com.scaleguard.server.licencing.licensing.LicenceUtil.dataDir(), "reputation", HexFormat.of().formatHex(d, 0, 12) + ".txt");
    }

    private static void fromFile(Feed f, Status s) {
        try {
            Path p = file(f.url);
            if (!Files.isRegularFile(p)) return;
            IpRanges.Builder b = new IpRanges.Builder();
            try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                for (String line; (line = r.readLine()) != null; ) b.add(line);
            }
            s.ranges = b.build();
            s.fetchedAt = Files.getLastModifiedTime(p).toMillis();
        } catch (Exception e) {
            LOG.debug("Reputation list {}: its saved copy could not be read: {}", f.name, e.toString());
        }
    }

    /** Reads a list from its address; throws with a plain reason when it can't be used. Nothing is changed by this. */
    static IpRanges read(Feed f, Path saveTo) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(f.url)).timeout(Duration.ofSeconds(60)).header("User-Agent", "ScaleGuard").GET().build();
        HttpResponse<java.io.InputStream> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (java.io.InputStream in = resp.body()) {
            if (resp.statusCode() != 200) throw new IllegalStateException("the server answered " + resp.statusCode());
            IpRanges.Builder b = new IpRanges.Builder();
            StringBuilder kept = new StringBuilder();
            long bytes = 0;
            int lines = 0;
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line; (line = r.readLine()) != null; ) {
                bytes += line.length() + 1;
                if (++lines > MAX_LINES || bytes > MAX_BYTES) throw new IllegalStateException("the list is too large (over " + MAX_LINES + " lines)");
                int before = b.entries();
                b.add(line);
                if (b.entries() > before) kept.append(line).append('\n');       // only what was understood is saved
            }
            IpRanges ranges = b.build();
            // a web page, an error text or an empty file is not a list: keep the last good copy instead
            if (ranges.entries == 0) throw new IllegalStateException("no addresses were found in it");
            if (saveTo != null) {
                Files.createDirectories(saveTo.getParent());
                Files.writeString(saveTo, kept, StandardCharsets.UTF_8);
            }
            return ranges;
        }
    }

    private static void fetch(Feed f) {
        Status s = STATUS.get(f.url);
        if (s == null) return;
        s.triedAt = System.currentTimeMillis();
        try {
            IpRanges r = read(f, file(f.url));
            s.ranges = r;
            s.fetchedAt = System.currentTimeMillis();
            s.error = "";
            LOG.info("Reputation list {}: {} addresses and ranges ({} lines left out)", f.name, r.entries, r.skipped);
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            s.error = why.length() > 200 ? why.substring(0, 200) : why;
            LOG.warn("Reputation list {} could not be fetched ({}); the last good copy stays in use", f.name, s.error);
        }
        rebuild();
    }

    private static volatile boolean soon;

    public static void refreshSoon() {
        soon = true;
    }

    private static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    boolean now = soon;
                    soon = false;
                    long time = System.currentTimeMillis();
                    for (Feed f : feeds) {
                        Status s = STATUS.get(f.url);
                        if (s == null) continue;
                        boolean due = time - s.fetchedAt >= f.hours * 3_600_000L && time - s.triedAt >= 600_000;     // a failed fetch is tried again after ten minutes
                        boolean asked = s.wanted;
                        s.wanted = false;
                        if (f.on && (now || due || asked)) fetch(f);
                    }
                    for (int i = 0; i < 30 && !soon; i++) Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    LOG.warn("Reputation lists: {}", e.toString());
                }
            }
        }, "sg-reputation");
        t.setDaemon(true);
        t.start();
    }

    public static Map<String, Object> view() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> lists = new ArrayList<>();
        for (Feed f : feeds) {
            Status s = STATUS.get(f.url);
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("name", f.name);
            l.put("url", f.url);
            l.put("hours", f.hours);
            l.put("on", f.on);
            l.put("refused", s == null ? 0 : s.refused.sum());
            l.put("nextFetch", s == null || !f.on ? 0 : Math.max(s.fetchedAt + f.hours * 3_600_000L, s.error.isEmpty() ? 0 : s.triedAt + 600_000));
            l.put("entries", s == null ? 0 : s.ranges.entries);
            l.put("skipped", s == null ? 0 : s.ranges.skipped);
            l.put("fetchedAt", s == null ? 0 : s.fetchedAt);
            l.put("error", s == null ? "" : s.error);
            lists.add(l);
        }
        m.put("lists", lists);
        m.put("ranges", all.size());
        m.put("refused", refused.sum());
        return m;
    }

    /** Fetch one list now (or all of them with {@link #refreshSoon}). */
    public static void refresh(String url) {
        Status s = STATUS.get(url);
        if (s != null) {
            s.wanted = true;
            soon = true;
        }
    }

    /**
     * What is in a list, from its saved copy: the lines that contain {@code q} (all of them when empty), at most
     * {@code limit}, and how many matched in all. Reads a file: call it off the I/O threads.
     */
    public static Map<String, Object> entries(String url, String q, int limit) throws Exception {
        if (feeds.stream().noneMatch(f -> f.url.equals(url))) throw new IllegalArgumentException("No such list.");
        List<String> shown = new ArrayList<>();
        int matched = 0;
        Path p = file(url);
        if (Files.isRegularFile(p)) {
            try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
                for (String line; (line = r.readLine()) != null; ) {
                    if (q != null && !q.isEmpty() && !line.contains(q)) continue;
                    if (matched++ < limit) shown.add(line.length() > 200 ? line.substring(0, 200) : line);
                }
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("matched", matched);
        m.put("entries", shown);
        return m;
    }

    /** Which lists an address is on, and whether it would be refused (it is not when exempt or a trusted proxy). */
    public static Map<String, Object> check(String ip) {
        List<String> on = new ArrayList<>();
        for (Feed f : feeds) {
            Status s = STATUS.get(f.url);
            if (s != null && s.ranges.contains(ip)) on.add(f.name + (f.on ? "" : " (switched off)"));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ip", ip);
        m.put("valid", IpRanges.ipv4(ip) >= 0);
        m.put("lists", on);
        boolean spared = AccessLists.get().isExempt(ip) || ClientIpResolver.isTrusted(ip);
        m.put("refused", all.contains(ip) && !spared);
        m.put("spared", all.contains(ip) && spared);
        return m;
    }

    /** For tests: puts a set of addresses in place as if it had been fetched. */
    static void set(IpRanges r) {
        all = r;
    }
}
