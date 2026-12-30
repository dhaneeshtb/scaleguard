package com.scaleguard.server.analytics;

import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SeoAnalyticsTest {

    static final String CHROME = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static void row(Connection db, long ts, String ip, String path, int status, String ua, String ref, String query) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("INSERT INTO access_log_raw (ts_ms, client_ip, path, status, duration_ms, user_agent, referer, query, route_id, node)"
                + " VALUES (?, ?, ?, ?, 5.0, ?, ?, ?, 'r1', 'n1')")) {
            ps.setLong(1, ts); ps.setString(2, ip); ps.setString(3, path); ps.setInt(4, status);
            ps.setString(5, ua); ps.setString(6, ref); ps.setString(7, query);
            ps.executeUpdate();
        }
    }

    @Test
    public void backlinksAreTheOtherWebsitesPeopleArriveFrom() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:")) {
            db.createStatement().execute("CREATE TABLE access_log_raw (bytes_out BIGINT, ts_ms BIGINT, client_ip VARCHAR, path VARCHAR, status INTEGER, duration_ms DOUBLE,"
                    + " user_agent VARCHAR, referer VARCHAR, query VARCHAR, route_id VARCHAR, node VARCHAR, host VARCHAR DEFAULT 'www.example.com:8443', method VARCHAR DEFAULT 'GET')");
            long now = 1_000_000, before = 100_000;
            row(db, now, "9.2.0.1", "/pricing", 200, CHROME, "https://www.blog.test/best-tools?utm=x&token=secret#top", null);
            row(db, now, "9.2.0.1", "/docs", 200, CHROME, "https://example.com/pricing", null);                  // then reads on, from our own page
            row(db, now, "9.2.0.2", "/pricing", 200, CHROME, "https://blog.test/best-tools", null);
            row(db, now, "9.2.0.3", "/", 200, CHROME, "http://blog.test/other", null);
            row(db, before, "9.2.0.9", "/", 200, CHROME, "https://blog.test/other", null);                       // the period before
            row(db, now, "9.2.0.4", "/", 200, CHROME, "https://news.test/item?id=7", null);
            row(db, now, "9.2.0.5", "/", 200, CHROME, "https://www.google.com/", null);                          // a search engine: reported elsewhere
            row(db, now, "9.2.0.6", "/", 200, CHROME, "https://chatgpt.com/", null);
            row(db, now, "9.2.0.7", "/", 200, CHROME, "https://shop.example.org/cart", null);                    // another site of ours
            row(db, now, "9.2.0.8", "/app.js", 200, CHROME, "https://cdn.test/x", null);                         // not a page
            row(db, now, "9.2.0.8", "/gone", 404, CHROME, "https://dead.test/x", null);                          // didn't arrive
            row(db, now, "66.249.66.1", "/", 200, "Googlebot/2.1", "https://spam.test/", null);                  // a crawler, not a person
            row(db, now, "9.2.0.10", "/", 200, CHROME, "javascript:alert(1)", null);
            SeoAnalytics.Query q = (sql, params, max) -> {
                try (PreparedStatement ps = db.prepareStatement(sql)) {
                    for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
                    List<Map<String, Object>> rows = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next() && rows.size() < max) {
                            Map<String, Object> m = new LinkedHashMap<>();
                            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) m.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                            rows.add(m);
                        }
                    }
                    return rows;
                }
            };
            List<Map<String, Object>> b = SeoAnalytics.backlinks(q, " WHERE ts_ms >= ?", List.of(0L), 500_000, List.of("shop.example.org", "example.com"));
            assertEquals(b.toString(), 2, b.size());
            Map<String, Object> blog = b.get(0);
            assertEquals("www. is the same site", "blog.test", blog.get("domain"));
            assertEquals(3L, ((Number) blog.get("visits")).longValue());
            assertEquals(3L, ((Number) blog.get("visitors")).longValue());
            assertEquals("one of them opened a second page", 1L, ((Number) blog.get("readOn")).longValue());
            assertEquals("/pricing", blog.get("topPage"));
            assertEquals(3L, ((Number) blog.get("linkingPages")).longValue());
            assertEquals(1L, ((Number) blog.get("prevVisits")).longValue());
            assertFalse("the linking page is shown without its query", b.toString().contains("secret") || b.toString().contains("id=7"));
            List<Map<String, Object>> blogPages = (List<Map<String, Object>>) blog.get("pageRows");
            assertEquals("every linking page is listed, not just the top one", 3, blogPages.size());
            assertTrue(blogPages.stream().anyMatch(p -> "http://blog.test/other".equals(p.get("page")) && "/".equals(p.get("landing"))));
            assertTrue(blogPages.stream().anyMatch(p -> "https://www.blog.test/best-tools".equals(p.get("page")) && "/pricing".equals(p.get("landing")) && 1L == ((Number) p.get("visits")).longValue()));
            assertEquals("news.test", b.get(1).get("domain"));
            assertEquals("https://news.test/item", b.get(1).get("topFrom"));
            assertEquals("new this period", 0L, ((Number) b.get(1).get("prevVisits")).longValue());
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    public void classifiesCrawlersAndVisitsFromSearchAndAi() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:")) {
            db.createStatement().execute("CREATE TABLE access_log_raw (bytes_out BIGINT, ts_ms BIGINT, client_ip VARCHAR, path VARCHAR, status INTEGER, duration_ms DOUBLE,"
                    + " user_agent VARCHAR, referer VARCHAR, query VARCHAR, route_id VARCHAR, node VARCHAR, host VARCHAR DEFAULT 'Example.com', method VARCHAR DEFAULT 'GET')");
            long t = 1_000_000;
            row(db, t, "66.249.66.1", "/docs", 200, "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)", null, null);
            row(db, t, "66.249.66.2", "/old", 404, "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko; compatible; Googlebot/2.1; +http://www.google.com/bot.html) Chrome/131.0 Safari/537.36", null, null);
            row(db, t, "66.249.66.1", "/robots.txt", 200, "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)", null, null);
            row(db, t, "40.77.167.1", "/docs", 200, "Mozilla/5.0 (compatible; bingbot/2.0; +http://www.bing.com/bingbot.htm)", null, null);
            row(db, t, "20.1.1.1", "/docs", 200, "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko); compatible; GPTBot/1.2; +https://openai.com/gptbot", null, null);
            row(db, t, "20.1.1.2", "/llms.txt", 200, "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko); compatible; OAI-SearchBot/1.0; +https://openai.com/searchbot", null, null);
            row(db, t, "20.1.1.3", "/pricing", 500, "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko); compatible; ChatGPT-User/1.0; +https://openai.com/bot", null, null);
            row(db, t, "3.3.3.3", "/docs", 200, "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko; compatible; ClaudeBot/1.0; +claudebot@anthropic.com)", null, null);
            row(db, t, "3.3.3.4", "/docs", 200, "Mozilla/5.0 (compatible; Claude-SearchBot/1.0; +https://www.anthropic.com)", null, null);
            row(db, t, "4.4.4.4", "/docs", 200, "Mozilla/5.0 (compatible; PerplexityBot/1.0; +https://perplexity.ai/perplexitybot)", null, null);
            row(db, t, "5.5.5.5", "/", 200, "Mozilla/5.0 (compatible; AhrefsBot/7.0; +http://ahrefs.com/robot/)", null, null);
            // people: from search engines and AI assistants (referrer or ChatGPT's utm_source), and a direct visit
            row(db, t, "9.0.0.1", "/docs", 200, CHROME, "https://www.google.co.uk/", null);
            row(db, t, "9.0.0.2", "/docs", 200, CHROME, "https://www.bing.com/search?q=x", null);
            row(db, t, "9.0.0.3", "/pricing", 200, CHROME, "https://chatgpt.com/", null);
            row(db, t, "9.0.0.4", "/pricing", 200, CHROME, null, "utm_source=chatgpt.com");
            row(db, t, "9.0.0.5", "/docs", 200, CHROME, "https://www.perplexity.ai/search/abc", null);
            row(db, t, "9.0.0.6", "/docs", 200, CHROME, "https://gemini.google.com/app", null);
            row(db, t, "9.0.0.7", "/", 200, CHROME, null, null);
            row(db, t, "9.0.0.8", "/", 200, CHROME, "https://notgoogle.com/", null);
            // a crawler with a search referrer is still a crawler, not a visit
            row(db, t, "66.249.66.1", "/docs", 200, "Googlebot/2.1", "https://www.google.com/", null);
            // assets are not content
            row(db, t, "66.249.66.1", "/static/app.js", 200, "Googlebot/2.1", null, null);
            // the previous period: /guide/old had 2 visits from Google and none now; /docs had 1
            long before = 100_000;
            row(db, before, "9.1.0.1", "/guide/old", 200, CHROME, "https://www.google.com/", null);
            row(db, before, "9.1.0.2", "/guide/old", 200, CHROME, "https://www.google.com/", null);
            row(db, before, "9.1.0.3", "/docs", 200, CHROME, "https://chatgpt.com/", null);
            // the same path on another site of the route is another page
            db.createStatement().execute("INSERT INTO access_log_raw (ts_ms, client_ip, path, status, duration_ms, user_agent, referer, query, route_id, node, host) VALUES (" + before + ", '9.1.0.4', '/docs', 200, 5.0, '" + CHROME
                    + "', 'https://www.google.com/', NULL, 'r1', 'n1', 'blog.example.com')");

            SeoAnalytics.Query q = (sql, params, max) -> {
                try (PreparedStatement ps = db.prepareStatement(sql)) {
                    for (int i = 0; i < params.size(); i++) ps.setObject(i + 1, params.get(i));
                    List<Map<String, Object>> rows = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next() && rows.size() < max) {
                            Map<String, Object> m = new LinkedHashMap<>();
                            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) m.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                            rows.add(m);
                        }
                    }
                    return rows;
                }
            };
            long from = 500_000;   // this period: [500k, 1M]; the rows at 100k are the previous one
            Map<String, Object> r = SeoAnalytics.report(q, " WHERE ts_ms >= ? AND route_id = ?", List.of(0L, "r1"), from, t, 60_000, null);

            Map<String, Object> tot = (Map<String, Object>) r.get("totals");
            assertEquals(21L, ((Number) tot.get("requests")).longValue());
            assertEquals("Googlebot ×5 (one with a referrer, one asset) + Bingbot", 6L, ((Number) tot.get("search")).longValue());
            assertEquals("OAI-SearchBot, Claude-SearchBot, PerplexityBot", 3L, ((Number) tot.get("aiSearch")).longValue());
            assertEquals(1L, ((Number) tot.get("aiUser")).longValue());
            assertEquals("GPTBot, ClaudeBot", 2L, ((Number) tot.get("aiTraining")).longValue());
            assertEquals(1L, ((Number) tot.get("seoTools")).longValue());
            assertEquals("Google (.co.uk) and Bing", 2L, ((Number) tot.get("searchVisits")).longValue());
            assertEquals("ChatGPT ×2 (referrer and utm_source), Perplexity, Gemini", 4L, ((Number) tot.get("aiVisits")).longValue());
            assertEquals("404 to Googlebot, 500 to ChatGPT-User", 2L, ((Number) tot.get("crawlErrors")).longValue());

            List<Map<String, Object>> sources = (List<Map<String, Object>>) r.get("sources");
            Map<String, Long> visits = new LinkedHashMap<>();
            sources.forEach(s -> visits.put((String) s.get("source"), ((Number) s.get("visits")).longValue()));
            assertEquals(Map.of("ChatGPT", 2L, "Perplexity", 1L, "Gemini", 1L, "Google", 1L, "Bing", 1L), visits);

            List<Map<String, Object>> bots = (List<Map<String, Object>>) r.get("bots");
            Map<String, Object> google = bots.stream().filter(b -> "Googlebot".equals(b.get("bot"))).findFirst().orElseThrow();
            assertEquals("search", google.get("category"));
            assertEquals(1L, ((Number) google.get("notFound")).longValue());
            assertEquals(2L, ((Number) google.get("ips")).longValue());

            List<Map<String, Object>> pages = (List<Map<String, Object>>) r.get("pages");
            assertTrue("each crawled page names its crawlers", pages.stream().allMatch(x -> x.get("bots") != null && !((String) x.get("bots")).isBlank()));
            assertTrue(pages.stream().anyMatch(x -> ((String) x.get("bots")).contains("Googlebot ×")));
            pages.forEach(x -> assertEquals("crawler counts add up to the page's crawls", ((Number) x.get("requests")).longValue(),
                    java.util.Arrays.stream(((String) x.get("bots")).split(", ")).mapToLong(b -> Long.parseLong(b.substring(b.lastIndexOf('×') + 1))).sum()));

            List<Map<String, Object>> discovery = (List<Map<String, Object>>) r.get("discovery");
            assertTrue(discovery.stream().anyMatch(d -> "/llms.txt".equals(d.get("path")) && "OAI-SearchBot".equals(d.get("bot"))));
            assertTrue(discovery.stream().anyMatch(d -> "/robots.txt".equals(d.get("path")) && "Googlebot".equals(d.get("bot"))));

            List<Map<String, Object>> errors = (List<Map<String, Object>>) r.get("crawlErrors");
            assertTrue(errors.stream().anyMatch(e -> "/old".equals(e.get("path")) && "example.com".equals(e.get("host")) && ((Number) e.get("status")).intValue() == 404));
            // /docs and /pricing both have 2 AI visits: ties sort by path
            List<Map<String, Object>> aiLanding = (List<Map<String, Object>>) r.get("aiLanding");
            assertEquals(List.of("/docs", "/pricing"), aiLanding.stream().map(l -> l.get("path")).toList());
            assertEquals("ChatGPT visitors landed on /pricing", "ChatGPT", aiLanding.get(1).get("sources"));

            Map<String, Object> prev = (Map<String, Object>) r.get("previous");
            assertEquals(3L, ((Number) prev.get("searchVisits")).longValue());
            assertEquals(1L, ((Number) prev.get("aiVisits")).longValue());

            // content: per page, this period and the one before; assets are left out
            Map<String, Map<String, Object>> content = new LinkedHashMap<>();
            ((List<Map<String, Object>>) r.get("content")).forEach(x -> content.put(x.get("host") + "" + x.get("path"), x));
            assertFalse(content.containsKey("example.com/static/app.js"));
            assertFalse("discovery files are not content", content.containsKey("example.com/robots.txt"));
            Map<String, Object> pricing = content.get("example.com/pricing");
            assertEquals("ChatGPT-User fetched it live", 1L, ((Number) pricing.get("aiLive")).longValue());
            assertEquals(2L, ((Number) pricing.get("aiVisits")).longValue());
            assertEquals(1L, ((Number) pricing.get("crawlErrors")).longValue());
            Map<String, Object> docs = content.get("example.com/docs");
            assertEquals("Googlebot ×2, Bingbot", 3L, ((Number) docs.get("searchCrawls")).longValue());
            assertEquals("GPTBot, ClaudeBot, Claude-SearchBot, PerplexityBot", 4L, ((Number) docs.get("aiCrawls")).longValue());
            assertEquals(1L, ((Number) docs.get("prevVisits")).longValue());
            assertEquals("hosts are lower-cased and kept apart", 1L, ((Number) content.get("blog.example.com/docs").get("prevVisits")).longValue());
            Map<String, Object> lost = content.get("example.com/guide/old");
            assertEquals("a page that only had visits before still shows", 0L, ((Number) lost.get("searchVisits")).longValue());
            assertEquals(2L, ((Number) lost.get("prevVisits")).longValue());

            Map<String, Map<String, Object>> sections = new LinkedHashMap<>();
            ((List<Map<String, Object>>) r.get("sections")).forEach(x -> sections.put(x.get("host") + "" + x.get("section"), x));
            assertEquals(2L, ((Number) sections.get("example.com/guide").get("prevVisits")).longValue());

            Map<String, Map<String, Object>> platforms = new LinkedHashMap<>();
            ((List<Map<String, Object>>) r.get("platforms")).forEach(x -> platforms.put((String) x.get("platform"), x));
            Map<String, Object> openai = platforms.get("OpenAI");
            assertEquals("GPTBot + OAI-SearchBot on content (llms.txt is discovery)", 1L, ((Number) openai.get("aiCrawls")).longValue());
            assertEquals(1L, ((Number) openai.get("aiLive")).longValue());
            assertEquals(2L, ((Number) openai.get("aiVisits")).longValue());
            assertEquals(1L, ((Number) openai.get("prevVisits")).longValue());
            assertEquals("google.co.uk now", 1L, ((Number) platforms.get("Google").get("searchVisits")).longValue());
            assertEquals("2 to /guide/old and 1 to the blog before", 3L, ((Number) platforms.get("Google").get("prevVisits")).longValue());

            // one platform: only OpenAI's crawlers and the visits ChatGPT sent
            Map<String, Object> o = SeoAnalytics.report(q, " WHERE ts_ms >= ? AND route_id = ?", List.of(0L, "r1"), from, t, 60_000, "OpenAI");
            Map<String, Object> ot = (Map<String, Object>) o.get("totals");
            assertEquals("GPTBot, OAI-SearchBot, ChatGPT-User + 2 ChatGPT visits", 5L, ((Number) ot.get("requests")).longValue());
            assertEquals(2L, ((Number) ot.get("aiVisits")).longValue());
            assertEquals(0L, ((Number) ot.get("searchVisits")).longValue());
            assertTrue(((List<Map<String, Object>>) o.get("bots")).stream().allMatch(b -> "OpenAI".equals(b.get("owner"))));
            assertThrows(IllegalArgumentException.class, () -> SeoAnalytics.report(q, "", List.of(), from, t, 60_000, "x' OR 1=1 --"));
        }
    }

    @Test
    public void humanBrowsersAreNotCrawlers() {
        for (String ua : List.of(CHROME,
                "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36 NAVER(inapp; search; 2000; 12.0.0)",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 YaBrowser/24.10 Safari/537.36",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36 Edg/131.0")) {
            String l = ua.toLowerCase();
            SeoAnalytics.BOTS.forEach(b -> assertFalse(ua + " looks like " + b.name(), l.contains(b.token())));
        }
    }
}
