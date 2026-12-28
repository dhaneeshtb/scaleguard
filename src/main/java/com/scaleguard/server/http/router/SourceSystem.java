package com.scaleguard.server.http.router;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/***
 * in case of kafka
 * scheme : kafka
 * path: topicname
 * groupid: appid
 * 
 */
public class SourceSystem {

  private String host;

  // null in a partial update = keep the saved value
  private Boolean tunnel;

  public boolean isTunnel() {
    return Boolean.TRUE.equals(tunnel);
  }

  public void setTunnel(boolean tunnel) {
    this.tunnel = tunnel;
  }

  private String port;
  private String scheme;
  private String basePath;
  private String id;
  private String name;
  private String groupId;
  private String target;//instance id or groupid
  private Boolean async;

  private String asyncEngine;

  public String getAsyncEngine() {
    return asyncEngine;
  }

  public void setAsyncEngine(String asyncEngine) {
    this.asyncEngine = asyncEngine;
  }

  private String callbackId;
  private String jwtKeylookup;

  private String certificateId;

  public String getSecappid() {
    return secappid;
  }

  public void setSecappid(String secappid) {
    this.secappid = secappid;
  }

  private String secappid;

  /** Scopes an access token must carry on this route (space or comma separated); blank = any token for the app. */
  private String oauthScopes;

  public String getOauthScopes() { return oauthScopes; }
  public void setOauthScopes(String oauthScopes) { this.oauthScopes = oauthScopes; }

  public boolean isAutoProcure() {
    return Boolean.TRUE.equals(autoProcure);
  }

  public void setAutoProcure(boolean autoProcure) {
    this.autoProcure = autoProcure;
  }

  private Boolean autoProcure;

  public String getCertificateId() {
    return certificateId;
  }

  public void setCertificateId(String certificateId) {
    this.certificateId = certificateId;
  }

  public TargetSystem getTargetSystem() {
    return targetSystem;
  }

  public void setTargetSystem(TargetSystem targetSystem) {
    this.targetSystem = targetSystem;
  }

  private TargetSystem targetSystem;

  public String getHeaderLookup() {
    return headerLookup;
  }

  public void setHeaderLookup(String headerLookup) {
    setJwtKeylookup(headerLookup);
  }

  private String headerLookup;

  public Map<String, List<String>> getKeyLookupMap() {
    return keyLookupMap;
  }

  public void setKeyLookupMap(
      Map<String, List<String>> keyLookupMap) {
    this.keyLookupMap = keyLookupMap;
  }

  private Map<String, List<String>> keyLookupMap=new HashMap<>();

  public String getJwtKeylookup() {
    return jwtKeylookup;
  }

  public void setJwtKeylookup(String jwtKeylookup) {
    this.jwtKeylookup = jwtKeylookup;
    if(jwtKeylookup!=null) {
      Arrays.stream(jwtKeylookup.split(";")).forEach(s-> {
        String[] tups =s.split(":");
        if(tups.length==2) {
          keyLookupMap.put(tups[0], Arrays.asList(tups[1].split(",")));
        }
      });
    }
  }

  /**
   * Per-route rate limit in requests per minute per client.
   * null or negative = use the global setting; 0 = unlimited for this route.
   */
  private Integer rateLimit;

  /*
   * Client-facing protocols for this route, like nginx's per-server "http2 on", "http3 on" and "grpc_pass".
   * null = on (the default); false = off. HTTP/1.1 is always available.
   */
  private Boolean http2;
  private Boolean http3;
  private Boolean grpc;

  public Boolean getHttp2() { return http2; }
  public void setHttp2(Boolean http2) { this.http2 = http2; }
  public Boolean getHttp3() { return http3; }
  public void setHttp3(Boolean http3) { this.http3 = http3; }
  public Boolean getGrpc() { return grpc; }
  public void setGrpc(Boolean grpc) { this.grpc = grpc; }

  /** SEO &amp; AEO analysis (crawlers, AI assistants, search visits, site audit) for this route. null/false = off: opt-in. */
  private Boolean seo;
  public Boolean getSeo() { return seo; }
  public void setSeo(Boolean seo) { this.seo = seo; }
  public boolean seoEnabled() { return Boolean.TRUE.equals(seo); }

  /** HTTP/2 (ALPN h2 over TLS, h2c with prior knowledge on plain HTTP) is accepted for this route. */
  public boolean http2Enabled() { return !Boolean.FALSE.equals(http2); }
  /** HTTP/3 over QUIC is offered (Alt-Svc) and accepted for this route; HTTPS routes only. */
  public boolean http3Enabled() { return !Boolean.FALSE.equals(http3) && "https".equalsIgnoreCase(scheme); }
  /** gRPC calls are proxied end to end over HTTP/2; needs HTTP/2. */
  public boolean grpcEnabled() { return !Boolean.FALSE.equals(grpc) && http2Enabled(); }

  /*
   * Per-route IP access, like nginx "allow …; deny …;" in a server block. Comma-separated IPs / CIDRs.
   * ipAllow non-empty = only these clients may use the route; ipDeny = refused. Checked after the gateway blocklist.
   */
  private String ipAllow;
  private String ipDeny;
  private transient volatile String compiledAllowSrc, compiledDenySrc;
  private transient volatile com.scaleguard.server.http.utils.CidrSet compiledAllow, compiledDeny;

  public String getIpAllow() { return ipAllow; }
  public void setIpAllow(String v) { this.ipAllow = v; }
  public String getIpDeny() { return ipDeny; }
  public void setIpDeny(String v) { this.ipDeny = v; }

  /** True when this route's allow/deny lists refuse the client (or the connecting peer, for deny). */
  public boolean refusesClient(String peerIp, String clientIp) {
    String d = ipDeny;
    if (d != null && !d.isBlank()) {
      if (!d.equals(compiledDenySrc)) { compiledDeny = com.scaleguard.server.http.utils.CidrSet.parse(d); compiledDenySrc = d; }
      if (compiledDeny.contains(clientIp) || (peerIp != null && compiledDeny.contains(peerIp))) return true;
    }
    String a = ipAllow;
    if (a != null && !a.isBlank()) {
      if (!a.equals(compiledAllowSrc)) { compiledAllow = com.scaleguard.server.http.utils.CidrSet.parse(a); compiledAllowSrc = a; }
      if (!compiledAllow.isEmpty() && !compiledAllow.contains(clientIp)) return true;
    }
    return false;
  }

  /** Login protection for apps with their own sign-in (brute force, bans, bot check, countries, alerts). null/off = none. */
  private com.scaleguard.server.security.LoginGuard.Config loginGuard;
  public com.scaleguard.server.security.LoginGuard.Config getLoginGuard() { return loginGuard; }
  public void setLoginGuard(com.scaleguard.server.security.LoginGuard.Config loginGuard) { this.loginGuard = loginGuard; }

  /** Bot check for the route or some of its paths; null = off. */
  private com.scaleguard.server.security.BotCheck.Config botCheck;
  public com.scaleguard.server.security.BotCheck.Config getBotCheck() { return botCheck; }
  public void setBotCheck(com.scaleguard.server.security.BotCheck.Config botCheck) { this.botCheck = botCheck; }

  /** Sign-in with an OpenID Connect provider in front of this route (docs/SIGN_IN.md). Null or disabled = no sign-in. */
  private com.scaleguard.server.security.SignIn.Config signIn;
  public com.scaleguard.server.security.SignIn.Config getSignIn() { return signIn; }
  public void setSignIn(com.scaleguard.server.security.SignIn.Config signIn) { this.signIn = signIn; }

  /** AI and SEO-tool crawlers this route refuses, by kind (docs/BOT_CHECK.md). Null = all allowed. */
  private com.scaleguard.server.analytics.Crawlers.Policy crawlers;
  public com.scaleguard.server.analytics.Crawlers.Policy getCrawlers() { return crawlers; }
  public void setCrawlers(com.scaleguard.server.analytics.Crawlers.Policy crawlers) { this.crawlers = crawlers; }

  /** Send visitors of http:// to this HTTPS route (308). null/false = off. */
  private Boolean httpsRedirect;
  public Boolean getHttpsRedirect() { return httpsRedirect; }
  public void setHttpsRedirect(Boolean httpsRedirect) { this.httpsRedirect = httpsRedirect; }
  public boolean redirectsToHttps() { return Boolean.TRUE.equals(httpsRedirect) && "https".equalsIgnoreCase(scheme); }

  /** Strict-Transport-Security: days browsers use https only for this host. null/0 = no header. */
  private Integer hstsDays;
  public Integer getHstsDays() { return hstsDays; }
  public void setHstsDays(Integer hstsDays) { this.hstsDays = hstsDays; }
  /** The Strict-Transport-Security value, or null. */
  public String hsts() { return hstsDays == null || hstsDays <= 0 ? null : "max-age=" + hstsDays * 86_400L; }

  /** Accept access tokens of another issuer (OpenID Connect provider) on this route. Blank = none. */
  private String tokenIssuer;
  /** Audience such a token must carry (space or comma separated; any one of them). */
  private String tokenAudience;
  /** The issuer's key set; blank = found through its /.well-known/openid-configuration. */
  private String tokenJwksUrl;
  public String getTokenIssuer() { return tokenIssuer; }
  public void setTokenIssuer(String tokenIssuer) { this.tokenIssuer = tokenIssuer; }
  public String getTokenAudience() { return tokenAudience; }
  public void setTokenAudience(String tokenAudience) { this.tokenAudience = tokenAudience; }
  public String getTokenJwksUrl() { return tokenJwksUrl; }
  public void setTokenJwksUrl(String tokenJwksUrl) { this.tokenJwksUrl = tokenJwksUrl; }
  public boolean externalTokens() { return tokenIssuer != null && !tokenIssuer.isBlank(); }

  /** Availability objective in percent (99.9): an alert is sent when its error budget burns too fast. null/0 = none. */
  private Double sloTarget;
  public Double getSloTarget() { return sloTarget; }
  public void setSloTarget(Double sloTarget) { this.sloTarget = sloTarget; }

  /** What is wrong with these settings, or null. */
  public String problem() {
    if (botCheck != null && botCheck.problem() != null) return botCheck.problem();
    if (crawlers != null && crawlers.problem() != null) return crawlers.problem();
    if (signIn != null && signIn.problem() != null) return signIn.problem();
    if (hstsDays != null && (hstsDays < -1 || hstsDays > 730)) return "Strict-Transport-Security must be 0 (off) to 730 days.";
    if (sloTarget != null && sloTarget > 0 && (sloTarget < 90 || sloTarget > 99.99)) return "The availability objective must be between 90 and 99.99 percent.";
    return com.scaleguard.server.security.oauth.ExternalTokens.problem(this);
  }

  public Integer getRateLimit() {
    return rateLimit;
  }

  public void setRateLimit(Integer rateLimit) {
    this.rateLimit = rateLimit;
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

  public boolean isAsync() {
    return Boolean.TRUE.equals(async);
  }

  public void setAsync(boolean async) {
    this.async = async;
  }

  public String getCallbackId() {
    return callbackId;
  }

  public void setCallbackId(String callbackId) {
    this.callbackId = callbackId;
  }

  public String getTarget() {
    return target;
  }

  public void setTarget(String target) {
    this.target = target;
  }
}
