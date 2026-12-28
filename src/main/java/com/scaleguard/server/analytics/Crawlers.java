package com.scaleguard.server.analytics;

import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * Who a crawler is, for the requests that decide on it: search engines proved by DNS always get through the bot check, so a
 * site never drops out of search results because of it, and a route can refuse AI and SEO-tool crawlers by kind.
 * The names come from the same list the SEO &amp; AEO report uses ({@link SeoAnalytics#BOTS}).
 */
public final class Crawlers {

    private static final Logger LOG = LoggerFactory.getLogger(Crawlers.class);
    public static final String OUTCOME = "crawler_blocked";

    /**
     * Host names each search engine documents for its crawlers: the address must resolve to a name under one of them, and
     * that name back to the address. Engines that publish only address lists (DuckDuckGo) can't be proved this way.
     */
    private static final Map<String, List<String>> DOMAINS = Map.ofEntries(
            Map.entry("Google", List.of("googlebot.com", "google.com", "googleusercontent.com")),
            Map.entry("Microsoft", List.of("search.msn.com")),
            Map.entry("Apple", List.of("applebot.apple.com")),
            Map.entry("Yandex", List.of("yandex.ru", "yandex.net", "yandex.com")),
            Map.entry("Baidu", List.of("baidu.com", "baidu.jp")),
            Map.entry("Yahoo", List.of("crawl.yahoo.net")),
            Map.entry("Naver", List.of("naver.com")),
            Map.entry("Seznam", List.of("seznam.cz")),
            Map.entry("Huawei", List.of("petalsearch.com")),
            Map.entry("Sogou", List.of("sogou.com")),
            Map.entry("Mojeek", List.of("mojeek.com")));

    private static final long VERIFIED_MS = 86_400_000L, FAKE_MS = 3_600_000L;
    /** Requests let through from one address while its name is looked up, and addresses looked up at a time. */
    private static final int WHILE_PENDING = 50, MAX_PENDING = 500, MAX_CACHED = 100_000;

    private record Entry(String owner, long until) {}

    private static final Map<String, Entry> CACHE = new ConcurrentHashMap<>();
    private static final Map<String, AtomicInteger> PENDING = new ConcurrentHashMap<>();
    private static volatile long warnedAt;

    /** Address → the name it resolves to (the address itself when it has none). Replaced in tests. */
    static Function<String, String> reverse = ip -> {
        try {
            return InetAddress.getByName(ip).getCanonicalHostName();
        } catch (Exception e) {
            return ip;
        }
    };
    /** Whether the name resolves to the address. */
    static BiPredicate<String, String> forward = (host, ip) -> {
        try {
            InetAddress want = InetAddress.getByName(ip);
            for (InetAddress a : InetAddress.getAllByName(host)) if (a.equals(want)) return true;
        } catch (Exception e) {
            // no such name
        }
        return false;
    };

    private Crawlers() {}

    /** The known crawler a User-Agent names, or null. */
    static SeoAnalytics.Bot bot(String userAgent) {
        if (userAgent == null || userAgent.isEmpty()) return null;
        String ua = userAgent.toLowerCase(Locale.ROOT);
        for (SeoAnalytics.Bot b : SeoAnalytics.BOTS) if (ua.contains(b.token())) return b;
        return null;
    }

    /**
     * True for a request that says it is a search engine's crawler and comes from that engine's network. While an address
     * is being looked up for the first time its requests pass too (a few dozen): a real crawler must never be turned away,
     * and an impostor gains a second once an hour.
     */
    public static boolean verifiedSearchEngine(String ip, String userAgent) {
        SeoAnalytics.Bot b = ip == null ? null : bot(userAgent);
        if (b == null || !"search".equals(b.category()) || !DOMAINS.containsKey(b.owner())) return false;
        long now = System.currentTimeMillis();
        Entry e = CACHE.get(ip);
        if (e != null && e.until > now) return b.owner().equals(e.owner);
        AtomicInteger passed = PENDING.get(ip);
        if (passed != null) return passed.incrementAndGet() <= WHILE_PENDING;
        if (PENDING.size() >= MAX_PENDING) {      // a flood of claims: indexing matters more than the check
            if (now - warnedAt > 60_000) {
                warnedAt = now;
                LOG.warn("Too many addresses claiming to be search engines to verify at once; letting them through for now");
            }
            return true;
        }
        if (PENDING.putIfAbsent(ip, new AtomicInteger(1)) == null) Thread.ofVirtual().name("sg-crawler-verify").start(() -> {
            try {
                String owner = owner(ip);
                if (CACHE.size() > MAX_CACHED) CACHE.clear();
                CACHE.put(ip, new Entry(owner, System.currentTimeMillis() + (owner == null ? FAKE_MS : VERIFIED_MS)));
            } finally {
                PENDING.remove(ip);
            }
        });
        return true;
    }

    /** The search engine whose network the address belongs to, by reverse then forward DNS; null when none. */
    static String owner(String ip) {
        String host = String.valueOf(reverse.apply(ip)).toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        for (var e : DOMAINS.entrySet()) {
            for (String d : e.getValue()) if (host.endsWith("." + d)) return forward.test(host, ip) ? e.getKey() : null;
        }
        return null;
    }

    /** A route's choice per kind of crawler: "block", or anything else for allow. Search engines and link previews have no setting: they are never refused here. */
    public static final class Policy {
        public String aiTraining, aiSearch, aiAssistants, seoTools;

        private boolean blocks(String category) {
            return "block".equals(switch (category) {
                case "ai_training" -> aiTraining;
                case "ai_search" -> aiSearch;
                case "ai_user" -> aiAssistants;
                case "seo_tool" -> seoTools;
                default -> null;
            });
        }

        public String problem() {
            for (String v : new String[]{aiTraining, aiSearch, aiAssistants, seoTools}) if (v != null && !v.isEmpty() && !"allow".equals(v) && !"block".equals(v)) return "A crawler setting must be allow or block.";
            return null;
        }
    }

    /** The name of the crawler when this route refuses its kind; null to go on. robots.txt stays readable, so a crawler can learn it isn't wanted. */
    public static String refused(Policy p, HttpRequest req) {
        if (p == null || p.aiTraining == null && p.aiSearch == null && p.aiAssistants == null && p.seoTools == null) return null;
        SeoAnalytics.Bot b = bot(req.headers().get(HttpHeaderNames.USER_AGENT));
        if (b == null || !p.blocks(b.category())) return null;
        String uri = req.uri();
        return uri.equals("/robots.txt") || uri.startsWith("/robots.txt?") ? null : b.name();
    }

    /** Every known crawler: {name, category, owner}, for the settings page and robots.txt lines. */
    public static List<Map<String, String>> list() {
        List<Map<String, String>> out = new ArrayList<>();
        for (SeoAnalytics.Bot b : SeoAnalytics.BOTS) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("name", b.name());
            m.put("category", b.category());
            m.put("owner", b.owner());
            out.add(m);
        }
        return out;
    }
}
