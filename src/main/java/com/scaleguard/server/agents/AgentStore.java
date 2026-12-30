package com.scaleguard.server.agents;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.server.assistant.AssistantSettings;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Control agents (docs/CONTROL_AGENT.md): programs on other machines that connect out to this server and carry out
 * start, stop, restart and status for applications <em>their own configuration</em> names. This server can only name an
 * application and one of those actions; it never sends a command line.
 *
 * Both directions are signed with Ed25519: an agent's messages with the key it made at enrolment (only the public half
 * is known here), instructions with this server's key (which the agent pinned at enrolment). An instruction is for one
 * agent, one application and one action, expires after a minute and is carried out once.
 */
public final class AgentStore {

    static final String PROP = "agents.config";
    static final ObjectMapper JSON = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    public static final List<String> ACTIONS = List.of("start", "stop", "restart", "status");
    static final long TOKEN_MS = 15 * 60_000, INSTRUCTION_MS = 60_000, ONLINE_MS = 20_000, SKEW_MS = 120_000;
    private static final Logger LOG = LoggerFactory.getLogger(AgentStore.class);
    private static final AgentStore INSTANCE = new AgentStore();
    /** DER header of an Ed25519 public key; the 32 key bytes follow. */
    private static final byte[] SPKI = HexFormat.of().parseHex("302a300506032b6570032100");

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Agent {
        public String id = "", name = "", publicKey = "", hostname = "", os = "", version = "";
        public long created;
        public boolean enabled = true;
    }

    /** One instruction and what became of it: also the audit record. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Instruction {
        public String id = "", agentId = "", app = "", action = "", by = "", ip = "";
        /**
         * pending (not fetched yet) → sent (fetched) → running (the agent said it started) → done; or expired (never
         * fetched), lost (fetched, never started) and timeout (started, no answer within the action's own time limit).
         */
        public String state = "pending", output = "";
        public long issued, expires, started, deadline, done;
        public int exitCode = -1;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class State {
        public List<Agent> agents = new ArrayList<>();
        public List<Instruction> log = new ArrayList<>();
        /** This server's signing key (PKCS#8), sealed; and its public half as agents pin it. */
        public String sealed, serverKey;
    }

    /** What an agent said in its last poll; not saved. */
    static final class Live {
        volatile long seen;
        volatile List<Map<String, Object>> apps = List.of();
        final Set<String> nonces = new LinkedHashSet<>();
    }

    private record Token(String name, long expires) {}

    private volatile State state;
    private volatile PrivateKey signer;
    private final Map<String, Live> live = new ConcurrentHashMap<>();
    private final Map<String, Token> tokens = new ConcurrentHashMap<>();       // SHA-256 of the token → what it is for

    private AgentStore() {}

    public static AgentStore get() {
        if (INSTANCE.state == null) INSTANCE.reload();
        return INSTANCE;
    }

    public synchronized void reload() {
        State s = new State();
        PrivateKey key = null;
        try {
            for (SystemProperty p : SystemPropertyDB.getInstance().readAll()) {
                if (!PROP.equals(p.getId()) || p.getValue() == null) continue;
                s = JSON.readValue(p.getValue(), State.class);
                if (s.sealed != null) key = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(AssistantSettings.decrypt(s.sealed))));
            }
        } catch (Exception e) {
            // sealed with a key made from the admin password: after a password change the signing key is gone and agents must enrol again
            LOG.error("Control agents: this server's signing key can't be read ({}). Agents have to be enrolled again.", e.getMessage());
            s.sealed = null;
            s.serverKey = null;
        }
        state = s;
        signer = key;
    }

    public State state() {
        return state;
    }

    private State copy() {
        return JSON.convertValue(state, State.class);
    }

    private void persist(State s) throws Exception {
        long old = System.currentTimeMillis() - 90L * 24 * 3600_000;
        s.log.removeIf(i -> i.issued < old);        // the record of what was done is kept 90 days, at most 300 entries
        while (s.log.size() > 300) s.log.remove(0);
        SystemProperty p = new SystemProperty();
        p.setId(PROP);
        p.setName(PROP);
        p.setGroupname("agents");
        p.setValue(JSON.writeValueAsString(s));
        p.setMts(System.currentTimeMillis());
        p.setUts(p.getMts());
        SystemPropertyDB.getInstance().save(List.of(p));
        state = s;
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    /** Makes this server's signing key the first time one is needed. */
    private synchronized void ensureKey(State s) throws Exception {
        if (signer != null && s.serverKey != null) return;
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] spki = kp.getPublic().getEncoded();
        s.serverKey = Base64.getEncoder().encodeToString(java.util.Arrays.copyOfRange(spki, spki.length - 32, spki.length));
        s.sealed = AssistantSettings.encrypt(Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()));
        signer = kp.getPrivate();
    }

    static PublicKey publicKey(String raw32) throws Exception {
        byte[] raw = Base64.getDecoder().decode(raw32);
        if (raw.length != 32) throw new IllegalArgumentException("not an Ed25519 public key");
        byte[] spki = new byte[SPKI.length + 32];
        System.arraycopy(SPKI, 0, spki, 0, SPKI.length);
        System.arraycopy(raw, 0, spki, SPKI.length, 32);
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));
    }

    /** The exact bytes of an instruction that are signed here and checked by the agent. */
    static String signed(Instruction i) {
        return i.id + "\n" + i.agentId + "\n" + i.app + "\n" + i.action + "\n" + i.expires;
    }

    private String sign(Instruction i) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(signer);
        s.update(signed(i).getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(s.sign());
    }

    // ------------------------------------------------------------------ admin side

    /** What an agent is told to expect of this server's key at enrolment ("sha256:…"), so a look-alike server is refused. */
    public synchronized String fingerprint() throws Exception {
        if (state.serverKey == null || signer == null) {
            State s = copy();
            ensureKey(s);
            persist(s);
        }
        return "sha256:" + Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(state.serverKey)));
    }

    /** How often agents should ask, in milliseconds: every few seconds for a handful, slower as there are more, so a restart of this server is not met by all of them at once. */
    int pace(boolean busy) {
        if (busy) return 1000;
        return Math.min(30_000, Math.max(3000, state.agents.size() * 60));
    }

    private static final java.util.concurrent.atomic.AtomicLong REJECTED = new java.util.concurrent.atomic.AtomicLong(), REJECT_WINDOW = new java.util.concurrent.atomic.AtomicLong();

    /** Refused messages are worth seeing, but must not fill the log when someone hammers the endpoint: ten a minute. */
    static void rejected(String what, String why) {
        long minute = System.currentTimeMillis() / 60_000;
        if (REJECT_WINDOW.getAndSet(minute) != minute) REJECTED.set(0);
        if (REJECTED.incrementAndGet() <= 10) LOG.warn("Control agents: refused {} ({})", what, why);
    }

    /** A one-time enrolment token for a new agent, valid for 15 minutes. Only its hash is kept. */
    public synchronized String newToken(String name) throws Exception {
        name = name == null ? "" : name.trim();
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9 ._-]{0,62}")) throw new IllegalArgumentException("give the agent a name: letters, digits, spaces and . _ -");
        long now = System.currentTimeMillis();
        tokens.values().removeIf(t -> t.expires < now);
        if (tokens.size() >= 50) throw new IllegalArgumentException("too many enrolment tokens waiting; let some expire");
        String token = random(32);
        tokens.put(sha256(token), new Token(name, now + TOKEN_MS));
        return token;
    }

    public synchronized void update(String id, JsonNode in) throws Exception {
        State s = copy();
        Agent a = s.agents.stream().filter(x -> x.id.equals(id)).findFirst().orElseThrow(() -> new IllegalArgumentException("agent not found"));
        if (in.has("enabled")) a.enabled = in.path("enabled").asBoolean(true);
        persist(s);
    }

    public synchronized void delete(String id) throws Exception {
        State s = copy();
        if (!s.agents.removeIf(a -> a.id.equals(id))) throw new IllegalArgumentException("agent not found");
        live.remove(id);
        persist(s);
    }

    boolean online(String id) {
        Live l = live.get(id);
        return l != null && System.currentTimeMillis() - l.seen < ONLINE_MS;
    }

    Live live(String id) {
        return live.get(id);
    }

    /** Queues one action for one application of one agent. Only what the agent itself offers can be asked for. */
    public synchronized Instruction instruct(String agentId, String app, String action, String by, String ip) throws Exception {
        State s = copy();
        Agent a = s.agents.stream().filter(x -> x.id.equals(agentId)).findFirst().orElseThrow(() -> new IllegalArgumentException("agent not found"));
        if (!a.enabled) throw new IllegalArgumentException("this agent is switched off");
        if (!online(agentId)) throw new IllegalArgumentException("the agent is not connected");
        if (!ACTIONS.contains(action)) throw new IllegalArgumentException("actions are " + String.join(", ", ACTIONS));
        boolean offered = live.get(agentId).apps.stream().anyMatch(m -> app.equals(m.get("name")) && m.get("actions") instanceof List<?> l && l.contains(action));
        if (!offered) throw new IllegalArgumentException("the agent does not offer " + action + " for " + app);
        long now = System.currentTimeMillis();
        expire(s, now);
        if (s.log.stream().anyMatch(i -> i.agentId.equals(agentId) && i.app.equals(app) && (i.state.equals("pending") || i.state.equals("sent") || i.state.equals("running"))))
            throw new IllegalArgumentException("an action for " + app + " is still running");
        ensureKey(s);
        Instruction i = new Instruction();
        i.id = "in_" + random(12);
        i.agentId = agentId;
        i.app = app;
        i.action = action;
        i.by = by == null ? "" : by;
        i.ip = ip == null ? "" : ip;
        i.issued = now;
        i.expires = now + INSTRUCTION_MS;
        s.log.add(i);
        persist(s);
        return i;
    }

    /** Brings instruction states up to date when nobody is calling in (the page asks, the agents are gone). */
    public synchronized void sweep() {
        State s = copy();
        try {
            if (expire(s, System.currentTimeMillis())) persist(s);
        } catch (Exception e) {
            LOG.debug("Control agents: could not save instruction states: {}", e.toString());
        }
    }

    private static boolean expire(State s, long now) {
        boolean changed = false;
        for (Instruction i : s.log) {
            String to = i.state.equals("pending") && i.expires < now ? "expired"
                    : i.state.equals("sent") && i.expires + 30_000 < now ? "lost"                  // fetched, but the agent never said it started
                    : i.state.equals("running") && i.deadline > 0 && i.deadline < now ? "timeout"  // started, no answer in the action's own time plus a margin
                    : null;
            if (to != null) {
                i.state = to;
                i.done = now;
                changed = true;
            }
        }
        return changed;
    }

    // ------------------------------------------------------------------ agent side

    /** A new agent hands in its one-time token and the public half of the key it just made. */
    public synchronized Map<String, Object> enroll(JsonNode in) throws Exception {
        Token t = tokens.remove(sha256(in.path("token").asText("")));       // gone whether or not the rest is right: one try per token
        if (t == null || t.expires < System.currentTimeMillis()) {
            rejected("an enrolment", "token unknown, used or expired");
            throw new SecurityException("the enrolment token is not valid (they work once, for 15 minutes)");
        }
        String key = in.path("publicKey").asText("");
        publicKey(key);
        State s = copy();
        ensureKey(s);
        Agent a = new Agent();
        a.id = "ag_" + random(9);
        a.name = t.name;
        a.publicKey = key;
        a.hostname = clean(in.path("hostname").asText(""), 120);
        a.os = clean(in.path("os").asText(""), 40);
        a.version = clean(in.path("version").asText(""), 40);
        a.created = System.currentTimeMillis();
        s.agents.add(a);
        persist(s);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("agentId", a.id);
        o.put("serverKey", s.serverKey);
        return o;
    }

    static String clean(String s, int max) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length() && b.length() < max; i++) {
            char ch = s.charAt(i);
            b.append(ch == '\n' || ch == '\t' || ch >= 0x20 && ch != 0x7f ? ch : ' ');
        }
        return b.toString();
    }

    /**
     * The agent behind a signed message, or SecurityException: unknown or switched-off agent, wrong signature, a clock too
     * far off, or a message seen before.
     */
    public Agent verify(String payload, String sig) throws Exception {
        JsonNode p = JSON.readTree(payload);
        String id = p.path("agentId").asText("");
        Agent a = state.agents.stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (a == null || !a.enabled) {
            rejected("a message for " + clean(id, 40), a == null ? "no such agent" : "agent switched off");
            throw new SecurityException("unknown agent");
        }
        Signature v = Signature.getInstance("Ed25519");
        v.initVerify(publicKey(a.publicKey));
        v.update(payload.getBytes(StandardCharsets.UTF_8));
        boolean ok;
        try {
            ok = v.verify(Base64.getDecoder().decode(sig));
        } catch (RuntimeException | java.security.SignatureException e) {
            ok = false;
        }
        if (!ok) {
            rejected("a message for " + a.name, "signature is not this agent's");
            throw new SecurityException("bad signature");
        }
        if (Math.abs(System.currentTimeMillis() - p.path("ts").asLong(0)) > SKEW_MS) {
            rejected("a message from " + a.name, "its time is more than two minutes off: check the machine's clock");
            throw new SecurityException("the agent's clock is too far off");
        }
        String nonce = p.path("nonce").asText("");
        Live l = live.computeIfAbsent(id, k -> new Live());
        synchronized (l.nonces) {
            if (nonce.length() < 16 || !l.nonces.add(nonce)) {
                rejected("a message from " + a.name, "sent twice");
                throw new SecurityException("message repeated");
            }
            // everything older than the allowed clock difference is refused by its time, so this many is plenty
            while (l.nonces.size() > 2000) l.nonces.remove(l.nonces.iterator().next());
        }
        return a;
    }

    /** The agent reports what it manages and how each is doing, and collects what it should do. */
    public synchronized Map<String, Object> poll(Agent a, JsonNode p) throws Exception {
        Live l = live.computeIfAbsent(a.id, k -> new Live());
        l.seen = System.currentTimeMillis();
        List<Map<String, Object>> apps = new ArrayList<>();
        for (JsonNode n : p.path("apps")) {
            String name = n.path("name").asText("");
            if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}") || apps.size() >= 100) continue;
            List<String> actions = new ArrayList<>();
            n.path("actions").forEach(x -> { if (ACTIONS.contains(x.asText()) && !actions.contains(x.asText())) actions.add(x.asText()); });
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("actions", actions);
            m.put("status", clean(n.path("status").asText(""), 200));
            m.put("running", n.path("running").isBoolean() ? n.path("running").asBoolean() : null);
            m.put("timeout", Math.max(1, Math.min(3600, n.path("timeout").asInt(60))));
            apps.add(m);
        }
        l.apps = apps;
        long now = System.currentTimeMillis();
        State s = copy();
        boolean changed = false, busy = false;
        // what the agent says it has started
        for (JsonNode r : p.path("running")) {
            for (Instruction i : s.log) {
                if (!i.id.equals(r.asText()) || !i.agentId.equals(a.id) || !(i.state.equals("sent") || i.state.equals("pending"))) continue;
                int limit = apps.stream().filter(m -> i.app.equals(m.get("name"))).map(m -> (Integer) m.get("timeout")).findFirst().orElse(60);
                i.state = "running";
                i.started = now;
                i.deadline = now + limit * 1000L + 30_000;
                changed = true;
            }
        }
        changed |= expire(s, now);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Instruction i : s.log) {
            if (i.agentId.equals(a.id) && (i.state.equals("pending") || i.state.equals("sent") || i.state.equals("running"))) busy = true;
            if (!i.agentId.equals(a.id) || i.expires < now || !(i.state.equals("pending") || i.state.equals("sent"))) continue;
            if (i.state.equals("pending")) {
                i.state = "sent";
                changed = true;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i.id);
            m.put("agentId", i.agentId);
            m.put("app", i.app);
            m.put("action", i.action);
            m.put("expires", i.expires);
            m.put("sig", sign(i));
            out.add(m);
        }
        if (changed) persist(s);
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("instructions", out);
        answer.put("next", pace(busy));
        return answer;
    }

    public synchronized void result(Agent a, JsonNode p) throws Exception {
        State s = copy();
        Instruction i = s.log.stream().filter(x -> x.id.equals(p.path("id").asText("")) && x.agentId.equals(a.id)).findFirst().orElse(null);
        if (i == null || i.state.equals("done")) return;
        if (i.started == 0) i.started = i.issued;
        i.state = "done";
        i.done = System.currentTimeMillis();
        i.exitCode = p.path("exitCode").asInt(-1);
        i.output = clean(p.path("output").asText(""), 8000);
        persist(s);
    }
}
