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
 * <pre>GET /analytics/seo?range=24h[&amp;route=id][&amp;node=name]</pre>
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
    record Source(String name, String kind, List<String> domains, List<String> utm) {}

    /** AI first: gemini.google.com must not count as Google search. */
    static final List<Source> SOURCES = List.of(
            new Source("ChatGPT", "ai", List.of("chatgpt.com", "chat.openai.com"), List.of("chatgpt.com", "chatgpt")),
            new Source("Perplexity", "ai", List.of("perplexity.ai"), List.of("perplexity")),
            new Source("Claude", "ai", List.of("claude.ai"), List.of("claude.ai", "claude")),
            new Source("Gemini", "ai", List.of("gemini.google.com", "bard.google.com"), List.of("gemini")),
            new Source("Copilot", "ai", List.of("copilot.microsoft.com", "copilot.cloud.microsoft"), List.of("copilot.com", "copilot")),
            new Source("Le Chat", "ai", List.of("chat.mistral.ai"), List.of()),
            new Source("DeepSeek", "ai", List.of("chat.deepseek.com"), List.of()),
            new Source("Meta AI", "ai", List.of("meta.ai"), List.of()),
            new Source("Grok", "ai", List.of("grok.com"), List.of("grok")),
            new Source("You.com", "ai", List.of("you.com"), List.of()),
            new Source("Phind", "ai", List.of("phind.com"), List.of()),
            new Source("Google", "search", List.of(), List.of()),   // google.<any TLD>, matched by pattern below
            new Source("Bing", "search", List.of("bing.com"), List.of()),
            new Source("DuckDuckGo", "search", List.of("duckduckgo.com"), List.of()),
            new Source("Yahoo", "search", List.of("search.yahoo.com", "yahoo.com"), List.of()),
            new Source("Yandex", "search", List.of("yandex.ru", "yandex.com"), List.of()),
            new Source("Baidu", "search", List.of("baidu.com"), List.of()),
            new Source("Ecosia", "search", List.of("ecosia.org"), List.of()),
            new Source("Brave Search", "search", List.of("search.brave.com"), List.of()),
            new Source("Startpage", "search", List.of("startpage.com"), List.of()),
            new Source("Qwant", "search", List.of("qwant.com"), List.of()),
            new Source("Kagi", "search", List.of("kagi.com"), List.of()),
            new Source("Naver", "search", List.of("search.naver.com", "naver.com"), List.of()),
            new Source("Seznam", "search", List.of("seznam.cz"), List.of()));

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
     * The classified requests in the filtered window, as CTE "c": ts_ms, client_ip, path, status, duration_ms,
     * bot, category, owner (crawlers), source, kind (people arriving from search or AI; NULL for crawlers).
     */
    static String classified(String where) {
        List<String[]> bots = BOTS.stream().map(x -> new String[]{x.name(), x.category(), x.owner()}).toList();
        List<String[]> srcs = SOURCES.stream().map(s -> new String[]{s.name(), s.kind()}).toList();
        return "WITH r AS (SELECT ts_ms, client_ip, path, status, duration_ms, " + botCase() + " AS bot, " + sourceCase() + " AS src"
                + " FROM (SELECT ts_ms, client_ip, path, status, duration_ms, lower(coalesce(user_agent, '')) AS ua,"
                + " regexp_extract(lower(coalesce(referer, '')), '^[a-z][a-z0-9+.-]*://([^/:?#]+)', 1) AS rh, lower(coalesce(query, '')) AS lq"
                + " FROM access_log_raw" + where + ")),"
                + " k(bot, category, owner) AS (VALUES " + values(bots) + "),"
                + " s(src, kind) AS (VALUES " + values(srcs) + "),"
                + " c AS (SELECT r.ts_ms, r.client_ip, r.path, r.status, r.duration_ms, r.bot, k.category, k.owner,"
                + " CASE WHEN r.bot IS NULL THEN r.src END AS source, CASE WHEN r.bot IS NULL THEN s.kind END AS kind"
                + " FROM r LEFT JOIN k ON k.bot = r.bot LEFT JOIN s ON s.src = r.src) ";
    }

    static final String AI = "category IN ('ai_search', 'ai_user', 'ai_training')";
    static final String CRAWL = "category IN ('search', 'ai_search', 'ai_user', 'ai_training')";
    static final String DISCOVERY = "(path IN ('/robots.txt', '/llms.txt', '/llms-full.txt', '/ai.txt', '/.well-known/ai.txt') OR path ILIKE '%sitemap%.xml' OR path ILIKE '%sitemap%.xml.gz')";

    /** Runs a query and returns its rows as maps (lets the report run on the store or, in tests, on any DuckDB). */
    interface Query {
        List<Map<String, Object>> run(String sql, List<Object> params, int maxRows) throws Exception;
    }

    static Map<String, Object> report(Query q, String where, List<Object> p, long from, long to, long bucket) throws Exception {
        String c = classified(where);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("bucketMs", bucket);
        out.put("totals", q.run(c + """
                SELECT count(*) AS requests,
                       count_if(category = 'search') AS search, count_if(category = 'ai_search') AS aiSearch,
                       count_if(category = 'ai_user') AS aiUser, count_if(category = 'ai_training') AS aiTraining,
                       count_if(category = 'seo_tool') AS seoTools, count_if(category = 'social') AS social,
                       count_if(kind = 'search') AS searchVisits, count_if(kind = 'ai') AS aiVisits,
                       count_if(%s AND status >= 400) AS crawlErrors, count_if(%s) AS crawls
                FROM c""".formatted(CRAWL, CRAWL), p, 1).get(0));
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
                SELECT path, status, count(*) AS requests, string_agg(DISTINCT bot, ', ' ORDER BY bot) AS bots, max(ts_ms) AS lastSeen
                FROM c WHERE %s AND status >= 400 GROUP BY path, status ORDER BY requests DESC LIMIT 25""".formatted(CRAWL), p, 25));
        out.put("pages", q.run(c + """
                SELECT path, count_if(category = 'search') AS search, count_if(%s) AS ai, count(*) AS requests,
                       count_if(status >= 400) AS errors, max(ts_ms) AS lastSeen
                FROM c WHERE %s AND NOT %s GROUP BY path ORDER BY requests DESC LIMIT 20""".formatted(AI, CRAWL, DISCOVERY), p, 20));
        out.put("discovery", q.run(c + """
                SELECT path, bot, count(*) AS requests, arg_max(status, ts_ms) AS lastStatus, max(ts_ms) AS lastSeen
                FROM c WHERE bot IS NOT NULL AND %s GROUP BY path, bot ORDER BY path, requests DESC LIMIT 100""".formatted(DISCOVERY), p, 100));
        out.put("sources", q.run(c + """
                SELECT source, kind, count(*) AS visits, count(DISTINCT client_ip) AS visitors, count(DISTINCT path) AS pages
                FROM c WHERE kind IS NOT NULL GROUP BY ALL ORDER BY visits DESC""", p, 40));
        out.put("aiLanding", q.run(c + """
                SELECT path, count(*) AS visits, string_agg(DISTINCT source, ', ' ORDER BY source) AS sources
                FROM c WHERE kind = 'ai' GROUP BY path ORDER BY visits DESC, path LIMIT 15""", p, 15));
        out.put("searchLanding", q.run(c + """
                SELECT path, count(*) AS visits, string_agg(DISTINCT source, ', ' ORDER BY source) AS sources
                FROM c WHERE kind = 'search' GROUP BY path ORDER BY visits DESC, path LIMIT 15""", p, 15));
        return out;
    }
}
