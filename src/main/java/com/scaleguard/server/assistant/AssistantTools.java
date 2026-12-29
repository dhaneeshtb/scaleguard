package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.certificates.CertificateJobs;
import com.scaleguard.server.http.reverse.RequestRoute.Caller;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RateLimitManager;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.server.http.utils.CidrSet;
import com.scaleguard.server.security.waf.WafEngine;
import com.scaleguard.server.security.waf.WafPolicy;
import com.scaleguard.utils.JSON;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import io.netty.handler.ssl.CertificateStore;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Everything the model can do. Lookups answer at once, from a fixed list of fields: no keys, certificates, headers or
 * query strings. The others only add steps to {@code change}; {@link Changes} runs those once an admin approves.
 */
final class AssistantTools {

    static final int MAX_RESULT = 40_000;
    private static final List<String> RANGES = List.of("15m", "1h", "6h", "24h", "7d", "30d");
    private static final List<String> STRATEGIES = List.of("ROUND_ROBIN", "LEAST_CONNECTIONS", "WEIGHTED", "ACTIVE_STANDBY", "LEAST_LOADED", "SESSION_AFFINITY");
    private static final List<String> CRAWLER_RULES = List.of("allow", "block");

    private interface Tool {
        Object run(AssistantTools t, JsonNode args) throws Exception;
    }

    private record Entry(ToolSpecification spec, String label, Tool tool) {}

    private static final Map<String, Entry> TOOLS = new LinkedHashMap<>();

    private static void tool(String name, String label, String description, Consumer<JsonObjectSchema.Builder> params, Tool tool) {
        JsonObjectSchema.Builder b = JsonObjectSchema.builder();
        params.accept(b);
        TOOLS.put(name, new Entry(ToolSpecification.builder().name(name).description(description).parameters(b.build()).build(), label, tool));
    }

    private static JsonArraySchema strings(String description) {
        return JsonArraySchema.builder().description(description).items(new JsonStringSchema()).build();
    }

    static {
        tool("list_routes", "Looked at routes and servers",
                "Lists the routes (public host name and path, HTTPS, rate limit, IP rules, firewall), how each balances traffic, and its backend servers with their ids and live health. At most 100 routes; use search to narrow.",
                b -> b.addStringProperty("search", "Only routes whose name, host or server address contains this"), AssistantTools::listRoutes);
        tool("get_traffic", "Checked traffic",
                "Traffic figures for a period: totals, errors, response times (ms), a time series, and the top routes, paths, client IPs, backend servers, status codes and firewall rules.",
                b -> b.addEnumProperty("range", RANGES, "Default 1h").addStringProperty("route", "Route id or name; leave out for all routes"), AssistantTools::traffic);
        tool("get_requests", "Read recent requests",
                "Recent individual requests, newest first, at most 50.",
                b -> b.addEnumProperty("range", RANGES, "Default 1h").addStringProperty("route", "Route id or name")
                        .addStringProperty("status", "A status code such as 502, or a class such as 5xx").addStringProperty("ip", "Client IP")
                        .addEnumProperty("outcome", List.of("waf_blocked", "rate_limited", "ip_blocked"), "Only requests ScaleGuard refused for this reason"),
                AssistantTools::requests);
        tool("get_protection", "Checked protection settings",
                "The global rate limit, the blocked and exempt IP lists, and the clients refused most in the last hour.", b -> {}, AssistantTools::protection);
        tool("get_certificates", "Checked certificates",
                "HTTPS certificate state for every HTTPS route: issued with its expiry date, still being issued, or failed and why.", b -> {}, AssistantTools::certificates);

        tool("list_functions", "Looked at cloud functions",
                "Lists the cloud functions (small Groovy programs that answer a route themselves instead of a backend) with their ids, whether they are on, their methods, how many routes use them and their run counters, and the names of the gateway secrets that exist.",
                b -> {}, AssistantTools::listFunctions);
        tool("get_function", "Read a cloud function",
                "One cloud function in full: its code, limits, network permission, config values, the routes that use it and its last runs with errors and log lines.",
                b -> b.addStringProperty("function", "Function id or name").required("function"), AssistantTools::getFunction);
        tool("check_function_code", "Checked function code",
                "Compiles Groovy code for a cloud function without saving or running it, and returns the error if it isn't allowed.",
                b -> b.addStringProperty("code").required("code"), AssistantTools::checkFunction);

        tool("save_function", "Prepared a cloud function", """
                Proposes creating a cloud function, or changing one (give function). Only what is given changes. The code is Groovy and is compiled first; a compile error comes back so you can fix it.
                """ + FunctionCoder.API,
                b -> b.addStringProperty("function", "Id or name of the function to change; leave out to create one")
                        .addStringProperty("name", "Required for a new function").addStringProperty("description").addStringProperty("code", "The whole Groovy source")
                        .addBooleanProperty("enabled").addProperty("methods", strings("HTTP methods it answers, others get 405. Empty list = any method"))
                        .addIntegerProperty("timeout_ms", "Time limit of a run, 10-60000; default 5000").addIntegerProperty("max_concurrent", "Runs at a time, 1-1000; default 10")
                        .addStringProperty("config", "Plain non-secret values the code reads as config.KEY, as lines of KEY=value. Replaces the whole list")
                        .addBooleanProperty("network_enabled", "Lets the code call other servers with http. Off by default")
                        .addProperty("allowed_hosts", strings("Hosts it may call, e.g. api.example.com or *.example.com. Empty list = any public host"))
                        .addProperty("secrets", strings("Names of existing gateway secrets it may read with ctx.secret; the complete list"))
                        .addStringProperty("route", "New function only: id or name of an existing route that should be answered by it from now on"),
                AssistantTools::saveFunction);
        tool("attach_function", "Prepared a route change", "Proposes that an existing route is answered by an existing cloud function instead of its current target. Rate limits, firewall and sign-in checks of the route stay as they are.",
                b -> b.addStringProperty("function", "Function id or name").addStringProperty("route", "Route id or name").required("function", "route"), AssistantTools::attachFunction);

        tool("publish_site", "Prepared a new site",
                "Proposes a new route: visitors of a host name are sent to one or more existing servers. With https, a free certificate is requested automatically; the host name's DNS must point to this ScaleGuard server.",
                b -> b.addStringProperty("host", "Public host name, e.g. shop.example.com")
                        .addProperty("servers", strings("Server addresses, e.g. http://10.0.0.5:3000"))
                        .addBooleanProperty("https", "Default true").addStringProperty("path", "Only this path and below; default /")
                        .addIntegerProperty("port", "Public port; leave out for the usual 443 or 80")
                        .addEnumProperty("balancing", STRATEGIES, "Default ROUND_ROBIN")
                        .addIntegerProperty("rate_limit_per_minute", "Requests per minute per client IP")
                        .addEnumProperty("firewall", List.of("off", "detect", "block"), "detect only logs attacks; default off").required("host", "servers"),
                AssistantTools::publishSite);
        tool("add_servers", "Prepared new servers", "Proposes adding backend servers to a route.",
                b -> b.addStringProperty("route", "Route id or name").addProperty("servers", strings("Server addresses, e.g. http://10.0.0.7:3000"))
                        .addIntegerProperty("weight", "Share of traffic under WEIGHTED balancing, 1-1000; default 1")
                        .addBooleanProperty("standby", "Only used when no active server can take the request").required("route", "servers"),
                AssistantTools::addServers);
        tool("update_server", "Prepared a server change",
                "Proposes changing one backend server. enabled=false drains it: it gets no new requests, those in progress finish.",
                b -> b.addStringProperty("server_id", "Id from list_routes").addBooleanProperty("enabled").addIntegerProperty("weight", "1-1000")
                        .addIntegerProperty("max_connections", "Most requests at a time; 0 = no limit").addBooleanProperty("standby").required("server_id"),
                AssistantTools::updateServer);
        tool("remove_server", "Prepared a server removal", "Proposes removing a backend server from its route for good. Prefer draining when it may come back.",
                b -> b.addStringProperty("server_id", "Id from list_routes").required("server_id"), AssistantTools::removeServer);
        tool("update_balancing", "Prepared a balancing change", "Proposes changing how a route's traffic is spread over its servers and when it gives up on one.",
                b -> b.addStringProperty("route", "Route id or name").addEnumProperty("strategy", STRATEGIES)
                        .addIntegerProperty("connect_timeout_ms", "100-60000").addIntegerProperty("read_timeout_seconds", "1-3600")
                        .addIntegerProperty("retries", "Connection attempts on another server, 0-10")
                        .addBooleanProperty("circuit_breaker", "Stop sending requests for a while when most of them fail").required("route"),
                AssistantTools::updateBalancing);
        tool("update_route_protection", "Prepared a protection change", "Proposes changing a route's own rate limit, IP rules, firewall, bot check or AI crawler policy.",
                b -> b.addStringProperty("route", "Route id or name")
                        .addIntegerProperty("rate_limit_per_minute", "Per client IP; 0 = unlimited, -1 = follow the global limit")
                        .addProperty("allowed_ips", strings("The complete list of IPs/CIDRs allowed in; everyone else is refused. Empty list = no restriction"))
                        .addProperty("denied_ips", strings("The complete list of IPs/CIDRs refused on this route. Empty list = none"))
                        .addEnumProperty("firewall", List.of("off", "detect", "block"), "detect only logs attacks")
                        .addEnumProperty("bot_check", List.of("off", "puzzle", "captcha"), "A \"verify you are human\" page before visitors reach the route: puzzle is invisible and takes under a second, captcha shows the widget of Turnstile, hCaptcha or reCAPTCHA. Everything that isn't a browser then gets 403")
                        .addEnumProperty("ai_training", CRAWLER_RULES, "Crawlers that collect pages to train AI models")
                        .addEnumProperty("ai_search", CRAWLER_RULES, "Crawlers that index pages so an AI assistant can cite them")
                        .addEnumProperty("ai_assistants", CRAWLER_RULES, "AI assistants fetching a page for a person's question")
                        .addEnumProperty("seo_tools", CRAWLER_RULES, "Backlink and ranking crawlers. Search engines are never refused")
                        .required("route"),
                AssistantTools::updateProtection);
        tool("enable_https", "Prepared a certificate request", "Proposes requesting a free certificate for an existing HTTPS route that has none, or retrying one that failed. For a site that is only on http, use publish_site with https.",
                b -> b.addStringProperty("route", "Route id or name").required("route"), AssistantTools::enableHttps);
        tool("update_global_rate_limit", "Prepared a rate limit change", "Proposes changing the rate limit that applies to every route without its own.",
                b -> b.addBooleanProperty("enabled").addIntegerProperty("per_minute", "Requests per minute per client IP").addIntegerProperty("burst_seconds", "1-3600"),
                AssistantTools::updateGlobalLimit);
        tool("block_ips", "Prepared an IP block", "Proposes refusing all requests from IP addresses or CIDR ranges, on every route.",
                b -> b.addProperty("ips", strings("IPs or CIDRs")).addIntegerProperty("hours", "How long; leave out for permanently")
                        .addStringProperty("note", "Short reason, shown in the list").required("ips"), AssistantTools::blockIps);
        tool("unblock_ips", "Prepared an unblock", "Proposes taking entries off the global block list.",
                b -> b.addProperty("ips", strings("Entries exactly as on the list")).required("ips"), AssistantTools::unblockIps);
    }

    static final List<ToolSpecification> SPECS = TOOLS.values().stream().map(Entry::spec).toList();

    private final Caller caller;
    /** Steps proposed so far in this turn, and what the admin should know before approving. */
    final ArrayNode steps = JSON.array();
    final ArrayNode warnings = JSON.array();

    AssistantTools(Caller caller) {
        this.caller = caller;
    }

    static String label(String tool) {
        Entry e = TOOLS.get(tool);
        return e == null ? "Tried an unknown action" : e.label();
    }

    /** Runs one tool call. Mistakes come back as text the model can act on. */
    String run(String name, String arguments) {
        Entry e = TOOLS.get(name);
        if (e == null) return "Error: there is no tool named " + name;
        ArrayNode stepsBefore = steps.deepCopy(), warningsBefore = warnings.deepCopy();
        try {
            JsonNode args = arguments == null || arguments.isBlank() ? JSON.object() : JSON.parse(arguments);
            Object r = e.tool().run(this, args);
            String text = r instanceof String s ? s : JSON.toString(r);
            return text.length() <= MAX_RESULT ? text : text.substring(0, MAX_RESULT) + "… (cut off: ask for less)";
        } catch (Exception x) {
            steps.removeAll().addAll(stepsBefore);   // a refused call leaves nothing behind
            warnings.removeAll().addAll(warningsBefore);
            return "Error: " + (x.getMessage() == null ? x.getClass().getSimpleName() : x.getMessage());
        }
    }

    // ------------------------------------------------------------------ lookups

    private Object listRoutes(JsonNode a) throws Exception {
        String search = text(a, "search", "").toLowerCase(Locale.ROOT);
        Map<String, JsonNode> health = new LinkedHashMap<>();
        for (JsonNode h : Changes.call("GET", "backends", null).path("hosts")) health.put(h.path("id").asText(), h);
        ArrayNode routes = JSON.array();
        int total = 0;
        for (SourceSystem s : RouteTable.getInstance().getSourceSystsems()) {
            ObjectNode r = JSON.object();
            r.put("id", s.getId()).put("name", s.getName()).put("url", url(s));
            if ("https".equalsIgnoreCase(s.getScheme())) r.put("automaticCertificate", s.isAutoProcure());
            if (s.getRateLimit() != null && s.getRateLimit() >= 0) r.put("rateLimitPerMinute", s.getRateLimit());
            if (s.getIpAllow() != null && !s.getIpAllow().isBlank()) r.put("allowedIps", s.getIpAllow());
            if (s.getIpDeny() != null && !s.getIpDeny().isBlank()) r.put("deniedIps", s.getIpDeny());
            r.put("firewall", firewall(s.getId()));
            r.put("botCheck", s.getBotCheck() != null && s.getBotCheck().enabled ? s.getBotCheck().type : "off");
            r.put("crawlers", crawlerPolicy(JSON.toJson(s.getCrawlers())));
            r.put("loginProtection", s.getLoginGuard() != null && s.getLoginGuard().enabled);
            TargetSystem t = targetOf(s);
            if (t != null) {
                r.put("balancing", strategy(t)).put("connectTimeoutMs", t.connectTimeoutMillis()).put("readTimeoutSeconds", t.readTimeoutMillis() / 1000)
                        .put("retries", t.connectRetries()).put("circuitBreaker", Boolean.TRUE.equals(t.getCircuitBreaker()));
                if (t.getHostGroupId() == null) r.put("target", t.getScheme() + ":" + t.getHost());
                ArrayNode servers = r.putArray("servers");
                for (HostGroup h : serversOf(t)) {
                    JsonNode live = health.getOrDefault(h.getId(), JSON.object());
                    ObjectNode o = servers.addObject().put("id", h.getId()).put("address", address(h)).put("state", live.path("state").asText())
                            .put("enabled", h.isActive()).put("standby", h.isBackup()).put("weight", h.getWeight());
                    for (String f : List.of("maxConns", "activeConnections", "atCapacity", "requests", "failures", "lastFailure", "activeCheck"))
                        if (live.hasNonNull(f)) o.set(f, live.get(f));
                }
            }
            if (!r.toString().toLowerCase(Locale.ROOT).contains(search)) continue;
            if (++total <= 100) routes.add(r);
        }
        ObjectNode out = JSON.object().put("matching", total);
        out.set("routes", routes);
        return out;
    }

    private Object listFunctions(JsonNode a) throws Exception {
        ObjectNode all = (ObjectNode) Changes.call("GET", "functions", null);
        all.remove(List.of("defaults", "limits"));
        return all;
    }

    /** The function's definition as the admin API gives it; by id, or by name when exactly that one exists. */
    private static ObjectNode function(JsonNode a) throws Exception {
        String q = text(a, "function", "");
        ObjectNode f = Changes.read("function", q);
        if (f == null) {
            JsonNode named = Changes.functionNamed(q);
            if (named != null) f = Changes.read("function", named.path("id").asText());
        }
        if (f == null) throw bad("There is no cloud function \"" + q + "\". Use list_functions.");
        return f;
    }

    private Object getFunction(JsonNode a) throws Exception {
        String id = function(a).path("id").asText();
        ObjectNode f = (ObjectNode) Changes.call("GET", "functions/" + id, null);
        ArrayNode runs = f.putArray("lastRuns");
        for (JsonNode r : Changes.call("GET", "functions/" + id + "/runs", null).path("runs")) if (runs.size() < 5) runs.add(r);
        return f;
    }

    private static String compileError(String code) throws Exception {
        JsonNode r = Changes.call("POST", "functions/check", JSON.object().put("code", code));
        return r.path("ok").asBoolean() ? null : r.path("error").asText("It doesn't compile.");
    }

    private Object checkFunction(JsonNode a) throws Exception {
        String e = compileError(text(a, "code", ""));
        return e == null ? "It compiles and uses only what functions may use. It was not run or saved." : "Error: " + e;
    }

    private static ArrayNode texts(JsonNode a, String field) {
        ArrayNode out = JSON.array();
        for (JsonNode v : a.path(field)) if (!v.asText().isBlank()) out.add(v.asText().trim());
        return out;
    }

    private Object saveFunction(JsonNode a) throws Exception {
        ObjectNode f = JSON.object();
        for (String s : List.of("name", "description")) if (a.hasNonNull(s)) f.put(s, a.get(s).asText().trim());
        if (a.hasNonNull("code")) {
            String code = a.get("code").asText(), e = compileError(code);
            if (e != null) throw bad("The code doesn't compile: " + e);
            f.put("code", code);
        }
        if (a.hasNonNull("enabled")) f.put("enabled", a.get("enabled").asBoolean());
        if (a.has("methods")) {
            ArrayNode m = f.putArray("methods");
            for (JsonNode v : texts(a, "methods")) {
                if (!v.asText().matches("(?i)GET|POST|PUT|PATCH|DELETE|HEAD|OPTIONS")) throw bad(v.asText() + " isn't an HTTP method a function can answer.");
                m.add(v.asText().toUpperCase(Locale.ROOT));
            }
        }
        put(f, "timeoutMs", number(a, "timeout_ms", 10, 60_000));
        put(f, "maxConcurrent", number(a, "max_concurrent", 1, 1000));
        if (a.hasNonNull("config")) {
            ObjectNode c = f.putObject("config");
            for (String line : a.get("config").asText().split("\\R")) {
                if (line.isBlank()) continue;
                int eq = line.indexOf('=');
                if (eq < 1) throw bad("Config is lines of KEY=value; this one isn't: " + cut(line, 60));
                c.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        if (a.hasNonNull("network_enabled")) f.put("networkEnabled", a.get("network_enabled").asBoolean());
        if (a.has("allowed_hosts")) f.set("allowedHosts", texts(a, "allowed_hosts"));
        if (a.has("secrets")) {
            ArrayNode names = texts(a, "secrets");
            Set<String> known = new HashSet<>();
            Changes.call("GET", "functions", null).path("secrets").forEach(s -> known.add(s.asText()));
            for (JsonNode n : names) if (!known.contains(n.asText())) throw bad("There is no secret named " + n.asText() + ". An admin creates secrets on the Cloud functions page; you can't see or set their values.");
            f.set("secrets", names);
        }
        if (f.isEmpty()) throw bad("Nothing to create or change was given.");

        boolean edit = a.hasNonNull("function");
        ObjectNode now = edit ? function(a) : null;
        JsonNode after = edit ? ((ObjectNode) now.deepCopy()).setAll(f) : f;
        if (after.path("networkEnabled").asBoolean() && (f.has("networkEnabled") || f.has("allowedHosts") || f.has("code")))
            warn("With the network on, this function can send what it sees to " + (after.path("allowedHosts").isEmpty() ? "any public server" : "these servers: " + shown(after.get("allowedHosts"))) + ".");
        if (f.has("secrets") && !f.get("secrets").isEmpty()) warn("It can read the secrets " + shown(f.get("secrets")) + ". With the network on, it could send them to a server it may call.");
        if (f.has("code")) warn("Read the code before you apply: it runs inside ScaleGuard, on real requests.");
        if (edit) {
            if (a.hasNonNull("route")) throw bad("Use attach_function to send a route to a function that exists.");
            String id = now.path("id").asText(), name = now.path("name").asText();
            edit("function", id, "Change function " + name, name, f);
            for (JsonNode s : steps) if (id.equals(s.path("id").asText()) && s.path("after").has("code")) ((ObjectNode) s).put("code", s.at("/after/code").asText());
            return PENDING;
        }
        String name = f.path("name").asText("");
        if (name.isEmpty() || !f.has("code")) throw bad("A new function needs a name and code.");
        if (Changes.functionNamed(name) != null) throw bad("There is a function named " + name + " already. Give function to change it, or choose another name.");
        ObjectNode step = step("create", "function", "Create function " + name, name).put("code", f.get("code").asText());
        step.set("record", f);
        for (var it = f.fields(); it.hasNext(); ) {
            var e = it.next();
            if (!List.of("name", "code").contains(e.getKey())) row(step, LABELS.getOrDefault(e.getKey(), e.getKey()), null, show(e.getKey(), e.getValue()));
        }
        if (a.hasNonNull("route")) {
            SourceSystem s = route(a);
            step.put("route", s.getId());
            row(step, "Answers route", null, s.getName() + " (" + url(s) + "), instead of " + show("target", JSON.toJson(String.valueOf(s.getTarget()))));
        } else row(step, "Answers route", null, "None yet: it runs once a route is sent to it");
        return added(step);
    }

    private Object attachFunction(JsonNode a) throws Exception {
        ObjectNode f = function(a);
        SourceSystem s = route(a);
        String id = f.path("id").asText();
        String target = RouteTable.getInstance().getTargetSystems().values().stream().filter(t -> "function".equalsIgnoreCase(t.getScheme()) && id.equals(t.getHost()))
                .map(TargetSystem::getGroupId).findFirst().orElse("fn-" + id);
        if (!f.path("enabled").asBoolean()) warn("The function " + f.path("name").asText() + " is switched off, so the route would answer with an error until it is on.");
        return edit("source", s.getId(), "Answer " + s.getName() + " with function " + f.path("name").asText(), s.getName(), JSON.object().put("target", target));
    }

    private static String shown(JsonNode list) {
        List<String> out = new ArrayList<>();
        list.forEach(v -> out.add(v.asText()));
        return String.join(", ", out);
    }

    private Object traffic(JsonNode a) throws Exception {
        String route = a.hasNonNull("route") ? route(a).getId() : null;
        JsonNode s = Changes.call("GET", "analytics/summary?range=" + choice(a, "range", RANGES, "1h") + (route == null ? "" : "&route=" + enc(route)), null);
        ObjectNode out = JSON.object();
        for (String f : List.of("range", "totals", "routes", "paths", "clients", "backends", "statuses", "outcomes", "wafRules")) out.set(f, s.get(f));
        for (JsonNode c : out.path("clients")) ((ObjectNode) c).put("userAgent", cut(c.path("userAgent").asText(), 80));
        ArrayNode series = out.putArray("series");
        for (JsonNode p : s.path("series")) {
            series.addObject().put("t", java.time.Instant.ofEpochMilli(p.path("t").asLong()).toString()).put("requests", p.path("total").asLong())
                    .put("errors5xx", p.path("c5xx").asLong()).put("p95ms", Math.round(p.path("p95").asDouble()));
        }
        if (s.at("/totals/requests").asLong() == 0) out.put("note", "No requests recorded in this period; request analytics may be switched off.");
        return out;
    }

    private Object requests(JsonNode a) throws Exception {
        StringBuilder q = new StringBuilder("analytics/logs?limit=50&range=" + choice(a, "range", RANGES, "1h"));
        if (a.hasNonNull("route")) q.append("&route=").append(enc(route(a).getId()));
        for (String f : List.of("status", "ip", "outcome")) if (a.hasNonNull(f)) q.append('&').append(f).append('=').append(enc(a.get(f).asText()));
        ArrayNode out = JSON.array();
        for (JsonNode r : Changes.call("GET", q.toString(), null).path("rows")) {
            ObjectNode o = out.addObject().put("time", java.time.Instant.ofEpochMilli(r.path("ts").asLong()).toString());
            for (String f : List.of("client_ip", "country", "method", "host", "path", "route_name", "backend", "status", "duration_ms", "outcome", "waf_rule", "user_agent"))
                if (r.hasNonNull(f)) o.set(f, r.get(f).isTextual() ? JSON.toJson(cut(r.get(f).asText(), 200)) : r.get(f));
        }
        return out;
    }

    private Object protection(JsonNode a) {
        ObjectNode out = JSON.object();
        out.set("globalRateLimit", Changes.read("ratelimit", ""));
        ObjectNode lists = JSON.toJson(AccessLists.get().view()).deepCopy();
        for (String l : List.of(AccessLists.BLOCKED, AccessLists.EXEMPT)) {
            ArrayNode all = (ArrayNode) lists.get(l);
            lists.put(l + "Count", all.size());
            while (all.size() > 200) all.remove(all.size() - 1);
        }
        out.set("ipLists", lists);
        return out;
    }

    private Object certificates(JsonNode a) {
        ArrayNode out = JSON.array();
        for (SourceSystem s : RouteTable.getInstance().getSourceSystsems()) {
            if (!"https".equalsIgnoreCase(s.getScheme()) || s.getHost() == null) continue;
            Map<String, Object> p = CertificateJobs.progress(s.getHost());
            ObjectNode o = out.addObject().put("route", s.getName()).put("host", s.getHost()).put("automatic", s.isAutoProcure())
                    .put("state", String.valueOf(p.get("state"))).put("message", String.valueOf(p.get("message")));
            CertificateStore.CertificateInfo c = CertificateStore.get(s.getHost().toLowerCase(Locale.ROOT));
            if (c != null && c.getKeyCertChain() != null && c.getKeyCertChain().length > 0) o.put("expires", c.getKeyCertChain()[0].getNotAfter().toInstant().toString());
        }
        return out;
    }

    // ------------------------------------------------------------------ proposals

    private Object publishSite(JsonNode a) {
        String host = text(a, "host", "").toLowerCase(Locale.ROOT);
        if (!host.matches("(?=.{1,253}$)[a-z0-9]([a-z0-9.-]*[a-z0-9])?")) throw bad("host must be a plain host name such as shop.example.com, without http:// or a path.");
        String path = text(a, "path", "/");
        if (!path.matches("/[A-Za-z0-9._~/-]{0,200}")) throw bad("path must start with / and hold only letters, digits and . _ ~ - /");
        boolean https = a.path("https").asBoolean(true);
        List<String> servers = servers(a);
        Integer own = number(a, "port", 1, 65_535);
        String port = own != null ? String.valueOf(own) : https ? "443" : "80";
        String url = (https ? "https://" : "http://") + host + (port.equals(https ? "443" : "80") ? "" : ":" + port) + path;
        for (SourceSystem s : RouteTable.getInstance().getSourceSystsems()) {
            if (host.equalsIgnoreCase(s.getHost()) && port.equals(s.getPort()) && path.equals(s.getBasePath() == null ? "/" : s.getBasePath()))
                throw bad(url(s) + " is already served by route \"" + s.getName() + "\". Change that route instead.");
        }
        String base = (host + (path.equals("/") ? "" : path) + (https ? "" : "-http")).replaceAll("[^a-z0-9A-Z]+", "-"), name = base;
        for (int i = 2; nameTaken(name); i++) name = base + "-" + i;

        ObjectNode body = JSON.object().put("sourceURL", url).put("name", name);
        servers.forEach(body.putArray("targets")::add);
        ObjectNode step = step("create", "site", "Put " + url.replaceAll("/$", "") + " online", name);
        step.set("body", body);
        ObjectNode extras = step.putObject("extras");
        row(step, "Servers", null, String.join("\n", servers));
        String lb = choice(a, "balancing", STRATEGIES, null);
        if (lb != null) extras.putObject("target").put("lbStrategy", lb);
        row(step, "Balancing", null, pretty(lb == null ? "ROUND_ROBIN" : lb));
        row(step, "HTTPS certificate", null, https ? "Requested automatically (Let's Encrypt)" : "None, plain http");
        Integer limit = number(a, "rate_limit_per_minute", 0, 10_000_000);
        if (limit != null) {
            extras.putObject("source").put("rateLimit", limit);
            row(step, "Rate limit", null, limitText(limit));
        }
        String fw = choice(a, "firewall", List.of("off", "detect", "block"), null);
        if (fw != null && !"off".equals(fw)) {
            extras.set("waf", wafFields(fw));
            row(step, "Firewall", null, firewallText(fw));
        }
        if (https) warn("The DNS name " + host + " has to point to this server, otherwise no certificate is issued.");
        return added(step);
    }

    private Object addServers(JsonNode a) {
        SourceSystem s = route(a);
        TargetSystem t = balanced(s);
        Integer weight = number(a, "weight", 1, 1000);
        boolean standby = a.path("standby").asBoolean(false);
        List<HostGroup> have = serversOf(t);
        for (String address : servers(a)) {
            URI u = URI.create(address);
            int port = port(u);
            if (proposed("host", address) || have.stream().anyMatch(h -> u.getHost().equalsIgnoreCase(h.getHost()) && String.valueOf(port).equals(h.getPort())))
                throw bad(address + " already belongs to this route.");
            if (u.getPath() != null && u.getPath().length() > 1) throw bad("A server address can't have a path here: the route's own path applies to all its servers.");
            ObjectNode r = JSON.object().put("groupId", t.getHostGroupId()).put("host", u.getHost()).put("port", String.valueOf(port)).put("scheme", u.getScheme())
                    .put("priority", 10).put("active", true).put("type", standby ? "Standby" : "active").put("weight", weight == null ? 1 : weight);
            if (!have.isEmpty() && have.get(0).getHealth() != null && have.get(0).getHealth().startsWith("/")) r.put("health", have.get(0).getHealth());
            ObjectNode step = step("create", "host", "Add server " + address + " to " + s.getName(), address);
            step.set("record", r);
            row(step, "Role", null, standby ? "Standby" : "Active");
            if (weight != null) row(step, "Weight", null, String.valueOf(weight));
            steps.add(step);
        }
        return PENDING;
    }

    private Object updateServer(JsonNode a) {
        HostGroup h = server(a);
        ObjectNode after = JSON.object();
        if (a.hasNonNull("enabled")) after.put("active", a.get("enabled").asBoolean());
        Integer weight = number(a, "weight", 1, 1000), max = number(a, "max_connections", 0, 1_000_000);
        if (weight != null) after.put("weight", weight);
        if (max != null) after.put("maxConns", max);
        if (a.hasNonNull("standby")) after.put("type", a.get("standby").asBoolean() ? "Standby" : "active");
        String what = after.size() == 1 && after.has("active") ? (after.get("active").asBoolean() ? "Put " + address(h) + " back into service" : "Drain " + address(h)) : "Change server " + address(h);
        Object r = edit("host", h.getId(), what, address(h), after);
        if (after.has("active") && !after.get("active").asBoolean()) warnIfNoneLeft(h);
        return r;
    }

    private Object removeServer(JsonNode a) {
        HostGroup h = server(a);
        for (JsonNode s : steps) if (h.getId().equals(s.path("id").asText())) throw bad("This server is already part of the proposed change.");
        ObjectNode step = step("delete", "host", "Remove server " + address(h) + " from " + routesOf(h), address(h));
        step.put("id", h.getId()).set("record", Changes.hostRecord(JSON.toJson(h)));
        steps.add(step);
        warnIfNoneLeft(h);
        return PENDING;
    }

    private Object updateBalancing(JsonNode a) {
        SourceSystem s = route(a);
        ObjectNode after = JSON.object();
        String lb = choice(a, "strategy", STRATEGIES, null);
        if (lb != null) after.put("lbStrategy", lb);
        put(after, "connectTimeoutMs", number(a, "connect_timeout_ms", 100, 60_000));
        put(after, "readTimeoutSeconds", number(a, "read_timeout_seconds", 1, 3600));
        put(after, "retries", number(a, "retries", 0, 10));
        if (a.hasNonNull("circuit_breaker")) after.put("circuitBreaker", a.get("circuit_breaker").asBoolean());
        TargetSystem t = balanced(s);
        long shared = RouteTable.getInstance().getSourceSystsems().stream().filter(o -> t.getGroupId() != null && t.getGroupId().equals(o.getTarget())).count();
        if (shared > 1) warn("These settings are shared by " + shared + " routes that use the same target.");
        return edit("target", t.getId(), "Change balancing of " + s.getName(), s.getName(), after);
    }

    private Object updateProtection(JsonNode a) {
        SourceSystem s = route(a);
        ObjectNode after = JSON.object();
        put(after, "rateLimit", number(a, "rate_limit_per_minute", -1, 10_000_000));
        if (a.hasNonNull("allowed_ips")) {
            String list = ips(a, "allowed_ips");
            after.put("ipAllow", list);
            if (!list.isEmpty() && !covers(list, caller.ip())) warn("Your own address (" + caller.ip() + ") isn't on the allowed list for " + s.getName() + ".");
        }
        if (a.hasNonNull("denied_ips")) {
            String list = ips(a, "denied_ips");
            after.put("ipDeny", list);
            if (covers(list, caller.ip())) warn("This refuses your own address (" + caller.ip() + ") on " + s.getName() + ".");
        }
        String bot = choice(a, "bot_check", List.of("off", "puzzle", "captcha"), null);
        if (bot != null) {
            JsonNode now = Changes.read("source", s.getId()).path("botCheck");
            ObjectNode c = now.isObject() ? now.deepCopy() : JSON.object();      // keeps the paths that are set
            c.put("enabled", !"off".equals(bot));
            if (!"off".equals(bot)) {
                c.put("type", bot);
                warn("Everything that isn't a browser gets 403 on " + s.getName() + ": API clients, mobile apps, webhooks and search engines. List their paths under \"Never these paths\" in the route's Bot check section.");
                if ("captcha".equals(bot) && !com.scaleguard.server.security.BotCheck.captchaReady()) warn("No CAPTCHA keys are saved yet, so visitors get the invisible puzzle until you add them in the route's Bot check section.");
            }
            after.set("botCheck", c);
        }
        JsonNode crawlers = Changes.read("source", s.getId()).path("crawlers");
        ObjectNode policy = JSON.object();      // every kind, so that undo finds what was saved
        CRAWLERS.forEach((field, kind) -> policy.put(field, choice(a, kind.argument(), CRAWLER_RULES, crawlerRule(crawlers, field))));
        if (CRAWLERS.keySet().stream().anyMatch(f -> !policy.path(f).asText().equals(crawlerRule(crawlers, f)))) {
            after.set("crawlers", policy);
            if (List.of("aiSearch", "aiAssistants").stream().anyMatch(f -> crawlerRule(policy, f).equals("block") && crawlerRule(crawlers, f).equals("allow")))
                warn("AI answers stop citing " + s.getName() + " when AI search or AI assistants are blocked.");
        }
        String fw = choice(a, "firewall", List.of("off", "detect", "block"), null);
        if (after.isEmpty() && fw == null) throw bad("Nothing to change was given.");
        String title = "Change protection of " + s.getName();
        if (!after.isEmpty()) edit("source", s.getId(), title, s.getName(), after);
        if (fw != null) edit("waf", s.getId(), title, s.getName(), wafFields(fw));
        return PENDING;
    }

    private record CrawlerKind(String argument, String label) {}

    /** The fields of {@code Crawlers.Policy}, in the order they are shown. */
    private static final Map<String, CrawlerKind> CRAWLERS = new LinkedHashMap<>();
    static {
        CRAWLERS.put("aiTraining", new CrawlerKind("ai_training", "AI training"));
        CRAWLERS.put("aiSearch", new CrawlerKind("ai_search", "AI search"));
        CRAWLERS.put("aiAssistants", new CrawlerKind("ai_assistants", "AI assistants"));
        CRAWLERS.put("seoTools", new CrawlerKind("seo_tools", "SEO tools"));
    }

    private static String crawlerRule(JsonNode policy, String field) {
        return policy != null && "block".equals(policy.path(field).asText()) ? "block" : "allow";
    }

    private static String crawlerPolicy(JsonNode policy) {
        String blocked = CRAWLERS.entrySet().stream().filter(e -> crawlerRule(policy, e.getKey()).equals("block"))
                .map(e -> e.getValue().label()).collect(Collectors.joining(", "));
        return blocked.isEmpty() ? "All allowed" : "Blocked: " + blocked;
    }

    private Object enableHttps(JsonNode a) {
        SourceSystem s = route(a);
        if (!"https".equalsIgnoreCase(s.getScheme())) throw bad("This route is on http. Use publish_site with https=true and the same servers to add an https route.");
        if (CertificateStore.get(s.getHost().toLowerCase(Locale.ROOT)) != null) throw bad(s.getHost() + " already has a certificate.");
        ObjectNode step = step("edit", "source", "Request a certificate for " + s.getHost(), s.getName()).put("id", s.getId());
        step.putObject("before").put("autoProcure", s.isAutoProcure());
        step.putObject("after").put("autoProcure", true);
        row(step, "Automatic certificate", s.isAutoProcure() ? "On" : "Off", s.isAutoProcure() ? "On, requested again" : "On");
        warn("The DNS name " + s.getHost() + " has to point to this server, otherwise no certificate is issued.");
        return added(step);
    }

    private Object updateGlobalLimit(JsonNode a) {
        ObjectNode after = JSON.object();
        if (a.hasNonNull("enabled")) after.put("enabled", a.get("enabled").asBoolean());
        put(after, "perMinute", number(a, "per_minute", 1, 10_000_000));
        put(after, "burstSeconds", number(a, "burst_seconds", 1, 3600));
        return edit("ratelimit", "", "Change the global rate limit", "The global rate limit", after);
    }

    private Object blockIps(JsonNode a) {
        Integer hours = number(a, "hours", 1, 87_600);
        int already = steps.size();
        for (String ip : list(a, "ips")) {
            String v = AccessLists.normalise(ip);
            if (v == null) throw bad(ip + " isn't an IP address or CIDR range.");
            if (covers(v, caller.ip())) throw bad(v + " includes the address the admin is connected from (" + caller.ip() + "), so blocking it would lock them out.");
            String proxies = RateLimitManager.getInstance().getSettings().trustedProxies();
            if (covers(proxies, v.split("/")[0])) throw bad(v + " is one of the trusted proxies in front of ScaleGuard; blocking it would refuse everyone who comes through it.");
            if (Changes.blocked(v) != null || proposed("block", v)) continue;
            ObjectNode step = step("create", "block", "Block " + v, v);
            step.putObject("record").put("value", v).put("note", cut(text(a, "note", "Blocked with the assistant"), 200)).put("ttlSeconds", hours == null ? 0L : hours * 3600L);
            row(step, "For", null, hours == null ? "Until unblocked" : hours + (hours == 1 ? " hour" : " hours"));
            steps.add(step);
        }
        if (steps.size() == already) throw bad("Those addresses are blocked already.");
        return PENDING;
    }

    private Object unblockIps(JsonNode a) {
        for (String ip : list(a, "ips")) {
            if (proposed("block", ip)) continue;
            JsonNode e = Changes.blocked(ip);
            if (e == null) throw bad(ip + " isn't on the block list.");
            ObjectNode step = step("delete", "block", "Unblock " + ip, ip);
            step.putObject("record").put("value", ip).put("note", e.path("note").asText("")).put("expiresAt", e.path("expiresAt").asLong(0));
            steps.add(step);
        }
        return PENDING;
    }

    // ------------------------------------------------------------------ building steps

    private static final String PENDING = "Added to the change the admin is being shown. Nothing is changed until they press Apply.";
    private static final Map<String, String> LABELS = Map.ofEntries(Map.entry("active", "Takes traffic"), Map.entry("weight", "Weight"),
            Map.entry("maxConns", "Most requests at a time"), Map.entry("type", "Role"), Map.entry("lbStrategy", "Balancing"),
            Map.entry("connectTimeoutMs", "Connect timeout (ms)"), Map.entry("readTimeoutSeconds", "Response timeout (s)"), Map.entry("retries", "Retries"),
            Map.entry("circuitBreaker", "Circuit breaker"), Map.entry("rateLimit", "Rate limit"), Map.entry("ipAllow", "Allowed IPs"),
            Map.entry("ipDeny", "Refused IPs"), Map.entry("enabled", "On"), Map.entry("mode", "Mode"), Map.entry("perMinute", "Requests per minute"),
            Map.entry("burstSeconds", "Burst (s)"), Map.entry("botCheck", "Bot check"), Map.entry("crawlers", "AI crawlers"),
            Map.entry("target", "Answered by"), Map.entry("name", "Name"), Map.entry("description", "Description"), Map.entry("code", "Code"), Map.entry("methods", "Methods"),
            Map.entry("timeoutMs", "Time limit (ms)"), Map.entry("maxConcurrent", "Runs at a time"), Map.entry("config", "Config"), Map.entry("networkEnabled", "Outbound network"),
            Map.entry("allowedHosts", "Servers it may call"), Map.entry("secrets", "Secrets it can read"));

    private static ObjectNode step(String op, String kind, String title, String name) {
        ObjectNode s = JSON.object().put("op", op).put("kind", kind).put("title", title).put("name", name);
        s.putArray("rows");
        return s;
    }

    private static void row(ObjectNode step, String label, String from, String to) {
        ((ArrayNode) step.get("rows")).addObject().put("label", label).put("from", from).put("to", to);
    }

    private boolean proposed(String kind, String name) {
        for (JsonNode s : steps) if (kind.equals(s.path("kind").asText()) && name.equals(s.path("name").asText())) return true;
        return false;
    }

    private Object added(ObjectNode step) {
        for (JsonNode s : steps) if (s.path("title").equals(step.path("title"))) throw bad("This is already part of the proposed change.");
        steps.add(step);
        return PENDING;
    }

    /** One edit step per record: a second change to the same record in a turn joins the first. */
    private Object edit(String kind, String id, String title, String name, ObjectNode after) {
        ObjectNode now = Changes.read(kind, id), step = null;
        for (JsonNode s : steps) {
            if (!id.isEmpty() && id.equals(s.path("id").asText()) && "delete".equals(s.path("op").asText())) throw bad("This server is already being removed in the proposed change.");
            if ("edit".equals(s.path("op").asText()) && kind.equals(s.path("kind").asText()) && id.equals(s.path("id").asText())) step = (ObjectNode) s;
        }
        if (step != null) {
            after = ((ObjectNode) step.get("after").deepCopy()).setAll(after);
            if (!title.equals(step.path("title").asText())) title = "Change " + name;
        }
        ObjectNode before = JSON.object();
        for (var it = after.fields(); it.hasNext(); ) {
            var f = it.next();
            if (Changes.fieldsAre(now, JSON.object().set(f.getKey(), f.getValue()))) it.remove();
            else before.set(f.getKey(), now.get(f.getKey()));
        }
        if (after.isEmpty()) {
            if (step == null) throw bad("That's how it is set already.");
        }
        ObjectNode made = step("edit", kind, title, name).put("id", id);
        made.set("before", before);
        made.set("after", after);
        after.fields().forEachRemaining(f -> row(made, LABELS.getOrDefault(f.getKey(), f.getKey()), show(f.getKey(), before.get(f.getKey())), show(f.getKey(), f.getValue())));
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i) == step) {
                if (after.isEmpty()) steps.remove(i); else steps.set(i, made);
                return PENDING;
            }
        }
        steps.add(made);
        return PENDING;
    }

    private static String show(String field, JsonNode v) {
        boolean none = v == null || v.isNull() || v.isValueNode() && v.asText().isEmpty() || v.isNumber() && v.asLong() < 0;      // lists and groups say for themselves when they are empty
        return switch (field) {
            case "lbStrategy" -> pretty(none ? "ROUND_ROBIN" : v.asText());
            case "rateLimit" -> none ? "Global limit" : limitText(v.asInt());
            case "ipAllow" -> none ? "Everyone" : v.asText();
            case "ipDeny" -> none ? "None" : v.asText();
            case "maxConns" -> none || v.asInt() == 0 ? "No limit" : v.asText();
            case "type" -> none ? "Active" : pretty(v.asText());
            case "mode" -> firewallText(v.asText());
            case "code" -> none ? "None" : v.asText().split("\\R").length == 1 ? "1 line, shown below" : v.asText().split("\\R").length + " lines, shown below";
            case "methods" -> none || v.isEmpty() ? "Any" : shown(v);
            case "allowedHosts" -> none || v.isEmpty() ? "Any public server" : shown(v);
            case "secrets" -> none || v.isEmpty() ? "None" : shown(v);
            case "config" -> {
                List<String> pairs = new ArrayList<>();
                if (v != null) v.fields().forEachRemaining(e -> pairs.add(e.getKey() + "=" + e.getValue().asText()));
                yield pairs.isEmpty() ? "None" : String.join(", ", pairs);
            }
            case "target" -> {
                TargetSystem t = none ? null : RouteTable.getInstance().getTargetSystems().get(v.asText());
                if (t == null) yield none ? "Nothing" : v.asText().startsWith("fn-") ? "This function" : v.asText();
                if (!"function".equalsIgnoreCase(t.getScheme())) yield "Servers of " + t.getName();
                ObjectNode fn = Changes.read("function", String.valueOf(t.getHost()));
                yield "Function " + (fn == null ? t.getHost() : fn.path("name").asText());
            }
            case "botCheck" -> v == null || !v.path("enabled").asBoolean() ? "Off" : "captcha".equals(v.path("type").asText()) ? "CAPTCHA" : "Invisible puzzle";
            case "crawlers" -> crawlerPolicy(v);
            default -> v != null && v.isBoolean() ? v.asBoolean() ? "Yes" : "No" : none ? "circuitBreaker".equals(field) ? "No" : "Default" : v.asText();
        };
    }

    private void warn(String text) {
        for (JsonNode w : warnings) if (text.equals(w.asText())) return;
        warnings.add(text);
    }

    private void warnIfNoneLeft(HostGroup h) {
        boolean left = RouteTable.getInstance().getHostGroups().stream().filter(o -> h.getGroupId() != null && h.getGroupId().equals(o.getGroupId()) && o.isActive())
                .anyMatch(o -> {
                    for (JsonNode s : steps)
                        if (o.getId().equals(s.path("id").asText()) && ("delete".equals(s.path("op").asText()) || s.path("after").has("active") && !s.at("/after/active").asBoolean())) return false;
                    return true;
                });
        if (!left) warn("This leaves " + routesOf(h) + " with no server in use: its visitors will get errors.");
    }

    // ------------------------------------------------------------------ helpers

    private static IllegalArgumentException bad(String message) {
        return new IllegalArgumentException(message);
    }

    private static void put(ObjectNode o, String field, Integer v) {
        if (v != null) o.put(field, v);
    }

    private static ObjectNode wafFields(String choice) {
        return "off".equals(choice) ? JSON.object().put("enabled", false) : JSON.object().put("enabled", true).put("mode", choice);
    }

    private static String firewall(String routeId) {
        WafPolicy p = WafEngine.getInstance().policy(routeId);
        return p.enabled ? p.mode : "off";
    }

    private static String firewallText(String mode) {
        return switch (mode) {
            case "detect" -> "Only log attacks";
            case "anomaly" -> "Block by score";
            default -> "Block attacks";
        };
    }

    private static String limitText(int perMinute) {
        return perMinute == 0 ? "Unlimited" : perMinute + " requests/min per IP";
    }

    private static String pretty(String constant) {
        String s = constant.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static String strategy(TargetSystem t) {
        return t.getLbStrategy() == null || t.getLbStrategy().isBlank() ? "ROUND_ROBIN" : t.getLbStrategy();
    }

    private static String url(SourceSystem s) {
        String port = s.getPort(), scheme = s.getScheme() == null ? "http" : s.getScheme();
        boolean usual = port == null || port.equals("https".equals(scheme) ? "443" : "80");
        return scheme + "://" + s.getHost() + (usual ? "" : ":" + port) + (s.getBasePath() == null ? "/" : s.getBasePath());
    }

    private static String address(HostGroup h) {
        return h.getScheme() + "://" + h.getHost() + ":" + h.getPort();
    }

    static TargetSystem targetOf(SourceSystem s) {
        return s.getTarget() == null ? null : RouteTable.getInstance().getTargetSystems().get(s.getTarget());
    }

    static List<HostGroup> serversOf(TargetSystem t) {
        return RouteTable.getInstance().getHostGroups().stream().filter(h -> h.getGroupId() != null && h.getGroupId().equals(t.getHostGroupId())).toList();
    }

    private static String routesOf(HostGroup h) {
        List<String> names = RouteTable.getInstance().getSourceSystsems().stream().filter(s -> {
            TargetSystem t = targetOf(s);
            return t != null && h.getGroupId() != null && h.getGroupId().equals(t.getHostGroupId());
        }).map(SourceSystem::getName).toList();
        return names.isEmpty() ? "its group" : String.join(", ", names);
    }

    private static TargetSystem balanced(SourceSystem s) {
        TargetSystem t = targetOf(s);
        if (t == null || t.getHostGroupId() == null || t.getHostGroupId().isBlank())
            throw bad("Route \"" + s.getName() + "\" doesn't use a group of servers (it points to a single address, a function or a hosted site). Change it on the Traffic page.");
        return t;
    }

    private static SourceSystem route(JsonNode a) {
        String q = text(a, "route", "");
        List<SourceSystem> all = RouteTable.getInstance().getSourceSystsems();
        for (SourceSystem s : all) if (q.equals(s.getId())) return s;
        List<SourceSystem> hits = all.stream().filter(s -> q.equalsIgnoreCase(s.getName()) || q.equalsIgnoreCase(s.getHost())).toList();
        if (hits.size() == 1) return hits.get(0);
        throw bad(hits.isEmpty() ? "There is no route \"" + q + "\". Use list_routes." : "Several routes match \"" + q + "\". Use the id from list_routes.");
    }

    private static HostGroup server(JsonNode a) {
        String id = text(a, "server_id", "");
        return RouteTable.getInstance().getHostGroups().stream().filter(h -> id.equals(h.getId())).findFirst()
                .orElseThrow(() -> bad("There is no server with id " + id + ". Use list_routes."));
    }

    private static boolean nameTaken(String name) {
        return RouteTable.getInstance().getSourceSystsems().stream().anyMatch(s -> name.equalsIgnoreCase(s.getName()));
    }

    private static List<String> servers(JsonNode a) {
        List<String> out = new ArrayList<>();
        for (String raw : list(a, "servers")) {
            String s = raw.contains("://") ? raw : "http://" + raw;
            if (!s.matches("https?://[A-Za-z0-9]([A-Za-z0-9._-]*[A-Za-z0-9])?(:\\d{1,5})?(/[A-Za-z0-9._~/-]*)?")) throw bad(raw + " isn't a server address such as http://10.0.0.5:3000.");
            URI u = URI.create(s);
            if (u.getHost() == null || port(u) < 1 || port(u) > 65_535) throw bad(raw + " isn't a server address such as http://10.0.0.5:3000.");
            String full = u.getScheme() + "://" + u.getHost() + ":" + port(u) + (u.getPath() == null || u.getPath().equals("/") ? "" : u.getPath());
            if (out.contains(full)) throw bad(raw + " is listed twice.");
            out.add(full);
        }
        return out;
    }

    private static int port(URI u) {
        return u.getPort() >= 0 ? u.getPort() : "https".equals(u.getScheme()) ? 443 : 80;
    }

    private static List<String> list(JsonNode a, String field) {
        List<String> out = new ArrayList<>();
        for (JsonNode v : a.path(field)) if (!v.asText().isBlank()) out.add(v.asText().trim());
        if (out.isEmpty()) throw bad(field + " is empty.");
        if (out.size() > 100) throw bad("At most 100 " + field + " at a time.");
        return out;
    }

    private static String ips(JsonNode a, String field) {
        List<String> out = new ArrayList<>();
        for (JsonNode v : a.path(field)) {
            String n = AccessLists.normalise(v.asText());
            if (n == null) throw bad(v.asText() + " isn't an IP address or CIDR range.");
            out.add(n);
        }
        return String.join(",", out);
    }

    private static boolean covers(String cidrs, String ip) {
        return cidrs != null && ip != null && !cidrs.isBlank() && CidrSet.parse(cidrs).contains(ip);
    }

    private static String text(JsonNode a, String field, String otherwise) {
        String v = a.path(field).asText("").trim();
        return v.isEmpty() || a.path(field).isNull() ? otherwise : v;
    }

    private static Integer number(JsonNode a, String field, int min, int max) {
        if (!a.hasNonNull(field)) return null;
        JsonNode v = a.get(field);
        if (!v.canConvertToInt() || v.asInt() < min || v.asInt() > max) throw bad(field + " must be a whole number from " + min + " to " + max + ".");
        return v.asInt();
    }

    private static String choice(JsonNode a, String field, List<String> allowed, String otherwise) {
        String v = text(a, field, null);
        if (v == null) return otherwise;
        if (!allowed.contains(v)) throw bad(field + " must be one of " + String.join(", ", allowed) + ".");
        return v;
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
