package com.scaleguard.server.cluster;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.db.ConnectionUtil;
import com.scaleguard.server.licencing.licensing.LicenceUtil;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * The whole configuration as one zip, and back.
 *
 * <p>Tables are the ones the cluster replicates ({@link LedgerTables}): routes, targets, host groups, settings, DNS,
 * functions, apps and clients, async engines, certificate orders and certificate files. Each is written as JSON rows,
 * so a backup from SQLite restores into PostgreSQL and the other way round. Certificates and the ACME account keys on
 * disk go in under {@code files/}. Not included: OAuth token state (restoring it could revive revoked sessions),
 * analytics, and {@code scaleguard.env} (ports and the admin login belong to the machine).
 *
 * <p>A restore checks the whole zip before changing anything, saves the current configuration to
 * {@code ~/.scaleguard/backups/pre-restore-*.zip}, replaces each table it contains, records the rows in the cluster
 * ledger so other nodes follow, and reloads every subsystem — no restart.
 */
public final class ConfigBackup {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigBackup.class);
    static final int FORMAT = 1;
    static final Set<String> SKIP = Set.of("oauth_revoked_tokens", "oauth_refresh_tokens");
    static final List<String> KEY_FILES = List.of("user.key", "domain.key");
    static final long MAX_BYTES = 100L << 20;
    static final int MAX_ENTRIES = 20_000;
    private static final Pattern FILE_NAME = Pattern.compile("files/(user\\.key|domain\\.key|certs/[A-Za-z0-9._@+\\-]+(/[A-Za-z0-9._@+\\-]+)*)");
    private static final Pattern TABLE_NAME = Pattern.compile("tables/([a-z0-9_]+)\\.json");
    private static final int KEEP_SAFETY_COPIES = 10;

    private ConfigBackup() {}

    /** A checked backup: nothing in it has been applied yet. */
    record Parsed(JsonNode manifest, Map<String, List<JsonNode>> tables, Map<String, byte[]> files, List<String> unknownTables) {
        Map<String, Object> summary() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("created", manifest.path("created").asLong(0));
            m.put("from", manifest.path("from").asText(""));
            Map<String, Integer> counts = new TreeMap<>();
            tables.forEach((t, rows) -> counts.put(t, rows.size()));
            m.put("tables", counts);
            m.put("certificateFiles", files.keySet().stream().filter(f -> f.startsWith("certs/")).count());
            m.put("accountKeys", files.keySet().stream().filter(KEY_FILES::contains).toList());
            m.put("skippedTables", unknownTables);
            return m;
        }
    }

    static File certsDir() {
        return new File(System.getProperty("certs.path", LicenceUtil.homeFile("certs").getPath()));
    }

    // ------------------------------------------------------------------ backup

    public static byte[] export() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Map<String, Integer> counts = new TreeMap<>();
        int certFiles = 0;
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            try (Connection c = ConnectionUtil.getConnection()) {
                for (LedgerTables.Spec s : specs().values()) {
                    if (s.ensure() != null) s.ensure().run();
                    List<String> rows = new ArrayList<>();
                    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM " + s.table())) {
                        while (rs.next()) rows.add(LedgerTables.rowJson(rs, s));
                    }
                    put(zip, "tables/" + s.table() + ".json", ("[" + String.join(",\n", rows) + "]").getBytes(StandardCharsets.UTF_8));
                    counts.put(s.table(), rows.size());
                }
            }
            for (String k : KEY_FILES) {
                File f = LicenceUtil.homeFile(k);
                if (f.isFile()) put(zip, "files/" + k, Files.readAllBytes(f.toPath()));
            }
            Path certs = certsDir().toPath();
            if (Files.isDirectory(certs)) {
                List<Path> all;
                try (Stream<Path> w = Files.walk(certs)) {
                    all = w.filter(Files::isRegularFile).sorted().toList();
                }
                for (Path p : all) {
                    String rel = certs.relativize(p).toString().replace(File.separatorChar, '/');
                    if (!FILE_NAME.matcher("files/certs/" + rel).matches()) continue;   // names a restore would refuse
                    put(zip, "files/certs/" + rel, Files.readAllBytes(p));
                    certFiles++;
                }
            }
            ObjectNode m = JSON.object();
            m.put("format", FORMAT);
            m.put("created", System.currentTimeMillis());
            m.put("from", hostName());
            m.set("tables", JSON.toJson(counts));
            m.put("certificateFiles", certFiles);
            put(zip, "manifest.json", JSON.toString(m).getBytes(StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    private static void put(ZipOutputStream zip, String name, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    // ------------------------------------------------------------------ check

    /** Reads and checks a backup completely; throws {@link IllegalArgumentException} with a readable reason. */
    static Parsed parse(byte[] data) throws IOException {
        Map<String, LedgerTables.Spec> specs = specs();
        JsonNode manifest = null;
        Map<String, List<JsonNode>> tables = new TreeMap<>();
        Map<String, byte[]> files = new TreeMap<>();
        List<String> unknown = new ArrayList<>();
        long total = 0;
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) throw new IllegalArgumentException("The backup has too many files.");
                if (e.isDirectory()) continue;
                byte[] body = readCapped(zip, MAX_BYTES - total);
                total += body.length;
                String name = e.getName();
                var t = TABLE_NAME.matcher(name);
                if ("manifest.json".equals(name)) {
                    manifest = JSON.parse(new String(body, StandardCharsets.UTF_8));
                } else if (t.matches()) {
                    String table = t.group(1);
                    if (SKIP.contains(table)) continue;
                    LedgerTables.Spec s = specs.get(table);
                    if (s == null) { unknown.add(table); continue; }
                    JsonNode rows = JSON.parse(new String(body, StandardCharsets.UTF_8));
                    if (rows == null || !rows.isArray()) throw new IllegalArgumentException(name + " isn't a list of rows.");
                    List<JsonNode> list = new ArrayList<>();
                    for (JsonNode r : rows) {
                        if (!r.isObject()) throw new IllegalArgumentException(name + " has a row that isn't an object.");
                        for (String k : s.keys())
                            if (r.path(k).isMissingNode() || r.path(k).isNull())
                                throw new IllegalArgumentException(name + " has a row without " + k + ".");
                        list.add(r);
                    }
                    tables.put(table, list);
                } else if (FILE_NAME.matcher(name).matches() && !name.contains("..")) {
                    files.put(name.substring("files/".length()), body);
                } else {
                    throw new IllegalArgumentException("Unexpected file in the backup: " + name);
                }
            }
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalArgumentException("This isn't a readable ScaleGuard backup (" + ex.getMessage() + ").");
        }
        if (manifest == null || manifest.path("format").asInt(0) == 0)
            throw new IllegalArgumentException("This isn't a ScaleGuard backup: manifest.json is missing.");
        if (manifest.path("format").asInt() > FORMAT)
            throw new IllegalArgumentException("This backup was made by a newer ScaleGuard. Update this server first.");
        if (tables.isEmpty()) throw new IllegalArgumentException("The backup has no configuration in it.");
        return new Parsed(manifest, tables, files, unknown);
    }

    private static byte[] readCapped(InputStream in, long left) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (b.size() + n > left) throw new IllegalArgumentException("The backup unpacks to more than " + (MAX_BYTES >> 20) + " MB.");
            b.write(buf, 0, n);
        }
        return b.toByteArray();
    }

    public static Map<String, Object> inspect(byte[] data) throws IOException {
        return parse(data).summary();
    }

    // ------------------------------------------------------------------ restore

    public static synchronized Map<String, Object> restore(byte[] data) throws Exception {
        Parsed p = parse(data);                       // everything is checked before anything changes
        File safety = saveSafetyCopy();
        Map<String, LedgerTables.Spec> specs = specs();
        for (Map.Entry<String, List<JsonNode>> t : p.tables().entrySet()) replace(specs.get(t.getKey()), t.getValue());
        writeFiles(p.files());
        ClusterManager.changed(ClusterManager.get().scopes());   // shared-database clusters reload by version
        ClusterManager.get().reloadAllLocal("restore");
        Map<String, Object> out = p.summary();
        out.put("safetyCopy", safety.getPath());
        LOG.info("Configuration restored from a backup of {} ({} tables, {} certificate files); the previous configuration is in {}",
                out.get("from"), p.tables().size(), out.get("certificateFiles"), safety);
        return out;
    }

    /** Replaces the table's rows with the backup's, in one transaction, then logs every touched key for the cluster. */
    private static void replace(LedgerTables.Spec s, List<JsonNode> rows) throws Exception {
        if (s.ensure() != null) s.ensure().run();
        Set<List<String>> keys = new LinkedHashSet<>();
        String keyCols = String.join(", ", s.keys());
        try (Connection c = ConnectionUtil.getConnection()) {
            Set<String> cols = LedgerTables.columns(c, s.table());
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT DISTINCT " + keyCols + " FROM " + s.table())) {
                while (rs.next()) {
                    List<String> k = new ArrayList<>();
                    for (int i = 1; i <= s.keys().size(); i++) k.add(rs.getString(i));
                    if (!k.contains(null)) keys.add(k);
                }
            }
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                try (Statement st = c.createStatement()) {
                    st.executeUpdate("DELETE FROM " + s.table());
                }
                for (JsonNode r : rows) {
                    List<String> names = new ArrayList<>();
                    List<Object> values = new ArrayList<>();
                    for (Iterator<Map.Entry<String, JsonNode>> it = r.fields(); it.hasNext(); ) {
                        Map.Entry<String, JsonNode> f = it.next();
                        String col = f.getKey().toLowerCase(Locale.ROOT);
                        if (!cols.contains(col) || s.skip().contains(col)) continue;   // older/newer schema: shared columns only
                        JsonNode v = f.getValue();
                        names.add(col);
                        values.add(v.isNull() ? null : v.isIntegralNumber() ? (Object) v.asLong()
                                : v.isNumber() ? (Object) v.asDouble() : v.isBoolean() ? (Object) v.asBoolean() : v.asText());
                    }
                    String sql = "INSERT INTO " + s.table() + " (" + String.join(", ", names) + ") VALUES ("
                            + String.join(", ", names.stream().map(x -> "?").toList()) + ")";
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        for (int i = 0; i < values.size(); i++) ps.setObject(i + 1, values.get(i));
                        ps.executeUpdate();
                    }
                    keys.add(s.keys().stream().map(k -> r.path(k).asText()).toList());
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw new IllegalStateException("Restoring " + s.table() + " failed, so it was left as it was: " + e.getMessage(), e);
            } finally {
                c.setAutoCommit(auto);
            }
        }
        LedgerTables.captureKeys(s.table(), new ArrayList<>(keys));   // no-op outside a ledger cluster
    }

    private static void writeFiles(Map<String, byte[]> files) throws IOException {
        for (String k : KEY_FILES) {
            byte[] b = files.get(k);
            if (b != null) writePrivate(LicenceUtil.homeFile(k).toPath(), b);
        }
        if (files.keySet().stream().noneMatch(f -> f.startsWith("certs/"))) return;   // backup without certificate files: keep ours
        // the restored folder is built beside the live one and swapped in, so a failure never leaves half a folder
        Path live = certsDir().toPath().toAbsolutePath();
        Path fresh = live.resolveSibling(live.getFileName() + ".restoring");
        deleteTree(fresh);
        for (Map.Entry<String, byte[]> f : files.entrySet()) {
            if (!f.getKey().startsWith("certs/")) continue;
            Path target = fresh.resolve(f.getKey().substring("certs/".length())).normalize();
            if (!target.startsWith(fresh)) throw new IllegalArgumentException("Unsafe file name in the backup: " + f.getKey());
            Files.createDirectories(target.getParent());
            writePrivate(target, f.getValue());
        }
        Path old = live.resolveSibling(live.getFileName() + ".previous");
        deleteTree(old);
        if (Files.exists(live)) Files.move(live, old);
        Files.move(fresh, live);
        deleteTree(old);
    }

    /** Certificates and keys are private keys: owner-only where the file system supports it. */
    private static void writePrivate(Path target, byte[] data) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, data);
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // not a POSIX file system (Windows)
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (Stream<Path> w = Files.walk(p)) {
            for (Path x : w.sorted(Comparator.reverseOrder()).toList()) Files.delete(x);
        }
    }

    /** The configuration as it was before the restore, kept in ~/.scaleguard/backups (the newest few). */
    private static File saveSafetyCopy() throws Exception {
        File dir = LicenceUtil.homeFile("backups");
        Files.createDirectories(dir.toPath());
        File f = new File(dir, "pre-restore-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".zip");
        writePrivate(f.toPath(), export());
        File[] old = dir.listFiles((d, n) -> n.startsWith("pre-restore-") && n.endsWith(".zip"));
        if (old != null && old.length > KEEP_SAFETY_COPIES) {
            java.util.Arrays.sort(old, Comparator.comparing(File::getName));
            for (int i = 0; i < old.length - KEEP_SAFETY_COPIES; i++) Files.deleteIfExists(old[i].toPath());
        }
        return f;
    }

    private static Map<String, LedgerTables.Spec> specs() {
        Map<String, LedgerTables.Spec> m = new TreeMap<>();
        for (LedgerTables.Spec s : LedgerTables.specs()) if (!SKIP.contains(s.table())) m.put(s.table(), s);
        return m;
    }

    private static String hostName() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "";
        }
    }
}
