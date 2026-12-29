package com.scaleguard.server.analytics;

/**
 * What visitors use, read from the User-Agent each request already carries: kind of device, platform and browser.
 * Counted per visitor address, so a desktop page that loads fifty files doesn't outweigh a phone. A User-Agent is what the
 * client says about itself: good enough for shares, not for security.
 */
final class Devices {

    private Devices() {}

    private static final String PROGRAM = "ua = '' OR regexp_matches(ua, '^(curl|wget|python|go-http-client|java/|postmanruntime|node|axios|ruby|php|guzzle|libwww|apache-httpclient|insomnia|httpie|k6|got |undici|aiohttp|scrapy)')";
    private static final String APP = "regexp_matches(ua, 'okhttp|dalvik|cfnetwork|dart/|flutter|alamofire|reactnative|expo/')";

    /** One row per dimension and value: dim ('device', 'platform', 'browser'), name, requests, visitors. Crawlers and scripts are kinds of device and have no platform or browser. */
    static String sql(String where) {
        return "WITH u AS (SELECT client_ip, lower(coalesce(user_agent, '')) AS ua FROM access_log_raw" + where + "),"
                + " k AS (SELECT client_ip, ua, (" + SeoAnalytics.botCase() + " IS NOT NULL OR regexp_matches(ua, 'bot|spider|crawl|slurp|uptime|pingdom|monitor|headless')) AS crawler, (" + PROGRAM + ") AS program FROM u),"
                + " d AS (SELECT client_ip,"
                + " CASE WHEN crawler THEN 'Crawlers and monitors' WHEN program THEN 'Scripts and API clients'"
                + "  WHEN regexp_matches(ua, 'smart-?tv|appletv|roku|tizen|web0s|webos|crkey|playstation|xbox|nintendo') THEN 'TV and console'"
                + "  WHEN regexp_matches(ua, 'watch os|wear os|android wear|apple watch|pixel watch|galaxy watch') THEN 'Watch'"
                + "  WHEN contains(ua, 'ipad') OR contains(ua, 'tablet') OR (contains(ua, 'android') AND NOT contains(ua, 'mobi') AND NOT " + APP + ") THEN 'Tablet'"
                + "  WHEN regexp_matches(ua, 'mobi|iphone|ipod|android|okhttp|dalvik|harmonyos|openharmony') OR (contains(ua, 'cfnetwork') AND NOT contains(ua, 'macintosh')) THEN 'Mobile'"
                + "  ELSE 'Desktop' END AS device,"
                + " CASE WHEN crawler OR program THEN NULL WHEN contains(ua, 'watch os') THEN 'watchOS' WHEN regexp_matches(ua, 'wear os|android wear|pixel watch|galaxy watch') THEN 'Wear OS' WHEN regexp_matches(ua, 'harmonyos|openharmony') THEN 'HarmonyOS' WHEN contains(ua, 'playstation') THEN 'PlayStation' WHEN contains(ua, 'xbox') THEN 'Xbox' WHEN contains(ua, 'nintendo') THEN 'Nintendo Switch' WHEN regexp_matches(ua, 'iphone|ipod') THEN 'iPhone' WHEN contains(ua, 'ipad') THEN 'iPad'"
                + "  WHEN regexp_matches(ua, 'android|okhttp|dalvik') THEN 'Android' WHEN contains(ua, 'cfnetwork') THEN 'Apple app' WHEN contains(ua, 'windows') THEN 'Windows'"
                + "  WHEN regexp_matches(ua, 'macintosh|mac os x') THEN 'macOS' WHEN contains(ua, 'cros') THEN 'ChromeOS' WHEN regexp_matches(ua, 'linux|x11') THEN 'Linux' ELSE 'Other' END AS platform,"
                + " CASE WHEN crawler OR program THEN NULL WHEN " + APP + " THEN 'In an app'"
                + "  WHEN regexp_matches(ua, 'fban|fbav|instagram|linkedinapp|tiktok|snapchat|twitter|line/|micromessenger|telegram|discord|reddit|pinterest|kakaotalk') THEN 'Inside a social app'"
                + "  WHEN regexp_matches(ua, 'duckduckgo/|ddg/') THEN 'DuckDuckGo' WHEN contains(ua, 'vivaldi/') THEN 'Vivaldi' WHEN contains(ua, 'brave/') THEN 'Brave' WHEN regexp_matches(ua, 'edg/|edga/|edgios') THEN 'Edge' WHEN regexp_matches(ua, 'opr/|opera') THEN 'Opera' WHEN contains(ua, 'samsungbrowser') THEN 'Samsung Internet'"
                + "  WHEN regexp_matches(ua, 'firefox|fxios') THEN 'Firefox' WHEN contains(ua, 'ucbrowser') THEN 'UC Browser' WHEN contains(ua, 'yabrowser') THEN 'Yandex Browser'"
                + "  WHEN contains(ua, 'huaweibrowser') THEN 'Huawei Browser' WHEN contains(ua, 'nintendobrowser') THEN 'Nintendo Browser'"
                + "  WHEN regexp_matches(ua, 'crios|chrome|chromium') THEN 'Chrome' WHEN contains(ua, 'safari') THEN 'Safari' ELSE 'Other' END AS browser FROM k)"
                + " SELECT 'device' AS dim, device AS name, count(*) AS requests, count(DISTINCT client_ip) AS visitors FROM d GROUP BY device"
                + " UNION ALL SELECT 'platform', platform, count(*), count(DISTINCT client_ip) FROM d WHERE platform IS NOT NULL GROUP BY platform"
                + " UNION ALL SELECT 'browser', browser, count(*), count(DISTINCT client_ip) FROM d WHERE browser IS NOT NULL GROUP BY browser"
                + " ORDER BY dim, visitors DESC, name";
    }
}
