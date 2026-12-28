package com.scaleguard.server.analytics;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * The IP location services GeoIp can use. Each one knows its URL, how the key is sent, and how to read its answer
 * into {@link GeoIp.Geo}. Adding a service is adding one entry to {@link #ALL}.
 */
final class GeoIpProviders {

    /** How a service reported a problem inside a 200 answer, or null when the answer is a location. */
    record Problem(String message, boolean keyOrQuota) { }

    record Provider(String id, String label, String site, boolean keyRequired, String keyHint, int perMinute, int defaultDaily,
                    BiFunction<String, String, String> url,               // (key, ip) → URL
                    java.util.function.Function<String, String> auth,     // key → Authorization header, or null
                    java.util.function.Function<JsonNode, Problem> problem,
                    BiFunction<String, JsonNode, GeoIp.Geo> parse) {
        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id); m.put("label", label); m.put("site", site); m.put("keyRequired", keyRequired); m.put("keyHint", keyHint);
            m.put("defaultDailyLimit", defaultDaily);
            return m;
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static String text(JsonNode n) {
        return n == null || !n.isValueNode() || n.asText().isBlank() ? null : n.asText();
    }

    static Double num(JsonNode n) {
        try { return n.isNumber() ? n.asDouble() : n.isTextual() && !n.asText().isBlank() ? Double.parseDouble(n.asText()) : null; } catch (Exception e) { return null; }
    }

    private static boolean keyOrQuota(String msg) {
        String m = msg == null ? "" : msg.toLowerCase(java.util.Locale.ROOT);
        return m.contains("key") || m.contains("token") || m.contains("access") || m.contains("limit") || m.contains("quota")
                || m.contains("subscription") || m.contains("rate");
    }

    private static Problem none(JsonNode n) {
        return null;
    }

    static final List<Provider> ALL = List.of(
            new Provider("ipgeolocation", "ipgeolocation.io", "https://app.ipgeolocation.io", true, "API key", 120, 1000,
                    (k, ip) -> "https://api.ipgeolocation.io/v3/ipgeo?apiKey=" + enc(k) + "&ip=" + enc(ip), k -> null, GeoIpProviders::none,
                    (ip, n) -> {
                        JsonNode l = n.path("location");
                        String org = text(n.path("asn").path("organization"));
                        if (org == null) org = text(n.path("isp").path("organization"));
                        return new GeoIp.Geo(ip, text(l.path("country_code2")), text(l.path("country_name")), text(l.path("state_prov")),
                                text(l.path("city")), num(l.path("latitude")), num(l.path("longitude")), org, null);
                    }),
            new Provider("ipinfo", "ipinfo.io", "https://ipinfo.io", true, "Access token", 300, 1600,
                    (k, ip) -> "https://ipinfo.io/" + enc(ip) + "/json?token=" + enc(k), k -> null,
                    n -> n.path("bogon").asBoolean() ? new Problem("Not a public IP (bogon)", false) : null,
                    (ip, n) -> {
                        String[] loc = String.valueOf(text(n.path("loc"))).split(",");
                        Double lat = loc.length == 2 ? num(new com.fasterxml.jackson.databind.node.TextNode(loc[0])) : null;
                        Double lon = loc.length == 2 ? num(new com.fasterxml.jackson.databind.node.TextNode(loc[1])) : null;
                        String cc = text(n.path("country"));
                        return new GeoIp.Geo(ip, cc, countryName(cc), text(n.path("region")), text(n.path("city")), lat, lon, text(n.path("org")), null);
                    }),
            new Provider("ipapico", "ipapi.co", "https://ipapi.co", false, "API key (optional on the free plan)", 30, 1000,
                    (k, ip) -> "https://ipapi.co/" + enc(ip) + "/json/" + (k.isBlank() ? "" : "?key=" + enc(k)), k -> null,
                    n -> n.path("error").asBoolean() ? new Problem(String.valueOf(text(n.path("reason"))), keyOrQuota(text(n.path("reason")))) : null,
                    (ip, n) -> new GeoIp.Geo(ip, text(n.path("country_code")), text(n.path("country_name")), text(n.path("region")),
                            text(n.path("city")), num(n.path("latitude")), num(n.path("longitude")), text(n.path("org")), null)),
            new Provider("ipapicom", "ip-api.com", "https://ip-api.com", false, "Pro key (blank = free plan, 45 a minute)", 40, 0,
                    (k, ip) -> (k.isBlank() ? "http://ip-api.com/json/" : "https://pro.ip-api.com/json/") + enc(ip)
                            + "?fields=status,message,country,countryCode,regionName,city,lat,lon,org,isp" + (k.isBlank() ? "" : "&key=" + enc(k)),
                    k -> null,
                    n -> "fail".equals(text(n.path("status"))) ? new Problem(String.valueOf(text(n.path("message"))), keyOrQuota(text(n.path("message")))) : null,
                    (ip, n) -> new GeoIp.Geo(ip, text(n.path("countryCode")), text(n.path("country")), text(n.path("regionName")),
                            text(n.path("city")), num(n.path("lat")), num(n.path("lon")),
                            text(n.path("org")) != null ? text(n.path("org")) : text(n.path("isp")), null)),
            new Provider("ipstack", "ipstack", "https://ipstack.com", true, "Access key", 60, 3,
                    (k, ip) -> "https://api.ipstack.com/" + enc(ip) + "?access_key=" + enc(k), k -> null,
                    n -> n.has("success") && !n.path("success").asBoolean()
                            ? new Problem(String.valueOf(text(n.path("error").path("info"))), n.path("error").path("code").asInt() < 300) : null,
                    (ip, n) -> new GeoIp.Geo(ip, text(n.path("country_code")), text(n.path("country_name")), text(n.path("region_name")),
                            text(n.path("city")), num(n.path("latitude")), num(n.path("longitude")),
                            text(n.path("connection").path("isp")), null)),
            new Provider("ip2location", "IP2Location.io", "https://www.ip2location.io", true, "API key", 120, 1000,
                    (k, ip) -> "https://api.ip2location.io/?key=" + enc(k) + "&ip=" + enc(ip), k -> null,
                    n -> n.has("error") ? new Problem(String.valueOf(text(n.path("error").path("error_message"))),
                            keyOrQuota(text(n.path("error").path("error_message")))) : null,
                    (ip, n) -> new GeoIp.Geo(ip, text(n.path("country_code")), text(n.path("country_name")), text(n.path("region_name")),
                            text(n.path("city_name")), num(n.path("latitude")), num(n.path("longitude")), text(n.path("as")), null)),
            maxmind("maxmind-geolite", "MaxMind GeoLite2 (free)", "https://geolite.info"),
            maxmind("maxmind-geoip2", "MaxMind GeoIP2 City", "https://geoip.maxmind.com")
    );

    /** MaxMind web services: HTTP basic auth with the account id and licence key. */
    private static Provider maxmind(String id, String label, String host) {
        return new Provider(id, label, "https://www.maxmind.com", true, "accountId:licenseKey", 120, 1000,
                (k, ip) -> host + "/geoip/v2.1/city/" + enc(ip),
                k -> "Basic " + Base64.getEncoder().encodeToString(k.getBytes(StandardCharsets.UTF_8)),
                GeoIpProviders::none,
                (ip, n) -> new GeoIp.Geo(ip, text(n.path("country").path("iso_code")), text(n.path("country").path("names").path("en")),
                        text(n.path("subdivisions").path(0).path("names").path("en")), text(n.path("city").path("names").path("en")),
                        num(n.path("location").path("latitude")), num(n.path("location").path("longitude")),
                        text(n.path("traits").path("autonomous_system_organization")), null));
    }

    static Provider get(String id) {
        for (Provider p : ALL) if (p.id().equals(id)) return p;
        return ALL.get(0);
    }

    static boolean exists(String id) {
        return ALL.stream().anyMatch(p -> p.id().equals(id));
    }

    /** ipinfo answers with country codes only. */
    private static String countryName(String code) {
        if (code == null) return null;
        String name = new java.util.Locale("", code).getDisplayCountry(java.util.Locale.ENGLISH);
        return name.isBlank() || name.equals(code) ? code : name;
    }

    private GeoIpProviders() {}
}
