package com.scaleguard.server.security;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.RateLimitManager;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.utils.CidrSet;
import com.scaleguard.utils.JSON;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin API for HTTP rate limiting.
 * <pre>
 * GET  /ratelimit   current settings, live stats, per-route overrides
 * POST /ratelimit   {"enabled":true,"perMinute":6000,"burstSeconds":10,"trustedProxies":"127.0.0.1/32,..."}
 * POST /ratelimit/routeaccess   {"route":"<source id>","ip":"203.0.113.7","deny":true}  add or remove one IP on a route's deny list
 * </pre>
 */
public class RateLimitRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    /** The list and address look-ups take their question in the query string; every other call here goes by the path alone. */
    @Override
    public boolean receivesQueryString() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        RateLimitManager rl = RateLimitManager.getInstance();
        String[] parts = Slashes.trim(uri.split("\\?")[0]).split("/");
        if ("get".equalsIgnoreCase(method) && parts.length == 3 && "feeds".equals(parts[1])) {
            // GET /ratelimit/feeds/entries?url=…&q=203.0&limit=200   what is in a list (from its saved copy)
            // GET /ratelimit/feeds/check?ip=203.0.113.7              which lists an address is on
            Map<String, String> q = new LinkedHashMap<>();
            String query = uri.contains("?") ? uri.substring(uri.indexOf('?') + 1) : "";
            for (String kv : query.split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0) q.put(kv.substring(0, eq), java.net.URLDecoder.decode(kv.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8));
            }
            if ("check".equals(parts[2])) return RequestRoutingResponse.succes(JSON.toString(ReputationLists.check(q.getOrDefault("ip", "").trim())));
            if ("entries".equals(parts[2])) {
                int limit;
                try {
                    limit = Math.max(1, Math.min(1000, Integer.parseInt(q.getOrDefault("limit", "200"))));
                } catch (NumberFormatException e) {
                    limit = 200;
                }
                int max = limit;
                return RequestRoutingResponse.later(() -> {
                    try {
                        return RequestRoutingResponse.succes(JSON.toString(ReputationLists.entries(q.getOrDefault("url", ""), q.getOrDefault("q", "").trim(), max)));
                    } catch (IllegalArgumentException e) {
                        return RequestRoutingResponse.response(404, JSON.toString(Map.of("message", e.getMessage())));
                    }
                });
            }
            return RequestRoutingResponse.response(404, "{}");
        }
        if ("get".equalsIgnoreCase(method)) {
            return RequestRoutingResponse.succes(JSON.toString(view(rl)));
        }
        if ("post".equalsIgnoreCase(method) && parts.length == 2 && "routeaccess".equals(parts[1])) {
            // POST /ratelimit/routeaccess   {"route":"<source id>","ip":"203.0.113.7","deny":true|false}
            JsonNode n = JSON.parse(body);
            if (n == null) return error("Request body must be JSON.");
            String id = n.path("route").asText(""), ip = n.path("ip").asText("").trim();
            if (ip.isEmpty() || CidrSet.parse(ip).isEmpty()) return error("Not a valid IP or CIDR range: " + ip);
            SourceSystem ss = RouteTable.getInstance().getSourceSystsems().stream().filter(s -> id.equals(s.getId())).findFirst().orElse(null);
            if (ss == null) return RequestRoutingResponse.response(404, JSON.toString(Map.of("message", "No such source route.")));
            java.util.LinkedHashSet<String> deny = new java.util.LinkedHashSet<>();
            for (String d : (ss.getIpDeny() == null ? "" : ss.getIpDeny()).split("[,\\s]+")) if (!d.isBlank()) deny.add(d.trim());
            if (n.path("deny").asBoolean(true)) deny.add(ip); else deny.remove(ip);
            // Save the whole source with the new list: a partial update would reset its unset boolean settings.
            com.fasterxml.jackson.databind.node.ObjectNode full = com.scaleguard.server.http.router.LocalSystemLoader.mapper.valueToTree(ss);
            full.put("ipDeny", String.join(",", deny));
            com.scaleguard.server.http.router.ConfigManager.update("sourcesystems", "post", new String[]{"sourcesystems"}, full.toString());
            return RequestRoutingResponse.succes(JSON.toString(view(rl)));
        }
        if ("post".equalsIgnoreCase(method) && parts.length >= 2 && "feeds".equals(parts[1])) {
            // POST /ratelimit/feeds           {"name":"Spamhaus DROP","url":"https://…/drop.txt","hours":24}   add, or change one by its url
            // POST /ratelimit/feeds/remove    {"url":"https://…"}
            // POST /ratelimit/feeds/refresh   fetch them all again now
            JsonNode n = JSON.parse(body == null || body.isBlank() ? "{}" : body);
            if (n == null) return error("Request body must be JSON.");
            try {
                if (parts.length == 3 && "remove".equals(parts[2])) {
                    if (!ReputationLists.remove(n.path("url").asText(""))) return RequestRoutingResponse.response(404, JSON.toString(Map.of("message", "No such list.")));
                } else if (parts.length == 3 && "refresh".equals(parts[2])) {
                    if (n.hasNonNull("url")) ReputationLists.refresh(n.get("url").asText());     // one list, or all of them
                    else ReputationLists.refreshSoon();
                } else if (parts.length == 2) {
                    ReputationLists.add(n);
                } else {
                    return RequestRoutingResponse.response(404, "{}");
                }
            } catch (IllegalArgumentException e) {
                return error(e.getMessage());
            }
            return RequestRoutingResponse.succes(JSON.toString(view(rl)));
        }
        if ("post".equalsIgnoreCase(method) && parts.length == 2 && "protect".equals(parts[1])) {
            // POST /ratelimit/protect   {"autoBlock":true,"strikes":30,"windowSeconds":60,"blockSeconds":300,"maxBlockSeconds":86400,
            //                            "slowClients":true,"headerSeconds":30,"bodySeconds":60,"maxConnsPerIp":0}   (only what is given changes)
            JsonNode n = JSON.parse(body);
            if (n == null) return error("Request body must be JSON.");
            try {
                Protection.update(n);
            } catch (IllegalArgumentException e) {
                return error(e.getMessage());
            }
            return RequestRoutingResponse.succes(JSON.toString(view(rl)));
        }
        if ("post".equalsIgnoreCase(method) && parts.length >= 2 && "access".equals(parts[1])) {
            // POST /ratelimit/access          {"list":"blocked"|"exempt","values":"203.0.113.7, 10.0.0.0/8","note":"…","ttlSeconds":3600}
            // POST /ratelimit/access/remove   {"list":"blocked"|"exempt","value":"10.0.0.0/8"}
            JsonNode n = JSON.parse(body);
            if (n == null) return error("Request body must be JSON.");
            String list = n.path("list").asText("");
            AccessLists acl = AccessLists.get();
            try {
                if (parts.length == 3 && "remove".equals(parts[2])) {
                    if (!acl.remove(list, n.path("value").asText(""))) return RequestRoutingResponse.response(404, JSON.toString(Map.of("message", "Not on the list.")));
                } else if (parts.length == 2) {
                    String values = n.hasNonNull("values") ? n.get("values").asText("") : n.path("value").asText("");
                    long ttl = n.path("ttlSeconds").asLong(0);
                    if (ttl < 0 || ttl > 3650L * 86400) return error("ttlSeconds must be between 0 (permanent) and 10 years.");
                    acl.add(list, values, n.hasNonNull("note") ? n.get("note").asText() : null, ttl);
                } else {
                    return RequestRoutingResponse.response(404, "{}");
                }
            } catch (IllegalArgumentException e) {
                return error(e.getMessage());
            }
            return RequestRoutingResponse.succes(JSON.toString(view(rl)));
        }
        if ("post".equalsIgnoreCase(method)) {
            JsonNode n = JSON.parse(body);
            if (n == null) return error("Request body must be JSON.");
            RateLimitManager.Settings cur = rl.getSettings();
            boolean enabled = n.has("enabled") ? n.get("enabled").asBoolean() : cur.enabled();
            int perMinute = n.has("perMinute") ? n.get("perMinute").asInt(-1) : cur.perMinute();
            int burst = n.has("burstSeconds") ? n.get("burstSeconds").asInt(-1) : cur.burstSeconds();
            String trusted = n.has("trustedProxies") ? n.get("trustedProxies").asText("") : cur.trustedProxies();
            String clusterMode = n.has("clusterMode") ? n.get("clusterMode").asText("") : cur.clusterMode();
            if (!List.of("local", "shared", "divided", "strict").contains(clusterMode)) {
                return error("clusterMode must be local, shared, divided or strict.");
            }

            if (perMinute < 1 || perMinute > 10_000_000) return error("Requests per minute must be between 1 and 10,000,000.");
            if (burst < 1 || burst > 3600) return error("Burst must be between 1 and 3600 seconds.");
            List<String> bad = new ArrayList<>();
            for (String part : trusted.split(",")) {
                String p = part.trim();
                if (!p.isEmpty() && CidrSet.parse(p).isEmpty()) bad.add(p);
            }
            if (!bad.isEmpty()) return error("Not a valid IP or CIDR range: " + String.join(", ", bad));

            rl.update(new RateLimitManager.Settings(enabled, perMinute, burst, trusted, clusterMode));
            return RequestRoutingResponse.succes(JSON.toString(view(rl)));
        }
        return RequestRoutingResponse.response(405, "{}");
    }

    private static Map<String, Object> view(RateLimitManager rl) {
        RateLimitManager.Settings s = rl.getSettings();
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("enabled", s.enabled());
        settings.put("perMinute", s.perMinute());
        settings.put("burstSeconds", s.burstSeconds());
        settings.put("trustedProxies", s.trustedProxies());
        settings.put("clusterMode", s.clusterMode());
        out.put("settings", settings);
        out.put("stats", rl.stats());
        out.put("access", AccessLists.get().view());
        out.put("protect", Protection.view());
        out.put("feeds", ReputationLists.view());
        List<Map<String, Object>> routes = new ArrayList<>();
        for (SourceSystem ss : RouteTable.getInstance().getSourceSystsems()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", ss.getId());
            r.put("name", ss.getName());
            r.put("host", ss.getHost());
            r.put("rateLimit", ss.getRateLimit() == null || ss.getRateLimit() < 0 ? null : ss.getRateLimit());
            r.put("ipAllow", ss.getIpAllow() == null || ss.getIpAllow().isBlank() ? null : ss.getIpAllow());
            r.put("ipDeny", ss.getIpDeny() == null || ss.getIpDeny().isBlank() ? null : ss.getIpDeny());
            routes.add(r);
        }
        out.put("routes", routes);
        return out;
    }

    private static RequestRoutingResponse error(String message) {
        return RequestRoutingResponse.response(400, JSON.toString(Map.of("message", message)));
    }
}
