package com.scaleguard.server.analytics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * SEO and AEO (answer-engine optimisation) analytics, read from the access log: which search-engine and AI crawlers
 * fetch the site, what they get back (errors and redirects hurt indexing), whether they read robots.txt, sitemaps and
 * llms.txt, and how many people arrive from search engines and from AI assistants (ChatGPT, Perplexity, Claude, ...).
 *
 * <p>Nothing extra is done per request: crawlers are recognised from the stored user agent and visits from the stored
 * referrer (and ChatGPT's {@code utm_source}) when the report is asked for. User agents can be faked; the report shows
 * how many distinct IPs each crawler used, so an impostor with a crawler's name stands out.
 *
 * <p>Content: per page and per section (first path segment), crawls by search and AI crawlers, live AI fetches, visits
 * from search and AI, and the previous period's visits, so the UI can point at pages to improve, fix or build on.
 * Platform: {@code &platform=OpenAI} narrows the whole report to one company's crawlers and the visits its products
 * send (OpenAI = GPTBot, OAI-SearchBot, ChatGPT-User and visits from ChatGPT).
 * <pre>GET /analytics/seo?range=24h[&amp;route=id][&amp;node=name][&amp;platform=OpenAI]</pre>
 */
final class SeoAnalytics {

    private SeoAnalytics() {}

    /** search: search-engine crawler (SEO). ai_search: indexes for AI answers. ai_user: fetches a page live for a
     *  person's question. ai_training: collects model training data. seo_tool: third-party SEO crawlers. social: link previews. */
    record Bot(String token, String name, String category, String owner) {}

    /** First match wins, so a more specific token comes before one it contains. Tokens are matched lower-case. */
    static final List<Bot> BOTS = List.of(
            // AI assistants fetching a page for a person's question, right now
            new Bot("chatgpt-user", "ChatGPT-User", "ai_user", "OpenAI"),
            new Bot("claude-user", "Claude-User", "ai_user", "Anthropic"),
            new Bot("claude-web", "Claude-Web", "ai_user", "Anthropic"),
            new Bot("perplexity-user", "Perplexity-User", "ai_user", "Perplexity"),
            new Bot("mistralai-user", "MistralAI-User", "ai_user", "Mistral"),
            new Bot("meta-externalfetcher", "Meta-ExternalFetcher", "ai_user", "Meta"),
            // AI search indexes (what answer engines cite)
            new Bot("oai-searchbot", "OAI-SearchBot", "ai_search", "OpenAI"),
            new Bot("claude-searchbot", "Claude-SearchBot", "ai_search", "Anthropic"),
            new Bot("perplexitybot", "PerplexityBot", "ai_search", "Perplexity"),
            new Bot("duckassistbot", "DuckAssistBot", "ai_search", "DuckDuckGo"),
            new Bot("youbot", "YouBot", "ai_search", "You.com"),
            new Bot("phindbot", "PhindBot", "ai_search", "Phind"),
            // AI training crawlers
            new Bot("gptbot", "GPTBot", "ai_training", "OpenAI"),
            new Bot("claudebot", "ClaudeBot", "ai_training", "Anthropic"),
            new Bot("anthropic-ai", "anthropic-ai", "ai_training", "Anthropic"),
            new Bot("google-cloudvertexbot", "Google-CloudVertexBot", "ai_training", "Google"),
            new Bot("meta-externalagent", "Meta-ExternalAgent", "ai_training", "Meta"),
            new Bot("facebookbot", "FacebookBot", "ai_training", "Meta"),
            new Bot("applebot-extended", "Applebot-Extended", "ai_training", "Apple"),
            new Bot("amazonbot", "Amazonbot", "ai_training", "Amazon"),
            new Bot("bytespider", "Bytespider", "ai_training", "ByteDance"),
            new Bot("ccbot", "CCBot", "ai_training", "Common Crawl"),
            new Bot("cohere", "cohere-ai", "ai_training", "Cohere"),
            new Bot("ai2bot", "AI2Bot", "ai_training", "Allen AI"),
            new Bot("diffbot", "Diffbot", "ai_training", "Diffbot"),
            new Bot("timpibot", "Timpibot", "ai_training", "Timpi"),
            new Bot("imagesiftbot", "ImagesiftBot", "ai_training", "Hive"),
            new Bot("omgilibot", "Omgilibot", "ai_training", "Webz.io"),
            // search engines
            new Bot("google-inspectiontool", "Google-InspectionTool", "search", "Google"),
            new Bot("storebot-google", "Storebot-Google", "search", "Google"),
            new Bot("adsbot-google", "AdsBot-Google", "search", "Google"),
            new Bot("googleother", "GoogleOther", "search", "Google"),
            new Bot("googlebot", "Googlebot", "search", "Google"),
            new Bot("bingbot", "Bingbot", "search", "Microsoft"),
            new Bot("bingpreview", "BingPreview", "search", "Microsoft"),
            new Bot("adidxbot", "AdIdxBot", "search", "Microsoft"),
            new Bot("duckduckbot", "DuckDuckBot", "search", "DuckDuckGo"),
            new Bot("applebot", "Applebot", "search", "Apple"),
            new Bot("yandex", "YandexBot", "search", "Yandex"),
            new Bot("baiduspider", "Baiduspider", "search", "Baidu"),
            new Bot("yahoo! slurp", "Yahoo Slurp", "search", "Yahoo"),
            new Bot("yeti/", "Yeti (Naver)", "search", "Naver"),
            new Bot("seznambot", "SeznamBot", "search", "Seznam"),
            new Bot("petalbot", "PetalBot", "search", "Huawei"),
            new Bot("qwant", "Qwantbot", "search", "Qwant"),
            new Bot("mojeekbot", "MojeekBot", "search", "Mojeek"),
            new Bot("sogou web spider", "Sogou", "search", "Sogou"),
            // SEO tools
            new Bot("ahrefsbot", "AhrefsBot", "seo_tool", "Ahrefs"),
            new Bot("semrushbot", "SemrushBot", "seo_tool", "Semrush"),
            new Bot("mj12bot", "MJ12bot", "seo_tool", "Majestic"),
            new Bot("dotbot", "DotBot", "seo_tool", "Moz"),
            new Bot("rogerbot", "rogerbot", "seo_tool", "Moz"),
            new Bot("screaming frog", "Screaming Frog", "seo_tool", "Screaming Frog"),
            new Bot("dataforseobot", "DataForSeoBot", "seo_tool", "DataForSEO"),
            new Bot("serpstatbot", "SerpstatBot", "seo_tool", "Serpstat"),
            new Bot("blexbot", "BLEXBot", "seo_tool", "WebMeUp"),
            // link previews
            new Bot("facebookexternalhit", "facebookexternalhit", "social", "Meta"),
            new Bot("twitterbot", "Twitterbot", "social", "X"),
            new Bot("linkedinbot", "LinkedInBot", "social", "LinkedIn"),
            new Bot("slackbot", "Slackbot", "social", "Slack"),
            new Bot("discordbot", "Discordbot", "social", "Discord"),
            new Bot("whatsapp", "WhatsApp", "social", "Meta"),
            new Bot("telegrambot", "TelegramBot", "social", "Telegram"),
            new Bot("pinterestbot", "Pinterestbot", "social", "Pinterest"));

    /** A visit's source, from the referrer's host (the domain or any subdomain of it) or a utm_source value. */
    record Source(String name, String kind, String owner, List<String> domains, List<String> utm) {}

    /** AI first: gemini.google.com must not count as Google search. */
    static final List<Source> SOURCES = List.of(
            new Source("ChatGPT", "ai", "OpenAI", List.of("chatgpt.com", "chat.openai.com"), List.of("chatgpt.com", "chatgpt")),
            new Source("Perplexity", "ai", "Perplexity", List.of("perplexity.ai"), List.of("perplexity")),
            new Source("Claude", "ai", "Anthropic", List.of("claude.ai"), List.of("claude.ai", "claude")),
            new Source("Gemini", "ai", "Google", List.of("gemini.google.com", "bard.google.com"), List.of("gemini")),
            new Source("Copilot", "ai", "Microsoft", List.of("copilot.microsoft.com", "copilot.cloud.microsoft"), List.of("copilot.com", "copilot")),
            new Source("Le Chat", "ai", "Mistral", List.of("chat.mistral.ai"), List.of()),
            new Source("DeepSeek", "ai", "DeepSeek", List.of("chat.deepseek.com"), List.of()),
            new Source("Meta AI", "ai", "Meta", List.of("meta.ai"), List.of()),
            new Source("Grok", "ai", "xAI", List.of("grok.com"), List.of("grok")),
            new Source("You.com", "ai", "You.com", List.of("you.com"), List.of()),
            new Source("Phind", "ai", "Phind", List.of("phind.com"), List.of()),
            new Source("Google", "search", "Google", List.of(), List.of()),   // google.<any TLD>, matched by pattern below
            new Source("Bing", "search", "Microsoft", List.of("bing.com"), List.of()),
            new Source("DuckDuckGo", "search", "DuckDuckGo", List.of("duckduckgo.com"), List.of()),
            new Source("Yahoo", "search", "Yahoo", List.of("search.yahoo.com", "yahoo.com"), List.of()),
            new Source("Yandex", "search", "Yandex", List.of("yandex.ru", "yandex.com"), List.of()),
            new Source("Baidu", "search", "Baidu", List.of("baidu.com"), List.of()),
            new Source("Ecosia", "search", "Ecosia", List.of("ecosia.org"), List.of()),
            new Source("Brave Search", "search", "Brave", List.of("search.brave.com"), List.of()),
            new Source("Startpage", "search", "Startpage", List.of("startpage.com"), List.of()),
            new Source("Qwant", "search", "Qwant", List.of("qwant.com"), List.of()),
            new Source("Kagi", "search", "Kagi", List.of("kagi.com"), List.of()),
            new Source("Naver", "search", "Naver", List.of("search.naver.com", "naver.com"), List.of()),
            new Source("Seznam", "search", "Seznam", List.of("seznam.cz"), List.of()));

    /** Every platform (company) a crawler or visit source belongs to; the only values ?platform= accepts. */
    static final java.util.Set<String> PLATFORMS = java.util.stream.Stream.concat(BOTS.stream().map(Bot::owner), SOURCES.stream().map(Source::owner))
            .collect(Collectors.toCollection(java.util.TreeSet::new));

    private static String lit(String s) {
        if (s.contains("'")) throw new IllegalArgumentException(s);   // constants only, never user input
        return "'" + s + "'";
    }

    /** CASE over the lower-cased user agent (column ua) → crawler name, or NULL for everything else. */
    static String botCase() {
        StringBuilder b = new StringBuilder("CASE");
        for (Bot x : BOTS) b.append(" WHEN contains(ua, ").append(lit(x.token())).append(") THEN ").append(lit(x.name()));
        return b.append(" END").toString();
    }

    /** CASE over the referrer host (rh) and lower-cased query (lq) → source name, or NULL. */
    static String sourceCase() {
        StringBuilder b = new StringBuilder("CASE");
        for (Source s : SOURCES) {
            List<String> c = new ArrayList<>();
            for (String d : s.domains()) c.add("rh = " + lit(d) + " OR ends_with(rh, " + lit("." + d) + ")");
            for (String u : s.utm()) c.add("contains(lq, " + lit("utm_source=" + u) + ")");
            if (s.name().equals("Google")) c.add("regexp_matches(rh, '(^|\\.)google\\.[a-z]{2,3}(\\.[a-z]{2})?$')");
            b.append(" WHEN ").append(String.join(" OR ", c)).append(" THEN ").append(lit(s.name()));
        }
        return b.append(" END").toString();
    }

    private static String values(List<String[]> rows) {
        return rows.stream().map(r -> "(" + java.util.Arrays.stream(r).map(SeoAnalytics::lit).collect(Collectors.joining(", ")) + ")")
                .collect(Collectors.joining(", "));
    }

    /**
     * The classified requests, as CTEs "a" (the whole filtered window: this period and the one before, for trends) and
     * "c" (this period, from {@code from}): ts_ms, client_ip, method, host, path, status, duration_ms, bot, category (crawlers),
     * source, kind (people arriving from search or AI; NULL for crawlers), owner (the platform of either). With a
     * platform, only that platform's rows.
     */
    static String classified(String where, long from, String platform) {
        List<String[]> bots = BOTS.stream().map(x -> new String[]{x.name(), x.category(), x.owner()}).toList();
        List<String[]> srcs = SOURCES.stream().map(s -> new String[]{s.name(), s.kind(), s.owner()}).toList();
        return "WITH r AS (SELECT ts_ms, client_ip, method, host, path, status, duration_ms, sent, rh, ref, " + botCase() + " AS bot, " + sourceCase() + " AS src"
                + " FROM (SELECT ts_ms, client_ip, upper(coalesce(method, 'GET')) AS method, lower(coalesce(host, '')) AS host, path, status, duration_ms, coalesce(bytes_out, 0) AS sent, lower(coalesce(user_agent, '')) AS ua,"
                + " regexp_extract(lower(coalesce(referer, '')), '^[a-z][a-z0-9+.-]*://([^/:?#]+)', 1) AS rh, lower(coalesce(query, '')) AS lq,"
                + " regexp_extract(coalesce(referer, ''), '^https?://[^?#]+') AS ref"      // the linking page without its query: that can hold tokens
                + " FROM access_log_raw" + where + ")),"
                + " k(bot, category, owner) AS (VALUES " + values(bots) + "),"
                + " s(src, kind, sowner) AS (VALUES " + values(srcs) + "),"
                + " a AS (SELECT * FROM (SELECT r.ts_ms, r.client_ip, r.method, r.host, r.path, r.status, r.duration_ms, r.sent, r.rh, r.ref, r.bot, k.category,"
                + " CASE WHEN r.bot IS NULL THEN r.src END AS source, CASE WHEN r.bot IS NULL THEN s.kind END AS kind,"
                + " CASE WHEN r.bot IS NULL THEN s.sowner ELSE k.owner END AS owner"
                + " FROM r LEFT JOIN k ON k.bot = r.bot LEFT JOIN s ON s.src = r.src)"
                + (platform == null ? "" : " WHERE owner = " + lit(platform)) + "),"
                + " c AS (SELECT * FROM a WHERE ts_ms >= " + from + ") ";
    }

    static final String AI = "category IN ('ai_search', 'ai_user', 'ai_training')";
    static final String CRAWL = "category IN ('search', 'ai_search', 'ai_user', 'ai_training')";
    /** Pages people read: not discovery files, scripts, styles, images or fonts. */
    static final String CONTENT_PAGE = "NOT %s AND NOT regexp_matches(lower(path), '\\.(js|mjs|css|map|png|jpe?g|gif|svg|ico|webp|avif|woff2?|ttf|otf|eot|mp4|webm|mp3|wasm)$')"
            + " AND NOT starts_with(path, '/_next/') AND NOT starts_with(path, '/static/') AND NOT starts_with(path, '/assets/')";
    /** A page's section: its first path segment ("/docs/install" → "/docs"). */
    static final String SECTION = "CASE WHEN path = '/' THEN '/' ELSE coalesce(nullif(regexp_extract(path, '^(/[^/?#]+)', 1), ''), path) END";

    static final String DISCOVERY = "(path IN ('/robots.txt', '/llms.txt', '/llms-full.txt', '/ai.txt', '/.well-known/ai.txt') OR path ILIKE '%sitemap%.xml' OR path ILIKE '%sitemap%.xml.gz')";

    /** Runs a query and returns its rows as maps (lets the report run on the store or, in tests, on any DuckDB). */
    interface Query {
        List<Map<String, Object>> run(String sql, List<Object> params, int maxRows) throws Exception;
    }

    /**
     * Crawls and visits per key for content pages, with the previous period's visits and crawls; rows only seen in the
     * previous period are kept, so lost pages show up. {@code select} names the key columns ("host, path"), {@code keys}
     * the same columns as returned ("host, path").
     */
    static String content(String c, long from, String select, String keys, String filter, int limit) {
        String rows = "(" + CRAWL + " OR kind IS NOT NULL) AND " + CONTENT_PAGE.formatted(DISCOVERY) + filter;
        return c + """
                , cur AS (SELECT %1$s, count(DISTINCT path) AS pages,
                       count_if(category = 'search') AS searchCrawls, count_if(category IN ('ai_search', 'ai_training')) AS aiCrawls,
                       count_if(category = 'ai_user') AS aiLive, count_if(kind = 'search') AS searchVisits, count_if(kind = 'ai') AS aiVisits,
                       count(DISTINCT client_ip) FILTER (WHERE kind IS NOT NULL) AS visitors,
                       count_if(bot IS NOT NULL AND status >= 400) AS crawlErrors, coalesce(sum(sent) FILTER (WHERE bot IS NOT NULL), 0) AS crawlBytes,
                       max(ts_ms) FILTER (WHERE category = 'search') AS lastSearchCrawl,
                       max(ts_ms) FILTER (WHERE category IN ('ai_search', 'ai_training', 'ai_user')) AS lastAiCrawl
                  FROM c WHERE %3$s GROUP BY ALL),
                  prev AS (SELECT %1$s, count_if(kind IS NOT NULL) AS prevVisits, count_if(bot IS NOT NULL) AS prevCrawls
                  FROM a WHERE ts_ms < %4$d AND %3$s GROUP BY ALL)
                SELECT %2$s, coalesce(pages, 0) AS pages, coalesce(searchCrawls, 0) AS searchCrawls, coalesce(aiCrawls, 0) AS aiCrawls,
                       coalesce(aiLive, 0) AS aiLive, coalesce(searchVisits, 0) AS searchVisits, coalesce(aiVisits, 0) AS aiVisits,
                       coalesce(visitors, 0) AS visitors, coalesce(crawlErrors, 0) AS crawlErrors, lastSearchCrawl, lastAiCrawl,
                       coalesce(prevVisits, 0) AS prevVisits, coalesce(prevCrawls, 0) AS prevCrawls, coalesce(crawlBytes, 0) AS crawlBytes
                FROM cur FULL JOIN prev USING (%2$s)
                ORDER BY 5 * (coalesce(searchVisits, 0) + coalesce(aiVisits, 0)) + 3 * coalesce(aiLive, 0)
                         + coalesce(searchCrawls, 0) + coalesce(aiCrawls, 0) + coalesce(prevVisits, 0) DESC, %2$s
                LIMIT %5$d""".formatted(select, keys, rows, from, limit);
    }

    /**
     * Websites that link here, seen when someone follows the link: the visits whose referrer is another site that is neither a
     * search engine nor an AI assistant nor one of our own hosts. {@code readOn}: visitors from it who opened a second page,
     * which is what tells a link people care about from one they bounce off. Anyone can send a made-up referrer.
     */
    static List<Map<String, Object>> backlinks(Query q, String where, List<Object> p, long from, List<String> ownHosts) throws Exception {
        String page = CONTENT_PAGE.formatted(DISCOVERY), bare = "regexp_replace(%s, '^www\\.', '')";
        String own = ownHosts.stream().filter(h -> !h.contains("'")).map(SeoAnalytics::lit).collect(Collectors.joining(", "));
        List<Map<String, Object>> rows = q.run(classified(where, from, null) + """
                , m AS (SELECT client_ip FROM c WHERE bot IS NULL AND %1$s GROUP BY client_ip HAVING count(DISTINCT path) >= 2),
                  b AS (SELECT *, %2$s AS domain FROM a WHERE bot IS NULL AND source IS NULL AND rh <> '' AND method = 'GET' AND status < 400 AND %1$s
                        AND %2$s <> %3$s%4$s),
                  cur AS (SELECT domain, count(*) AS visits, count(DISTINCT client_ip) AS visitors, count(DISTINCT path) AS pages,
                                 count(DISTINCT ref) FILTER (WHERE ref <> '') AS linkingPages, mode(path) AS topPage, mode(ref) FILTER (WHERE ref <> '') AS topFrom,
                                 max(ts_ms) AS lastSeen, count(DISTINCT client_ip) FILTER (WHERE client_ip IN (SELECT client_ip FROM m)) AS readOn
                          FROM b WHERE ts_ms >= %5$d GROUP BY 1),
                  prev AS (SELECT domain, count(*) AS prevVisits FROM b WHERE ts_ms < %5$d GROUP BY 1)
                SELECT cur.*, coalesce(prevVisits, 0) AS prevVisits FROM cur LEFT JOIN prev USING (domain) ORDER BY visits DESC, domain LIMIT 100"""
                .formatted(page, bare.formatted("rh"), bare.formatted("regexp_replace(host, ':\\d+$', '')"), own.isEmpty() ? "" : " AND " + bare.formatted("rh") + " NOT IN (" + own + ")", from), p, 100);
        // Every linking page, under its domain. shortcut: 1000 pages in all, by domain name; rank per domain if one site crowds out the rest.
        Map<String, List<Map<String, Object>>> pagesByDomain = new LinkedHashMap<>();
        for (Map<String, Object> row : q.run(classified(where, from, null) + """
                , b AS (SELECT *, %2$s AS domain FROM a WHERE bot IS NULL AND source IS NULL AND rh <> '' AND method = 'GET' AND status < 400 AND %1$s
                        AND %2$s <> %3$s%4$s)
                SELECT domain, ref AS page, host, path AS landing, count(*) AS visits, count(DISTINCT client_ip) AS visitors, max(ts_ms) AS lastSeen
                FROM b WHERE ts_ms >= %5$d AND ref <> ''
                GROUP BY ALL ORDER BY domain, visits DESC, lastSeen DESC, page, host, landing LIMIT 1000"""
                .formatted(page, bare.formatted("rh"), bare.formatted("regexp_replace(host, ':\\d+$', '')"), own.isEmpty() ? "" : " AND " + bare.formatted("rh") + " NOT IN (" + own + ")", from), p, 1000))
            pagesByDomain.computeIfAbsent(String.valueOf(row.remove("domain")), k -> new ArrayList<>()).add(row);
        for (Map<String, Object> row : rows) row.put("pageRows", pagesByDomain.getOrDefault(String.valueOf(row.get("domain")), List.of()));
        return rows;
    }

    /** A goal: a request that means a lead (a form sent, a thank-you page). Method null = any; path ending in * = prefix. */
    record Goal(String method, String path) {
        /** "POST /contact", "/thank-you" or "/book/*"; null if it isn't one. */
        static Goal parse(String s) {
            String[] w = s.trim().split("\\s+");
            if (w.length == 1 && w[0].startsWith("/")) return new Goal(null, w[0]);
            if (w.length == 2 && w[0].matches("[A-Za-z]{3,7}") && w[1].startsWith("/")) return new Goal(w[0].toUpperCase(java.util.Locale.ROOT), w[1]);
            return null;
        }

        /** The path as a LIKE pattern: % and _ taken literally, a trailing * matches the rest. */
        String like() {
            boolean prefix = path.endsWith("*");
            String p = (prefix ? path.substring(0, path.length() - 1) : path).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            return prefix ? p + "%" : p;
        }
    }

    /**
     * Leads by where the visitor first came from: per source (search engines, AI assistants), the visitors it sent in
     * [from, to) and how many of them later reached a goal; and the landing pages those leads started on. A visitor is a
     * client IP (shortcut: IPs shared behind one NAT count as one visitor; a first-party cookie would be exact).
     * Goals by people with no search or AI visit count as other leads (direct, links, ads).
     */
    static Map<String, Object> leads(Query q, String where, List<Object> p, long from, String platform, List<Goal> goals) throws Exception {
        if (goals.isEmpty()) return null;
        List<Object> params = new ArrayList<>(p);
        StringBuilder cond = new StringBuilder();
        for (Goal g : goals) {
            if (cond.length() > 0) cond.append(" OR ");
            cond.append("(path LIKE ? ESCAPE '\\'");
            params.add(g.like());
            if (g.method() != null) { cond.append(" AND method = ?"); params.add(g.method()); }
            cond.append(")");
        }
        String base = classified(where, from, null) + """
                , v AS (SELECT client_ip, arg_min(source, ts_ms) AS source, arg_min(kind, ts_ms) AS kind, arg_min(owner, ts_ms) AS owner,
                               arg_min(host, ts_ms) AS host, arg_min(path, ts_ms) AS landing, min(ts_ms) AS first
                        FROM c WHERE kind IS NOT NULL GROUP BY client_ip),
                  g AS (SELECT client_ip, max(ts_ms) AS last, count(*) AS hits FROM c WHERE bot IS NULL AND (%s) GROUP BY client_ip),
                  j AS (SELECT v.*, g.last IS NOT NULL AND g.last >= v.first AS lead FROM v LEFT JOIN g USING (client_ip) %s)
                """.formatted(cond, platform == null ? "" : "WHERE v.owner = " + lit(platform));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("goals", goals.stream().map(g -> (g.method() == null ? "" : g.method() + " ") + g.path()).toList());
        out.put("bySource", q.run(base + """
                SELECT source, kind, count(*) AS visitors, count_if(lead) AS leads FROM j GROUP BY ALL ORDER BY leads DESC, visitors DESC, source""", params, 40));
        out.put("byLanding", q.run(base + """
                SELECT host, landing AS path, count(*) AS visitors, count_if(lead) AS leads,
                       string_agg(DISTINCT source, ', ' ORDER BY source) FILTER (WHERE lead) AS sources
                FROM j GROUP BY host, landing HAVING count_if(lead) > 0 ORDER BY leads DESC, visitors DESC, host, path LIMIT 20""", params, 20));
        out.put("totals", q.run(base + """
                SELECT (SELECT count(*) FROM g) AS leads, (SELECT count_if(lead) FROM j) AS fromSearchAndAi,
                       (SELECT count(*) FROM v) AS visitors""", params, 1).get(0));
        return out;
    }

    /**
     * The report for [from, to). {@code where} must start at the previous period ({@code from - (to - from)}) so pages
     * and platforms can show their trend; every other figure covers [from, to). {@code platform} (nullable) narrows it.
     */
    static Map<String, Object> report(Query q, String where, List<Object> p, long from, long to, long bucket, String platform) throws Exception {
        if (platform != null && !PLATFORMS.contains(platform)) throw new IllegalArgumentException("Unknown platform: " + platform);
        String c = classified(where, from, platform);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("bucketMs", bucket);
        out.put("platform", platform);
        out.put("totals", q.run(c + """
                SELECT count(*) AS requests,
                       count_if(category = 'search') AS search, count_if(category = 'ai_search') AS aiSearch,
                       count_if(category = 'ai_user') AS aiUser, count_if(category = 'ai_training') AS aiTraining,
                       count_if(category = 'seo_tool') AS seoTools, count_if(category = 'social') AS social,
                       count_if(kind = 'search') AS searchVisits, count_if(kind = 'ai') AS aiVisits,
                       count_if(%s AND status >= 400) AS crawlErrors, count_if(%s) AS crawls
                FROM c""".formatted(CRAWL, CRAWL), p, 1).get(0));
        out.put("previous", q.run(c + """
                SELECT coalesce(count_if(%s), 0) AS crawls, coalesce(count_if(category = 'ai_user'), 0) AS aiUser,
                       coalesce(count_if(kind = 'search'), 0) AS searchVisits, coalesce(count_if(kind = 'ai'), 0) AS aiVisits
                FROM a WHERE ts_ms < %d""".formatted(CRAWL, from), p, 1).get(0));
        out.put("platforms", q.run(content(c, from, "owner AS platform", "platform", " AND owner IS NOT NULL", 40), p, 40));
        out.put("sections", q.run(content(c, from, "host, " + SECTION + " AS section", "host, section", "", 30), p, 30));
        out.put("content", q.run(content(c, from, "host, path", "host, path", "", 300), p, 300));
        out.put("series", q.run(c + """
                SELECT (ts_ms // %d) * %d AS t,
                       count_if(category = 'search') AS search, count_if(category = 'ai_search') AS aiSearch,
                       count_if(category = 'ai_user') AS aiUser, count_if(category = 'ai_training') AS aiTraining,
                       count_if(kind = 'search') AS searchVisits, count_if(kind = 'ai') AS aiVisits
                FROM c WHERE bot IS NOT NULL OR kind IS NOT NULL GROUP BY 1 ORDER BY 1""".formatted(bucket, bucket), p, 2000));
        out.put("bots", q.run(c + """
                SELECT bot, category, owner, count(*) AS requests, count(DISTINCT client_ip) AS ips, count(DISTINCT path) AS pages,
                       count_if(status < 300) AS ok, count_if(status >= 300 AND status < 400) AS redirects,
                       count_if(status = 404 OR status = 410) AS notFound, count_if(status >= 500) AS errors,
                       quantile_cont(duration_ms, 0.95) AS p95, max(ts_ms) AS lastSeen
                FROM c WHERE bot IS NOT NULL GROUP BY ALL ORDER BY requests DESC LIMIT 60""", p, 60));
        out.put("crawlErrors", q.run(c + """
                SELECT host, path, status, count(*) AS requests, string_agg(DISTINCT bot, ', ' ORDER BY bot) AS bots, max(ts_ms) AS lastSeen
                FROM c WHERE %s AND status >= 400 GROUP BY host, path, status ORDER BY requests DESC LIMIT 25""".formatted(CRAWL), p, 25));
        out.put("pages", q.run(c + """
                SELECT host, path, sum(search)::BIGINT AS search, sum(ai)::BIGINT AS ai, sum(n)::BIGINT AS requests,
                       sum(errors)::BIGINT AS errors, max(lastSeen) AS lastSeen,
                       string_agg(coalesce(bot, 'unknown') || ' ×' || n, ', ' ORDER BY n DESC, bot) AS bots
                FROM (SELECT host, path, bot, count(*) AS n, count_if(category = 'search') AS search, count_if(%s) AS ai,
                             count_if(status >= 400) AS errors, max(ts_ms) AS lastSeen
                      FROM c WHERE %s AND NOT %s GROUP BY host, path, bot)
                GROUP BY host, path ORDER BY requests DESC, host, path LIMIT 20""".formatted(AI, CRAWL, DISCOVERY), p, 20));
        out.put("discovery", q.run(c + """
                SELECT host, path, bot, count(*) AS requests, arg_max(status, ts_ms) AS lastStatus, max(ts_ms) AS lastSeen
                FROM c WHERE bot IS NOT NULL AND %s GROUP BY host, path, bot ORDER BY host, path, requests DESC LIMIT 100""".formatted(DISCOVERY), p, 100));
        out.put("sources", q.run(c + """
                SELECT source, kind, count(*) AS visits, count(DISTINCT client_ip) AS visitors, count(DISTINCT path) AS pages
                FROM c WHERE kind IS NOT NULL GROUP BY ALL ORDER BY visits DESC""", p, 40));
        out.put("aiLanding", q.run(c + """
                SELECT host, path, count(*) AS visits, string_agg(DISTINCT source, ', ' ORDER BY source) AS sources
                FROM c WHERE kind = 'ai' GROUP BY host, path ORDER BY visits DESC, host, path LIMIT 15""", p, 15));
        out.put("searchLanding", q.run(c + """
                SELECT host, path, count(*) AS visits, string_agg(DISTINCT source, ', ' ORDER BY source) AS sources
                FROM c WHERE kind = 'search' GROUP BY host, path ORDER BY visits DESC, host, path LIMIT 15""", p, 15));
        return out;
    }
}
