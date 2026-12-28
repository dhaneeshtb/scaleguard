package com.scaleguard.server.http.router;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Selects the best backend host from a group of candidates for multi-cluster,
 * disaster-recovery load balancing.
 *
 * <h3>Disaster-recovery semantics</h3>
 * <ul>
 *   <li><b>ACTIVE_STANDBY</b> — traffic always goes to the lowest-priority Active host.
 *       Standby hosts receive traffic only when ALL Active hosts are unreachable.
 *       Within each tier hosts are selected round-robin to spread load evenly.</li>
 *   <li><b>ROUND_ROBIN</b> — equal distribution across all reachable hosts.</li>
 *   <li><b>LEAST_CONNECTIONS</b> — always pick the host with the fewest in-flight connections.</li>
 *   <li><b>WEIGHTED</b> — distribute proportionally to each host's {@code weight} field.</li>
 *   <li><b>LEAST_LOADED</b> — of two hosts picked at random, the one with more room left by its own report.</li>
 *   <li><b>SESSION_AFFINITY</b> — the same host for the same visitor, by rendezvous hashing.</li>
 * </ul>
 *
 * <p>All strategies silently skip unreachable hosts (active checks by {@link HostGroupWatcher}, passive
 * ejection by {@link PassiveHealthManager}). If every host is out only through passive ejection, the
 * actively-healthy hosts are used anyway (panic mode).
 * If <em>all</em> hosts are unreachable, {@code null} is returned and the caller must
 * surface a 502 to the client.</p>
 */
public class BestHostSelector {

    private static final Logger LOG = LoggerFactory.getLogger(BestHostSelector.class);

    public enum LoadBalanceStrategy {
        ROUND_ROBIN,
        LEAST_CONNECTIONS,
        WEIGHTED,
        ACTIVE_STANDBY,
        LEAST_LOADED,
        SESSION_AFFINITY
    }

    // Counters are per-strategy so they do not interfere with each other
    private static final AtomicLong roundRobinCounter  = new AtomicLong(0);
    private static final AtomicLong weightedCounter    = new AtomicLong(0);
    // Separate counters for ACTIVE_STANDBY tiers — dedicated so they never interfere
    // with the plain ROUND_ROBIN counter on routes that mix both strategies.
    private static final AtomicLong activeCounter      = new AtomicLong(0);
    private static final AtomicLong standbyCounter     = new AtomicLong(0);
    private static volatile long lastAllDownLog = System.nanoTime() - 60_000_000_000L;

    /** Select the best host using the default ROUND_ROBIN strategy. */
    public static HostGroup getBestHost(List<HostGroup> hostGroups) {
        return getBestHost(hostGroups, LoadBalanceStrategy.ROUND_ROBIN);
    }

    /**
     * Select the best host using the specified load balancing strategy.
     *
     * @param hostGroups list of candidate hosts (may contain unreachable hosts)
     * @param strategy   the load balancing strategy to apply
     * @return the selected HostGroup, or {@code null} if no reachable hosts exist
     */
    public static HostGroup getBestHost(List<HostGroup> hostGroups, LoadBalanceStrategy strategy) {
        return getBestHost(hostGroups, strategy, null, 0, null);
    }

    /**
     * @param key       what SESSION_AFFINITY keeps on one host (null = no such key: round robin)
     * @param slowStart seconds over which a returning host gets back to its full share (0 = off)
     * @param failed    hosts SESSION_AFFINITY just failed to reach, or null; the other strategies move on by themselves
     */
    static HostGroup getBestHost(List<HostGroup> hostGroups, LoadBalanceStrategy strategy, String key, int slowStart, java.util.Set<HostGroup> failed) {
        if (hostGroups == null || hostGroups.isEmpty()) {
            return null;
        }

        // Servers marked down (active=false) never get traffic; servers at max_conns are skipped.
        List<HostGroup> usable = hostGroups.stream().filter(HostGroup::isActive).collect(Collectors.toList());
        List<HostGroup> reachable = usable.stream()
                .filter(h -> h.isReachable() && !h.isAtCapacity())
                .collect(Collectors.toList());

        if (reachable.isEmpty()) {
            // Panic mode: if hosts are out only because passive health checking ejected them, keep using the
            // actively-healthy ones rather than failing every request (outlier detection must never black out a service).
            reachable = usable.stream().filter(h -> h.isActivelyHealthy() && !h.isAtCapacity()).collect(Collectors.toList());
        }
        if (strategy != LoadBalanceStrategy.ACTIVE_STANDBY && reachable.size() > 1) {
            // Backup servers (type Standby) only take traffic when no primary can (nginx "backup")
            List<HostGroup> primaries = reachable.stream().filter(h -> !h.isBackup()).collect(Collectors.toList());
            if (!primaries.isEmpty()) reachable = primaries;
        }
        if (reachable.isEmpty()) {
            // All hosts are down — log (at most every 30 s, this runs per request) so operators can act
            long now = System.nanoTime();
            if (now - lastAllDownLog < 30_000_000_000L) return null;
            lastAllDownLog = now;
            LOG.error("ALL hosts in group are unreachable — cannot route request. Hosts: {}",
                    hostGroups.stream()
                            .map(h -> h.getHost() + ":" + h.getPort())
                            .collect(Collectors.joining(", ")));
            return null;
        }
        boolean sticky = strategy == LoadBalanceStrategy.SESSION_AFFINITY && key != null;
        if (sticky && failed != null) {
            List<HostGroup> others = reachable.stream().filter(h -> !failed.contains(h)).collect(Collectors.toList());
            if (!others.isEmpty()) reachable = others;
        }
        if (slowStart > 0 && reachable.size() > 1) reachable = warm(reachable, slowStart, sticky ? key : null);

        switch (strategy) {
            case LEAST_CONNECTIONS: return selectLeastConnections(reachable);
            case WEIGHTED:          return selectWeighted(reachable);
            case ACTIVE_STANDBY:    return selectActiveStandby(reachable);
            case LEAST_LOADED:      return selectLeastLoaded(reachable);
            case SESSION_AFFINITY:  return sticky ? selectSticky(reachable, key, true) : selectRoundRobin(reachable);
            default:                return selectRoundRobin(reachable);
        }
    }

    /** Parse a strategy name, returning ROUND_ROBIN for null / unrecognised values. */
    public static LoadBalanceStrategy parseStrategy(String strategy) {
        if (strategy == null || strategy.isEmpty()) {
            return LoadBalanceStrategy.ROUND_ROBIN;
        }
        try {
            return LoadBalanceStrategy.valueOf(strategy.toUpperCase());
        } catch (IllegalArgumentException e) {
            LOG.warn("Unknown LB strategy '{}', falling back to ROUND_ROBIN", strategy);
            return LoadBalanceStrategy.ROUND_ROBIN;
        }
    }

    // -------------------------------------------------------------------------
    // Strategy implementations
    // -------------------------------------------------------------------------

    /**
     * Round-robin across all reachable hosts.
     * Uses an {@link AtomicLong} to stay safe under concurrent Netty I/O threads.
     */
    static HostGroup selectRoundRobin(List<HostGroup> hosts) {
        int idx = (int) (Math.abs(roundRobinCounter.getAndIncrement()) % hosts.size());
        return hosts.get(idx);
    }

    /**
     * Least-connections: always pick the host with the fewest active in-flight connections.
     * Connection tracking is maintained by {@link HostGroup#incrementConnections()} /
     * {@link HostGroup#decrementConnections()} in the proxy handlers.
     */
    static HostGroup selectLeastConnections(List<HostGroup> hosts) {
        // Rotate among the hosts tied for the fewest connections; otherwise the first host in the
        // list wins every tie and takes all traffic whenever connections are short-lived.
        int min = Integer.MAX_VALUE;
        List<HostGroup> least = new java.util.ArrayList<>(hosts.size());
        for (HostGroup h : hosts) {
            int open = h.getActiveConnections().get();   // read once: other threads change it meanwhile
            if (open < min) { min = open; least.clear(); }
            if (open == min) least.add(h);
        }
        return least.get((int) (Math.abs(leastConnCounter.getAndIncrement()) % least.size()));
    }

    private static final AtomicLong leastConnCounter = new AtomicLong(0);

    /**
     * Least-loaded: compares two random hosts, so that requests don't all rush to the single best one between two reports.
     * The one with fewer connections for the room it has left wins. Unless both reported recently, connections decide,
     * which also lets a host nobody has heard from get a request and report again.
     */
    static HostGroup selectLeastLoaded(List<HostGroup> hosts) {
        int n = hosts.size();
        if (n == 1) return hosts.get(0);
        java.util.concurrent.ThreadLocalRandom rnd = java.util.concurrent.ThreadLocalRandom.current();
        int i = rnd.nextInt(n), j = rnd.nextInt(n - 1);
        HostGroup a = hosts.get(i), b = hosts.get(j < i ? j : j + 1);
        LoadReport la = a.getLoadReport(), lb = b.getLoadReport();
        boolean known = la != null && lb != null;
        return cost(a, known ? la.load() : 0) <= cost(b, known ? lb.load() : 0) ? a : b;
    }

    private static double cost(HostGroup h, double load) {
        return (h.getActiveConnections().get() + 1) / Math.max(1 - load, 0.02);
    }

    /**
     * For a kept-alive client connection on a LEAST_LOADED target: true when its next request should go to a new choice
     * instead of {@code current}, because that host is clearly busier than another one. Only some requests move, more of
     * them the bigger the gap, so that the connections don't all leave at once.
     */
    public static boolean shouldMove(TargetSystem target, HostGroup current) {
        if (current == null || !target.isLeastLoaded() || target.getHostGroups() == null) return false;
        LoadReport mine = current.getLoadReport();
        if (mine == null) return false;
        double least = 1;
        for (HostGroup h : target.getHostGroups()) {
            if (h == current || !h.isActive() || !h.isReachable() || h.isAtCapacity() || h.isBackup()) continue;
            LoadReport r = h.getLoadReport();
            if (r != null) least = Math.min(least, r.load());
        }
        double gap = mine.load() - least;
        return gap > 0.2 && java.util.concurrent.ThreadLocalRandom.current().nextDouble() < gap * 0.2;
    }

    // ---- slow start ----

    /**
     * Leaves a host that just came back out of some choices, so that it gets its {@link HostGroup#warmth} of the requests it
     * would normally get, whatever the strategy. By key when there is one: a visitor who moved to the host then stays there.
     */
    private static List<HostGroup> warm(List<HostGroup> hosts, int window, String key) {
        long now = System.nanoTime();
        List<HostGroup> out = new java.util.ArrayList<>(hosts.size());
        boolean primary = false, hadPrimary = false;
        for (HostGroup h : hosts) {
            hadPrimary |= !h.isBackup();
            double share = h.warmth(window, now);
            if (share < 1 && (key == null ? java.util.concurrent.ThreadLocalRandom.current().nextDouble() : unit(key, h, 7)) >= share) continue;
            out.add(h);
            primary |= !h.isBackup();
        }
        return out.isEmpty() || hadPrimary && !primary ? hosts : out;    // a cold primary still goes before a backup
    }

    // ---- session affinity ----

    /** Below this many open connections a host is never passed over: a few busy visitors must not lose their server. */
    private static final int STICKY_MIN = 50;

    /**
     * Rendezvous hashing: every host gets a score from the key and its own id, the highest wins. When a host goes away only
     * its visitors move, and every cluster node chooses the same host. A host with over 1.25 times the average number of
     * connections for its weight is passed over ({@code bounded}).
     */
    static HostGroup selectSticky(List<HostGroup> hosts, String key, boolean bounded) {
        double perWeight = 0;
        if (bounded) {
            long open = 0, weight = 0;
            for (HostGroup h : hosts) { open += h.getActiveConnections().get(); weight += Math.max(h.getWeight(), 1); }
            perWeight = 1.25 * open / weight;
        }
        HostGroup best = null;
        double top = -1;
        for (HostGroup h : hosts) {
            int w = Math.max(h.getWeight(), 1);
            if (bounded && h.getActiveConnections().get() > Math.max(STICKY_MIN, perWeight * w)) continue;
            double score = -w / Math.log(unit(key, h, 0));
            if (score > top) { top = score; best = h; }
        }
        return best != null ? best : selectSticky(hosts, key, false);
    }

    /** True when a kept-alive connection to {@code current} may carry a request with this key. */
    static boolean staysOn(TargetSystem target, HostGroup current, String key) {
        List<HostGroup> hosts = target.getHostGroups();
        if (hosts == null) return true;
        HostGroup now = target.getHostGroup(key, null);
        if (now == null || now == current) return true;
        // it was moved here because its own host is full: don't send it back and forth
        return current.isReachable() && current.isActive() && now.getActiveConnections().get() >= STICKY_MIN
                && selectSticky(hosts.stream().filter(h -> h.isActive() && h.isReachable()).collect(Collectors.toList()), key, false) == current;
    }

    /** A number in (0, 1) that is always the same for this key and host. */
    private static double unit(String key, HostGroup h, long salt) {
        long x = 0xcbf29ce484222325L ^ salt;
        String host = h.getId() != null ? h.getId() : h.getHost() + ":" + h.getPort();
        for (int i = 0; i < key.length(); i++) x = (x ^ key.charAt(i)) * 0x100000001b3L;
        x = (x ^ 0x1f) * 0x100000001b3L;
        for (int i = 0; i < host.length(); i++) x = (x ^ host.charAt(i)) * 0x100000001b3L;
        x = (x ^ (x >>> 33)) * 0xff51afd7ed558ccdL;         // spread the bits: FNV alone favours some hosts
        x = (x ^ (x >>> 33)) * 0xc4ceb9fe1a85ec53L;
        x ^= x >>> 33;
        return ((x >>> 11) + 0.5) / (1L << 53);
    }

    /**
     * Weighted round-robin: distribute proportionally to each host's {@code weight} field.
     * Hosts with weight ≤ 0 are treated as weight 1.
     */
    static HostGroup selectWeighted(List<HostGroup> hosts) {
        int totalWeight = hosts.stream().mapToInt(h -> Math.max(h.getWeight(), 1)).sum();
        int idx = (int) (Math.abs(weightedCounter.getAndIncrement()) % totalWeight);
        int cumulative = 0;
        for (HostGroup host : hosts) {
            cumulative += Math.max(host.getWeight(), 1);
            if (idx < cumulative) {
                return host;
            }
        }
        return hosts.get(0);
    }

    /**
     * Active-Standby with multi-cluster disaster recovery.
     *
     * <h4>Selection algorithm</h4>
     * <ol>
     *   <li>Split reachable hosts into <em>Active</em> (type={@code "Active"} or priority ≤ 0)
     *       and <em>Standby</em> (all others).</li>
     *   <li>Among Active hosts, sort by {@code priority} ascending then by
     *       {@code weight} descending so the highest-capacity primary is preferred.</li>
     *   <li>If at least one Active host is reachable, select from Active hosts
     *       using round-robin to spread load within the primary cluster.</li>
     *   <li>If <em>all</em> Active hosts are unreachable (disaster scenario),
     *       fall over to Standby hosts — also sorted by priority and selected
     *       round-robin within the standby cluster.</li>
     *   <li>If no Standby either, return {@code null} (total blackout).</li>
     * </ol>
     *
     * <h4>Configuration</h4>
     * Set {@link HostGroup#setType(String)} to {@code "Active"} or {@code "Standby"}.
     * Set {@link HostGroup#setPriority(int)} to control ordering within each tier
     * (lower value = higher priority). Set {@link HostGroup#setWeight(int)} for
     * weighted selection within the same priority tier.
     */
    static HostGroup selectActiveStandby(List<HostGroup> hosts) {
        // Partition by type
        List<HostGroup> activeHosts = hosts.stream()
                .filter(h -> "Active".equalsIgnoreCase(h.getType()) || h.getType() == null)
                .sorted(Comparator.comparingInt(HostGroup::getPriority)
                        .thenComparingInt(h -> -Math.max(h.getWeight(), 1)))
                .collect(Collectors.toList());

        List<HostGroup> standbyHosts = hosts.stream()
                .filter(h -> "Standby".equalsIgnoreCase(h.getType()))
                .sorted(Comparator.comparingInt(HostGroup::getPriority)
                        .thenComparingInt(h -> -Math.max(h.getWeight(), 1)))
                .collect(Collectors.toList());

        if (!activeHosts.isEmpty()) {
            // Primary cluster available — round-robin within active tier
            int idx = (int) (Math.abs(activeCounter.getAndIncrement()) % activeHosts.size());
            return activeHosts.get(idx);
        }

        if (!standbyHosts.isEmpty()) {
            // DISASTER FAILOVER — all active hosts are down, switching to standby cluster
            LOG.warn("DISASTER FAILOVER: all Active hosts are unreachable, failing over to {} Standby host(s): {}",
                    standbyHosts.size(),
                    standbyHosts.stream()
                            .map(h -> h.getHost() + ":" + h.getPort())
                            .collect(Collectors.joining(", ")));
            int idx = (int) (Math.abs(standbyCounter.getAndIncrement()) % standbyHosts.size());
            return standbyHosts.get(idx);
        }

        // Total blackout — caller must handle null
        return null;
    }
}
