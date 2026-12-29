package com.scaleguard.server.s3proxy;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.server.assistant.AssistantSettings;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.server.http.utils.Slashes;
import com.scaleguard.server.sites.S3Client;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Settings of the S3 proxy (docs/S3_PROXY.md): the real buckets, the names partners see and the keys handed to them.
 * One JSON document in system_properties; every secret sits in its {@code sealed} part, encrypted.
 */
public final class S3ProxyStore {

    // shortcut: one document for everything, rewritten on each change; move keys to their own table past a few hundred partners
    static final String PROP = "s3proxy.config";
    /** Host of a route target that serves every share; any other host is the name of the one share it serves. */
    public static final String ALL = "s3proxy";
    static final ObjectMapper JSON = new ObjectMapper();
    public static final List<String> RIGHTS = List.of("read", "write", "list", "delete");
    private static final Logger LOG = LoggerFactory.getLogger(S3ProxyStore.class);
    private static final S3ProxyStore INSTANCE = new S3ProxyStore();

    /** A real bucket and the credentials for it. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Connection {
        public String id = "", name = "", endpoint = "", region = "us-east-1", bucket = "", accessKey = "";
        /** s3, sftp, ftp or local (a folder on this server: {@code path}). */
        public String type = "s3";
        /** For sftp and ftp: the server and the login name. */
        public String host = "", user = "";
        /** For sftp and ftp: the folder on the server that shares are inside (empty = where the login lands). */
        public String path = "";
        public int port;
        /** sftp: the server's host key (SHA256:…); another key is refused. */
        public String hostKey = "";
        /** ftp: explicit, implicit or none (unencrypted, only when saved so on purpose). */
        public String tls = "explicit";
        /** ftp: the server's certificate must be valid for its name. */
        public boolean tlsVerify = true;
    }

    /** The bucket name partners use, and the folder of the real bucket behind it. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Share {
        public String name = "", connection = "", prefix = "";
    }

    /** A partner's access key. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Key {
        public String id = "", label = "";
        /** Client id of a ScaleGuard OAuth client that may use this access with a bearer token; empty = none. */
        public String oauthClient = "";
        /** Share name → what the key may do there (see {@link #RIGHTS}). */
        public Map<String, List<String>> grants = new TreeMap<>();
        /** Epoch milliseconds; 0 = never. */
        public long expires;
        public boolean enabled = true;
        /** May sign in over SFTP and SCP (off unless switched on for this partner). */
        public boolean sftp;
        /** SSH public keys ("ssh-ed25519 AAAA… comment") that may sign in over SFTP and SCP. */
        public List<String> sshKeys = new ArrayList<>();
        public long created;

        boolean usable() {
            return enabled && (expires <= 0 || System.currentTimeMillis() < expires);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class State {
        public List<Connection> connections = new ArrayList<>();
        public List<Share> shares = new ArrayList<>();
        public List<Key> keys = new ArrayList<>();
        public String sealed;
        /** Port of the SFTP and SCP listener; 0 = off. */
        public int sftpPort;
        /** Route id → the target the route had before the storage was associated with it, so disassociating can put it back. */
        public Map<String, String> previousTargets = new TreeMap<>();
    }

    /** What requests read: replaced as a whole on every change. */
    private record Loaded(State state, Map<String, String> secrets, Map<String, Key> keys, Map<String, Share> shares, Map<String, Key> byClient) {}

    private volatile Loaded loaded;

    private S3ProxyStore() {}

    public static S3ProxyStore get() {
        if (INSTANCE.loaded == null) INSTANCE.reload();
        return INSTANCE;
    }

    /** Reads the saved settings again (startup, and when another cluster node changed them). */
    public synchronized void reload() {
        State s = new State();
        Map<String, String> secrets = new TreeMap<>();
        try {
            for (SystemProperty p : SystemPropertyDB.getInstance().readAll()) {
                if (!PROP.equals(p.getId()) || p.getValue() == null) continue;
                s = JSON.readValue(p.getValue(), State.class);
                if (s.sealed != null) secrets = JSON.readValue(AssistantSettings.decrypt(s.sealed), new TypeReference<TreeMap<String, String>>() {});
            }
        } catch (Exception e) {
            // the secrets are sealed with a key made from the admin password: after a password change they can't be read
            LOG.error("S3 proxy: saved keys can't be read ({}). Enter the bucket credentials again and issue new partner keys.", e.getMessage());
        }
        loaded = index(s, secrets);
        gate(s.sftpPort);
    }

    private static boolean gateUsed;

    /** The SSH classes are loaded only once a port was ever set. */
    private static void gate(int port) {
        if (port <= 0 && !gateUsed) return;
        gateUsed = true;
        SftpGate.sync(port);
    }

    private static Loaded index(State s, Map<String, String> secrets) {
        Map<String, Key> keys = new LinkedHashMap<>();
        Map<String, Share> shares = new LinkedHashMap<>();
        Map<String, Key> byClient = new LinkedHashMap<>();
        s.keys.forEach(k -> {
            keys.put(k.id, k);
            if (k.oauthClient != null && !k.oauthClient.isEmpty()) byClient.put(k.oauthClient, k);
        });
        s.shares.forEach(x -> shares.put(x.name, x));
        return new Loaded(s, secrets, keys, shares, byClient);
    }

    public State state() {
        return loaded.state;
    }

    Key key(String id) {
        return loaded.keys.get(id);
    }

    Key keyOfClient(String oauthClientId) {
        return loaded.byClient.get(oauthClientId);
    }

    String keySecret(String id) {
        return loaded.secrets.get("k:" + id);
    }

    public boolean hasShare(String name) {
        return loaded.shares.containsKey(name);
    }

    Share share(String name) {
        return loaded.shares.get(name);
    }

    /** The files of a share, whatever kind of storage holds them; null when its connection is gone or has no readable secret. */
    Store files(Share share) {
        Loaded l = loaded;
        for (Connection c : l.state.connections) {
            if (!c.id.equals(share.connection)) continue;
            String secret = l.secrets.get("c:" + c.id), key = l.secrets.get("p:" + c.id);
            String folder = c.path == null || c.path.isEmpty() ? share.prefix : share.prefix.isEmpty() ? c.path : (c.path.equals("/") ? "" : c.path) + "/" + share.prefix;
            if ("local".equals(c.type)) return new LocalStore(c.path, share.prefix);
            if ("sftp".equals(c.type)) return secret == null && key == null ? null : new SftpStore(new SftpStore.Target(c.id, c.host, c.port, c.user, secret, key, c.hostKey), folder);
            if ("ftp".equals(c.type)) return secret == null ? null : new FtpStore(new FtpStore.Target(c.host, c.port, c.user, secret, c.tls, c.tlsVerify), folder);
            S3Client.Config cfg = backend(share);
            return cfg == null ? null : new Store.S3(cfg);
        }
        return null;
    }

    /** For a share in an S3 bucket: where its objects are, with the credentials; null for other storages or when the secret is unreadable. */
    S3Client.Config backend(Share share) {
        Loaded l = loaded;
        for (Connection c : l.state.connections) {
            if (!c.id.equals(share.connection) || (c.type != null && !c.type.equals("s3"))) continue;
            S3Client.Config cfg = new S3Client.Config();
            cfg.endpoint = c.endpoint;
            cfg.region = c.region;
            cfg.bucket = c.bucket;
            cfg.prefix = share.prefix;
            cfg.accessKey = c.accessKey;
            cfg.secretKey = l.secrets.get("c:" + c.id);
            return cfg.secretKey == null ? null : cfg;
        }
        return null;
    }

    // ------------------------------------------------------------------ changes (admin API)

    private State copy() {
        return JSON.convertValue(loaded.state, State.class);
    }

    private void persist(State s, Map<String, String> secrets) throws Exception {
        s.sealed = AssistantSettings.encrypt(JSON.writeValueAsString(secrets));
        SystemProperty p = new SystemProperty();
        p.setId(PROP);
        p.setName(PROP);
        p.setGroupname("s3proxy");
        p.setValue(JSON.writeValueAsString(s));
        p.setMts(System.currentTimeMillis());
        p.setUts(p.getMts());
        SystemPropertyDB.getInstance().save(List.of(p));
        loaded = index(s, secrets);
        gate(s.sftpPort);
    }

    private static String random(String alphabet, int n) {
        SecureRandom rng = new SecureRandom();
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(alphabet.charAt(rng.nextInt(alphabet.length())));
        return b.toString();
    }

    /** Creates or changes a connection; an empty secret keeps the saved one. */
    public synchronized Connection saveConnection(JsonNode in) throws Exception {
        State s = copy();
        Map<String, String> secrets = new TreeMap<>(loaded.secrets);
        String id = in.path("id").asText("");
        Connection c = s.connections.stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (c == null) {
            if (!id.isEmpty()) throw new IllegalArgumentException("connection not found");
            c = new Connection();
            c.id = "c" + random("abcdefghijklmnopqrstuvwxyz0123456789", 8);
            s.connections.add(c);
        }
        String type = in.path("type").asText(c.type == null ? "s3" : c.type);
        String secret = in.path("secretKey").asText("");
        if (secret.isBlank()) secret = secrets.get("c:" + c.id);
        if (type.equals("s3")) {
            S3Client.Config check = new S3Client.Config();
            check.endpoint = in.path("endpoint").asText("");
            check.region = in.path("region").asText("");
            check.bucket = in.path("bucket").asText("");
            check.accessKey = in.path("accessKey").asText("");
            check.secretKey = secret;
            String bad = check.validate();
            if (bad != null) throw new IllegalArgumentException(bad);
            c.name = in.path("name").asText("").trim();
            if (c.name.isEmpty()) c.name = check.bucket;
            c.endpoint = check.endpoint;
            c.region = check.region;
            c.bucket = check.bucket;
            c.accessKey = check.accessKey.trim();
        } else if (type.equals("sftp") || type.equals("ftp")) {
            String host = in.path("host").asText("").trim(), user = in.path("user").asText("").trim();
            int port = in.path("port").asInt(0);
            if (port == 0) port = type.equals("sftp") ? 22 : 21;
            if (!host.matches("[A-Za-z0-9]([A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")) throw new IllegalArgumentException("enter the server's host name or address");
            if (port < 1 || port > 65535) throw new IllegalArgumentException("the port is a number from 1 to 65535");
            if (user.isEmpty() || user.length() > 128 || !user.matches("[^\\s:@/]+")) throw new IllegalArgumentException("enter the login name");
            if (type.equals("sftp")) {
                String key = in.path("privateKey").asText("");
                if (key.isBlank()) key = secrets.get("p:" + c.id);
                if (key != null && !key.isBlank()) SftpStore.keys(key);       // refuses what isn't a usable private key
                if ((secret == null || secret.isEmpty()) && (key == null || key.isBlank())) throw new IllegalArgumentException("enter a password or a private key");
                String hostKey = in.path("hostKey").asText("").trim();
                boolean moved = !host.equals(c.host) || port != c.port;
                if (hostKey.isEmpty() && !moved) hostKey = c.hostKey;
                // first save: the key the server shows now is recorded, and shown so it can be compared with the server's own
                if (hostKey == null || hostKey.isEmpty()) hostKey = SftpStore.hostKey(host, port);
                if (!hostKey.matches("SHA256:[A-Za-z0-9+/=]{20,64}")) throw new IllegalArgumentException("the host key looks like SHA256:… (leave it empty to read it from the server)");
                c.hostKey = hostKey;
                if (key != null && !key.isBlank()) secrets.put("p:" + c.id, key);
            } else {
                String tls = in.path("tls").asText(c.tls == null ? "explicit" : c.tls);
                if (!List.of("explicit", "implicit", "none").contains(tls)) throw new IllegalArgumentException("tls is explicit, implicit or none");
                if (tls.equals("none") && !in.path("allowPlain").asBoolean(false) && !"none".equals(c.tls))
                    throw new IllegalArgumentException("plain FTP sends the password and the files unencrypted; confirm it with allowPlain");
                if (secret == null || secret.isEmpty()) throw new IllegalArgumentException("enter the password");
                c.tls = tls;
                c.tlsVerify = !in.has("tlsVerify") ? c.tlsVerify : in.path("tlsVerify").asBoolean(true);
            }
            String path = in.has("path") ? in.path("path").asText("").trim() : c.path == null ? "" : c.path;
            if (path.length() > 1) path = Slashes.trimEnd(path);
            if (!path.matches("[A-Za-z0-9_./-]*") || List.of(path.split("/")).contains("..") || List.of(path.split("/")).contains("."))
                throw new IllegalArgumentException("the folder may contain letters, digits and _ . / -");
            c.path = path;
            c.host = host;
            c.port = port;
            c.user = user;
            c.name = in.path("name").asText("").trim();
            if (c.name.isEmpty()) c.name = host;
        } else if (type.equals("local")) {
            String path = in.path("path").asText("").trim();
            if (path.length() > 1) path = Slashes.trimEnd(path);
            String bad = LocalStore.refuse(path);
            if (bad != null) throw new IllegalArgumentException(bad);
            c.path = path;
            c.name = in.path("name").asText("").trim();
            if (c.name.isEmpty()) c.name = path;
        } else {
            throw new IllegalArgumentException("type is s3, sftp, ftp or local");
        }
        c.type = type;
        if (secret != null && !secret.isEmpty()) secrets.put("c:" + c.id, secret.trim());
        persist(s, secrets);
        return c;
    }

    public synchronized void deleteConnection(String id) throws Exception {
        State s = copy();
        if (s.shares.stream().anyMatch(x -> x.connection.equals(id))) throw new IllegalArgumentException("a share still uses this connection; delete the share first");
        if (!s.connections.removeIf(c -> c.id.equals(id))) throw new IllegalArgumentException("connection not found");
        Map<String, String> secrets = new TreeMap<>(loaded.secrets);
        secrets.remove("c:" + id);
        secrets.remove("p:" + id);
        persist(s, secrets);
    }

    /** Creates a share, or changes the connection and folder of an existing one (found by name). */
    public synchronized Share saveShare(JsonNode in) throws Exception {
        State s = copy();
        String name = in.path("name").asText("").trim(), prefix = Slashes.trim(in.path("prefix").asText("").trim()), conn = in.path("connection").asText("");
        if (!name.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) throw new IllegalArgumentException("the name is 3 to 63 lower-case letters, digits, dots and dashes");
        if (!prefix.matches("[A-Za-z0-9_./-]*") || List.of(prefix.split("/")).stream().anyMatch(x -> x.equals(".") || x.equals("..") || x.isEmpty() && !prefix.isEmpty()))
            throw new IllegalArgumentException("the folder may contain letters, digits and _ . / -");
        if (s.connections.stream().noneMatch(c -> c.id.equals(conn))) throw new IllegalArgumentException("choose a connection");
        Share share = s.shares.stream().filter(x -> x.name.equals(name)).findFirst().orElse(null);
        if (share == null) {
            share = new Share();
            share.name = name;
            s.shares.add(share);
        }
        share.connection = conn;
        share.prefix = prefix;
        persist(s, loaded.secrets);
        return share;
    }

    /** Deletes a share and takes it out of every key. */
    public synchronized void deleteShare(String name) throws Exception {
        State s = copy();
        if (!s.shares.removeIf(x -> x.name.equals(name))) throw new IllegalArgumentException("share not found");
        s.keys.forEach(k -> k.grants.remove(name));
        persist(s, loaded.secrets);
    }

    private static void fill(Key k, JsonNode in, State s) {
        if (in.has("label")) k.label = in.path("label").asText("").trim();
        if (k.label.isEmpty()) throw new IllegalArgumentException("enter a label, such as the partner's name");
        if (in.has("oauthClient")) {
            String c = in.path("oauthClient").asText("").trim();
            if (!c.isEmpty() && com.scaleguard.server.application.ClientInfo.byClientId(c) == null) throw new IllegalArgumentException("OAuth client " + c + " not found");
            if (!c.isEmpty() && s.keys.stream().anyMatch(x -> x != k && c.equals(x.oauthClient))) throw new IllegalArgumentException("that OAuth client already belongs to another partner");
            k.oauthClient = c;
        }
        if (in.has("sftp")) k.sftp = in.path("sftp").asBoolean(false);
        if (in.has("sshKeys")) {
            List<String> keys = new ArrayList<>();
            in.path("sshKeys").forEach(n -> {
                String line = n.asText("").trim();
                if (line.isEmpty()) return;
                SftpGate.publicKey(line);       // refuses what isn't a public key
                keys.add(line);
            });
            if (keys.size() > 20) throw new IllegalArgumentException("at most 20 SSH keys per partner");
            k.sshKeys = keys;
        }
        if (in.has("expires")) k.expires = in.path("expires").asLong(0);
        if (in.has("enabled")) k.enabled = in.path("enabled").asBoolean(true);
        if (in.has("grants")) {
            Map<String, List<String>> grants = new TreeMap<>();
            in.path("grants").fields().forEachRemaining(e -> {
                if (s.shares.stream().noneMatch(x -> x.name.equals(e.getKey()))) throw new IllegalArgumentException("share " + e.getKey() + " not found");
                List<String> rights = new ArrayList<>();
                e.getValue().forEach(r -> {
                    if (!RIGHTS.contains(r.asText())) throw new IllegalArgumentException("rights are " + String.join(", ", RIGHTS));
                    if (!rights.contains(r.asText())) rights.add(r.asText());
                });
                if (!rights.isEmpty()) grants.put(e.getKey(), rights);
            });
            k.grants = grants;
        }
    }

    /** Remembers (or, with null, forgets) what a route pointed at before the storage; returns what was remembered. */
    public synchronized String previousTarget(String sourceId, String target, boolean write) throws Exception {
        String had = loaded.state.previousTargets == null ? null : loaded.state.previousTargets.get(sourceId);
        if (!write) return had;
        State s = copy();
        if (s.previousTargets == null) s.previousTargets = new TreeMap<>();
        if (target == null) s.previousTargets.remove(sourceId);
        else s.previousTargets.put(sourceId, target);
        persist(s, loaded.secrets);
        return had;
    }

    public synchronized void saveSettings(JsonNode in) throws Exception {
        State s = copy();
        int port = in.path("sftpPort").asInt(0);
        if (port < 0 || port > 65535) throw new IllegalArgumentException("the port is a number from 1 to 65535, or 0 for off");
        s.sftpPort = port;
        persist(s, loaded.secrets);
    }

    /** A new key; the secret is in the answer once and never again. */
    public synchronized Map<String, Object> createKey(JsonNode in) throws Exception {
        State s = copy();
        Key k = new Key();
        k.id = "SG" + random("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789", 18);
        k.created = System.currentTimeMillis();
        fill(k, in, s);
        s.keys.add(k);
        byte[] b = new byte[30];
        new SecureRandom().nextBytes(b);
        String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        Map<String, String> secrets = new TreeMap<>(loaded.secrets);
        secrets.put("k:" + k.id, secret);
        persist(s, secrets);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("key", k);
        o.put("secret", secret);
        return o;
    }

    public synchronized Key updateKey(String id, JsonNode in) throws Exception {
        State s = copy();
        Key k = s.keys.stream().filter(x -> x.id.equals(id)).findFirst().orElseThrow(() -> new IllegalArgumentException("key not found"));
        fill(k, in, s);
        persist(s, loaded.secrets);
        return k;
    }

    public synchronized void deleteKey(String id) throws Exception {
        State s = copy();
        if (!s.keys.removeIf(k -> k.id.equals(id))) throw new IllegalArgumentException("key not found");
        Map<String, String> secrets = new TreeMap<>(loaded.secrets);
        secrets.remove("k:" + id);
        persist(s, secrets);
    }
}
