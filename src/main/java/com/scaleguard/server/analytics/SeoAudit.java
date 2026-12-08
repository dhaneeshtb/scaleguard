package com.scaleguard.server.analytics;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Site audit for one host the proxy serves: reads robots.txt and the sitemaps it lists (or /sitemap.xml), compares the
 * sitemap's pages with what search and AI crawlers actually fetched (sitemap coverage), and fetches the most important
 * pages to check what a crawler gets: status, noindex, canonical, title, description, H1, structured data, amount of
 * text and speed (page health).
 *
 * <p>Pages are fetched from the site's public address, like a crawler does, with the user agent {@value #UA}, which
 * the SEO report does not count as a crawler. Only the audited host is fetched: sitemap entries on other hosts are
 * counted, never followed, and the host must be one the access log has requests for.
 * <pre>GET /analytics/seoaudit?host=example.com&amp;range=30d[&amp;route=id]</pre>
 */
final class SeoAudit {

    static final String UA = "Mozilla/5.0 (compatible; ScaleGuard-SEO-Audit/1.0)";
    static final int MAX_SITEMAPS = 20, MAX_URLS = 5000, MAX_PAGES = 40, MAX_BYTES = 2 << 20;

    private SeoAudit() {}

    /** A fetched resource: headers lower-cased; the body is cut at {@link #MAX_BYTES}. */
    record Page(int status, Map<String, String> headers, byte[] body, long ms) {
        String header(String name) { return headers.getOrDefault(name, ""); }
        String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    interface Fetcher {
        Page get(String url) throws Exception;
    }

    static Map<String, Object> run(SeoAnalytics.Query q, String where, List<Object> p, long from, String host, Fetcher f) throws Exception {
        host = host.trim().toLowerCase(Locale.ROOT);
        List<Object> hp = new ArrayList<>(p);
        hp.add(host);
        String c = SeoAnalytics.classified(where, from, null);
        if (q.run(c + "SELECT 1 FROM a WHERE host = ? LIMIT 1", hp, 1).isEmpty())
            throw new IllegalArgumentException("No requests for " + host + " in this time range.");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("host", host);
        String base = "https://" + host;
        Page robots;
        try {
            robots = f.get(base + "/robots.txt");
        } catch (Exception e) {
            base = "http://" + host;   // no TLS on this site
            robots = f.get(base + "/robots.txt");
        }
        out.put("base", base);

        // ---- robots.txt and sitemaps
        List<String> listed = new ArrayList<>();
        if (robots.status() == 200) {
            for (String line : robots.text().split("\n")) {
                String l = line.trim();
                if (l.toLowerCase(Locale.ROOT).startsWith("sitemap:")) listed.add(l.substring(8).trim());
            }
        }
        out.put("robots", Map.of("status", robots.status(), "sitemaps", listed));
        if (listed.isEmpty()) listed.add(base + "/sitemap.xml");

        Set<String> paths = new LinkedHashSet<>();
        List<Map<String, Object>> maps = new ArrayList<>();
        int otherHosts = 0;
        Deque<String> queue = new ArrayDeque<>(listed);
        Set<String> seen = new java.util.HashSet<>();
        while (!queue.isEmpty() && maps.size() < MAX_SITEMAPS) {
            String url = queue.poll();
            if (!seen.add(url)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("url", url);
            maps.add(m);
            if (!host.equals(hostOf(url))) { m.put("error", "On another host: not read"); continue; }
            try {
                Page sm = f.get(url);
                m.put("status", sm.status());
                if (sm.status() != 200) { m.put("error", "Returns " + sm.status()); continue; }
                String xml = xml(sm.body());
                List<String> locs = locs(xml);
                if (xml.contains("<sitemapindex")) { queue.addAll(locs); m.put("sitemaps", locs.size()); continue; }
                int n = 0;
                for (String loc : locs) {
                    if (!host.equals(hostOf(loc))) { otherHosts++; continue; }
                    if (paths.size() >= MAX_URLS) break;
                    paths.add(pathOf(loc));
                    n++;
                }
                m.put("urls", n);
            } catch (Exception e) {
                m.put("error", "Couldn't read it: " + e.getMessage());
            }
        }

        // ---- what crawlers and visitors did, per page of this host
        Map<String, Map<String, Object>> stats = new HashMap<>();
        for (Map<String, Object> r : q.run(c + """
                SELECT path, count_if(category = 'search') AS search, count_if(%s) AS ai, count_if(kind IS NOT NULL) AS visits,
                       max(ts_ms) FILTER (WHERE category = 'search') AS lastSearch, max(ts_ms) FILTER (WHERE %s) AS lastAi
                FROM c WHERE host = ? AND (%s OR kind IS NOT NULL) AND %s GROUP BY path""".formatted(
                SeoAnalytics.AI, SeoAnalytics.AI, SeoAnalytics.CRAWL, SeoAnalytics.CONTENT_PAGE.formatted(SeoAnalytics.DISCOVERY)), hp, 50_000)) {
            stats.put((String) r.get("path"), r);
        }

        List<Map<String, Object>> notCrawled = new ArrayList<>(), noSearch = new ArrayList<>(), noAi = new ArrayList<>();
        int bySearch = 0, byAi = 0;
        for (String path : paths) {
            Map<String, Object> s = stats.get(path);
            long search = num(s, "search"), ai = num(s, "ai");
            if (search > 0) bySearch++;
            if (ai > 0) byAi++;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("path", path);
            row.put("search", search);
            row.put("ai", ai);
            row.put("visits", num(s, "visits"));
            if (search == 0 && ai == 0) notCrawled.add(row);
            else if (search == 0) noSearch.add(row);
            else if (ai == 0) noAi.add(row);
        }
        List<Map<String, Object>> notInSitemap = stats.values().stream()
                .filter(s -> !paths.contains((String) s.get("path")) && num(s, "search") + num(s, "ai") > 0)
                .sorted(BUSIEST)
                .limit(50).toList();
        Map<String, Object> cov = new LinkedHashMap<>();
        cov.put("sitemaps", maps);
        cov.put("urls", paths.size());
        cov.put("otherHosts", otherHosts);
        cov.put("crawledBySearch", bySearch);
        cov.put("crawledByAi", byAi);
        cov.put("notCrawled", notCrawled.stream().limit(100).toList());
        cov.put("notCrawledCount", notCrawled.size());
        cov.put("noSearch", noSearch.stream().limit(50).toList());
        cov.put("noSearchCount", noSearch.size());
        cov.put("noAi", noAi.stream().limit(50).toList());
        cov.put("noAiCount", noAi.size());
        cov.put("notInSitemap", notInSitemap);
        out.put("coverage", cov);

        // ---- page health: the home page, the most crawled and visited pages, then sitemap pages nobody crawls
        Set<String> pick = new LinkedHashSet<>();
        pick.add("/");
        stats.values().stream()
                .sorted(BUSIEST)
                .limit(25).forEach(s -> pick.add((String) s.get("path")));
        notCrawled.stream().limit(MAX_PAGES).forEach(s -> pick.add((String) s.get("path")));
        List<String> audit = pick.stream().limit(MAX_PAGES).toList();
        String b = base;
        List<Map<String, Object>> health = new ArrayList<>();
        try (ExecutorService ex = Executors.newFixedThreadPool(6, Thread.ofVirtual().name("seo-audit-", 0).factory())) {
            List<Future<Map<String, Object>>> fs = new ArrayList<>();
            for (String path : audit) {
                fs.add(ex.submit(() -> {
                    Map<String, Object> h;
                    try {
                        h = health(path, f.get(b + path), b);
                    } catch (Exception e) {
                        h = new LinkedHashMap<>();
                        h.put("path", path);
                        h.put("issues", List.of(issue("error", "Couldn't fetch it: " + e.getMessage())));
                    }
                    h.put("inSitemap", paths.contains(path));
                    Map<String, Object> s = stats.get(path);
                    h.put("search", num(s, "search"));
                    h.put("ai", num(s, "ai"));
                    h.put("visits", num(s, "visits"));
                    return h;
                }));
            }
            for (Future<Map<String, Object>> x : fs) health.add(x.get());
        }
        out.put("health", health);
        return out;
    }

    // ------------------------------------------------------------------ page health

    private static final Pattern TITLE = Pattern.compile("(?is)<title[^>]*>(.*?)</title>");
    private static final Pattern TAG = Pattern.compile("(?is)<(meta|link|html)\\b([^>]*)>");
    private static final Pattern ATTR = Pattern.compile("(?is)([a-z][\\w:-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");
    private static final Pattern LD = Pattern.compile("(?is)<script[^>]*application/ld\\+json[^>]*>(.*?)</script>");
    private static final Pattern LD_TYPE = Pattern.compile("\"@type\"\\s*:\\s*(\\[[^\\]]*\\]|\"[^\"]+\")");
    private static final Pattern H1 = Pattern.compile("(?i)<h1[\\s>]");
    private static final Pattern NOT_TEXT = Pattern.compile("(?is)<!--.*?-->|<(head|script|style|noscript|template|svg)\\b.*?</\\1>");

    /** What a crawler gets for one page, and what to fix (issues: level "error" or "warn"). */
    static Map<String, Object> health(String path, Page pg, String base) {
        Map<String, Object> h = new LinkedHashMap<>();
        List<Map<String, String>> issues = new ArrayList<>();
        h.put("path", path);
        h.put("status", pg.status());
        h.put("ms", pg.ms());
        h.put("bytes", pg.body().length);
        String xRobots = pg.header("x-robots-tag").toLowerCase(Locale.ROOT);
        if (pg.status() >= 300 && pg.status() < 400) {
            h.put("location", pg.header("location"));
            issues.add(issue("warn", "Redirects to " + pg.header("location") + ": link and list the final address instead"));
        } else if (pg.status() >= 400) {
            issues.add(issue("error", "Returns " + pg.status() + ": crawlers drop pages that fail"));
        }
        if (pg.status() == 200 && pg.header("content-type").toLowerCase(Locale.ROOT).contains("html")) {
            String html = pg.text();
            Matcher t = TITLE.matcher(html);
            String title = t.find() ? clean(t.group(1)) : "";
            String desc = "", robots = "", canonical = "", lang = "";
            Matcher m = TAG.matcher(html);
            while (m.find()) {
                Map<String, String> a = attrs(m.group(2));
                switch (m.group(1).toLowerCase(Locale.ROOT)) {
                    case "meta" -> {
                        String name = a.getOrDefault("name", "").toLowerCase(Locale.ROOT);
                        if (name.equals("description")) desc = clean(a.getOrDefault("content", ""));
                        if (name.equals("robots") || name.equals("googlebot")) robots += " " + a.getOrDefault("content", "").toLowerCase(Locale.ROOT);
                    }
                    case "link" -> {
                        if (a.getOrDefault("rel", "").toLowerCase(Locale.ROOT).contains("canonical")) canonical = a.getOrDefault("href", "");
                    }
                    default -> lang = a.getOrDefault("lang", "");
                }
            }
            List<String> types = new ArrayList<>();
            Matcher ld = LD.matcher(html);
            while (ld.find()) {
                Matcher ty = LD_TYPE.matcher(ld.group(1));
                while (ty.find()) for (String x : ty.group(1).replaceAll("[\\[\\]\"]", "").split(",")) if (!x.isBlank() && !types.contains(x.trim())) types.add(x.trim());
            }
            int h1 = 0;
            for (Matcher x = H1.matcher(html); x.find(); ) h1++;
            String text = clean(NOT_TEXT.matcher(html).replaceAll(" ").replaceAll("(?s)<[^>]*>", " "));
            int words = text.isBlank() ? 0 : text.split("\\s+").length;
            h.put("title", title);
            h.put("description", desc);
            h.put("canonical", canonical);
            h.put("robots", (robots + " " + xRobots).trim());
            h.put("lang", lang);
            h.put("h1", h1);
            h.put("structuredData", types);
            h.put("words", words);

            if ((robots + " " + xRobots).contains("noindex")) issues.add(issue("error", "Marked noindex: search engines will drop this page"));
            if (!canonical.isBlank()) {
                String to = canonical.startsWith("/") ? base + canonical : canonical;
                if (!sameUrl(to, base + path)) issues.add(issue("error", "Canonical points to " + canonical + ": this page won't rank itself"));
            }
            if (title.isBlank()) issues.add(issue("error", "No title"));
            else if (title.length() > 60) issues.add(issue("warn", "Title is " + title.length() + " characters: Google shows about 60"));
            if (desc.isBlank()) issues.add(issue("warn", "No meta description: search and AI pick their own snippet"));
            else if (desc.length() > 160) issues.add(issue("warn", "Description is " + desc.length() + " characters: about 160 are shown"));
            if (h1 == 0) issues.add(issue("warn", "No H1 heading"));
            else if (h1 > 1) issues.add(issue("warn", h1 + " H1 headings: use one for the page's topic"));
            if (types.isEmpty()) issues.add(issue("warn", "No structured data (JSON-LD): rich results and AI answers rely on it"));
            if (words < 150) issues.add(issue("warn", "Only " + words + " words of text: thin content, or the text needs JavaScript to appear"));
        } else if (pg.status() == 200) {
            if (xRobots.contains("noindex")) issues.add(issue("error", "Marked noindex (X-Robots-Tag)"));
        }
        if (pg.ms() > 1000) issues.add(issue("warn", "Slow: " + pg.ms() + " ms to answer"));
        h.put("issues", issues);
        return h;
    }

    private static Map<String, String> issue(String level, String text) {
        return Map.of("level", level, "text", text);
    }

    private static Map<String, String> attrs(String s) {
        Map<String, String> a = new HashMap<>();
        Matcher m = ATTR.matcher(s);
        while (m.find()) a.put(m.group(1).toLowerCase(Locale.ROOT), m.group(2) != null ? m.group(2) : m.group(3) != null ? m.group(3) : m.group(4));
        return a;
    }

    private static String clean(String s) {
        return s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&nbsp;", " ").replaceAll("\\s+", " ").trim();
    }

    /** Same page: scheme, host case and a trailing slash don't matter. */
    static boolean sameUrl(String a, String b) {
        try {
            URI x = URI.create(a.trim()), y = URI.create(b.trim());
            return String.valueOf(x.getHost()).equalsIgnoreCase(String.valueOf(y.getHost())) && norm(x.getRawPath()).equals(norm(y.getRawPath()));
        } catch (Exception e) {
            return false;
        }
    }

    private static String norm(String p) {
        if (p == null || p.isEmpty()) return "/";
        return p.length() > 1 && p.endsWith("/") ? p.substring(0, p.length() - 1) : p;
    }

    // ------------------------------------------------------------------ sitemaps

    private static final Pattern LOC = Pattern.compile("(?is)<loc>\\s*(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?\\s*</loc>");

    static List<String> locs(String xml) {
        List<String> out = new ArrayList<>();
        Matcher m = LOC.matcher(xml);
        while (m.find()) out.add(m.group(1).trim().replace("&amp;", "&"));
        return out;
    }

    /** The sitemap's text, gunzipped when it's .gz. */
    static String xml(byte[] body) throws Exception {
        if (body.length > 1 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) {
            try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
                return new String(in.readNBytes(8 * MAX_BYTES), StandardCharsets.UTF_8);
            }
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    /** host[:port], lower-cased, as the access log stores it. */
    static String hostOf(String url) {
        try {
            URI u = URI.create(url.trim());
            return u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT) + (u.getPort() > 0 ? ":" + u.getPort() : "");
        } catch (Exception e) {
            return "";
        }
    }

    static String pathOf(String url) {
        String p = URI.create(url.trim()).getRawPath();
        return p == null || p.isEmpty() ? "/" : p;
    }

    /** Most crawled and visited first (a visit counts as 5 crawls), then by path. */
    private static final java.util.Comparator<Map<String, Object>> BUSIEST = java.util.Comparator
            .comparingLong((Map<String, Object> s) -> -(num(s, "search") + num(s, "ai") + 5 * num(s, "visits")))
            .thenComparing(s -> (String) s.get("path"));

    private static long num(Map<String, Object> m, String k) {
        return m == null || m.get(k) == null ? 0 : ((Number) m.get(k)).longValue();
    }

    // ------------------------------------------------------------------ fetching

    private static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5)).build();

    /** GET without following redirects, as a crawler sees the first answer. */
    static final Fetcher HTTP_FETCHER = url -> {
        long t0 = System.nanoTime();
        HttpResponse<InputStream> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                .header("User-Agent", UA).header("Accept", "text/html,application/xml;q=0.9,*/*;q=0.8").GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        byte[] body;
        try (InputStream in = r.body()) {
            body = in.readNBytes(MAX_BYTES);
        }
        Map<String, String> headers = new HashMap<>();
        r.headers().map().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), String.join(", ", v)));
        return new Page(r.statusCode(), headers, body, (System.nanoTime() - t0) / 1_000_000);
    };
}
