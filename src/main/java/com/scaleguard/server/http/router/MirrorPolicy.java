package com.scaleguard.server.http.router;

/**
 * A request mirror on a target (Envoy's request_mirror_policies, plus store-and-forward). Every request the target
 * proxies that matches (methods, path regex, percent) is also sent to {@code url}; the client only ever sees the
 * primary's answer. Durable mirrors queue copies in the analytics DuckDB and deliver them in order, retrying until the
 * secondary takes them, so a secondary that is down or paused catches up later. See TrafficMirror.
 * Optional numbers: null or <= 0 = default.
 */
public class MirrorPolicy {
    private String name;               // unique per target
    private String url;                // base URL, e.g. http://new-system:8080; the request's path and query are appended
    private Integer percent;           // share of matching requests mirrored (default 100)
    private String methods;            // comma separated, empty = all
    private String pattern;            // regex on the path, empty = all
    private Boolean onlyIfPrimaryOk;   // mirror only requests the primary answered below 400 (default true)
    private Boolean durable;           // queue in DuckDB, deliver in order with retries (default false = fire and forget)
    private Integer maxAttempts;       // durable: attempts before a copy is set aside as dead (default 0 = keep trying)
    private Integer timeoutSeconds;    // per delivery (default 10)
    private Boolean disabled;

    public String getName() { return name; }
    public void setName(String v) { this.name = v; }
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

    public int percent() { return percent != null && percent > 0 ? Math.min(100, percent) : 100; }
    public boolean onlyIfPrimaryOk() { return !Boolean.FALSE.equals(onlyIfPrimaryOk); }
    public boolean durable() { return Boolean.TRUE.equals(durable); }
    public int maxAttempts() { return maxAttempts != null && maxAttempts > 0 ? maxAttempts : 0; }
    public int timeoutSeconds() { return timeoutSeconds != null && timeoutSeconds > 0 ? Math.min(600, timeoutSeconds) : 10; }
    public boolean enabled() { return !Boolean.TRUE.equals(disabled) && url != null && !url.isBlank() && name != null && !name.isBlank(); }
}
