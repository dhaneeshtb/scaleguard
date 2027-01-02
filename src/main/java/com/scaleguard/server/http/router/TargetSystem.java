package com.scaleguard.server.http.router;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.scaleguard.server.http.cache.CachedResource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class TargetSystem {
  public List<CachedResource> getCachedResources() {
    return cachedResources;
  }

  public void setCachedResources(List<CachedResource> cachedResources) {
    this.cachedResources = cachedResources;
  }

  private List<CachedResource> cachedResources;
  private List<HostGroup> hostGroups;
  private String host;
  private String port;

  public String getHostGroupId() {
    return hostGroupId;
  }

  public void setHostGroupId(String hostGroupId) {
    this.hostGroupId = hostGroupId;
  }

  private String hostGroupId;


  public List<HostGroup> getHostGroups() {
    return hostGroups;
  }


  @JsonIgnore
  public HostGroup  getHostGroup() {
    return getHostGroup(null, null);
  }

  /** @param key what a SESSION_AFFINITY target keeps on one server; {@code failed}: servers it must not use any more */
  HostGroup getHostGroup(String key, java.util.Set<HostGroup> failed) {
    if (hostGroups == null || hostGroups.isEmpty()) {
      return null;
    }
    return BestHostSelector.getBestHost(hostGroups, BestHostSelector.parseStrategy(lbStrategy), key, slowStartSeconds(), failed);
  }

  @JsonIgnore
  public boolean isSessionAffinity() {
    return "SESSION_AFFINITY".equalsIgnoreCase(lbStrategy);
  }

  /** What identifies a visitor for SESSION_AFFINITY: "ip" (default), "cookie" (one ScaleGuard sets) or "header:NAME". */
  private String affinityKey;
  public String getAffinityKey() { return affinityKey; }
  public void setAffinityKey(String v) { this.affinityKey = v; }

  /** Seconds over which a new or returning server gets back to its full share of traffic; null or <= 0 = at once. */
  private Integer slowStartSeconds;
  public Integer getSlowStartSeconds() { return slowStartSeconds; }
  public void setSlowStartSeconds(Integer v) { this.slowStartSeconds = v; }
  public int slowStartSeconds() { return slowStartSeconds == null ? 0 : Math.min(3600, slowStartSeconds); }

  /** Idle connections kept per server and processor core for HTTP/2 and HTTP/3 requests (nginx keepalive); null or <= 0 = none. */
  private Integer keepaliveConnections;
  public Integer getKeepaliveConnections() { return keepaliveConnections; }
  public void setKeepaliveConnections(Integer v) { this.keepaliveConnections = v; }
  /**
   * Server connections kept open for the next HTTP/2 or HTTP/3 request (nginx "keepalive"). Not set (null, or -1 as the
   * console sends it) = the default ({@code -Dscaleguard.keepaliveConnections}, 512); 0 = a new connection for every
   * such request, as it was before. This is how many may WAIT, per server and I/O thread, not how many are opened: that follows
   * the requests under way at once. With fewer places than that, every answer beyond them closes its connection and the next
   * request opens one (measured: 32 places and 200 HTTP/2 requests at once gave half the throughput of 512).
   */
  static final int DEFAULT_KEEPALIVE = Math.clamp(Integer.getInteger("scaleguard.keepaliveConnections", 512), 0, 1000);
  public int keepaliveConnections() { return keepaliveConnections == null || keepaliveConnections < 0 ? DEFAULT_KEEPALIVE : Math.clamp(keepaliveConnections, 0, 1000); }

  /** What is wrong with these settings, in words for the admin, or null. */
  public String problem() {
    if (affinityKey != null && !affinityKey.isBlank() && !affinityKey.matches("ip|cookie|header:[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}"))
      return "Session affinity key must be ip, cookie or header:NAME.";
    if (keepaliveConnections != null && keepaliveConnections > 1000) return "At most 1000 connections can be kept open per server.";
    if (slowStartSeconds != null && slowStartSeconds > 3600) return "Slow start can be at most 3600 seconds.";
    return null;
  }


  @JsonIgnore
  public boolean isLeastLoaded() {
    return "LEAST_LOADED".equalsIgnoreCase(lbStrategy);
  }

  public void setHostGroups(List<HostGroup> hostGroups) {
    this.hostGroups = hostGroups;
  }

  private String scheme;
  private String basePath;
  private String id;
  private String name;
  private String groupId;
  private Map<String, String> includeHeaders = new HashMap<>();
  private Map<String, String> excludeHeaders = new HashMap<>();

  public boolean isEnableCache() {
    return Boolean.TRUE.equals(enableCache);
  }

  public void setEnableCache(boolean enableCache) {
    this.enableCache = enableCache;
  }

  private Boolean enableCache;   // null in a partial update = keep the saved value

  private String lbStrategy;

  /*
   * Upstream behaviour, after nginx's proxy_* directives. null or <= 0 = the server default.
   *   connectTimeoutMs   proxy_connect_timeout       (default scaleguard.connectTimeoutMs, 5000)
   *   readTimeoutSeconds proxy_read_timeout          (default scaleguard.readTimeoutSeconds, 60) → 504 when exceeded
   *   retries            proxy_next_upstream_tries−1 (connect failures retried on another backend; default 1)
   *   tlsVerify          proxy_ssl_verify            (default false, as in nginx)
   *   tlsServerName      proxy_ssl_name              (SNI / verified name; default the backend's host)
   */
  private Integer connectTimeoutMs;
  private Integer readTimeoutSeconds;
  private Integer retries;
  private Boolean tlsVerify;
  private String tlsServerName;

  public Integer getConnectTimeoutMs() { return connectTimeoutMs; }
  public void setConnectTimeoutMs(Integer v) { this.connectTimeoutMs = v; }
  public Integer getReadTimeoutSeconds() { return readTimeoutSeconds; }
  public void setReadTimeoutSeconds(Integer v) { this.readTimeoutSeconds = v; }
  public Integer getRetries() { return retries; }
  public void setRetries(Integer v) { this.retries = v; }
  public Boolean getTlsVerify() { return tlsVerify; }
  public void setTlsVerify(Boolean v) { this.tlsVerify = v; }
  public String getTlsServerName() { return tlsServerName; }
  public void setTlsServerName(String v) { this.tlsServerName = v; }

  private static final int DEFAULT_CONNECT_MS = Integer.getInteger("scaleguard.connectTimeoutMs", 5_000);
  private static final int DEFAULT_READ_S = Integer.getInteger("scaleguard.readTimeoutSeconds", 60);
  private static final int DEFAULT_RETRIES = Integer.getInteger("scaleguard.connectRetries", 1);

  public int connectTimeoutMillis() { return connectTimeoutMs != null && connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_CONNECT_MS; }
  public long readTimeoutMillis() { return (readTimeoutSeconds != null && readTimeoutSeconds > 0 ? readTimeoutSeconds : DEFAULT_READ_S) * 1000L; }
  /** Connect retries on another backend; a negative value means the default, 0 turns retries off. */
  public int connectRetries() { return retries != null && retries >= 0 ? retries : DEFAULT_RETRIES; }

  /*
   * Resilience (see CircuitBreaker). Optional numbers: null or <= 0 = default.
   *   circuitBreaker      open the circuit when cbErrorPercent of at least cbMinRequests requests in the last
   *                       cbWindowSeconds failed; short-circuit for cbOpenSeconds, then let one trial through
   *   serveLastGood       keep the last 2xx answer per cache key (method, URI, host, rule key headers, body checksum)
   *                       and serve it when the circuit is open or the upstream fails (5xx, timeout, refused)
   *   lastGoodTtlSeconds  how long a last good answer can be served (default 1 day)
   */
  private Boolean circuitBreaker;
  private Integer cbErrorPercent;
  private Integer cbMinRequests;
  private Integer cbWindowSeconds;
  private Integer cbOpenSeconds;
  private Boolean serveLastGood;
  private Integer lastGoodTtlSeconds;

  public Boolean getCircuitBreaker() { return circuitBreaker; }
  public void setCircuitBreaker(Boolean v) { this.circuitBreaker = v; }
  public Integer getCbErrorPercent() { return cbErrorPercent; }
  public void setCbErrorPercent(Integer v) { this.cbErrorPercent = v; }
  public Integer getCbMinRequests() { return cbMinRequests; }
  public void setCbMinRequests(Integer v) { this.cbMinRequests = v; }
  public Integer getCbWindowSeconds() { return cbWindowSeconds; }
  public void setCbWindowSeconds(Integer v) { this.cbWindowSeconds = v; }
  public Integer getCbOpenSeconds() { return cbOpenSeconds; }
  public void setCbOpenSeconds(Integer v) { this.cbOpenSeconds = v; }
  public Boolean getServeLastGood() { return serveLastGood; }
  public void setServeLastGood(Boolean v) { this.serveLastGood = v; }
  public Integer getLastGoodTtlSeconds() { return lastGoodTtlSeconds; }
  public void setLastGoodTtlSeconds(Integer v) { this.lastGoodTtlSeconds = v; }

  public int cbErrorPercent() { return cbErrorPercent != null && cbErrorPercent > 0 ? Math.min(100, cbErrorPercent) : 50; }
  public int cbMinRequests() { return cbMinRequests != null && cbMinRequests > 0 ? cbMinRequests : 20; }
  public int cbWindowSeconds() { return cbWindowSeconds != null && cbWindowSeconds > 0 ? Math.min(120, cbWindowSeconds) : 10; }
  public int cbOpenSeconds() { return cbOpenSeconds != null && cbOpenSeconds > 0 ? cbOpenSeconds : 30; }
  public boolean serveLastGood() { return Boolean.TRUE.equals(serveLastGood); }
  public int lastGoodTtlSeconds() { return lastGoodTtlSeconds != null && lastGoodTtlSeconds > 0 ? lastGoodTtlSeconds : 86_400; }

  /** Request mirrors (shadow copies to other systems); see MirrorPolicy. */
  private List<MirrorPolicy> mirrors;

  public List<MirrorPolicy> getMirrors() { return mirrors; }
  public void setMirrors(List<MirrorPolicy> mirrors) { this.mirrors = mirrors; }

  public String getLbStrategy() {
    return lbStrategy;
  }

  public void setLbStrategy(String lbStrategy) {
    this.lbStrategy = lbStrategy;
  }

  public String getHost() {
    return host;
  }

  public void setHost(String host) {
    this.host = host;
  }

  public String getPort() {
    return port;
  }

  public void setPort(String port) {
    this.port = port;
  }

  public String getScheme() {
    return scheme;
  }

  public void setScheme(String scheme) {
    this.scheme = scheme;
  }

  public String getBasePath() {
    return basePath;
  }

  public void setBasePath(String basePath) {
    this.basePath = basePath;
  }

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getGroupId() {
    return groupId;
  }

  public void setGroupId(String groupId) {
    this.groupId = groupId;
  }

  public Map<String, String> getIncludeHeaders() {
    return includeHeaders;
  }

  public void setIncludeHeaders(Map<String, String> includeHeaders) {
    this.includeHeaders = includeHeaders;
  }

  public Map<String, String> getExcludeHeaders() {
    return excludeHeaders;
  }

  public void setExcludeHeaders(Map<String, String> excludeHeaders) {
    this.excludeHeaders = excludeHeaders;
  }
}
