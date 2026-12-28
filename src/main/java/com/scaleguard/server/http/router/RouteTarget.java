package com.scaleguard.server.http.router;

import io.netty.handler.codec.http.HttpHeaders;

public class RouteTarget {

    private SourceSystem sourceSystem;

    private TargetSystem targetSystem;

    private String targetHost;

    /** Backend host chosen for this request's connection (for passive health accounting). */
    private HostGroup selectedHost;

    public HostGroup getSelectedHost() {
        return selectedHost;
    }

    public void setSelectedHost(HostGroup selectedHost) {
        this.selectedHost = selectedHost;
    }

    /** Cache key under which this request's last good answer is kept / served (null = no last-good fallback). */
    private String lastGoodKey;

    public String getLastGoodKey() {
        return lastGoodKey;
    }

    public void setLastGoodKey(String lastGoodKey) {
        this.lastGoodKey = lastGoodKey;
    }

    /** Lifetime in seconds of this request's cached answer (its cache rule's ttl); 0 = the default. */
    private int cacheTtl;

    public int getCacheTtl() {
        return cacheTtl;
    }

    public void setCacheTtl(int cacheTtl) {
        this.cacheTtl = cacheTtl;
    }

    static final String COOKIE = "sg_affinity";
    private String newCookie;

    /** The server for this request, kept the same for one visitor on SESSION_AFFINITY targets. Not one of {@code failed}. */
    public HostGroup pickHost(java.util.Set<HostGroup> failed) {
        return targetSystem.getHostGroup(targetSystem.isSessionAffinity() ? affinityValue() : null, failed);
    }

    /** For a kept-alive client connection: true when this request belongs on another server than {@code current}. */
    public boolean belongsElsewhere(HostGroup current) {
        if (!targetSystem.isSessionAffinity() || current == null) return false;
        String v = affinityValue();
        // a request that gets a new cookie needs a connection of its own, whose first answer carries it
        return newCookie != null || v != null && !BestHostSelector.staysOn(targetSystem, current, v);
    }

    private String affinityValue() {
        String by = targetSystem.getAffinityKey();
        if (by == null || by.isBlank() || "ip".equals(by)) return clientIp;
        if (by.startsWith("header:")) return headers == null ? null : headers.get(by.substring(7));
        String value = cookie(COOKIE);
        if (value != null || lastGoodKey != null || shared) return value;   // a shared answer must not carry one visitor's cookie
        if (newCookie == null) newCookie = java.util.UUID.randomUUID().toString();
        return newCookie;
    }

    /** This request's answer is cached and given to other visitors too. */
    private boolean shared;

    public void setShared(boolean shared) {
        this.shared = shared;
    }

    private String cookie(String name) {
        if (headers == null) return null;
        for (String h : headers.getAll("Cookie"))
            for (String c : h.split(";")) {
                int eq = c.indexOf('=');
                if (eq > 0 && c.substring(0, eq).trim().equals(name) && eq < c.length() - 1) return c.substring(eq + 1).trim();
            }
        return null;
    }

    /** The Set-Cookie value for the first answer after ScaleGuard gave this visitor an id; null afterwards. It holds no secret. */
    public String takeSetCookie(boolean tls) {
        String v = newCookie;
        newCookie = null;
        return v == null ? null : COOKIE + "=" + v + "; Path=/; HttpOnly; SameSite=Lax" + (tls ? "; Secure" : "");
    }

    private String uri;

    public String getUri() {
        return uri;
    }

    public void setUri(String uri) {
        this.uri = uri;
    }

    private String clientIp;

    public HttpHeaders getHeaders() {
        return headers;
    }

    public void setHeaders(HttpHeaders headers) {
        this.headers = headers;
    }

    private HttpHeaders headers;

    public String getClientIp() {
        return clientIp;
    }

    public void setClientIp(String clientIp) {
        this.clientIp = clientIp;
    }

    public String getTargetHost() {
        return targetHost;
    }

    public void setTargetHost(String targetHost) {
        this.targetHost = targetHost;
    }

    public void setStartTime(long startTime) {
        this.startTime = startTime;
    }

    private long startTime;

    public RouteTarget(SourceSystem sourceSystem,TargetSystem targetSystem){
        this.sourceSystem=sourceSystem;
        this.targetSystem=targetSystem;
        this.startTime = System.currentTimeMillis();
    }

    public long getStartTime() {
        return startTime;
    }


    public SourceSystem getSourceSystem() {
        return sourceSystem;
    }

    public void setSourceSystem(SourceSystem sourceSystem) {
        this.sourceSystem = sourceSystem;
    }

    public TargetSystem getTargetSystem() {
        return targetSystem;
    }

    public void setTargetSystem(TargetSystem targetSystem) {
        this.targetSystem = targetSystem;
    }
}
