package com.scaleguard.server.agents;

import com.scaleguard.server.http.router.ConfigManager;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RouteTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One application on several machines (docs/CONTROL_AGENT.md): a wanted number of running copies, kept true. Every few
 * seconds this compares what the agents report with what is wanted and takes at most one step per application: start
 * a copy on another machine, or take one out of the load balancer, let its requests finish, and stop it. It uses the
 * same signed start, stop and restart instructions an admin can send: nothing new reaches the machines.
 *
 * The load balancer follows in the same step: a machine's backend is on only while its copy runs and is not being
 * drained; ScaleGuard's own health check then decides when a started copy gets requests.
 */
public final class AppGroups {

    private static final Logger LOG = LoggerFactory.getLogger(AppGroups.class);
    static final long DRAIN_MS = 15_000, DRAIN_MIN_MS = 2_000, COOL_MS = 60_000, SETTLE_MS = 20_000;
    private static volatile boolean started;

    private AppGroups() {}

    /** What is known about one machine of a group at this moment. */
    public record View(String agentId, boolean online, boolean running, boolean busy, boolean canStart, boolean canStop, boolean draining, boolean drainDone, boolean cooling) {}

    /** The one thing to do next for a group: start, drain, stop, or nothing (kind "none" and "brake" say why). */
    public record Step(String kind, String agentId, String why) {}

    /**
     * Decides the next step from the wanted count and the machines' states. One change at a time; nothing at all while most
     * machines are unreachable, because that is far more often this server's own network than all of them failing at once.
     */
    public static Step plan(int count, List<View> members) {
        long online = members.stream().filter(View::online).count();
        if (members.size() >= 2 && online * 2 < members.size()) return new Step("brake", null, "Most machines are not connected, so nothing is changed.");
        if (members.stream().anyMatch(View::busy)) return new Step("none", null, "Waiting for an action to finish.");
        for (View m : members) {
            if (!m.draining()) continue;
            return m.drainDone() ? new Step("stop", m.agentId(), "Stopping a copy that has finished its requests.") : new Step("none", null, "Letting a copy finish its requests before it is stopped.");
        }
        long running = members.stream().filter(m -> m.online() && m.running()).count();
        if (running < count) {
            for (View m : members) if (m.online() && !m.running() && m.canStart() && !m.cooling()) return new Step("start", m.agentId(), "Starting a copy: " + running + " of " + count + " are running.");
            return new Step("none", null, running + " of " + count + " are running, and there is no connected machine left to start one on.");
        }
        if (running > count) {
            for (int i = members.size() - 1; i >= 0; i--) {
                View m = members.get(i);
                if (m.online() && m.running() && m.canStop() && !m.cooling()) return new Step("drain", m.agentId(), "Taking a copy out: " + running + " are running, " + count + " are wanted.");
            }
            return new Step("none", null, running + " are running, " + count + " are wanted, but none of them can be stopped from here.");
        }
        return new Step("none", null, "As wanted.");
    }

    /** How long the load must have asked for fewer copies before one is taken away (going up is immediate). */
    static final long DOWN_MS = Math.max(5, Long.getLong("scaleguard.agents.scaleDownSeconds", 180)) * 1000;
    /** Requests in progress per group, smoothed over about ten seconds; in memory, on the node that manages the groups. */
    static final Map<String, Double> LOAD = new java.util.concurrent.ConcurrentHashMap<>();
    static final Map<String, Long> LOW_SINCE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final double ALPHA = 1 - Math.exp(-0.25 / 10);

    /**
     * The number of copies the load asks for: enough that each has at most {@code target} requests in progress, within
     * min..max. More copies at once; fewer only one at a time, after the load has asked for fewer for {@code downMs}.
     */
    public static int wanted(double load, int target, int min, int max, int current, long lowForMs, long downMs) {
        return next((int) Math.ceil(load / Math.max(1, target) - 1e-9), min, max, current, lowForMs, downMs);
    }

    /**
     * How many copies the measurements ask for, the largest of: enough for {@code target} requests in progress per copy;
     * and, as Kubernetes does it, the running copies times how far their machines' CPU or memory is from its target.
     * A target of 0 is not used; {@code woken} asks for at least one.
     */
    public static int need(double load, int target, int running, double cpu, int cpuTarget, double mem, int memTarget, boolean woken) {
        int need = woken ? 1 : 0;
        // the smoothed load never falls to exactly nothing: under a hundredth of a copy's worth counts as none
        if (target > 0) need = Math.max(need, (int) Math.ceil(load / target - 0.01));
        if (cpuTarget > 0) need = Math.max(need, (int) Math.ceil(running * cpu / cpuTarget - 1e-9));
        if (memTarget > 0) need = Math.max(need, (int) Math.ceil(running * mem / memTarget - 1e-9));
        return need;
    }

    /** From what is asked for to the next count: more at once, fewer one at a time and only after {@code downMs} of asking for fewer. */
    public static int next(int ask, int min, int max, int current, long lowForMs, long downMs) {
        int need = Math.max(min, Math.min(max, ask));
        if (need > current) return need;
        if (need < current && lowForMs >= downMs) return current - 1;
        return Math.max(min, Math.min(max, current));
    }

    /**
     * The members in the order {@link #plan} should consider them: a new copy goes where the fewest run (by place, then
     * by machine) and then to the least busy machine; the copy to take out is the one at the other end. With no places
     * named and nothing measured this is the order they were given in.
     */
    public static List<View> order(List<View> views, List<String> machine, List<String> zone, List<Double> cpu) {
        Map<String, Integer> perZone = new java.util.HashMap<>(), perMachine = new java.util.HashMap<>();
        for (int i = 0; i < views.size(); i++) {
            if (!(views.get(i).online() && views.get(i).running())) continue;
            perZone.merge(zone.get(i), 1, Integer::sum);
            perMachine.merge(machine.get(i), 1, Integer::sum);
        }
        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < views.size(); i++) idx.add(i);
        idx.sort(java.util.Comparator.<Integer>comparingInt(i -> perZone.getOrDefault(zone.get(i), 0))
                .thenComparingInt(i -> perMachine.getOrDefault(machine.get(i), 0))
                .thenComparingInt(i -> (int) (cpu.get(i) / 20)));        // in steps of 20%: small differences don't move copies around
        List<View> out = new ArrayList<>();
        for (int i : idx) out.add(views.get(i));
        return out;
    }

    /** A copy is restarted for not answering at most this often, and one group has at most one such restart a minute. */
    static final long HEAL_GAP_MS = 300_000, HEAL_GROUP_GAP_MS = 60_000;
    private static final Map<String, Long> FAILING = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Whether a copy that should be serving is not answering right now. With a health check set on its backend (Routes),
     * that check decides. Without one, a backend has no check of its own, so the copy is tried here: a connection to
     * its address. Through a tunnel that can't be done (the address is this server's own end), so failed requests decide.
     */
    static boolean failing(String hostId, String address, boolean tunnel) {
        HostGroup h = host(hostId);
        if (h == null || !h.isActive()) return false;
        if (h.getHealth() != null && !h.getHealth().isBlank()) return !h.isActivelyHealthy();
        return tunnel ? !h.isReachable() : !accepts(address);
    }

    /** How long a copy has been failing without a break; 0 = it is fine (or was, at the last look). */
    static long failingFor(String key, boolean failing, long now) {
        if (!failing) {
            FAILING.remove(key);
            return 0;
        }
        return now - FAILING.computeIfAbsent(key, k -> now) + 1;
    }

    /**
     * The copy to restart because it runs but has not answered for {@code healMs}: the first such one, and only when
     * nothing else is going on, that copy was not restarted for this in the last five minutes and the group not in the
     * last minute. So a copy that stays broken is tried again every five minutes, never in a loop, and copies that all
     * fail together (a database they share is down) are not all restarted at once. Null = nothing to heal.
     */
    public static String toHeal(List<View> views, List<Long> failingForMs, List<Long> sinceHealedMs, long healMs, long sinceGroupHealMs) {
        if (healMs <= 0 || sinceGroupHealMs < HEAL_GROUP_GAP_MS) return null;
        long online = views.stream().filter(View::online).count();
        if (views.size() >= 2 && online * 2 < views.size()) return null;
        if (views.stream().anyMatch(v -> v.busy() || v.draining())) return null;
        for (int i = 0; i < views.size(); i++) {
            View v = views.get(i);
            if (v.online() && v.running() && v.canStop() && !v.cooling() && failingForMs.get(i) >= healMs && sinceHealedMs.get(i) >= HEAL_GAP_MS) return v.agentId();
        }
        return null;
    }

    /** Host groups whose application has no copy serving and may be woken by a request; empty unless a group scales to zero. */
    private static volatile Map<String, Boolean> SLEEPING = Map.of();
    private static final Map<String, Long> WOKEN = new java.util.concurrent.ConcurrentHashMap<>();

    static void sleeping(java.util.Set<String> hostGroups) {
        if (hostGroups.isEmpty() && SLEEPING.isEmpty()) return;
        Map<String, Boolean> m = new java.util.HashMap<>();
        hostGroups.forEach(h -> m.put(h, true));
        SLEEPING = m;
    }

    /**
     * Asked for every proxied request: whether its backends are an application with no copy up that a request may
     * wake. Then the request is noted (a copy is started) and the caller holds it. One field read when nothing sleeps.
     */
    public static boolean asleep(String hostGroupId) {
        Map<String, Boolean> s = SLEEPING;
        if (s.isEmpty() || hostGroupId == null || !s.containsKey(hostGroupId)) return false;
        WOKEN.put(hostGroupId, System.currentTimeMillis());
        return true;
    }

    /** What the other nodes' proxies see, as they last said: node → {"at", "open": {app: n}, "served": {app: n}}. On the master only. */
    private static final Map<String, com.fasterxml.jackson.databind.JsonNode> REMOTE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<String, Long> REMOTE_AT = new java.util.concurrent.ConcurrentHashMap<>();

    /** Another node reports its requests in progress and requests answered per application, and the routes it was asked to wake. */
    public static void remote(String node, com.fasterxml.jackson.databind.JsonNode said) {
        if (node.isEmpty() || said == null) return;
        REMOTE.put(node, said);
        REMOTE_AT.put(node, System.currentTimeMillis());
        said.path("woken").forEach(h -> WOKEN.put(h.asText(), System.currentTimeMillis()));
    }

    /** The other nodes' figure for an application ("open" or "served"), from reports of the last ten seconds. */
    static long elsewhere(String what, String app) {
        long sum = 0, now = System.currentTimeMillis();
        for (Map.Entry<String, com.fasterxml.jackson.databind.JsonNode> e : REMOTE.entrySet())
            if (now - REMOTE_AT.getOrDefault(e.getKey(), 0L) < 10_000) sum += e.getValue().path(what).path(app).asLong(0);
        return sum;
    }

    /** The routes this node was asked to wake in the last few seconds, to tell the master. */
    static List<String> wokenHere(long now) {
        List<String> out = new ArrayList<>();
        WOKEN.forEach((h, at) -> { if (now - at < 5_000) out.add(h); });
        return out;
    }

    private static final Map<String, long[]> SERVED = new java.util.concurrent.ConcurrentHashMap<>();

    /** Requests a backend has answered since this server started; 0 when it has no backend. */
    static long served(String hostId) {
        HostGroup h = host(hostId);
        return h == null ? 0 : h.getPassive().requests.sum();
    }

    /** Whether the application answered a request within {@code withinMs}, going by the total its backends have served. */
    static boolean used(String app, long served, long now, long withinMs) {
        long[] last = SERVED.get(app);
        if (last == null || last[0] != served) SERVED.put(app, last = new long[]{served, last == null ? 0 : now});
        return now - last[1] < withinMs;
    }

    static boolean woken(String hostGroup, long now) {
        Long at = WOKEN.get(hostGroup);
        return at != null && now - at < 10_000;
    }

    /** Makes a route at {@code url} whose backends will be the application's copies; returns its host group. */
    static String newRoute(String name, String url) {
        if (!url.matches("https?://[A-Za-z0-9.-]{1,200}(:\\d{1,5})?")) throw new IllegalArgumentException("an address looks like https://shop.example.com");
        try {
            com.fasterxml.jackson.databind.node.ObjectNode in = AgentStore.JSON.createObjectNode().put("sourceURL", url).put("name", name);
            in.putArray("targets").add("http://127.0.0.1:9");      // the mapper wants one backend to shape the route; it is removed again below
            com.fasterxml.jackson.databind.JsonNode made = com.scaleguard.server.http.router.QuickSystemMapper.mapSystem(in);
            for (com.fasterxml.jackson.databind.JsonNode h : made.path("hostGroups")) removeBackend(h.path("id").asText(""));
            return made.path("targetSystem").path("hostGroupId").asText("h-" + name);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            String why = e.getCause() != null && e.getCause().getMessage() != null ? e.getCause().getMessage() : String.valueOf(e.getMessage());
            throw new IllegalArgumentException(why.contains("already exists") ? "a route named " + name + " already exists: choose it under Send requests through" : "the route could not be made: " + why);
        }
    }

    static void sample(String app, int open) {
        LOAD.merge(app, (double) open, (old, now) -> old + ALPHA * (now - old));
    }

    /** Starts the loop that keeps groups as wanted. In a cluster only the master acts. */
    public static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    for (int k = 0; k < 12; k++) {         // load is read four times a second, groups are put right every three
                        Thread.sleep(250);
                        AgentStore.get().sampleLoad();
                    }
                    if (!AgentRoute.elsewhere()) AgentStore.get().reconcile();
                    else AgentStore.get().follow();       // another node keeps the agents: pass tunnels on to it and tell it what this node sees
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    LOG.warn("Application groups: a pass failed", e);
                }
            }
        }, "sg-app-groups");
        t.setDaemon(true);
        t.start();
    }

    static HostGroup host(String id) {
        if (id == null || id.isEmpty()) return null;
        return RouteTable.getInstance().getHostGroups().stream().filter(h -> id.equalsIgnoreCase(h.getId())).findFirst().orElse(null);
    }

    /** Makes the backend of a member exist in the group's host group and be on or off; returns its id. */
    static String backend(String hostGroup, String hostId, String address, boolean on) {
        HostGroup h = host(hostId);
        int colon = address.lastIndexOf(':');
        String host = address.substring(0, colon), port = address.substring(colon + 1);
        if (h == null) {
            h = new HostGroup();
            h.setGroupId(hostGroup);
            h.setHost(host);
            h.setPort(port);
            h.setScheme("http");
            h.setType("active");
            h.setPriority(10);
            h.setActive(on);
            ConfigManager.update(h);
            return h.getId();
        }
        if (h.isActive() != on || !host.equals(h.getHost()) || !port.equals(h.getPort())) {
            HostGroup change = new HostGroup();
            change.setId(h.getId());
            change.setHost(host);
            change.setPort(port);
            change.setActive(on);
            ConfigManager.update(change);
        }
        return h.getId();
    }

    /** Whether something takes a connection at host:port right now (300 ms at most; only asked when a copy is about to join). */
    static boolean accepts(String address) {
        int colon = address.lastIndexOf(':');
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(address.substring(0, colon), Integer.parseInt(address.substring(colon + 1))), 300);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static void removeBackend(String hostId) {
        if (host(hostId) == null) return;
        try {
            ConfigManager.update("hostgroups", "DELETE", new String[]{"config", "hostgroups", hostId}, null);
        } catch (Exception e) {
            LOG.warn("Application groups: backend {} could not be removed: {}", hostId, e.toString());
        }
    }

    /** Requests a drained backend still has open; -1 when it has no backend. */
    static int open(String hostId) {
        HostGroup h = host(hostId);
        return h == null ? -1 : h.getActiveConnections().get();
    }

    static List<Map<String, Object>> apps(AgentStore.Live l) {
        return l == null ? new ArrayList<>() : l.apps;
    }
}
