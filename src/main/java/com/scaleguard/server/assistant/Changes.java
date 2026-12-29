package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.cluster.MasterRouter;
import com.scaleguard.server.http.reverse.RequestRoute.Caller;
import com.scaleguard.server.http.reverse.RequestRoutingContexts;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.ConfigManager;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.LocalSystemLoader;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.server.security.waf.WafEngine;
import com.scaleguard.utils.JSON;

import java.util.List;
import java.util.UUID;

/**
 * Runs the steps of an approved change through the same admin operations the UI uses, and undoes them.
 * <pre>
 * {"op":"edit",  "kind":"source|target|host|waf|ratelimit", "id", "before":{field:value}, "after":{field:value}}
 * {"op":"create"|"delete", "kind":"host",  "id", "record":{…}}
 * {"op":"create"|"delete", "kind":"site",  "body":{quick mapping}, "extras":{"source","target","waf"}, "created":{"source","target","hosts"}}
 * {"op":"create"|"delete", "kind":"block", "record":{"value","note","ttlSeconds"|"expiresAt"}}
 * </pre>
 * Every step can be turned round, so undo and roll-back are the same steps inverted, in reverse order. Each step first
 * checks that the configuration still is what the admin was shown.
 */
final class Changes {

    static final List<String> HOST_FIELDS = List.of("groupId", "host", "port", "scheme", "health", "priority", "active", "type", "cluster",
            "maxConns", "maxFails", "failTimeoutSeconds", "healthIntervalSeconds", "healthStatuses", "weight");
    private static final Object LOCK = new Object();

    static final class Stale extends RuntimeException {
        Stale(String what) {
            super(what + " was changed in the meantime, so nothing was applied. Ask again to get an up-to-date proposal.");
        }
    }

    private Changes() {}

    /** Applies all steps or none. Returns the log id. */
    static String apply(ArrayNode steps, Caller who, String request) throws Exception {
        String id = UUID.randomUUID().toString();
        synchronized (LOCK) {
            for (JsonNode s : steps) check(s);
            AssistantLog.begin(id, who, request, steps);
            try {
                runAll(steps);
            } catch (Exception e) {
                AssistantLog.finish(id, "failed", String.valueOf(e.getMessage()), steps);
                throw e;
            }
            AssistantLog.finish(id, "applied", null, steps);
        }
        return id;
    }

    static void undo(String logId, Caller who) throws Exception {
        synchronized (LOCK) {
            ObjectNode row = AssistantLog.get(logId);
            if (row == null) throw new IllegalArgumentException("No such change.");
            if (!"applied".equals(row.path("status").asText())) throw new IllegalArgumentException("Only an applied change can be undone.");
            ArrayNode back = inverted((ArrayNode) row.get("steps"));
            try {
                for (JsonNode s : back) check(s);
            } catch (Stale e) {
                throw new IllegalArgumentException("The configuration has changed since, so this can't be undone automatically. Change it by hand, or ask the assistant.");
            }
            runAll(back);
            AssistantLog.undone(logId, who);
        }
    }

    private static void runAll(ArrayNode steps) throws Exception {
        ArrayNode done = JSON.array();
        try {
            for (JsonNode s : steps) {
                run((ObjectNode) s);
                done.add(s);
            }
        } catch (Exception e) {
            String left = "";
            for (JsonNode s : inverted(done)) {
                try {
                    run((ObjectNode) s);
                } catch (Exception again) {
                    left += " Couldn't take back \"" + s.path("title").asText() + "\": " + again.getMessage();
                }
            }
            throw new IllegalStateException(e.getMessage() + (left.isEmpty() ? " Nothing was changed." : left), e);
        }
    }

    static ArrayNode inverted(ArrayNode steps) {
        ArrayNode out = JSON.array();
        for (int i = steps.size() - 1; i >= 0; i--) {
            ObjectNode s = steps.get(i).deepCopy();
            if ("edit".equals(s.path("op").asText())) {
                JsonNode before = s.get("before");
                s.set("before", s.get("after"));
                s.set("after", before);
            } else {
                s.put("op", "create".equals(s.path("op").asText()) ? "delete" : "create");
            }
            out.add(s);
        }
        return out;
    }

    // ------------------------------------------------------------------ one step

    static void check(JsonNode s) {
        String kind = s.path("kind").asText(), op = s.path("op").asText(), name = s.path("name").asText("This setting");
        boolean create = "create".equals(op);
        boolean same = switch (kind) {
            case "site" -> create ? RouteTable.getInstance().getSourceSystsems().stream().noneMatch(r -> s.at("/body/name").asText().equalsIgnoreCase(r.getName()))
                    : equal(s.get("created"), site(s.get("created")));
            case "block" -> create == (blocked(s.at("/record/value").asText()) == null);
            case "function" -> {
                if (create) yield functionNamed(s.at("/record/name").asText()) == null && (!s.hasNonNull("route") || read("source", s.get("route").asText()) != null);
                ObjectNode now = read(kind, s.path("id").asText());
                if ("edit".equals(op)) yield now != null && fieldsAre(now, s.get("before"));
                yield now != null && now.path("code").asText().equals(s.at("/record/code").asText());      // taking a new function back: only as it was made
            }
            case "host" -> {
                if (create) yield RouteTable.getInstance().getTargetSystems().values().stream().anyMatch(t -> s.at("/record/groupId").asText().equals(t.getHostGroupId()));
                ObjectNode now = read(kind, s.path("id").asText());
                yield now != null && ("edit".equals(op) ? fieldsAre(now, s.get("before")) : equal(hostRecord(now), s.get("record")));
            }
            default -> {
                ObjectNode now = read(kind, s.path("id").asText());
                yield now != null && fieldsAre(now, s.get("before"));
            }
        };
        if (!same) throw new Stale(name);
    }

    private static void run(ObjectNode s) throws Exception {
        String kind = s.path("kind").asText();
        boolean create = "create".equals(s.path("op").asText());
        if ("edit".equals(s.path("op").asText())) {
            edit(kind, s.path("id").asText(), s.get("after"));
        } else if ("host".equals(kind)) {
            if (create) {
                String id = call("POST", "config/hostgroups", s.get("record")).path("id").asText();
                s.put("id", id).set("record", hostRecord(read("host", id)));   // with the defaults it was given, for undo's check
            } else call("DELETE", "config/hostgroups/" + s.path("id").asText(), null);
        } else if ("block".equals(kind)) {
            block(s.get("record"), create);
        } else if ("function".equals(kind)) {
            String route = s.path("route").asText("");
            if (create) {
                String id = call("POST", "functions", s.get("record")).path("id").asText();
                s.put("id", id);
                if (route.isEmpty()) return;
                try {
                    s.put("oldTarget", read("source", route).path("target").asText(""));
                    edit("source", route, JSON.object().put("target", "fn-" + id));
                } catch (Exception e) {
                    call("DELETE", "functions/" + id, null);
                    throw e;
                }
            } else {
                String id = s.path("id").asText();
                ObjectNode source = route.isEmpty() ? null : read("source", route);
                if (source != null && ("fn-" + id).equals(source.path("target").asText())) edit("source", route, JSON.object().put("target", s.path("oldTarget").asText()));
                call("DELETE", "functions/" + id, null);      // refused while another route still uses it
            }
        } else if (create) {
            JsonNode made = call("POST", "config/quickmapping", s.get("body"));
            ObjectNode created = JSON.object();
            created.set("source", made.get("sourceSystem"));
            created.set("target", made.get("targetSystem"));
            created.set("hosts", made.get("hostGroups"));
            try {
                JsonNode x = s.path("extras");
                if (x.has("target")) edit("target", created.at("/target/id").asText(), x.get("target"));
                if (x.has("source")) edit("source", created.at("/source/id").asText(), x.get("source"));
                if (x.has("waf")) edit("waf", created.at("/source/id").asText(), x.get("waf"));
            } catch (Exception e) {
                deleteSite(created);
                throw e;
            }
            s.set("created", site(created));
        } else {
            deleteSite(s.get("created"));
        }
    }

    /** Saves the whole record with the new values: a partial one would reset the switches it leaves out. */
    private static void edit(String kind, String id, JsonNode after) throws Exception {
        ObjectNode full = read(kind, id);
        if (full == null) throw new IllegalStateException("It no longer exists.");
        after.fields().forEachRemaining(f -> full.set(f.getKey(), f.getValue().isNull() ? unset(kind, f.getKey()) : f.getValue()));
        switch (kind) {
            case "function" -> call("POST", "functions/" + id, full);
            case "source" -> {
                String target = after.path("target").asText("");      // a function's target is made the first time a route is sent to it
                if (target.startsWith("fn-") && !RouteTable.getInstance().getTargetSystems().containsKey(target)) call("POST", "functions/" + target.substring(3) + "/target", JSON.object());
                call("POST", "config/sourcesystems", full);
                if (after.path("autoProcure").asBoolean()) call("POST", "certificates/" + full.path("host").asText() + "/issue", JSON.object());
            }
            case "target" -> call("POST", "config/targetsystems", full);
            case "host" -> call("POST", "config/hostgroups", full);
            case "waf" -> call("POST", "waf/policy/" + id, full);
            case "ratelimit" -> call("POST", "ratelimit", full);
            default -> throw new IllegalStateException(kind);
        }
    }

    /** ConfigManager ignores nulls, so "back to the default" is written as the value that means it. */
    private static JsonNode unset(String kind, String field) {
        return switch (field) {
            case "rateLimit", "connectTimeoutMs", "readTimeoutSeconds", "retries", "maxConns" -> JSON.toJson(-1);
            case "circuitBreaker" -> JSON.toJson(false);
            case "botCheck" -> JSON.object().put("enabled", false);
            case "crawlers" -> JSON.object();
            default -> JSON.toJson("");
        };
    }

    private static void block(JsonNode r, boolean add) throws Exception {
        ObjectNode b = JSON.object().put("list", AccessLists.BLOCKED);
        if (!add) {
            call("POST", "ratelimit/access/remove", b.put("value", r.path("value").asText()));
            return;
        }
        long until = r.path("expiresAt").asLong(0), ttl = r.path("ttlSeconds").asLong(0);
        if (until > 0) {
            ttl = (until - System.currentTimeMillis()) / 1000;
            if (ttl <= 0) return;   // it would have expired by now
        }
        call("POST", "ratelimit/access", b.put("values", r.path("value").asText()).put("note", r.path("note").asText("")).put("ttlSeconds", ttl));
    }

    private static void deleteSite(JsonNode created) throws Exception {
        call("DELETE", "config/sourcesystems/" + created.at("/source/id").asText(), null);
        call("DELETE", "config/targetsystems/" + created.at("/target/id").asText(), null);
        for (JsonNode h : created.path("hosts")) call("DELETE", "config/hostgroups/" + h.path("id").asText(), null);
    }

    // ------------------------------------------------------------------ current state

    /** The live record as JSON, or null when it's gone. */
    static ObjectNode read(String kind, String id) {
        RouteTable rt = RouteTable.getInstance();
        return switch (kind) {
            case "source" -> tree(rt.getSourceSystsems().stream().filter(s -> id.equals(s.getId())).findFirst().orElse((SourceSystem) null), "targetSystem");
            case "target" -> tree(rt.getTargetSystems().values().stream().filter(t -> id.equals(t.getId())).findFirst().orElse((TargetSystem) null), "hostGroups");
            case "host" -> {
                ObjectNode h = tree(rt.getHostGroups().stream().filter(g -> id.equals(g.getId())).findFirst().orElse((HostGroup) null), "");
                yield h == null ? null : hostRecord(h).put("id", id);
            }
            case "function" -> {
                try {
                    ObjectNode f = (ObjectNode) call("GET", "functions/" + id, null);
                    f.remove(List.of("routes", "stats", "cache", "updated"));
                    yield f;
                } catch (Exception e) {
                    yield null;
                }
            }
            case "waf" -> rt.getSourceSystsems().stream().noneMatch(s -> id.equals(s.getId())) ? null : tree(WafEngine.getInstance().policy(id), "");
            case "ratelimit" -> {
                var s = com.scaleguard.server.http.router.RateLimitManager.getInstance().getSettings();
                yield JSON.object().put("enabled", s.enabled()).put("perMinute", s.perMinute()).put("burstSeconds", s.burstSeconds());
            }
            default -> null;
        };
    }

    private static ObjectNode tree(Object o, String without) {
        if (o == null) return null;
        ObjectNode n = LocalSystemLoader.mapper.valueToTree(o);
        n.remove(without);
        return n;
    }

    static ObjectNode hostRecord(JsonNode h) {
        ObjectNode out = JSON.object();
        for (String f : HOST_FIELDS) if (h.hasNonNull(f)) out.set(f, h.get(f));
        return out;
    }

    /** The records behind a published site as they are now; the certificate attaches itself later, so it doesn't count. */
    private static ObjectNode site(JsonNode created) {
        ObjectNode out = JSON.object();
        ObjectNode source = read("source", created.at("/source/id").asText()), target = read("target", created.at("/target/id").asText());
        if (source != null) source.remove("certificateId");
        out.set("source", source);
        out.set("target", target);
        ArrayNode hosts = out.putArray("hosts");
        String group = created.at("/target/hostGroupId").asText();
        for (HostGroup h : RouteTable.getInstance().getHostGroups()) if (group.equals(h.getGroupId())) hosts.add(read("host", h.getId()));
        return out;
    }

    /** The function with this name, any case, as the list shows it; null when there is none. */
    static JsonNode functionNamed(String name) {
        try {
            for (JsonNode f : call("GET", "functions", null).path("functions")) if (name.equalsIgnoreCase(f.path("name").asText())) return f;
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage());
        }
        return null;
    }

    static JsonNode blocked(String value) {
        for (JsonNode e : JSON.toJson(AccessLists.get().view()).path(AccessLists.BLOCKED)) if (value.equals(e.path("value").asText())) return e;
        return null;
    }

    static boolean fieldsAre(JsonNode now, JsonNode expected) {
        for (var it = expected.fields(); it.hasNext(); ) {
            var f = it.next();
            JsonNode want = f.getValue(), have = now.get(f.getKey());
            if (want != null && want.isObject() && want.path("enabled").asBoolean()) {      // a settings group that is on: the fields it names count, others may have been filled in
                if (have == null || !have.isObject() || !fieldsAre(have, want)) return false;
                continue;
            }
            if (!plain(have).equals(plain(want))) return false;
        }
        return true;
    }

    /** Text form in which every way of writing "not set" (null, "", -1, false) is the same. */
    private static String plain(JsonNode v) {
        if (v == null || v.isNull()) return "";
        if (v.isObject()) return (v.has("enabled") ? v.path("enabled").asBoolean() : v.valueStream().anyMatch(f -> !f.isNull())) ? v.toString() : "";      // a settings group, such as the bot check: off is off, whatever else it holds
        if (v.isArray()) return v.isEmpty() ? "" : v.toString();
        if (v.isNumber() && v.asLong() < 0 || v.isBoolean() && !v.asBoolean()) return "";
        return v.asText();
    }

    private static boolean equal(JsonNode a, JsonNode b) {
        return JSON.parse(a.toString()).equals(JSON.parse(b.toString()));   // re-read: 5 as int and as long are the same
    }

    // ------------------------------------------------------------------ admin operations

    /** An admin API call as the UI makes it: on the cluster's master when there is one. */
    static JsonNode call(String method, String path, JsonNode body) throws Exception {
        String json = body == null ? "" : body.toString();
        RequestRoutingResponse r = MasterRouter.route(method, "/" + path.split("\\?")[0], "/" + path + (path.contains("?") ? "&" : "?") + "scaleguard=true", json, null);
        if (r == null) {
            String[] parts = path.split("\\?")[0].split("/");
            if ("config".equals(parts[0])) return ConfigManager.update(parts[1], method, parts, json);
            r = RequestRoutingContexts.routesMap.get(parts[0]).handle(method, "/" + path, json);
        }
        if (r.getDeferred() != null) r = r.getDeferred().join();
        JsonNode out = r.getBody() == null || r.getBody().isBlank() ? JSON.object() : JSON.parse(r.getBody());
        if (r.getStatus() >= 300) throw new IllegalStateException(out == null ? "Failed with status " + r.getStatus() : out.path("message").asText("Failed with status " + r.getStatus()));
        return out;
    }
}
