package com.scaleguard.server.cluster;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Admin API for the configuration as a whole: its history, previewing a change and making it.
 * <pre>
 *   GET  /history?before=      what changed, newest first
 *   GET  /history/file         routes, targets and servers as one file
 *   POST /history/plan         what would change; nothing is changed
 *   POST /history/apply        makes the change; "plan" (optional) = the id of the plan that was looked at
 *        {"file": {...}}                   to match this file
 *        {"to": time}                      back to that point in the history
 *        {"to": time, "rows": [{"table", "key"}]}     only these
 *   GET, POST /history/guard     {"enabled"}: undo a change by itself when requests start failing
 * </pre>
 */
public class HistoryRoute implements RequestRoute {

    private static final int PAGE = 200;

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public boolean receivesQueryString() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) {
        String[] pq = uri.split("\\?", 2), parts = Slashes.trim(pq[0]).split("/");
        String action = parts.length > 1 ? parts[1] : "";
        boolean get = "get".equalsIgnoreCase(method), post = "post".equalsIgnoreCase(method);
        return RequestRoutingResponse.later(() -> {
            try {
                if (get) switch (action) {
                    case "file": return ok(ConfigPlan.file());
                    case "": return ok(history(before(pq.length > 1 ? pq[1] : "")));
                    case "guard": return ok(ConfigGuard.view());
                    default:
                }
                if (post) {
                    JsonNode in = JSON.parse(body);
                    if (in == null || !in.isObject()) throw new IllegalArgumentException("Body must be JSON.");
                    switch (action) {
                        case "plan": return ok(plan(in, false));
                        case "apply": return ok(plan(in, true));
                        case "guard":
                            if (!in.path("enabled").isBoolean()) throw new IllegalArgumentException("Send {\"enabled\": true} or {\"enabled\": false}.");
                            if (in.path("enabled").asBoolean() && ConfigGuard.available() != null) throw new IllegalArgumentException(ConfigGuard.available());
                            ConfigGuard.enable(in.path("enabled").asBoolean());
                            return ok(ConfigGuard.view());
                        default:
                    }
                }
                return error(404, "Unknown configuration action.");
            } catch (IllegalArgumentException e) {
                return error(400, e.getMessage());
            } catch (Stale e) {
                return error(409, "The configuration changed since the preview. Look at it again before applying.");
            } catch (Exception e) {
                return error(500, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    private static final class Stale extends Exception {}

    private static ObjectNode plan(JsonNode in, boolean apply) throws Exception {
        synchronized (ConfigPlan.class) {        // nobody else applies a plan between the check and the write
            List<ConfigPlan.Change> changes;
            String why;
            if (in.has("file")) {
                changes = ConfigPlan.fromFile(in.get("file"));
                why = "from a file";
            } else if (in.path("to").canConvertToLong() && in.path("to").asLong() > 0) {
                Set<String> only = null;
                if (in.has("rows")) {
                    only = new java.util.HashSet<>();
                    for (JsonNode r : in.get("rows")) only.add(Ledger.id(r.path("table").asText(), r.path("key").asText()));
                }
                changes = ConfigPlan.goBack(in.path("to").asLong(), only);
                why = "going back to an earlier configuration";
            } else throw new IllegalArgumentException("Send a \"file\", or \"to\" with a time from the history.");
            String id = ConfigPlan.id(changes);
            if (apply) {
                if (in.hasNonNull("plan") && !id.equals(in.get("plan").asText())) throw new Stale();
                ConfigPlan.apply(changes, why);
            }
            ObjectNode out = JSON.object().put("plan", id).put("applied", apply);
            ArrayNode list = out.putArray("changes");
            for (ConfigPlan.Change c : changes) list.add(c.json());
            return out;
        }
    }

    /** Changes made within two seconds of each other on one node are one change to a person: a saved form writes several rows. */
    private static ObjectNode history(long before) throws Exception {
        ObjectNode out = JSON.object().put("available", LedgerTables.active());
        ArrayNode groups = out.putArray("changes");
        if (!LedgerTables.active()) return out;
        long start = Ledger.get().completeFrom();
        out.put("since", start);
        List<Ledger.Entry> entries = Ledger.get().entries(ConfigPlan.TABLES, start, before, PAGE);
        ObjectNode group = null;
        String node = null;
        long last = 0;
        for (Ledger.Entry e : entries) {
            if (!ConfigPlan.covers(e.table(), e.key())) continue;
            JsonNode b = ConfigPlan.normal(e.table(), e.before()), a = ConfigPlan.normal(e.table(), e.after());
            if (java.util.Objects.equals(a, b)) continue;
            if (group == null || last - e.hlc() > 2_000_000 || !e.origin().equals(node)) {
                group = groups.addObject().put("to", e.hlc()).put("ts", e.hlc() / 1000).put("node", e.node());
                group.putArray("items");
            }
            group.put("before", e.hlc() - 1);
            group.withArrayProperty("items").add(ConfigPlan.describe(e.table(), e.key(), b, a));
            last = e.hlc();
            node = e.origin();
        }
        if (entries.size() == PAGE) out.put("next", entries.get(PAGE - 1).hlc());
        return out;
    }

    private static long before(String query) {
        for (String p : query.split("&")) if (p.matches("before=\\d{1,18}")) return Long.parseLong(p.substring(7));
        return Long.MAX_VALUE;
    }

    private static RequestRoutingResponse ok(ObjectNode n) {
        return RequestRoutingResponse.succes(n.toString());
    }

    private static RequestRoutingResponse error(int status, String msg) {
        return RequestRoutingResponse.response(status, JSON.toString(Map.of("message", msg)));
    }
}
