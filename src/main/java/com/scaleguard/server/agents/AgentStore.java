package com.scaleguard.server.agents;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.router.HostGroup;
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
        /**
         * Changing the agent's key: {@code rotate} = an admin asked and the agent has not answered yet; {@code nextKey} =
         * the key the agent offered, signed with its current one. Both keys are accepted until a message signed with the
         * new one arrives; from then on only the new one is ({@code keyChanged} says when).
         */
        public boolean rotate;
        /**
         * False for an agent that enrolled while new agents need approval and has not been approved: it may call in (so
         * it can be seen), but is sent nothing and is given no tunnel. Agents from before this existed are approved.
         */
        public boolean approved = true;
        public String nextKey = "";
        public long keyChanged;
        /** Where the machine is (a site, a network, a region), as an admin named it: copies are spread over these. */
        public String zone = "";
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
        /** An admin asked for it to be stopped; the agent is told with its next call. */
        public boolean cancel;
    }

    /** One machine of a group. {@code address} is where its copy listens, as an admin approved it (what the agent says is only a suggestion). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Member {
        public String agentId = "", address = "", hostId = "";
        /** The application's name on that machine when it differs from the group's: one of several copies there ("shop.9001"). */
        public String app = "";
        /** When a copy being taken out may be stopped at the latest; 0 = not being taken out. */
        public long drainUntil, drainFrom;
        /** In a rolling restart: "" (not its turn), drain, wait. */
        public String rolling = "";
        /** Requests reach the copy through its agent ({@link AgentTunnels}) instead of {@code address}. */
        public boolean tunnel;
        /** The loopback port of this server's end of the tunnel: kept, so every node and every restart uses the same one. */
        public int tunnelPort;
        /** Where the tunnelled application listens on its own machine, as its agent said: used only to put its redirects right. */
        public String origin = "";
        /** When this copy was last restarted for not answering. */
        public long healed;
        /** The Host header the application asked for in its apps.json; empty = the visitor's. */
        public String hostHeader = "";

        /** What tells this member from the others: the machine, and the copy on it when it has several. */
        String key() {
            return app.isEmpty() ? agentId : agentId + "/" + app;
        }
    }

    static String app(Group g, Member m) {
        return m.app.isEmpty() ? g.app : m.app;
    }

    /** Whether the number of copies follows a measurement. */
    static boolean auto(Group g) {
        return g.autoTarget > 0 || g.autoCpu > 0 || g.autoMem > 0;
    }

    /** An application wanted on several machines. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Group {
        public String app = "", hostGroup = "", note = "";
        public int count = 1;
        public boolean paused;
        /** Scaling by load: keep each copy at or under autoTarget requests in progress, with autoMin..autoMax copies. autoTarget 0 = off. */
        public int autoMin, autoMax, autoTarget;
        /** Also (or instead): keep the machines that run a copy at or under this CPU / memory percentage. 0 = off. */
        public int autoCpu, autoMem;
        /** Restart a copy that runs but has not passed its health check for this many seconds; 0 = off. {@code healedAt}: the last such restart. */
        public int heal;
        public long healedAt;
        public List<Member> members = new ArrayList<>();
        /** Agents still to be restarted in a rolling restart, in order. */
        public List<String> rolling = new ArrayList<>();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class State {
        public List<Group> groups = new ArrayList<>();
        public List<Agent> agents = new ArrayList<>();
        public List<Instruction> log = new ArrayList<>();
        /** New agents wait for an admin's approval before anything is sent to them. Off unless switched on. */
        public boolean approval;
        /** This server's signing key (PKCS#8), sealed; and its public half as agents pin it. */
        public String sealed, serverKey;
    }

    /** What an agent said in its last poll; not saved. */
    static final class Live {
        volatile long seen;
        volatile List<Map<String, Object>> apps = List.of();
        /** The machine's CPU (percent), memory and disk (bytes), as last reported. */
        volatile Map<String, Object> metrics = Map.of();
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

    // ------------------------------------------------------------------ changing an agent's key

    private static boolean signed(String key, byte[] message, String sig) {
        try {
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(publicKey(key));
            v.update(message);
            return v.verify(Base64.getDecoder().decode(sig));
        } catch (Exception e) {
            return false;
        }
    }

    /** Which of an agent's keys signed a message: "current", "next" (the one it is changing to), or null for neither. */
    static String signedBy(String payload, String sig, String current, String next) {
        byte[] message = payload.getBytes(StandardCharsets.UTF_8);
        if (signed(current, message, sig)) return "current";
        return next != null && !next.isEmpty() && signed(next, message, sig) ? "next" : null;
    }

    /** What an agent signs with its new key to show it holds it: its id and the new public key. */
    static boolean holds(String agentId, String newKey, String proof) {
        return signed(newKey, (agentId + "\n" + newKey).getBytes(StandardCharsets.UTF_8), proof);
    }

    /** Whether anything may be sent to this agent: false only while it waits for approval. */
    boolean approved(String id) {
        return state.agents.stream().noneMatch(a -> a.id.equals(id) && !a.approved);
    }

    /** Whether new agents have to be approved. */
    public synchronized void setApproval(boolean on) throws Exception {
        State s = copy();
        s.approval = on;
        persist(s);
    }

    /**
     * An admin stops an action. One that was not collected yet is simply withdrawn; one the agent has is stopped by the
     * agent when it next calls (it ends the command and reports). Asking twice, or for one that is over, changes nothing.
     */
    public synchronized void cancel(String instructionId) throws Exception {
        State s = copy();
        Instruction i = s.log.stream().filter(x -> x.id.equals(instructionId)).findFirst().orElseThrow(() -> new IllegalArgumentException("action not found"));
        if (!(i.state.equals("pending") || i.state.equals("sent") || i.state.equals("running")) || i.cancel) return;
        i.cancel = true;
        expire(s, System.currentTimeMillis());
        persist(s);
    }

    /** An admin asks an agent to change its key. The agent is told with its next call; nothing changes until it answers. */
    public synchronized void requestRotation(String id) throws Exception {
        State s = copy();
        Agent a = s.agents.stream().filter(x -> x.id.equals(id)).findFirst().orElseThrow(() -> new IllegalArgumentException("agent not found"));
        if (!a.enabled) throw new IllegalArgumentException("this agent is switched off");
        a.rotate = true;
        persist(s);
    }

    /**
     * The agent offers a new key, in a message signed with its current one, and shows it holds the new one. The current
     * key keeps working: if the agent never gets to use the new one (it crashed, the answer was lost), nothing is broken.
     */
    public synchronized void offerKey(Agent who, JsonNode p) throws Exception {
        String key = p.path("newKey").asText("");
        publicKey(key);
        State s = copy();
        Agent a = s.agents.stream().filter(x -> x.id.equals(who.id)).findFirst().orElseThrow(() -> new SecurityException("unknown agent"));
        if (key.equals(a.publicKey)) return;                    // it is already its key: said twice
        if (!holds(a.id, key, p.path("proof").asText(""))) {
            rejected("a new key from " + a.name, "it does not hold that key");
            throw new SecurityException("not accepted");
        }
        a.nextKey = key;
        a.rotate = false;
        persist(s);
    }

    /** The first message signed with the new key: it is the agent's key from now on, and the old one is refused. */
    private synchronized Agent adopt(String id) throws Exception {
        State s = copy();
        Agent a = s.agents.stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (a == null || a.nextKey.isEmpty()) return a;
        a.publicKey = a.nextKey;
        a.nextKey = "";
        a.rotate = false;
        a.keyChanged = System.currentTimeMillis();
        persist(s);
        AgentTunnels.drop(id);          // connections opened with the old key are closed; the agent opens new ones
        LOG.info("Control agents: {} now uses its new key", a.name);
        return a;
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
        // switched off: what it still holds open is closed now, not when it next calls
        if (!a.enabled) {
            AgentTunnels.drop(id);
            Live l = live.get(id);
            if (l != null) l.seen = 0;      // not connected as far as anything here is concerned: its backends go out of rotation on the next pass
        }
        if (in.has("zone")) a.zone = clean(in.path("zone").asText("").trim(), 40);
        if (in.path("approved").asBoolean(false)) a.approved = true;       // one way: to take it back, switch the agent off or remove it
        persist(s);
    }

    public synchronized void delete(String id) throws Exception {
        State s = copy();
        if (!s.agents.removeIf(a -> a.id.equals(id))) throw new IllegalArgumentException("agent not found");
        live.remove(id);
        AgentTunnels.drop(id);
        for (Group g : s.groups) {
            g.members.removeIf(m -> {
                if (!m.agentId.equals(id)) return false;
                AppGroups.removeBackend(m.hostId);
                return true;
            });
            g.count = Math.min(g.count, g.members.size());
        }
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
        if (!a.approved) throw new IllegalArgumentException("this agent is waiting for approval");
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

    // ------------------------------------------------------------------ application groups

    /** Creates a group or changes one (found by its application name). */
    public synchronized void saveGroup(JsonNode in) throws Exception {
        State s = copy();
        String app = in.path("app").asText("");
        if (!app.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}")) throw new IllegalArgumentException("choose an application");
        Group g = s.groups.stream().filter(x -> x.app.equals(app)).findFirst().orElse(null);
        if (g == null) {
            g = new Group();
            g.app = app;
            s.groups.add(g);
        }
        String newRoute = in.path("newRoute").asText("").trim();
        if (in.has("hostGroup") || !newRoute.isEmpty()) {
            // a new address for the application: a route of that name, whose backends are the copies
            String hg = newRoute.isEmpty() ? in.path("hostGroup").asText("").trim() : AppGroups.newRoute(app, newRoute);
            // only the backends of a route that exists: a group can't create backends somewhere of its own choosing
            if (!hg.isEmpty() && com.scaleguard.server.http.router.RouteTable.getInstance().getTargetSystems().values().stream().noneMatch(t -> hg.equals(t.getHostGroupId())))
                throw new IllegalArgumentException("no route uses the backends \"" + hg + "\"");
            if (!hg.equals(g.hostGroup)) for (Member m : g.members) {      // its backends belonged to the old host group
                AppGroups.removeBackend(m.hostId);
                m.hostId = "";
            }
            g.hostGroup = hg;
        }
        if (in.has("paused")) g.paused = in.path("paused").asBoolean(false);
        if (in.has("members")) {
            List<Member> members = new ArrayList<>();
            for (JsonNode n : in.path("members")) {
                String id = n.path("agentId").asText(""), address = n.path("address").asText("").trim(), on = n.path("app").asText("");
                String as = on.equals(app) ? "" : on;
                if (!as.isEmpty() && !as.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}")) throw new IllegalArgumentException("that is not an application name");
                if (s.agents.stream().noneMatch(a -> a.id.equals(id))) throw new IllegalArgumentException("agent " + id + " not found");
                if (!address.isEmpty() && !address.matches("[A-Za-z0-9.-]{1,200}:\\d{1,5}")) throw new IllegalArgumentException("an address looks like 10.0.0.5:8080");
                if (members.stream().anyMatch(m -> m.agentId.equals(id) && m.app.equals(as))) continue;
                Member m = g.members.stream().filter(x -> x.agentId.equals(id) && x.app.equals(as)).findFirst().orElseGet(Member::new);
                m.agentId = id;
                m.app = as;
                m.address = address;
                m.tunnel = n.path("tunnel").asBoolean(false);
                members.add(m);
            }
            for (Member old : g.members) if (members.stream().noneMatch(m -> m.key().equals(old.key()))) AppGroups.removeBackend(old.hostId);
            g.members = members;
        }
        if (in.has("heal")) {
            g.heal = in.path("heal").asInt(0);
            if (g.heal != 0 && (g.heal < 10 || g.heal > 3600)) throw new IllegalArgumentException("a copy is restarted after 10 to 3600 seconds of not answering, or 0 for never");
        }
        if (in.has("count")) g.count = in.path("count").asInt(1);
        if (in.has("auto")) {
            JsonNode a = in.path("auto");
            g.autoTarget = a.path("target").asInt(0);
            g.autoCpu = a.path("cpu").asInt(0);
            g.autoMem = a.path("memory").asInt(0);
            g.autoMin = a.path("min").asInt(1);
            g.autoMax = a.path("max").asInt(g.members.size());
            AppGroups.LOW_SINCE.remove(g.app);
        }
        if (g.autoTarget != 0 || auto(g)) {
            if (g.autoCpu < 0 || g.autoCpu > 100 || g.autoMem < 0 || g.autoMem > 100) throw new IllegalArgumentException("CPU and memory are percentages: 1 to 100, or 0 for off");
            if (g.autoTarget == 0) { /* by CPU or memory only: no route needed */ } else
            if (g.hostGroup.isEmpty()) throw new IllegalArgumentException("scaling by load needs the route whose requests are counted: choose one under Send requests through");
            if (g.autoTarget != 0 && (g.autoTarget < 1 || g.autoTarget > 100_000)) throw new IllegalArgumentException("the load per copy is 1 to 100000 requests in progress");
            if (g.autoMin < 0 || g.autoMin > g.autoMax || g.autoMax > g.members.size()) throw new IllegalArgumentException("the fewest and most copies are 0 to " + g.members.size() + ", fewest first");
            g.count = Math.max(g.autoMin, Math.min(g.autoMax, g.count));
        }
        if (g.count < 0 || g.count > g.members.size()) throw new IllegalArgumentException("the number of copies is 0 to " + g.members.size() + " (one per machine in the group)");
        persist(s);
    }

    public synchronized void deleteGroup(String app) throws Exception {
        State s = copy();
        Group g = s.groups.stream().filter(x -> x.app.equals(app)).findFirst().orElseThrow(() -> new IllegalArgumentException("group not found"));
        g.members.forEach(m -> AppGroups.removeBackend(m.hostId));
        s.groups.remove(g);
        persist(s);
    }

    /** Restarts the running copies one machine after another, each taken out of the load balancer first. */
    public synchronized void rollingRestart(String app) throws Exception {
        State s = copy();
        Group g = s.groups.stream().filter(x -> x.app.equals(app)).findFirst().orElseThrow(() -> new IllegalArgumentException("group not found"));
        if (!g.rolling.isEmpty()) throw new IllegalArgumentException("a rolling restart is already under way");
        for (Member m : g.members) if (online(m.agentId) && running(m.agentId, app(g, m))) g.rolling.add(m.key());
        if (g.rolling.isEmpty()) throw new IllegalArgumentException("no copy is running");
        persist(s);
    }

    private Map<String, Object> offered(String agentId, String app) {
        Live l = live.get(agentId);
        if (l == null) return null;
        return l.apps.stream().filter(m -> app.equals(m.get("name"))).findFirst().orElse(null);
    }

    boolean running(String agentId, String app) {
        Map<String, Object> o = offered(agentId, app);
        return o != null && Boolean.TRUE.equals(o.get("running"));
    }

    private static boolean can(Map<String, Object> o, String action) {
        return o != null && o.get("actions") instanceof List<?> l && l.contains(action);
    }

    /** Reads the requests in progress of every group that scales by load. Cheap, and safe to call from any node. */
    void sampleLoad() {
        for (Group g : state.groups) {
            if (g.autoTarget == 0) continue;
            int open = 0;
            for (Member m : g.members) open += Math.max(0, AppGroups.open(m.hostId));
            AppGroups.sample(g.app, open + (int) AppGroups.elsewhere("open", g.app));
        }
    }

    /** Moves the wanted number of copies with the load. Not while most machines are silent: then nothing is known. */
    private void autoscale(Group g, long now) {
        if (!auto(g) || !g.rolling.isEmpty() || (g.autoTarget > 0 && g.hostGroup.isEmpty())) return;
        long online = g.members.stream().filter(m -> online(m.agentId)).count();
        if (g.members.size() >= 2 && online * 2 < g.members.size()) return;
        double load = AppGroups.LOAD.getOrDefault(g.app, 0.0), cpu = 0, mem = 0;
        int running = 0, cpus = 0, mems = 0;
        for (Member m : g.members) {
            if (!online(m.agentId) || !running(m.agentId, app(g, m))) continue;
            running++;
            Map<String, Object> mt = live.get(m.agentId).metrics;
            if (mt.get("cpu") instanceof Number n) {
                cpu += n.doubleValue();
                cpus++;
            }
            if (mt.get("memUsed") instanceof Number u && mt.get("memTotal") instanceof Number t && t.doubleValue() > 0) {
                mem += 100 * u.doubleValue() / t.doubleValue();
                mems++;
            }
        }
        // a request arrived while nothing runs: one copy, at once
        boolean woken = g.count == 0 && AppGroups.woken(g.hostGroup, now);
        int ask = AppGroups.need(load, g.autoTarget, running, cpus == 0 ? 0 : cpu / cpus, g.autoCpu, mems == 0 ? 0 : mem / mems, g.autoMem, woken);
        // the last copy stays while the application is in use at all, however short its requests are
        long served = 0;
        for (Member m : g.members) served += AppGroups.served(m.hostId);
        served += AppGroups.elsewhere("served", g.app);
        if (AppGroups.used(g.app, served, now, AppGroups.DOWN_MS) && g.count > 0) ask = Math.max(ask, 1);
        int need = AppGroups.next(ask, g.autoMin, g.autoMax, g.count, 1, 1);     // what is asked for now, the wait aside
        if (need >= g.count) AppGroups.LOW_SINCE.remove(g.app);
        long since = need < g.count ? AppGroups.LOW_SINCE.computeIfAbsent(g.app, k -> now) : now;
        int next = AppGroups.next(ask, g.autoMin, g.autoMax, g.count, now - since, AppGroups.DOWN_MS);
        if (next == g.count) return;
        LOG.info("Application group {}: {} -> {} copies ({} requests in progress, CPU {}%, memory {}%{})", g.app, g.count, next, Math.round(load * 10) / 10.0,
                cpus == 0 ? "?" : Math.round(cpu / cpus), mems == 0 ? "?" : Math.round(mem / mems), woken ? ", woken by a request" : "");
        g.count = next;
        AppGroups.LOW_SINCE.remove(g.app);
    }

    /**
     * On a node that does not keep the agents, every few seconds: listen for the tunnelled applications and pass their
     * connections to the master, hold requests for applications that sleep, and tell the master what this node's proxy
     * sees (requests in progress and answered per application, and routes it was asked to wake).
     */
    void follow() {
        State s = state;
        Set<String> tunnels = new java.util.HashSet<>(), sleeping = new java.util.HashSet<>();
        Map<String, Object> open = new LinkedHashMap<>(), served = new LinkedHashMap<>();
        for (Group g : s.groups) {
            if (g.hostGroup.isEmpty()) continue;
            boolean serving = false;
            long o = 0, v = 0;
            for (Member m : g.members) {
                HostGroup h = AppGroups.host(m.hostId);
                serving |= h != null && h.isActive();
                o += Math.max(0, AppGroups.open(m.hostId));
                v += AppGroups.served(m.hostId);
                if (!m.tunnel || m.tunnelPort == 0) continue;
                tunnels.add(AgentTunnels.key(m.agentId, app(g, m)));
                try {
                    AgentTunnels.relay(m.agentId, app(g, m), m.tunnelPort);
                    AgentTunnels.origin(m.agentId, app(g, m), m.origin, m.hostHeader);
                } catch (Exception e) {
                    LOG.debug("Agent tunnel for {}: port {} can't be used on this node: {}", app(g, m), m.tunnelPort, e.toString());
                }
            }
            if (auto(g) && g.autoMin == 0 && !g.paused && !serving) sleeping.add(g.hostGroup);
            if (auto(g)) {
                open.put(g.app, o);
                served.put(g.app, v);
            }
        }
        AgentTunnels.keep(tunnels);
        AppGroups.sleeping(sleeping);
        if (open.isEmpty()) return;
        Map<String, Object> said = new LinkedHashMap<>();
        said.put("open", open);
        said.put("served", served);
        said.put("woken", AppGroups.wokenHere(System.currentTimeMillis()));
        com.scaleguard.server.cluster.MasterRouter.callMaster("agentlink", Map.of("op", "load", "node", com.scaleguard.server.cluster.ClusterManager.get().node(), "body", said));
    }

    /** One pass over every group: at most one step each. Called every few seconds on the node that keeps the agents. */
    public synchronized void reconcile() throws Exception {
        if (state.groups.isEmpty()) {
            AppGroups.sleeping(Set.of());
            AgentTunnels.keep(Set.of());
            return;
        }
        Set<String> tunnels = new java.util.HashSet<>(), sleeping = new java.util.HashSet<>();
        State s = copy();
        long now = System.currentTimeMillis();
        boolean changed = expire(s, now);
        int logged = s.log.size();
        for (Group g : s.groups) {
            String before = AgentStore.JSON.writeValueAsString(g);
            if (!g.paused) autoscale(g, now);
            if (!g.paused) step(s, g, now);
            else g.note = "Paused: nothing is started or stopped.";
            // the load balancer follows: a backend is on only while its copy runs and is not being taken out
            boolean serving = false;
            if (!g.hostGroup.isEmpty()) for (Member m : g.members) {
                if (m.tunnel) tunnels.add(AgentTunnels.key(m.agentId, app(g, m)));
                // through the agent, the backend is this server's own end of the tunnel
                String address = m.tunnel ? AgentTunnels.address(m.agentId, app(g, m), m.tunnelPort) : m.address;
                if (m.tunnel) {
                    m.tunnelPort = Integer.parseInt(address.substring(address.lastIndexOf(':') + 1));
                    Map<String, Object> o = offered(m.agentId, app(g, m));
                    if (o != null && o.get("address") instanceof String own && !own.isEmpty()) m.origin = own;
                    if (o != null) m.hostHeader = o.get("hostHeader") instanceof String h ? h : "";
                    AgentTunnels.origin(m.agentId, app(g, m), m.origin, m.hostHeader);
                }
                if (address.isEmpty()) continue;
                boolean on = online(m.agentId) && approved(m.agentId) && running(m.agentId, app(g, m)) && m.drainUntil == 0 && m.rolling.isEmpty();
                // a copy that was just started joins only once it takes a connection: "running" comes before "listening"
                HostGroup h = AppGroups.host(m.hostId);
                if (on && (h == null || !h.isActive()) && !(m.tunnel ? AgentTunnels.ready(m.agentId, app(g, m)) : AppGroups.accepts(address))) on = false;
                m.hostId = AppGroups.backend(g.hostGroup, m.hostId, address, on);
                serving |= on;
            }
            // may go down to no copies: while none serves, a request is held and wakes it (AppGroups.asleep)
            if (auto(g) && g.autoMin == 0 && !g.paused && !g.hostGroup.isEmpty() && !serving) sleeping.add(g.hostGroup);
            changed |= !before.equals(AgentStore.JSON.writeValueAsString(g));
        }
        AgentTunnels.keep(tunnels);
        AppGroups.sleeping(sleeping);
        if (changed || s.log.size() != logged) persist(s);
    }

    private void step(State s, Group g, long now) {
        List<AppGroups.View> views = new ArrayList<>();
        for (Member m : g.members) {
            Map<String, Object> o = offered(m.agentId, app(g, m));
            boolean busy = s.log.stream().anyMatch(i -> i.agentId.equals(m.agentId) && i.app.equals(app(g, m)) && (i.state.equals("pending") || i.state.equals("sent") || i.state.equals("running")));
            // a machine where the last start failed or got no answer is left alone for a minute
            Instruction last = null;
            for (Instruction i : s.log) if (i.agentId.equals(m.agentId) && i.app.equals(app(g, m))) last = i;
            boolean cooling = last != null && !last.action.equals("status") && now - Math.max(last.done, last.issued) < AppGroups.COOL_MS
                    && (last.state.equals("lost") || last.state.equals("timeout") || last.state.equals("expired") || last.state.equals("cancelled") || last.state.equals("done") && last.exitCode != 0);
            boolean on = online(m.agentId) && approved(m.agentId), up = running(m.agentId, app(g, m));
            // what the machine reports lags an action by a moment, and an application takes a while to come up:
            // for a short time after a start or stop that worked, go by the action
            boolean fresh = last != null && last.state.equals("done") && last.exitCode == 0 && now - last.done < AppGroups.SETTLE_MS;
            if (fresh && last.action.equals("start")) up = true;
            if (fresh && last.action.equals("stop")) up = false;
            // ...and a start that worked but left nothing running counts as a failed one
            cooling |= !up && last != null && last.action.equals("start") && last.state.equals("done") && now - last.done < AppGroups.COOL_MS;
            int open = AppGroups.open(m.hostId);
            boolean drainDone = m.drainUntil > 0 && (now >= m.drainUntil || (open <= 0 && now - m.drainFrom >= AppGroups.DRAIN_MIN_MS));
            // an action waiting for a machine that is gone holds nothing up: it is withdrawn by itself
            views.add(new AppGroups.View(m.key(), on, up, busy && on, can(o, "start"), can(o, "stop"), m.drainUntil > 0, drainDone, cooling));
        }
        // a copy that stopped by itself, or whose machine went away, is no longer being taken out
        for (int k = 0; k < g.members.size(); k++) {
            Member m = g.members.get(k);
            AppGroups.View v = views.get(k);
            if (m.drainUntil > 0 && !v.busy() && (!(v.online() && v.running()) || v.cooling())) m.drainUntil = m.drainFrom = 0;
            if (m.drainUntil == 0 && v.draining()) views.set(k, new AppGroups.View(v.agentId(), v.online(), v.running(), v.busy(), v.canStart(), v.canStop(), false, false, v.cooling()));
        }
        if (!g.rolling.isEmpty()) {
            roll(s, g, views, now);
            return;
        }
        // where the next copy goes, and which one leaves: spread over the places machines are in, then the least busy machine
        List<String> machines = new ArrayList<>(), zones = new ArrayList<>();
        List<Double> cpus = new ArrayList<>();
        for (Member x : g.members) {
            machines.add(x.agentId);
            zones.add(s.agents.stream().filter(a -> a.id.equals(x.agentId)).map(a -> a.zone).findFirst().orElse(""));
            Live l = live.get(x.agentId);
            cpus.add(l != null && l.metrics.get("cpu") instanceof Number n ? n.doubleValue() : 0.0);
        }
        AppGroups.Step step = AppGroups.plan(g.count, AppGroups.order(views, machines, zones, cpus));
        g.note = step.why();
        Member m = step.agentId() == null ? null : g.members.stream().filter(x -> x.key().equals(step.agentId())).findFirst().orElse(null);
        if (m == null && step.kind().equals("none") && g.heal > 0 && !g.hostGroup.isEmpty()) heal(s, g, views, now);
        if (m == null) return;
        try {
            switch (step.kind()) {
                case "start" -> instruct(s, m.agentId, app(g, m), "start");
                case "drain" -> {
                    if (g.hostGroup.isEmpty() || m.address.isEmpty()) instruct(s, m.agentId, app(g, m), "stop");     // nothing sends it requests: no need to wait
                    else {
                        m.drainFrom = now;
                        m.drainUntil = now + AppGroups.DRAIN_MS;
                    }
                }
                case "stop" -> instruct(s, m.agentId, app(g, m), "stop");      // it stays out of the load balancer until it has stopped
                default -> { }
            }
        } catch (IllegalArgumentException e) {
            g.note = e.getMessage();
        } catch (Exception e) {
            LOG.warn("Application groups: {} for {} could not be sent: {}", step.kind(), g.app, e.toString());
        }
    }

    /** A copy that runs but does not answer is restarted (or stopped, and then started again by the ordinary repair). */
    private void heal(State s, Group g, List<AppGroups.View> views, long now) {
        List<Long> failing = new ArrayList<>(), since = new ArrayList<>();
        for (Member x : g.members) {
            // a tunnel whose agent connections are gone fails the check too, and restarting the application would not help
            boolean tunnelDown = x.tunnel && !AgentTunnels.up(x.agentId, app(g, x));
            failing.add(AppGroups.failingFor(g.app + "\n" + x.key(), !tunnelDown && AppGroups.failing(x.hostId, x.address, x.tunnel), now));
            since.add(now - x.healed);
        }
        String key = AppGroups.toHeal(views, failing, since, g.heal * 1000L, now - g.healedAt);
        Member m = key == null ? null : g.members.stream().filter(x -> x.key().equals(key)).findFirst().orElse(null);
        if (m == null) return;
        try {
            instruct(s, m.agentId, app(g, m), can(offered(m.agentId, app(g, m)), "restart") ? "restart" : "stop");
            s.log.get(s.log.size() - 1).by = "group " + g.app + " (healing)";
            m.healed = g.healedAt = now;
            g.note = "Restarting a copy that has not answered for " + g.heal + " seconds.";
            LOG.info("Application group {}: restarting the copy on {} because it has not answered its health check for {} s", g.app, m.agentId, g.heal);
        } catch (IllegalArgumentException e) {
            g.note = e.getMessage();
        } catch (Exception e) {
            LOG.warn("Application groups: healing {} could not be sent: {}", g.app, e.toString());
        }
    }

    /** A rolling restart: the first machine in the list is taken out, restarted and awaited; then the next. */
    private void roll(State s, Group g, List<AppGroups.View> views, long now) throws RuntimeException {
        String id = g.rolling.get(0);
        int k = -1;
        for (int i = 0; i < g.members.size(); i++) if (g.members.get(i).key().equals(id)) k = i;
        if (k < 0 || !views.get(k).online()) {          // the machine left the group or went away: go on with the others
            if (k >= 0) g.members.get(k).rolling = "";
            g.rolling.remove(0);
            return;
        }
        Member m = g.members.get(k);
        AppGroups.View v = views.get(k);
        g.note = "Rolling restart: " + g.rolling.size() + " to go.";
        try {
            if (m.rolling.isEmpty()) {
                m.rolling = "drain";
                m.drainFrom = now;
            } else if (m.rolling.equals("drain")) {
                int open = AppGroups.open(m.hostId);
                boolean drained = g.hostGroup.isEmpty() || m.address.isEmpty() || now - m.drainFrom >= AppGroups.DRAIN_MS || (open <= 0 && now - m.drainFrom >= AppGroups.DRAIN_MIN_MS);
                if (drained && !v.busy()) {
                    instruct(s, m.agentId, app(g, m), "restart");
                    m.rolling = "wait";
                    m.drainFrom = now;
                }
            } else if (!v.busy() && (running(m.agentId, app(g, m)) && live.get(m.agentId).seen > lastDone(s, m.agentId, app(g, m)) + 1000 || now - m.drainFrom > 120_000)) {     // reported running after the restart (or given up on after two minutes): next machine
                m.rolling = "";
                m.drainFrom = 0;
                g.rolling.remove(0);
            }
        } catch (IllegalArgumentException e) {
            g.note = "Rolling restart stopped: " + e.getMessage();
            m.rolling = "";
            g.rolling.clear();
        } catch (Exception e) {
            LOG.warn("Application groups: rolling restart of {}: {}", g.app, e.toString());
        }
    }

    private static long lastDone(State s, String agentId, String app) {
        long t = 0;
        for (Instruction i : s.log) if (i.agentId.equals(agentId) && i.app.equals(app)) t = Math.max(t, Math.max(i.done, i.issued));
        return t;
    }

    /** As {@link #instruct}, inside a pass that already holds a copy of the state. */
    private void instruct(State s, String agentId, String app, String action) throws Exception {
        if (!online(agentId)) throw new IllegalArgumentException("the agent is not connected");
        if (s.agents.stream().anyMatch(a -> a.id.equals(agentId) && !a.approved)) throw new IllegalArgumentException("the agent is waiting for approval");
        ensureKey(s);
        long now = System.currentTimeMillis();
        Instruction i = new Instruction();
        i.id = "in_" + random(12);
        i.agentId = agentId;
        i.app = app;
        i.action = action;
        i.by = "group " + app;
        i.issued = now;
        i.expires = now + INSTRUCTION_MS;
        s.log.add(i);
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
            String to = i.cancel && i.state.equals("pending") ? "cancelled"                        // never collected: nothing to stop
                    : i.state.equals("pending") && i.expires < now ? "expired"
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
        a.approved = !s.approval;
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
        String by = signedBy(payload, sig, a.publicKey, a.nextKey);
        boolean ok = by != null;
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
        return by.equals("next") ? adopt(id) : a;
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
            String address = n.path("address").asText("");
            m.put("address", address.matches("[A-Za-z0-9.-]{1,200}:\\d{1,5}") ? address : "");
            m.put("tunnel", n.path("tunnel").asBoolean(false));
            String hostHeader = n.path("hostHeader").asText("");
            if (hostHeader.matches("[A-Za-z0-9.-]{1,200}(:\\d{1,5})?")) m.put("hostHeader", hostHeader);
            String of = n.path("of").asText("");
            if (of.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}")) m.put("of", of);     // one of several copies of that application on the machine
            number(n, "cpu", 100_000, m);
            number(n, "mem", 1e15, m);
            apps.add(m);
        }
        l.apps = apps;
        Map<String, Object> metrics = new LinkedHashMap<>();
        number(p.path("metrics"), "cpu", 100, metrics);
        for (String k : List.of("cores", "memUsed", "memTotal", "diskUsed", "diskTotal")) number(p.path("metrics"), k, 1e18, metrics);
        l.metrics = metrics;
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
            if (!i.agentId.equals(a.id) || i.expires < now || i.cancel || !a.approved || !(i.state.equals("pending") || i.state.equals("sent"))) continue;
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
        // the applications an admin put behind a tunnel on this machine; the agent opens one only where its own apps.json allows
        List<String> tunnels = new ArrayList<>();
        if (a.approved) for (Group g : s.groups) if (!g.hostGroup.isEmpty()) for (Member m : g.members) if (m.tunnel && m.agentId.equals(a.id)) tunnels.add(app(g, m));
        answer.put("tunnels", tunnels);
        // actions an admin asked to stop: the agent stops the ones it is running and answers for them as usual
        List<String> stop = new ArrayList<>();
        for (Instruction i : s.log) if (i.cancel && i.agentId.equals(a.id) && (i.state.equals("sent") || i.state.equals("running"))) stop.add(i.id);
        if (!stop.isEmpty()) answer.put("cancel", stop);
        if (a.rotate) answer.put("rotate", true);
        return answer;
    }

    /** Copies a reported number only if it is one and within reason: what an agent says is shown, never trusted. */
    private static void number(JsonNode from, String key, double max, Map<String, Object> into) {
        JsonNode n = from.path(key);
        if (n.isNumber() && n.asDouble() >= 0 && n.asDouble() <= max) into.put(key, n.isIntegralNumber() ? (Object) n.asLong() : (Object) n.asDouble());
    }

    public synchronized void result(Agent a, JsonNode p) throws Exception {
        State s = copy();
        Instruction i = s.log.stream().filter(x -> x.id.equals(p.path("id").asText("")) && x.agentId.equals(a.id)).findFirst().orElse(null);
        if (i == null || i.state.equals("done") || i.state.equals("cancelled")) return;
        if (i.started == 0) i.started = i.issued;
        i.state = i.cancel ? "cancelled" : "done";
        i.done = System.currentTimeMillis();
        i.exitCode = p.path("exitCode").asInt(-1);
        i.output = clean(p.path("output").asText(""), 8000);
        persist(s);
    }
}
