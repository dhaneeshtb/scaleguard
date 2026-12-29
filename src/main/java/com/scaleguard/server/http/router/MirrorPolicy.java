package com.scaleguard.server.http.router;

import com.scaleguard.server.http.utils.Slashes;
import java.util.Map;

/**
 * A request mirror on a target (Envoy's request_mirror_policies, plus store-and-forward). Every request the target
 * proxies that matches (methods, path regex, percent) is also sent to {@code url}; the client only ever sees the
 * primary's answer. Durable mirrors queue copies in the analytics DuckDB and deliver them in order, retrying until the
 * secondary takes them, so a secondary that is down or paused catches up later. See TrafficMirror.
 * Optional numbers: null or <= 0 = default.
 */
public class MirrorPolicy {
    private String name;               // unique per target
    private String target;             // an existing target's id: copies go to its best healthy host (its scheme, port, basePath); wins over url
    private String url;                // base URL, e.g. http://new-system:8080; the request's path and query are appended
    private Integer percent;           // share of matching requests mirrored (default 100)
    private String methods;            // comma separated, empty = all
    private String pattern;            // regex on the path, empty = all
    private Boolean onlyIfPrimaryOk;   // legacy: false = onPrimary "any"
    private String onPrimary;          // which primary answers get a copy: success (2xx), accepted (< 400, default) or any
    private Boolean durable;           // queue in DuckDB, deliver in order with retries (default false = fire and forget)
    private Integer maxAttempts;       // durable: attempts before a copy is set aside as dead (default 0 = keep trying)
    private Integer timeoutSeconds;    // per delivery (default 10)
    private Boolean disabled;
    /*
     * When the client gets its answer:
     *   async  (default) after the primary answers; the backup is sent in the background and its failures never reach the client
     *   sync   the client's answer waits for the backup; a backup failure is ignored (counted, and queued for retry if durable)
     *   strict the client's answer waits for the backup; a backup failure fails the request with 502, even though the
     *          primary already handled it (the client should retry an idempotent request)
     */
    private String mode;
    private String transport;          // durable copies go through: embedded (DuckDB queue, default) or kafka
    private String kafkaEngine;        // kafka: name of an Async Engine of type kafka (its brokers are used)
    private String topic;              // kafka: topic (default scaleguard-mirror.<targetId>.<name>)
    private Boolean ledger;            // keep a hash-chained ledger of every mirrored write (see MirrorLedger)

    public String getName() { return name; }
    public void setName(String v) { this.name = v; }
    public String getTarget() { return target; }
    public void setTarget(String v) { this.target = v; }
    public String getUrl() { return url; }
    public void setUrl(String v) { this.url = v; }
    public Integer getPercent() { return percent; }
    public void setPercent(Integer v) { this.percent = v; }
    public String getMethods() { return methods; }
    public void setMethods(String v) { this.methods = v; }
    public String getPattern() { return pattern; }
    public void setPattern(String v) { this.pattern = v; }
    public Boolean getOnlyIfPrimaryOk() { return onlyIfPrimaryOk; }
    public void setOnlyIfPrimaryOk(Boolean v) { this.onlyIfPrimaryOk = v; }
    public Boolean getDurable() { return durable; }
    public void setDurable(Boolean v) { this.durable = v; }
    public Integer getMaxAttempts() { return maxAttempts; }
    public void setMaxAttempts(Integer v) { this.maxAttempts = v; }
    public Integer getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(Integer v) { this.timeoutSeconds = v; }
    public Boolean getDisabled() { return disabled; }
    public void setDisabled(Boolean v) { this.disabled = v; }

    public String getOnPrimary() { return onPrimary; }
    public void setOnPrimary(String v) { this.onPrimary = v; }
    public String getMode() { return mode; }
    public void setMode(String v) { this.mode = v; }

    public String getTransport() { return transport; }
    public void setTransport(String v) { this.transport = v; }
    public String getKafkaEngine() { return kafkaEngine; }
    public void setKafkaEngine(String v) { this.kafkaEngine = v; }
    public String getTopic() { return topic; }
    public void setTopic(String v) { this.topic = v; }
    public Boolean getLedger() { return ledger; }
    public void setLedger(Boolean v) { this.ledger = v; }

    /** Durable copies go through Kafka (one partition per mirror, so order holds across nodes). */
    public boolean kafka() { return durable() && "kafka".equalsIgnoreCase(transport); }
    public boolean ledger() { return durable() && Boolean.TRUE.equals(ledger); }

    public String mode() { return "sync".equalsIgnoreCase(mode) ? "sync" : "strict".equalsIgnoreCase(mode) ? "strict" : "async"; }
    /** Whether the client's answer waits for this mirror. */
    public boolean waits() { return !"async".equals(mode()); }
    public boolean strict() { return "strict".equals(mode()); }
    public int percent() { return percent != null && percent > 0 ? Math.min(100, percent) : 100; }
    public String onPrimary() {
        if ("success".equalsIgnoreCase(onPrimary) || "any".equalsIgnoreCase(onPrimary) || "accepted".equalsIgnoreCase(onPrimary)) return onPrimary.toLowerCase();
        return Boolean.FALSE.equals(onlyIfPrimaryOk) ? "any" : "accepted";
    }
    /** Whether a request the primary answered with this status gets a copy ("success" keeps the mirror a pure backup of committed writes). */
    public boolean mirrors(int primaryStatus) {
        return switch (onPrimary()) {
            case "success" -> primaryStatus >= 200 && primaryStatus < 300;
            case "any" -> true;
            default -> primaryStatus < 400;
        };
    }
    public boolean durable() { return Boolean.TRUE.equals(durable); }
    public int maxAttempts() { return maxAttempts != null && maxAttempts > 0 ? maxAttempts : 0; }
    public int timeoutSeconds() { return timeoutSeconds != null && timeoutSeconds > 0 ? Math.min(600, timeoutSeconds) : 10; }
    public boolean enabled() {
        return !Boolean.TRUE.equals(disabled) && name != null && !name.isBlank() && (hasTarget() || (url != null && !url.isBlank()));
    }
    public boolean hasTarget() { return target != null && !target.isBlank(); }

    /** The live target named by {@code target}: by its id or its groupId (the route table is keyed by groupId). */
    public TargetSystem resolveTarget() {
        if (!hasTarget()) return null;
        String k = target.trim();
        Map<String, TargetSystem> all = RouteTable.getInstance().getTargetSystems();
        TargetSystem t = all.get(k);
        if (t != null) return t;
        for (TargetSystem x : all.values()) if (x != null && (k.equals(x.getId()) || k.equals(x.getGroupId()))) return x;
        return null;
    }

    /** Whether this mirror points back at the target it belongs to (every write would be applied twice). */
    public boolean pointsAt(TargetSystem self) {
        if (!hasTarget() || self == null) return false;
        String k = target.trim();
        return k.equals(self.getId()) || k.equals(self.getGroupId());
    }

    /**
     * Where a copy goes now: the url, or for an existing target its best healthy host (chosen per copy, so the target's
     * load balancing and health checks apply). Throws if the target is gone or has no host: a durable copy then waits.
     */
    public String baseUrl() {
        if (!hasTarget()) return Slashes.trimEnd(url.trim());
        TargetSystem t = resolveTarget();
        if (t == null) throw new IllegalStateException("mirror target " + target + " doesn't exist");
        HostGroup hg = t.getHostGroup();
        if (hg == null || hg.getHost() == null) throw new IllegalStateException("mirror target " + target + " has no available host");
        String scheme = hg.getScheme() != null && !hg.getScheme().isBlank() ? hg.getScheme() : t.getScheme();
        String bp = t.getBasePath() == null ? "" : t.getBasePath().trim().replaceAll("/+$", "");
        boolean port = hg.getPort() != null && !hg.getPort().isBlank();
        return scheme + "://" + hg.getHost() + (port ? ":" + hg.getPort().trim() : "") + bp;
    }
}
