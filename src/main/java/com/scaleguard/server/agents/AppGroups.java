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
        int need = Math.max(min, Math.min(max, (int) Math.ceil(load / Math.max(1, target) - 1e-9)));
        if (need > current) return need;
        if (need < current && lowForMs >= downMs) return current - 1;
        return Math.max(min, Math.min(max, current));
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
                    else AgentTunnels.keep(java.util.Set.of());       // tunnels end on the node that keeps the agents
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
