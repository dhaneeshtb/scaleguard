package com.scaleguard.server.analytics;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.*;

/** Leads by source, sitemap coverage and page health. */
public class SeoAuditTest {

    static final String CHROME = SeoAnalyticsTest.CHROME;
    static final String GOOGLEBOT = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)";
    static final String GPTBOT = "Mozilla/5.0 AppleWebKit/537.36 (KHTML, like Gecko); compatible; GPTBot/1.2; +https://openai.com/gptbot";

    private static Connection db() throws Exception {
        Connection db = DriverManager.getConnection("jdbc:duckdb:");
        db.createStatement().execute("CREATE TABLE access_log_raw (bytes_out BIGINT, ts_ms BIGINT, client_ip VARCHAR, method VARCHAR, host VARCHAR, path VARCHAR,"
                + " status INTEGER, duration_ms DOUBLE, user_agent VARCHAR, referer VARCHAR, query VARCHAR, route_id VARCHAR, node VARCHAR)");
        return db;
    }

    private static void row(Connection db, long ts, String ip, String method, String path, String ua, String ref) throws Exception {
        try (PreparedStatement ps = db.prepareStatement("INSERT INTO access_log_raw VALUES (0, ?, ?, ?, 'site.test', ?, 200, 5.0, ?, ?, NULL, 'r1', 'n1')")) {
            ps.setLong(1, ts); ps.setString(2, ip); ps.setString(3, method); ps.setString(4, path); ps.setString(5, ua); ps.setString(6, ref);
            ps.executeUpdate();
        }
    }

    private static SeoAnalytics.Query query(Connection db) {
        return (sql, params, max) -> {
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
    }

    @SuppressWarnings("unchecked")
    @Test
    public void leadsAreCreditedToWhereTheVisitorFirstCameFrom() throws Exception {
        try (Connection db = db()) {
            row(db, 1000, "1.1.1.1", "GET", "/services/civil", CHROME, "https://www.google.com/");
            row(db, 1500, "1.1.1.1", "GET", "/contact", CHROME, null);
            row(db, 1600, "1.1.1.1", "POST", "/contact", CHROME, null);                 // lead from Google, landed on /services/civil
            row(db, 1000, "2.2.2.2", "GET", "/services/criminal", CHROME, "https://chatgpt.com/");
            row(db, 1200, "2.2.2.2", "GET", "/thank-you/form", CHROME, null);           // lead from ChatGPT (prefix goal)
            row(db, 1000, "3.3.3.3", "GET", "/services/civil", CHROME, "https://www.google.com/");
            row(db, 1100, "3.3.3.3", "GET", "/contact", CHROME, null);                  // looked at the form, didn't send it
            row(db, 1000, "4.4.4.4", "POST", "/contact", CHROME, null);                 // direct: a lead, not from search or AI
            row(db, 1000, "5.5.5.5", "POST", "/contact", GOOGLEBOT, null);              // crawlers are never leads
            row(db, 900, "6.6.6.6", "POST", "/contact", CHROME, null);
            row(db, 1000, "6.6.6.6", "GET", "/", CHROME, "https://www.bing.com/");       // goal before the visit: not credited

            List<SeoAnalytics.Goal> goals = List.of(SeoAnalytics.Goal.parse("post /contact"), SeoAnalytics.Goal.parse("/thank-you/*"));
            assertEquals("POST", goals.get(0).method());
            assertNull(SeoAnalytics.Goal.parse("contact"));
            assertEquals("% and _ are literal", "/a\\_b\\%c", SeoAnalytics.Goal.parse("/a_b%c").like());

            Map<String, Object> l = SeoAnalytics.leads(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, null, goals);
            Map<String, Long> bySource = new HashMap<>(), visitors = new HashMap<>();
            ((List<Map<String, Object>>) l.get("bySource")).forEach(r -> {
                bySource.put((String) r.get("source"), ((Number) r.get("leads")).longValue());
                visitors.put((String) r.get("source"), ((Number) r.get("visitors")).longValue());
            });
            assertEquals(Long.valueOf(1), bySource.get("Google"));
            assertEquals(Long.valueOf(2), visitors.get("Google"));
            assertEquals(Long.valueOf(1), bySource.get("ChatGPT"));
            assertEquals(Long.valueOf(0), bySource.get("Bing"));
            Map<String, Object> tot = (Map<String, Object>) l.get("totals");
            assertEquals("1.1.1.1, 2.2.2.2, 4.4.4.4, 6.6.6.6", 4L, ((Number) tot.get("leads")).longValue());
            assertEquals(2L, ((Number) tot.get("fromSearchAndAi")).longValue());
            List<Map<String, Object>> landing = (List<Map<String, Object>>) l.get("byLanding");
            assertEquals(List.of("/services/civil", "/services/criminal"), landing.stream().map(r -> r.get("path")).sorted().toList());

            Map<String, Object> openai = SeoAnalytics.leads(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, "OpenAI", goals);
            assertEquals(List.of("ChatGPT"), ((List<Map<String, Object>>) openai.get("bySource")).stream().map(r -> r.get("source")).toList());
            assertNull(SeoAnalytics.leads(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, null, List.of()));
        }
    }

    static SeoAudit.Page page(int status, String type, String body) {
        return new SeoAudit.Page(status, Map.of("content-type", type), body.getBytes(StandardCharsets.UTF_8), 20);
    }

    static final String GOOD = "<html lang=en><head><title>Civil law services</title><meta name=\"description\" content=\"Help with civil cases.\">"
            + "<meta name=viewport content=\"width=device-width\"><link rel=\"canonical\" href=\"https://site.test/services/civil/\"><script type=\"application/ld+json\">{\"@type\":[\"LegalService\",\"Organization\"]}</script>"
            + "</head><body><h1>Civil law</h1><p>" + "word ".repeat(200) + "</p><script>var hidden = 'not text';</script></body></html>";

    @Test
    public void pageHealthFindsWhatHurtsIndexing() {
        Map<String, Object> good = SeoAudit.health("/services/civil", page(200, "text/html", GOOD), "https://site.test");
        assertEquals(List.of(), good.get("issues"));
        assertEquals("Civil law services", good.get("title"));
        assertEquals(List.of("LegalService", "Organization"), good.get("structuredData"));
        assertEquals("body text only: the H1 and 200 words", 202, good.get("words"));

        String bad = "<html><head><meta name='robots' content='noindex, follow'><link rel=canonical href=/other></head><body><h1>a</h1><h1>b</h1><div id=root></div></body></html>";
        String issues = SeoAudit.health("/x", page(200, "text/html; charset=utf-8", bad), "https://site.test").get("issues").toString();
        for (String s : List.of("noindex", "Canonical points to /other", "No title", "No meta description", "2 H1", "No structured data", "Only 2 words"))
            assertTrue(s + " in " + issues, issues.contains(s));

        assertTrue(SeoAudit.health("/gone", page(404, "text/html", ""), "https://site.test").get("issues").toString().contains("Returns 404"));
        SeoAudit.Page moved = new SeoAudit.Page(301, Map.of("location", "https://site.test/new"), new byte[0], 5);
        assertTrue(SeoAudit.health("/old", moved, "https://site.test").get("issues").toString().contains("Redirects to https://site.test/new"));
        SeoAudit.Page pdf = new SeoAudit.Page(200, Map.of("content-type", "application/pdf", "x-robots-tag", "noindex"), new byte[0], 5);
        assertTrue(SeoAudit.health("/a.pdf", pdf, "https://site.test").get("issues").toString().contains("X-Robots-Tag"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void sitemapCoverageComparesTheSitemapWithCrawls() throws Exception {
        try (Connection db = db()) {
            row(db, 1000, "66.249.66.1", "GET", "/services/civil", GOOGLEBOT, null);
            row(db, 1000, "20.1.1.1", "GET", "/services/civil", GPTBOT, null);
            row(db, 1000, "20.1.1.1", "GET", "/blog/a", GPTBOT, null);
            row(db, 1000, "66.249.66.1", "GET", "/promo", GOOGLEBOT, null);             // crawled, missing from the sitemap

            ByteArrayOutputStream gz = new ByteArrayOutputStream();
            try (GZIPOutputStream z = new GZIPOutputStream(gz)) {
                z.write("<urlset><url><loc>https://site.test/blog/a</loc></url><url><loc>https://other.test/x</loc></url></urlset>".getBytes(StandardCharsets.UTF_8));
            }
            Map<String, SeoAudit.Page> site = new HashMap<>();
            site.put("https://site.test/robots.txt", page(200, "text/plain", "User-agent: *\nSitemap: https://site.test/sitemap_index.xml\n"));
            site.put("https://site.test/sitemap_index.xml", page(200, "application/xml",
                    "<sitemapindex><sitemap><loc>https://site.test/pages.xml</loc></sitemap><sitemap><loc>https://site.test/blog.xml.gz</loc></sitemap>"
                            + "<sitemap><loc>http://169.254.169.254/latest.xml</loc></sitemap></sitemapindex>"));
            site.put("https://site.test/pages.xml", page(200, "application/xml",
                    "<urlset><url><loc>https://site.test/</loc></url><url><loc><![CDATA[https://site.test/services/civil]]></loc></url>"
                            + "<url><loc>https://site.test/services/criminal</loc></url></urlset>"));
            site.put("https://site.test/blog.xml.gz", new SeoAudit.Page(200, Map.of(), gz.toByteArray(), 5));
            List<String> fetched = java.util.Collections.synchronizedList(new ArrayList<>());
            SeoAudit.Fetcher f = url -> {
                fetched.add(url);
                SeoAudit.Page p = site.get(url);
                return p != null ? p : page(200, "text/html", GOOD);
            };

            Map<String, Object> r = SeoAudit.run(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, "SITE.test", f, null);
            Map<String, Object> cov = (Map<String, Object>) r.get("coverage");
            assertEquals("other.test/x counts by its path", 5, cov.get("urls"));
            assertEquals(1, cov.get("otherHosts"));
            assertEquals(1, cov.get("crawledBySearch"));
            assertEquals(2, cov.get("crawledByAi"));
            assertEquals(List.of("/", "/services/criminal", "/x"), ((List<Map<String, Object>>) cov.get("notCrawled")).stream().map(x -> x.get("path")).toList());
            assertEquals(List.of("/blog/a"), ((List<Map<String, Object>>) cov.get("noSearch")).stream().map(x -> x.get("path")).toList());
            assertEquals(List.of("/promo"), ((List<Map<String, Object>>) cov.get("notInSitemap")).stream().map(x -> x.get("path")).toList());
            assertFalse("never fetches another host", fetched.stream().anyMatch(u -> u.contains("169.254") || u.contains("other.test")));
            assertTrue("reads it from this site instead", fetched.contains("https://site.test/latest.xml"));
            assertTrue(r.get("notes").toString().contains("listed under other.test"));

            List<Map<String, Object>> health = (List<Map<String, Object>>) r.get("health");
            assertEquals("home first, then crawled pages, then sitemap pages nobody crawls",
                    List.of("/", "/services/civil", "/blog/a", "/promo", "/services/criminal", "/x"), health.stream().map(h -> h.get("path")).toList());
            assertEquals(false, health.get(3).get("inSitemap"));

            assertThrows(IllegalArgumentException.class, () -> SeoAudit.run(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, "evil.test", f, null));

            Map<String, String> c = status((List<Map<String, String>>) r.get("checklist"));
            assertEquals("pass", c.get("Served over HTTPS"));
            assertEquals("pass", c.get("Crawling allowed"));
            assertEquals("pass", c.get("Sitemap listed in robots.txt"));
            assertEquals("fail", c.get("Sitemap uses the site's own domain"));
            assertEquals("pass", c.get("Title"));
            assertEquals("pass", c.get("Mobile viewport"));
            assertEquals("warn", c.get("Link previews (Open Graph)"));
            assertEquals("GOOD answers /llms.txt too", "pass", c.get("llms.txt"));
            assertEquals("pass", c.get("Crawled by AI assistants"));
            assertEquals("warn", c.get("Sitemap pages crawled"));
        }
    }

    private static Map<String, String> status(List<Map<String, String>> checklist) {
        Map<String, String> m = new HashMap<>();
        checklist.forEach(i -> m.put(i.get("item"), i.get("status")));
        return m;
    }

    @SuppressWarnings("unchecked")
    @Test
    public void aRoutedSiteWithNoTrafficIsAuditedWithAChecklist() throws Exception {
        try (Connection db = db()) {
            Map<String, SeoAudit.Page> site = new HashMap<>();
            site.put("https://new.test/robots.txt", page(200, "text/plain",
                    "User-agent: GPTBot\nUser-agent: CCBot\nDisallow: /\n\nUser-agent: *\nDisallow: /admin # private\n"));
            site.put("https://new.test/llms.txt", page(404, "text/plain", ""));
            site.put("https://new.test/", page(200, "text/html", "<html><head><title>New</title></head><body><img src=a.png><h1>Hi</h1></body></html>"));
            SeoAudit.Fetcher f = url -> site.getOrDefault(url, page(404, "text/plain", ""));

            assertThrows(IllegalArgumentException.class, () -> SeoAudit.run(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, "new.test", f, null));
            Map<String, Object> r = SeoAudit.run(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, "new.test", f, null, h -> h.equals("new.test"));
            Map<String, String> c = status((List<Map<String, String>>) r.get("checklist"));
            assertEquals("pass", c.get("Crawling allowed"));
            assertEquals("warn", c.get("AI crawlers allowed"));
            assertTrue(((List<Map<String, String>>) r.get("checklist")).stream()
                    .anyMatch(i -> i.get("detail").equals("robots.txt blocks gptbot, ccbot")));
            assertEquals("warn", c.get("Sitemap listed in robots.txt"));
            assertEquals("warn", c.get("llms.txt"));
            assertEquals("warn", c.get("Mobile viewport"));
            assertEquals("warn", c.get("Language set"));
            assertEquals("warn", c.get("Image alt text"));
            assertEquals("warn", c.get("Crawled by search engines"));
            assertEquals("skip", c.get("Sitemap pages crawled"));
            assertFalse(c.containsValue(null));
            Map<String, Object> score = (Map<String, Object>) r.get("score");
            assertEquals("no sitemap at all is a violation", "fail", c.get("Sitemap readable"));
            assertEquals("violations", score.get("verdict"));
            assertTrue(((Number) score.get("score")).intValue() < 100);
        }
    }

    @Test
    public void complianceScoreCountsImproveAsHalfAndIgnoresUnchecked() {
        java.util.function.Function<String, Map<String, String>> item = st -> Map.of("status", st);
        Map<String, Object> s = SeoAudit.score(List.of(item.apply("pass"), item.apply("pass"), item.apply("warn"), item.apply("fail"), item.apply("skip")));
        assertEquals("(2 + 0.5) / 4", 63L, s.get("score"));
        assertEquals("violations", s.get("verdict"));
        assertEquals(1L, s.get("notChecked"));
        assertEquals("compliant", SeoAudit.score(List.of(item.apply("pass"), item.apply("skip"))).get("verdict"));
        assertEquals(100L, SeoAudit.score(List.of(item.apply("pass"))).get("score"));
        assertEquals("unknown", SeoAudit.score(List.of(item.apply("skip"))).get("verdict"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void keywordsAreRankedByWhereTheyAppear() {
        String civil = "<html><head><title>Civil law services</title><meta name=description content=\"Civil law help in Kochi\"></head>"
                + "<body><h1>Civil law</h1><p>Our civil law team handles property disputes. " + "Divorce. ".repeat(3) + "the and of</p></body></html>";
        String criminal = "<html><head><title>Criminal law</title></head><body><h1>Criminal defence</h1><p>Bail and civil law advice.</p></body></html>";
        List<Map<String, Object>> health = new ArrayList<>(List.of(
                SeoAudit.health("/services/civil-law", page(200, "text/html", civil), "https://site.test"),
                SeoAudit.health("/criminal", page(200, "text/html", criminal), "https://site.test"),
                SeoAudit.health("/gone", page(404, "text/html", "x"), "https://site.test")));
        List<Map<String, Object>> k = SeoAudit.keywords(health);
        Map<String, Map<String, Object>> by = new HashMap<>();
        k.forEach(x -> by.put((String) x.get("keyword"), x));

        assertEquals("the phrase in title, H1, URL, description and body on one page, and body on another, ranks first", "civil law", k.get(0).get("keyword"));
        assertEquals(100L, k.get(0).get("relevance"));
        assertEquals(2, by.get("civil law").get("pages"));
        assertEquals(1, by.get("civil law").get("inTitle"));
        assertEquals(1, by.get("civil law").get("inUrl"));
        assertEquals(List.of("/services/civil-law", "/criminal"), by.get("civil law").get("topPages"));
        assertTrue(((Number) by.get("criminal").get("relevance")).longValue() > ((Number) by.get("divorce").get("relevance")).longValue());
        assertEquals(3, by.get("divorce").get("bodyUses"));
        assertFalse("stop words never become keywords", by.containsKey("the") || by.containsKey("and"));
        assertFalse("used once in a body only: noise", by.containsKey("bail"));
        assertEquals(List.of("kochi", "lawyers", "kochi lawyers"), SeoAudit.terms("Kochi lawyers in 2024"));
        assertEquals("a phrase never spans a stop word", List.of("help", "kochi"), SeoAudit.terms("help in Kochi"));
        assertEquals(List.of(), SeoAudit.keywords(List.of()));
    }

    @Test
    public void robotsRulesGroupAgentsAndIgnoreComments() {
        Map<String, List<String>> r = SeoAudit.robotsRules("User-agent: A\nUser-agent: B\nDisallow: /\nUser-agent: C\nAllow: /\nDisallow:\n# Disallow: /x\n");
        assertEquals(List.of("/"), r.get("a"));
        assertEquals(List.of("/"), r.get("b"));
        assertEquals(List.of(), r.get("c"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void proxiedSitesWithRedirectsAndUpstreamAddressesAreAudited() throws Exception {
        try (Connection db = db()) {
            row(db, 1000, "66.249.66.1", "GET", "/services/civil-laws", GOOGLEBOT, null);
            // like a Framer site behind the proxy: http redirects to https and www, and robots.txt and the sitemap
            // name the upstream's own domain
            Map<String, SeoAudit.Page> site = new HashMap<>();
            site.put("http://site.test/robots.txt", new SeoAudit.Page(301, Map.of("location", "https://www.site.test/robots.txt"), new byte[0], 1));
            site.put("https://www.site.test/robots.txt", page(200, "text/plain", "Sitemap: https://x-659802.framer.app/sitemap.xml"));
            site.put("https://www.site.test/sitemap.xml", page(200, "application/xml",
                    "<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\"><url><loc>https://x-659802.framer.app/</loc></url>"
                            + "<url><loc>https://x-659802.framer.app/services/civil-laws</loc></url></urlset>"));
            List<String> fetched = java.util.Collections.synchronizedList(new ArrayList<>());
            SeoAudit.Fetcher unreachable = url -> { throw new java.net.ConnectException("Connection refused"); };
            SeoAudit.Fetcher viaProxy = url -> {
                fetched.add(url);
                SeoAudit.Page p = site.get(url);
                if (p == null && url.startsWith("https://site.test")) throw new javax.net.ssl.SSLHandshakeException("no certificate for site.test");
                return p != null ? p : page(200, "text/html", GOOD);
            };

            Map<String, Object> r = SeoAudit.run(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, "site.test", unreachable, viaProxy);
            assertEquals("followed the redirect to www over https", "https://www.site.test", r.get("base"));
            Map<String, Object> cov = (Map<String, Object>) r.get("coverage");
            assertEquals(2, cov.get("urls"));
            assertEquals(1, cov.get("crawledBySearch"));
            assertTrue(fetched.contains("https://www.site.test/sitemap.xml"));
            assertFalse(fetched.stream().anyMatch(u -> u.contains("framer.app")));
            String notes = r.get("notes").toString();
            assertTrue(notes, notes.contains("fetched through this proxy"));
            assertTrue(notes, notes.contains("robots.txt lists sitemaps on x-659802.framer.app"));
            assertTrue(notes, notes.contains("2 sitemap pages are listed under x-659802.framer.app"));

            Map<String, Object> down = SeoAudit.run(query(db), " WHERE ts_ms >= ?", List.of(0L), 0, "site.test", unreachable, unreachable);
            assertTrue(down.get("error").toString().contains("Connection refused"));
        }
    }

    @Test
    public void redirectsToAnotherSiteAreNotFollowed() {
        SeoAudit.Fetcher f = url -> new SeoAudit.Page(302, Map.of("location", "http://169.254.169.254/"), new byte[0], 1);
        Exception e = assertThrows(java.io.IOException.class, () -> SeoAudit.follow(f, "https://site.test/robots.txt", "site.test"));
        assertTrue(e.getMessage().contains("another site"));
        assertTrue(SeoAudit.sameSite("www.site.test", "site.test"));
        assertFalse(SeoAudit.sameSite("evil-site.test", "site.test"));
    }

    @Test
    public void parsesRawResponsesIncludingChunked() throws Exception {
        String raw = "HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nTransfer-Encoding: chunked\r\n\r\n5\r\n<urls\r\n4\r\net/>\r\n0\r\n\r\n";
        SeoAudit.Page p = SeoAudit.parse(raw.getBytes(StandardCharsets.ISO_8859_1), 3);
        assertEquals(200, p.status());
        assertEquals("<urlset/>", p.text());
        assertEquals("text/xml", p.header("content-type"));
        assertThrows(java.io.IOException.class, () -> SeoAudit.parse("garbage".getBytes(StandardCharsets.ISO_8859_1), 1));
    }
}
