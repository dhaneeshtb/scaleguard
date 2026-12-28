package com.scaleguard.server.cluster;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.certificates.CertificateJobs;
import com.scaleguard.server.db.ConnectionUtil;
import com.scaleguard.server.db.DBModelSystem;
import com.scaleguard.server.http.router.ConfigManager;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * What would change in the configuration, and making it so. A wanted configuration comes from the {@link Ledger}
 * ({@link #goBack}: as it was at a point in time) or from a file of routes, targets and servers ({@link #fromFile}).
 *
 * <p>{@link #apply} writes all rows in one transaction, records them in the ledger as new entries (history is never
 * edited, so going back can itself be undone) and reloads what they touch.
 */
final class ConfigPlan {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigPlan.class);
    static final String ROUTES = "source_systems", TARGETS = "target_systems", SERVERS = "host_groups";
    static final Set<String> ROUTING = Set.of(ROUTES, TARGETS, SERVERS);
    /** What can go back in time. Not certificates, hosted sites (they have their own versions) or token state. */
    static final Set<String> TABLES = Set.of(ROUTES, TARGETS, SERVERS, "dns_entries", "cloud_functions", "applications",
            "clientinfos", "asyncengines", "system_properties");
    /** Settings that are the server's own notes or keys in use, not choices an admin would take back. */
    private static final List<String> NOT_SETTINGS = List.of("alerts.state", "insights.", ConfigGuard.PREFIX, "oauth.keys", "sites.");
    private static final int MAX_ITEMS = 20_000;

    private ConfigPlan() {}

    /** One row to change: {@code before} and {@code after} for people and comparing, {@code row} to write (null = delete). */
    record Change(String table, String key, JsonNode before, JsonNode after, String row) {
        ObjectNode json() {
            return describe(table, key, before, after);
        }
    }

    static boolean covers(String table, String key) {
        return TABLES.contains(table) && (!"system_properties".equals(table) || NOT_SETTINGS.stream().noneMatch(key::startsWith));
    }

    // ------------------------------------------------------------------ reading rows

    private static Class<?> type(String table) {
        return switch (table) {
            case ROUTES -> SourceSystem.class;
            case TARGETS -> TargetSystem.class;
            case SERVERS -> HostGroup.class;
            default -> null;
        };
    }

    /** The row without what isn't configuration (save times, empty fields, copies of other rows); routes, targets and servers as the admin API shows them. */
    static JsonNode normal(String table, String row) {
        if (row == null) return null;
        ObjectNode r = (ObjectNode) JSON.parse(row);
        Class<?> type = type(table);
        if (type != null) {
            try {
                r = ConfigManager.mapper.valueToTree(ConfigManager.mapper.readValue(r.path("payload").asText(), type));
            } catch (Exception e) {
                r = (ObjectNode) JSON.parse(r.path("payload").asText("{}"));     // saved by a newer version: compare it as it is
            }
            r.remove(List.of("targetSystem", "hostGroups"));
        }
        r.remove(List.of("uts", "mts"));
        dropEmpty(r);
        return r;
    }

    private static void dropEmpty(JsonNode n) {
        if (n.isObject()) {
            for (var it = n.elements(); it.hasNext(); ) {
                JsonNode v = it.next();
                dropEmpty(v);
                if (v.isNull() || v.isContainerNode() && v.isEmpty()) it.remove();
            }
        } else if (n.isArray()) n.forEach(ConfigPlan::dropEmpty);
    }

    private static Map<String, String> current(Connection c, String table) throws Exception {
        LedgerTables.Spec s = LedgerTables.spec(table);
        if (s.ensure() != null) s.ensure().run();
        Map<String, String> out = new LinkedHashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + table)) {
            while (rs.next()) out.put(rs.getString("id"), LedgerTables.rowJson(rs, s));
        }
        return out;
    }

    // ------------------------------------------------------------------ wanted: a point in time

    /** What changes to get back to the configuration at {@code hlc}; {@code only}: just these rows ({@link Ledger#id}), or null for all. */
    static List<Change> goBack(long hlc, Set<String> only) throws Exception {
        if (!LedgerTables.active()) throw new IllegalArgumentException("Configuration history isn't available with a shared PostgreSQL database.");
        long start = Ledger.get().completeFrom();
        if (start == 0 || hlc < start) throw new IllegalArgumentException("The history doesn't go back that far.");
        LedgerTables.specs();
        Map<String, String> then = Ledger.get().rowsAt(hlc);
        List<Change> out = new ArrayList<>();
        try (Connection c = ConnectionUtil.getConnection()) {
            for (String table : new TreeSet<>(TABLES)) {
                Map<String, String> now = current(c, table);
                Set<String> keys = new LinkedHashSet<>(now.keySet());
                for (String id : then.keySet()) if (id.startsWith(table + '\0')) keys.add(id.substring(table.length() + 1));
                for (String key : keys) {
                    String id = Ledger.id(table, key);
                    if (!covers(table, key) || only != null && !only.contains(id)) continue;
                    if (!then.containsKey(id) && !Ledger.get().knows(table, key)) continue;     // never recorded: leave it alone
                    add(out, table, key, now.get(key), keepCertificate(table, then.get(id), now.get(key)));
                }
            }
        }
        return out;
    }

    /** Certificates don't go back in time, so a route keeps pointing at the one it has now. */
    private static String keepCertificate(String table, String row, String nowRow) {
        if (!ROUTES.equals(table) || row == null || nowRow == null) return row;
        ObjectNode r = (ObjectNode) JSON.parse(row);
        ObjectNode p = (ObjectNode) JSON.parse(r.path("payload").asText("{}"));
        p.set("certificateId", JSON.parse(JSON.parse(nowRow).path("payload").asText("{}")).get("certificateId"));
        return JSON.toString(r.put("payload", p.toString()));
    }

    private static void add(List<Change> out, String table, String key, String now, String wanted) {
        JsonNode before = normal(table, now), after = normal(table, wanted);
        if (java.util.Objects.equals(before, after)) return;
        out.add(new Change(table, key, before, after, wanted));
    }

    // ------------------------------------------------------------------ wanted: a file

    private static final Map<String, String> SECTIONS = new LinkedHashMap<>();
    static {
        SECTIONS.put("routes", ROUTES);
        SECTIONS.put("targets", TARGETS);
        SECTIONS.put("servers", SERVERS);
    }

    /** The routes, targets and servers as a file that {@link #fromFile} takes back. */
    static ObjectNode file() throws Exception {
        LedgerTables.specs();
        ObjectNode out = JSON.object();
        try (Connection c = ConnectionUtil.getConnection()) {
            for (var s : SECTIONS.entrySet()) {
                ArrayNode list = out.putArray(s.getKey());
                for (String row : current(c, s.getValue()).values()) list.add(normal(s.getValue(), row));
            }
        }
        return out;
    }

    /**
     * What changes to make the configuration match the file. A section it doesn't have is left alone; in one it has,
     * whatever isn't listed is removed. Items without an id are matched by what they are for.
     */
    static List<Change> fromFile(JsonNode file) throws Exception {
        if (file == null || !file.isObject()) throw new IllegalArgumentException("The file must be a JSON object with routes, targets and servers.");
        for (var it = file.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            if (!SECTIONS.containsKey(f)) throw new IllegalArgumentException("Unknown section \"" + f + "\"; use routes, targets and servers.");
        }
        LedgerTables.specs();
        List<Change> out = new ArrayList<>();
        Map<String, List<JsonNode>> result = new HashMap<>();
        try (Connection c = ConnectionUtil.getConnection()) {
            for (var section : SECTIONS.entrySet()) {
                String table = section.getValue();
                Map<String, String> now = current(c, table);
                List<JsonNode> all = result.computeIfAbsent(table, t -> new ArrayList<>());
                JsonNode list = file.get(section.getKey());
                if (list == null) {
                    now.values().forEach(r -> all.add(normal(table, r)));
                    continue;
                }
                if (!list.isArray() || list.size() > MAX_ITEMS) throw new IllegalArgumentException("\"" + section.getKey() + "\" must be a list.");
                Map<String, String> byIdentity = new HashMap<>();
                now.forEach((id, row) -> byIdentity.putIfAbsent(identity(table, normal(table, row)), id));
                Set<String> listed = new HashSet<>();
                for (int i = 0; i < list.size(); i++) {
                    String where = section.getKey() + "[" + i + "]";
                    if (!list.get(i).isObject()) throw new IllegalArgumentException(where + " must be an object.");
                    ObjectNode item = list.get(i).deepCopy();
                    if (ROUTES.equals(table) && item.path("basePath").asText("").isBlank()) item.put("basePath", "/");
                    String identity = identity(table, item), id = item.path("id").asText("");
                    if (id.isBlank()) {
                        id = byIdentity.get(identity);
                        if (id == null || listed.contains(id)) id = UUID.nameUUIDFromBytes((table + identity).getBytes(StandardCharsets.UTF_8)).toString();
                        item.put("id", id);
                    }
                    if (!listed.add(id)) throw new IllegalArgumentException(where + " is listed twice (" + identity + ").");
                    String row = keepCertificate(table, row(table, item, where), now.get(id));
                    all.add(normal(table, row));
                    add(out, table, id, now.get(id), row);
                }
                now.forEach((id, row) -> { if (!listed.contains(id)) add(out, table, id, row, null); });
            }
        }
        checkReferences(result, out);
        return out;
    }

    private static String identity(String table, JsonNode n) {
        return (switch (table) {
            case ROUTES -> n.path("host").asText() + ":" + n.path("port").asText() + n.path("basePath").asText() + n.path("jwtKeylookup").asText() + n.path("headerLookup").asText();
            case TARGETS -> n.path("groupId").asText();
            default -> n.path("groupId").asText() + " " + n.path("host").asText() + ":" + n.path("port").asText();
        }).toLowerCase(Locale.ROOT);
    }

    /** The table row of a file's item, after checking it. */
    private static String row(String table, ObjectNode item, String where) {
        for (String f : ROUTES.equals(table) ? List.of("host", "port", "scheme", "target") : TARGETS.equals(table) ? List.of("groupId", "scheme") : List.of("groupId", "host", "port"))
            if (item.path(f).asText("").isBlank()) throw new IllegalArgumentException(where + " has no " + f + ".");
        String port = item.path("port").asText("1");
        if (!port.matches("\\d{1,5}") || Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535) throw new IllegalArgumentException(where + ": " + port + " isn't a port.");
        DBModelSystem m;
        String problem = null, name = item.path("name").asText("");
        try {
            Object o = ConfigManager.mapper.treeToValue(item, type(table));
            if (o instanceof SourceSystem s) {
                problem = s.getLoginGuard() != null && s.getLoginGuard().problem() != null ? s.getLoginGuard().problem() : s.problem();
                m = ConfigManager.toDBModel(s);
            } else if (o instanceof TargetSystem t) {
                problem = t.problem();
                m = ConfigManager.toDBModel(t);
            } else m = ConfigManager.toDBModel((HostGroup) o);
        } catch (com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException e) {
            throw new IllegalArgumentException(where + " has an unknown field \"" + e.getPropertyName() + "\".");
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException(where + ": " + e.getOriginalMessage());
        }
        if (problem != null) throw new IllegalArgumentException(where + ": " + problem);
        return JSON.toString(JSON.object().put("id", m.getId()).put("name", m.getName() != null ? m.getName() : name.isEmpty() ? m.getId() : name)
                .put("groupid", m.getGroupId()).put("payload", m.getPayload()).put("uts", m.getUts()).put("mts", m.getMts()));
    }

    /** A route must have its target. Only what this change breaks is refused: an old loose end is not the file's fault. */
    private static void checkReferences(Map<String, List<JsonNode>> result, List<Change> changes) {
        Set<String> targets = new HashSet<>(), touched = new HashSet<>();
        result.get(TARGETS).forEach(t -> targets.add(t.path("groupId").asText()));
        for (Change c : changes) {
            if (ROUTES.equals(c.table)) touched.add(c.key);
            if (TARGETS.equals(c.table) && c.before != null) for (JsonNode r : result.get(ROUTES)) if (r.path("target").equals(c.before.path("groupId"))) touched.add(r.path("id").asText());
        }
        for (JsonNode r : result.get(ROUTES))
            if (touched.contains(r.path("id").asText()) && !targets.contains(r.path("target").asText()))
                throw new IllegalArgumentException("Route " + label(ROUTES, "", r) + " needs target \"" + r.path("target").asText() + "\", which isn't there.");
    }

    // ------------------------------------------------------------------ apply

    /** Names the exact set of changes, so that what was previewed is what gets applied. */
    static String id(List<Change> changes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Change c : changes) md.update((c.table + '\0' + c.key + '\0' + c.before + '\0' + c.after + '\n').getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(md.digest(), 0, 16);
    }

    static synchronized void apply(List<Change> changes, String why) throws Exception {
        if (changes.isEmpty()) return;
        if (!LedgerTables.active()) ConfigBackup.saveSafetyCopy();       // no history to go back with
        try (Connection c = ConnectionUtil.getConnection()) {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                for (Change x : changes) LedgerTables.writeRow(c, LedgerTables.spec(x.table), x.key, x.row);
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw new IllegalStateException("Nothing was changed: " + e.getMessage(), e);
            } finally {
                c.setAutoCommit(auto);
            }
        }
        Map<String, List<String>> keys = new LinkedHashMap<>();
        for (Change x : changes) keys.computeIfAbsent(x.table, t -> new ArrayList<>()).add(x.key);
        Set<String> scopes = new LinkedHashSet<>();
        keys.forEach((table, ids) -> {
            LedgerTables.capture(table, ids);
            scopes.addAll(LedgerTables.spec(table).scopes().apply(ids));
        });
        ClusterManager.changed(scopes);          // shared-database clusters reload by version
        ClusterManager.get().reloadLocal(scopes, why);
        for (Change x : changes) {
            if (!ROUTES.equals(x.table) || x.before != null || !x.after.path("autoProcure").asBoolean() || !x.after.path("certificateId").asText("").isEmpty()) continue;
            CertificateJobs.issue(ConfigManager.mapper.treeToValue(x.after, SourceSystem.class));
        }
        LOG.info("Configuration: {} change(s) applied ({})", changes.size(), why);
    }

    // ------------------------------------------------------------------ for people

    static String label(String table, String key, JsonNode n) {
        String name = n.path("name").asText("");
        return switch (table) {
            case ROUTES -> !name.isEmpty() ? name : n.path("host").asText() + n.path("basePath").asText();
            case TARGETS -> !name.isEmpty() ? name : n.path("groupId").asText();
            case SERVERS -> n.path("host").asText() + ":" + n.path("port").asText();
            default -> name.isEmpty() ? key : name;
        };
    }

    /** A change for the console and API. Values are shown for routes, targets and servers only: the others can hold secrets. */
    static ObjectNode describe(String table, String key, JsonNode before, JsonNode after) {
        ObjectNode o = JSON.object().put("table", table).put("key", key).put("name", label(table, key, after != null ? after : before))
                .put("action", before == null ? "create" : after == null ? "delete" : "update");
        ArrayNode fields = o.putArray("fields");
        if (before == null || after == null || !ROUTING.contains(table)) return o;
        Set<String> names = new TreeSet<>();
        before.fieldNames().forEachRemaining(names::add);
        after.fieldNames().forEachRemaining(names::add);
        for (String f : names) {
            JsonNode b = before.get(f), a = after.get(f);
            if (java.util.Objects.equals(b, a) || unset(b) && unset(a)) continue;
            fields.addObject().put("field", f).put("before", show(f, b)).put("after", show(f, a));
        }
        return o;
    }

    /** The console saves a blank field as "" or -1. */
    private static boolean unset(JsonNode v) { return v == null || v.asText().equals("-1") || v.isTextual() && v.asText().isEmpty(); }

    private static String show(String field, JsonNode v) {
        if (v == null) return null;
        if (field.toLowerCase(Locale.ROOT).matches(".*(secret|password).*")) return "•••";
        String s = v.isValueNode() ? v.asText() : hide(v.deepCopy()).toString();
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    private static JsonNode hide(JsonNode n) {
        if (n instanceof ObjectNode o) {
            List<String> names = new ArrayList<>();
            o.fieldNames().forEachRemaining(names::add);
            for (String f : names) {
                if (Arrays.stream(new String[]{"secret", "password", "authorization", "token", "api-key", "apikey"}).anyMatch(f.toLowerCase(Locale.ROOT)::contains) && o.get(f).isTextual()) o.put(f, "•••");
                else hide(o.get(f));
            }
        } else if (n.isArray()) n.forEach(ConfigPlan::hide);
        return n;
    }
}
