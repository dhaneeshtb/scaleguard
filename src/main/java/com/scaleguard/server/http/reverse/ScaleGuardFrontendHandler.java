/*
 * Copyright 2012 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package com.scaleguard.server.http.reverse;

import com.scaleguard.server.analytics.AccessLog;
import com.scaleguard.server.analytics.AccessLogStore;
import com.scaleguard.server.analytics.AccessRecord;
import com.scaleguard.server.analytics.TraceContext;
import com.scaleguard.server.http.router.AccessLists;
import com.scaleguard.server.http.router.ClientIpResolver;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.PassiveHealthManager;
import com.scaleguard.server.http.router.RateLimitManager;
import com.scaleguard.server.http.router.RouteTarget;
import com.scaleguard.server.security.waf.WafEngine;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;


public class ScaleGuardFrontendHandler extends ChannelInboundHandlerAdapter {

  private static final Logger logger
          = LoggerFactory.getLogger(ScaleGuardFrontendHandler.class);

  private static final RateLimitManager rateLimitManager = RateLimitManager.getInstance();

  private Channel outboundChannel;

  private RouteTarget targetSystem;

  /** Access-log record of the request being handled (set per request in channelRead). */
  private AccessRecord current;
  /** The current request's login-protection attempt (null when its route has none), matched to the backend's answer. */
  private com.scaleguard.server.security.LoginGuard.Attempt loginAttempt;

  private static final AccessLogStore ACCESS_LOG = AccessLogStore.getInstance();

  /**
   * Starts an access-log record for a routed request and propagates a W3C traceparent upstream.
   * Admin/internal requests (no route) aren't logged.
   */
  private static AccessRecord startRecord(ChannelHandlerContext ctx, Object msg, RouteTarget ts, String clientIp) {
    if (ts == null || !(msg instanceof HttpRequest req)) return null;
    // traffic recording (record/replay for migrations): one volatile read while nothing is being recorded
    com.scaleguard.server.analytics.TrafficRecorder.Capture cap = com.scaleguard.server.analytics.TrafficRecorder.ACTIVE
            ? com.scaleguard.server.analytics.TrafficRecorder.capture(ts.getSourceSystem() != null ? ts.getSourceSystem().getId() : null, req)
            : null;
    // request mirroring (shadow copies to other systems): nothing to do unless the target has mirrors
    java.util.List<com.scaleguard.server.analytics.TrafficMirror.Copy> mir = com.scaleguard.server.analytics.TrafficMirror.copies(ts.getTargetSystem(), req);
    if (cap == null && mir == null && !ACCESS_LOG.isRecording()) return null;
    io.netty.handler.codec.http.HttpHeaders h = req.headers();
    AccessRecord r = new AccessRecord();
    r.capture = cap;
    r.mirrors = mir;
    r.traceId = TraceContext.traceId(h.get("traceparent"));
    if (TraceContext.HEADERS) h.set("traceparent", TraceContext.traceparent(r.traceId));
    fill(r, ctx, req, clientIp);
    if (ts.getSourceSystem() != null) {
      r.routeId = ts.getSourceSystem().getId();
      r.routeName = ts.getSourceSystem().getName() != null ? ts.getSourceSystem().getName() : ts.getSourceSystem().getHost();
    }
    return r;
  }

  /** The request's own fields: client, method, host, path, protocol, agent, referrer, size. */
  private static AccessRecord fill(AccessRecord r, ChannelHandlerContext ctx, HttpRequest req, String clientIp) {
    io.netty.handler.codec.http.HttpHeaders h = req.headers();
    r.clientIp = clientIp;
    r.method = req.method().name();
    r.host = h.get(io.netty.handler.codec.http.HttpHeaderNames.HOST);
    r.setUri(req.uri());
    r.protocol = ctx.channel() instanceof io.netty.handler.codec.http2.Http2StreamChannel ? "HTTP/2"
            : com.scaleguard.server.http.h3.Http3Listener.isHttp3(ctx.channel()) ? "HTTP/3" : req.protocolVersion().text();
    r.tls = com.scaleguard.server.http.h2.ProtocolPipelines.isTls(ctx.channel());
    r.userAgent = h.get(io.netty.handler.codec.http.HttpHeaderNames.USER_AGENT);
    r.referer = h.get(io.netty.handler.codec.http.HttpHeaderNames.REFERER);
    if (req instanceof FullHttpRequest full) r.bytesIn = full.content().readableBytes();
    return r;
  }

  /** Adds X-Trace-Id to a locally generated error response so it can be found in the access log. */
  private static java.util.Map<String, String> withTrace(AccessRecord rec, java.util.Map<String, String> headers) {
    if (rec == null || rec.traceId == null || !TraceContext.HEADERS) return headers;
    java.util.Map<String, String> m = new java.util.HashMap<>(headers);
    m.put("X-Trace-Id", rec.traceId);
    return m;
  }

  /** Extra headers for answers we make ourselves (functions, sites): the trace id and Strict-Transport-Security. */
  private static java.util.Map<String, String> extras(AccessRecord rec, RouteTarget ts, ChannelHandlerContext ctx) {
    java.util.Map<String, String> m = withTrace(rec, java.util.Map.of());
    String hsts = ts.getSourceSystem().hsts();
    if (hsts == null || !com.scaleguard.server.http.h2.ProtocolPipelines.isTls(ctx.channel())) return m;
    m = new java.util.HashMap<>(m);
    m.put("Strict-Transport-Security", hsts);
    return m;
  }

  /**
   * http:// visitors of a route with "redirect to HTTPS" get a 308 (keeps method and body). Not for the gateway's own
   * pages and certificate checks, nor behind a proxy that already spoke https with the visitor.
   */
  private static boolean redirectToHttps(ChannelHandlerContext ctx, Object msg, String clientIp) {
    if (!(msg instanceof HttpRequest req)) return false;
    String host = req.headers().get(io.netty.handler.codec.http.HttpHeaderNames.HOST), uri = req.uri();
    com.scaleguard.server.http.router.SourceSystem to = com.scaleguard.server.http.router.RouteTable.getInstance().httpsRedirect(host, uri);
    if (to == null || !uri.startsWith("/") || uri.startsWith("/.well-known") || uri.startsWith("/adminui") || uri.contains("?scaleguard=true")
            || "https".equalsIgnoreCase(req.headers().get("X-Forwarded-Proto"))
            || com.scaleguard.server.http.h2.ProtocolPipelines.isTls(ctx.channel())) return false;
    if (ACCESS_LOG.isRecording()) {
      AccessRecord r = fill(new AccessRecord(), ctx, req, clientIp);
      r.routeId = to.getId();
      r.routeName = to.getName() != null ? to.getName() : to.getHost();
      r.finish(308, AccessRecord.REDIRECTED);
    }
    int colon = to.getHost().indexOf(':');
    String name = colon < 0 ? to.getHost() : to.getHost().substring(0, colon), p = colon < 0 ? to.getPort() : to.getHost().substring(colon + 1);
    DefaultResponseHandler.getInstance().handleResponse(ctx, new RequestRoutingResponse(308, "")
            .header("Location", "https://" + name + (p == null || p.isBlank() || "443".equals(p) ? "" : ":" + p) + uri));
    return true;
  }

  /** Browsers send CORS preflights without the token, so the app has to answer them itself. */
  private static boolean isPreflight(RouteTarget ts, Object msg) {
    return ts.getSourceSystem().externalTokens() && msg instanceof HttpRequest req
            && io.netty.handler.codec.http.HttpMethod.OPTIONS.equals(req.method()) && req.headers().contains("Access-Control-Request-Method");
  }

  /**
   * Runs {@code go} for a request that missed the cache, or lets it wait when its rule collapses identical requests and
   * one is already on its way. Returns whether msg was handed on (else the caller releases it).
   */
  private boolean collapsed(RouteTarget ts, ChannelHandlerContext ctx, Object msg, com.scaleguard.server.http.cache.CachedResponse cr,
                            java.util.function.BooleanSupplier go) {
    if (cr == null || cr.getKey() == null || cr.getResource() == null || !cr.getResource().isCollapse()) return go.getAsBoolean();
    final AccessRecord rec = current;
    final com.scaleguard.server.security.LoginGuard.Attempt attempt = loginAttempt;
    boolean lead = com.scaleguard.server.http.cache.Collapse.lead(ctx, cr.getKey(), () -> {
      boolean handedOn = false;
      try {
        if (!ctx.channel().isActive()) return;
        current = rec;
        loginAttempt = attempt;
        if (inboundHandler.serveCached(ctx, ts, cr.getKey())) return;
        handedOn = go.getAsBoolean();
      } catch (Exception e) {
        logger.error("A request that waited for an identical one failed: {}", e.toString(), e);
        DefaultResponseHandler.getInstance().handleFailure(ctx, "internal server error", HttpResponseStatus.INTERNAL_SERVER_ERROR);
      } finally {
        if (!handedOn) io.netty.util.ReferenceCountUtil.release(msg);
      }
    });
    if (!lead) return true;
    boolean handedOn = go.getAsBoolean();
    if (!handedOn && !"function".equalsIgnoreCase(ts.getTargetSystem().getScheme())) com.scaleguard.server.http.cache.Collapse.done(cr.getKey());
    return handedOn;
  }

  private int port = 80;

  private static final InboundMessageHandler inboundHandler = new InboundMessageHandler();

  public ScaleGuardFrontendHandler() {
  }

  public ScaleGuardFrontendHandler(int port) {
    this.port = port;
  }

  /**
   * Closes the specified channel after all queued write requests are flushed.
   */
  static void closeOnFlush(Channel ch) {
    if (ch != null && ch.isActive()) {
      if (ch.parent() != null && !(ch instanceof io.netty.channel.socket.SocketChannel)) {
        // HTTP/2 / HTTP/3 stream: its codec only accepts HTTP objects, so flush what's queued and close the stream
        ch.flush();
        ch.close();
        return;
      }
      ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
    }
  }

  @Override
  public void channelActive(ChannelHandlerContext ctx) {
    ctx.channel().config().setAutoRead(true);
  }

  private String portText;

  private String portText() {
    String p = portText;
    return p != null ? p : (portText = String.valueOf(port));
  }

  /** The connection's peer address never changes, so it is turned into a string once per connection, not per request. */
  private String cachedPeerIp;

  private String peerIp(ChannelHandlerContext ctx) {
    String p = cachedPeerIp;
    if (p == null) {
      InetSocketAddress peer = com.scaleguard.server.http.h3.Http3Listener.peer(ctx.channel());
      p = cachedPeerIp = peer != null ? peer.getAddress().getHostAddress() : "unknown";
    }
    return p;
  }

  @Override
  public void channelRead(final ChannelHandlerContext ctx, Object msg) {
    String inAddress = "unknown";
    boolean forwarded = false;
    try {
      String peerIp = peerIp(ctx);
      // Real client IP: X-Forwarded-For is only honoured when the peer is a trusted proxy.
      String xff = msg instanceof HttpRequest ? ((HttpRequest) msg).headers().get(InboundMessageHandler.X_FORWARDED_FOR) : null;
      inAddress = ClientIpResolver.resolve(peerIp, xff);

      if (redirectToHttps(ctx, msg, inAddress)) return;

      RouteTarget ts = inboundHandler.matchTarget(ctx, msg, portText(), peerIp, xff, inAddress);
      // Access log / analytics record for routed traffic (null when analytics is off or it's an admin request)
      AccessRecord rec = startRecord(ctx, msg, ts, inAddress);
      current = rec;

      // Per-route protocols (nginx "http2 off" / "http3 off" on a server): a request that arrived over a protocol
      // its route turned off gets 421 Misdirected Request, which tells the client to retry on a new connection —
      // where ALPN / Alt-Svc no longer offer that protocol for this host.
      if (ts != null && ts.getSourceSystem() != null) {
        boolean h2 = ctx.channel() instanceof io.netty.handler.codec.http2.Http2StreamChannel;
        boolean h3 = com.scaleguard.server.http.h3.Http3Listener.isHttp3(ctx.channel());
        if ((h2 && !ts.getSourceSystem().http2Enabled()) || (h3 && !ts.getSourceSystem().http3Enabled())) {
          if (rec != null) rec.finish(421, AccessRecord.MISDIRECTED);
          DefaultResponseHandler.getInstance().handleFailure(ctx,
                  (h3 ? "HTTP/3" : "HTTP/2") + " is turned off for this route; retry over " + (h3 ? "HTTP/2 or HTTP/1.1" : "HTTP/1.1"),
                  HttpResponseStatus.MISDIRECTED_REQUEST);
          return;
        }
      }

      // IP access lists: the gateway blocklist (Rate limiting page), then the route's own allow/deny. Routed traffic only —
      // the admin API isn't subject to them, so an operator can't lock themselves out.
      if (ts != null && (AccessLists.get().isBlocked(peerIp, inAddress)
              || com.scaleguard.server.security.ReputationLists.listed(inAddress)       // one field read while no list is set
              || (ts.getSourceSystem() != null && ts.getSourceSystem().refusesClient(peerIp, inAddress)))) {
        if (rec != null) rec.finish(403, AccessRecord.IP_BLOCKED);
        DefaultResponseHandler.getInstance().handleFailure(ctx, "Access denied", HttpResponseStatus.FORBIDDEN, withTrace(rec, java.util.Map.of()));
        return;
      }

      // Login protection (per route; off unless the route turns it on): countries, brute-force slow-down, bot check
      loginAttempt = null;
      if (ts != null && ts.getSourceSystem() != null && ts.getSourceSystem().getLoginGuard() != null && msg instanceof HttpRequest req) {
        com.scaleguard.server.security.LoginGuard.Refusal refusal = com.scaleguard.server.security.LoginGuard.check(ts.getSourceSystem(), inAddress, req);
        if (refusal != null) {
          if (rec != null) rec.finish(refusal.response().getStatus(), com.scaleguard.server.security.LoginGuard.OUTCOME);
          withTrace(rec, java.util.Map.of()).forEach(refusal.response()::header);
          DefaultResponseHandler.getInstance().handleResponse(ctx, refusal.response());
          return;
        }
        loginAttempt = com.scaleguard.server.security.LoginGuard.attempt(ts.getSourceSystem(), inAddress, msg);
      }

      RateLimitManager.Decision decision = rateLimitManager.check(ts, inAddress);
      if (!decision.allowed()) {
        // Logged (throttled) inside RateLimitManager — no per-request log line here.
        if (rec != null) rec.finish(429, AccessRecord.RATE_LIMITED);
        if (ts != null) com.scaleguard.server.security.Protection.refused(inAddress);
        DefaultResponseHandler.getInstance().handleFailure(ctx, "rate limit exceeded", HttpResponseStatus.TOO_MANY_REQUESTS,
                withTrace(rec, java.util.Map.of("Retry-After", String.valueOf(decision.retryAfterSeconds()))));
        return;
      }

      // AI and SEO-tool crawlers the route refuses (off unless the route sets it; search engines are never refused here)
      if (ts != null && ts.getSourceSystem() != null && ts.getSourceSystem().getCrawlers() != null && msg instanceof HttpRequest creq) {
        String crawler = com.scaleguard.server.analytics.Crawlers.refused(ts.getSourceSystem().getCrawlers(), creq);
        if (crawler != null) {
          if (rec != null) rec.finish(403, com.scaleguard.server.analytics.Crawlers.OUTCOME);
          DefaultResponseHandler.getInstance().handleFailure(ctx, crawler + " isn't allowed on this site", HttpResponseStatus.FORBIDDEN, withTrace(rec, java.util.Map.of()));
          return;
        }
      }

      // Bot check (per route; off unless the route turns it on)
      if (ts != null && ts.getSourceSystem() != null && ts.getSourceSystem().getBotCheck() != null && msg instanceof HttpRequest req) {
        RequestRoutingResponse refusal = com.scaleguard.server.security.BotCheck.check(ts.getSourceSystem(), inAddress, req);
        if (refusal != null) {
          if (rec != null) rec.finish(refusal.getStatus(), com.scaleguard.server.security.BotCheck.OUTCOME);
          withTrace(rec, java.util.Map.of()).forEach(refusal::header);
          DefaultResponseHandler.getInstance().handleResponse(ctx, refusal);
          return;
        }
      }

      // Sign-in in front of the route (off unless the route turns it on)
      if (ts != null && ts.getSourceSystem() != null && ts.getSourceSystem().getSignIn() != null && msg instanceof HttpRequest sreq) {
        RequestRoutingResponse answer = com.scaleguard.server.security.SignIn.check(ts.getSourceSystem(), sreq);
        if (answer != null) {
          if (rec != null) rec.finish(answer.getStatus(), com.scaleguard.server.security.SignIn.OUTCOME);
          withTrace(rec, java.util.Map.of()).forEach(answer::header);
          DefaultResponseHandler.getInstance().handleResponse(ctx, answer);
          return;
        }
      }

      // Web application firewall (per-route policy; a no-op when the route has it switched off)
      if (ts != null && msg instanceof FullHttpRequest && ts.getSourceSystem() != null) {
        WafEngine.Verdict verdict = WafEngine.getInstance().inspect(ts.getSourceSystem().getId(),
                ts.getSourceSystem().getName() != null ? ts.getSourceSystem().getName() : ts.getSourceSystem().getHost(),
                inAddress, (FullHttpRequest) msg);
        if (rec != null && !verdict.matches().isEmpty()) rec.wafRule = verdict.matches().get(0).ruleId();
        if (verdict.blocked()) {
          com.scaleguard.server.security.LoginGuard.wafBlocked(ts.getSourceSystem(), inAddress);
          if (rec != null) rec.finish(403, AccessRecord.WAF_BLOCKED);
          com.scaleguard.server.security.Protection.refused(inAddress);
          DefaultResponseHandler.getInstance().handleFailure(ctx,
                  "Request blocked by the web application firewall. Incident " + verdict.incidentId(),
                  HttpResponseStatus.FORBIDDEN, withTrace(rec, java.util.Map.of("X-ScaleGuard-Incident", verdict.incidentId())));
          return;
        }
      }

      if (ts == null) {
        // No matching route — serve internal response (admin UI, health, ACME, etc.)
        AccessRecord unrouted = msg instanceof HttpRequest req && ACCESS_LOG.isRecording() ? fill(new AccessRecord(), ctx, req, inAddress) : null;
        if (DefaultResponseHandler.getInstance().handle(ctx, null, msg) && unrouted != null) {
          // nothing answered it but the fallback: a host or path with no route (a wrong hostname, a scanner, a crawler
          // following an old link) — logged so it shows in analytics and SEO; the admin UI and API are never logged
          unrouted.finish(DefaultResponseHandler.unroutedStatus(msg), AccessRecord.NO_ROUTE);
        }
      } else {
        com.scaleguard.server.security.oauth.OAuthGuard.Result auth = ScaleguardClientAuthHandler.check(ts);
        // an S3 proxy address may ask for OAuth tokens and still take S3-signed requests: those are checked by its own handler
        if (!auth.ok() && !isPreflight(ts, msg) && !com.scaleguard.server.s3proxy.S3ProxyHandler.signed(ts, msg)) {
          if (rec != null) rec.finish(auth.httpStatus(), AccessRecord.AUTH_DENIED);
          DefaultResponseHandler.getInstance().handleResponse(ctx,
                  new RequestRoutingResponse(auth.httpStatus(), auth.body())
                          .header("WWW-Authenticate", auth.challenge()).header("Cache-Control", "no-store"));
          return;
        }

        String scheme = ts.getTargetSystem().getScheme();
        if ("function".equalsIgnoreCase(scheme)) {
          // cloud function target: no host group, the request is answered by sandboxed Groovy (docs/CLOUD_FUNCTIONS.md)
          // the target's response caching (rules with a TTL, same as for proxied targets) applies to function answers too
          final java.util.Map<String, String> extra = extras(rec, ts, ctx);
          final String clientAddress = inAddress;
          final AccessRecord record = rec;
          if (ts.getTargetSystem().isEnableCache() && msg instanceof FullHttpRequest) {
            final boolean[] fwd = {false};
            inboundHandler.handle(ctx, msg, ts, cr -> fwd[0] = collapsed(ts, ctx, msg, cr, () -> {
              com.scaleguard.server.functions.FunctionHandler.handle(ctx, msg, ts, record, clientAddress, extra, cr);
              return false;
            }));
            forwarded = fwd[0];
          } else {
            com.scaleguard.server.functions.FunctionHandler.handle(ctx, msg, ts, record, clientAddress, extra, null);
          }
        } else if ("site".equalsIgnoreCase(scheme) && msg instanceof HttpRequest req) {
          // hosted site target: static files of the live deploy, no host group (docs/SITES.md)
          com.scaleguard.server.sites.SiteHandler.handle(ctx, req, ts, rec, extras(rec, ts, ctx));
        } else if ("s3".equalsIgnoreCase(scheme) && msg instanceof FullHttpRequest req) {
          // S3 proxy target: partners use the S3 API with keys issued here, the real bucket's keys stay here (docs/S3_PROXY.md)
          com.scaleguard.server.s3proxy.S3ProxyHandler.handle(ctx, req, ts, rec, extras(rec, ts, ctx), auth.ok() ? auth.clientId() : null, inAddress);
        } else if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
          if (ts.getTargetSystem().isEnableCache() || ts.getTargetSystem().serveLastGood()) {
            final boolean[] fwd = {false};
            inboundHandler.handle(ctx, msg, ts, cr -> fwd[0] = collapsed(ts, ctx, msg, cr, () -> forward(ts, ctx, msg, cr)));
            forwarded = fwd[0];
          } else if (ts.getSourceSystem().isAsync()) {
            inboundHandler.handleAsync(ctx, msg, ts, null);
          } else {
            forwarded = forward(ts, ctx, msg, null);
          }
        } else if ("tcp".equalsIgnoreCase(scheme)) {
          forwarded = true;
          proeedToTarget(ts, ctx, msg, null);
        } else {
          inboundHandler.handleSubSystem(ctx, msg, ts, null);
        }
      }
    } catch (Exception e) {
      logger.error("Unexpected error handling inbound request from {}: {}", inAddress, e.getMessage(), e);
      // Best-effort: send 500 to the client so the connection is cleanly terminated
      try {
        DefaultResponseHandler.getInstance().handleFailure(ctx, "internal server error", HttpResponseStatus.INTERNAL_SERVER_ERROR);
      } catch (Exception suppressed) {
        logger.debug("Could not send error response to {}: {}", inAddress, suppressed.getMessage());
        closeOnFlush(ctx.channel());
      }
    } finally {
      // Release the request ByteBuf for non-proxy paths (internal responses).
      // Proxy paths forward msg to the outbound channel which takes ownership.
      if (!forwarded && msg instanceof io.netty.util.ReferenceCounted) {
        io.netty.util.ReferenceCountUtil.release(msg);
      }
    }
  }

  /**
   * Sends the request upstream unless the target's circuit is open; an open circuit answers from the last good
   * response (serveLastGood) or with 503. Returns whether msg was handed on (else the caller releases it).
   */
  private boolean forward(RouteTarget ts, ChannelHandlerContext ctx, Object msg, com.scaleguard.server.http.cache.CachedResponse cr) {
    // an application that scaled to no copies: the request starts one and waits for it
    if (com.scaleguard.server.agents.AppGroups.asleep(ts.getTargetSystem().getHostGroupId())) {
      hold(ts, ctx, msg, cr, 0);
      return true;
    }
    ts.setLastGoodKey(cr == null ? null : cr.getLastGoodKey());
    if (cr != null && cr.getResource() != null) ts.setCacheTtl(cr.getResource().getTtl());
    com.scaleguard.server.http.router.CircuitBreaker cb = com.scaleguard.server.http.router.CircuitBreaker.of(ts.getTargetSystem());
    if (cb != null && !cb.allow(ts.getTargetSystem())) {
      if (!com.scaleguard.server.http.cache.LastGood.serve(ctx.channel(), ts, "circuit-open", current)) {
        if (current != null) current.finish(503, AccessRecord.CIRCUIT_OPEN);
        DefaultResponseHandler.getInstance().handleFailure(ctx, "Upstream is failing; the circuit breaker is open. Try again shortly.",
                HttpResponseStatus.SERVICE_UNAVAILABLE,
                withTrace(current, java.util.Map.of("Retry-After", String.valueOf(ts.getTargetSystem().cbOpenSeconds()), "X-ScaleGuard-Circuit", "open")));
      }
      return false;
    }
    proeedToTarget(ts, ctx, msg, cr == null ? null : cr.getKey());
    return true;
  }

  /** The Host header for the backend: its own address as always, except behind an agent's tunnel (AgentTunnels.hostFor). */
  private static String hostFor(Object msg, HostGroup hg, String usual) {
    if (hg == null || !(msg instanceof HttpRequest r)) return usual;
    String visitors = r.headers().get("X-Forwarded-Host");       // set from the visitor's Host when the request was matched
    return com.scaleguard.server.agents.AgentTunnels.hostFor(hg.getHost(), hg.getPort(), visitors, usual);
  }

  /** Keeps a request (it owns msg meanwhile) until a copy of its application serves, looking twice a second for up to 30 seconds. */
  private void hold(RouteTarget ts, ChannelHandlerContext ctx, Object msg, com.scaleguard.server.http.cache.CachedResponse cr, int tries) {
    ctx.executor().schedule(() -> {
      boolean handed = false;
      try {
        if (!ctx.channel().isActive()) return;
        boolean asleep = com.scaleguard.server.agents.AppGroups.asleep(ts.getTargetSystem().getHostGroupId());
        if (asleep && tries < 60) {
          hold(ts, ctx, msg, cr, tries + 1);
          handed = true;
        } else if (asleep) {
          if (current != null) current.finish(503, AccessRecord.NO_BACKEND);
          DefaultResponseHandler.getInstance().handleFailure(ctx, "The application is starting. Try again shortly.", HttpResponseStatus.SERVICE_UNAVAILABLE,
                  withTrace(current, java.util.Map.of("Retry-After", "5")));
        } else {
          handed = forward(ts, ctx, msg, cr);
        }
      } catch (RuntimeException e) {
        logger.debug("A held request could not be sent on: {}", e.toString());
        closeOnFlush(ctx.channel());
      } finally {
        if (!handed) io.netty.util.ReferenceCountUtil.release(msg);
      }
    }, 500, java.util.concurrent.TimeUnit.MILLISECONDS);
  }

  /** The kept-alive backend connection was opened for a request with a cache / last-good key (one response per connection). */
  private boolean outboundKeyed;

  private boolean isSameSourceAndTarget(RouteTarget ts) {
    // Guard: targetSystem may be null if this handler handled an internal-only request before
    if (targetSystem == null) return false;
    return ts.getTargetSystem().getId().equalsIgnoreCase(targetSystem.getTargetSystem().getId())
            && ts.getSourceSystem().getId().equalsIgnoreCase(targetSystem.getSourceSystem().getId());
  }

  private void proeedToTarget(RouteTarget ts, final ChannelHandlerContext ctx, Object msg, String messageKey) {
    if (!(msg instanceof FullHttpRequest)) {
      logger.warn("Unexpected message type {} from {}, skipping proxy", msg.getClass().getSimpleName(),
              ctx.channel().remoteAddress());
      return;
    }
    boolean isWebsocket = ScaleguardWebsocketHandler.isWebSocketRequest((FullHttpRequest) msg);
    if (isWebsocket) {
      new ScaleguardWebsocketHandler().handleWebSocketProxy(ts, this, ctx, (FullHttpRequest) msg);
    } else if (outboundChannel == null || !outboundChannel.isActive() || !isSameSourceAndTarget(ts)
            // the backend handler keys its saves by the request that opened the connection, so keyed requests get their own
            // shortcut: a connection per keyed request; pair keys per response (like AccessLog) if that cost shows up
            || outboundKeyed || messageKey != null || ts.getLastGoodKey() != null
            || (targetSystem.getSelectedHost() != null && !targetSystem.getSelectedHost().isReachable())) {
      // (a kept-alive connection to a host that has since failed its health checks is not reused)
      handleNewOutboundChannel(ts, ctx, msg, messageKey);
    } else if ((com.scaleguard.server.http.router.BestHostSelector.shouldMove(ts.getTargetSystem(), targetSystem.getSelectedHost())
            || ts.belongsElsewhere(targetSystem.getSelectedHost()))
            && ScaleGuardBackendHandler.isIdle(outboundChannel)) {
      ScaleGuardBackendHandler.retire(outboundChannel);
      handleNewOutboundChannel(ts, ctx, msg, messageKey);
    } else {
      targetSystem.setStartTime(ts.getStartTime());   // the request's own start (one clock read per request)
      handleExistingOutboundChannel(ctx, msg, ts);
    }
  }

  private void handleNewOutboundChannel(RouteTarget ts, final ChannelHandlerContext ctx, Object msg, String messageKey) {
    handleNewOutboundChannel(ts, ctx, msg, messageKey, null, current);
  }

  /** Connect retries: nothing has been sent yet, so a failed connect is retried once on a different backend. */

  private void handleNewOutboundChannel(RouteTarget ts, final ChannelHandlerContext ctx, Object msg, String messageKey,
                                        java.util.Set<HostGroup> failed, AccessRecord rec) {
    final Channel inboundChannel = ctx.channel();
    Bootstrap b = new Bootstrap();
    b.group(inboundChannel.eventLoop())
        .channel(com.scaleguard.server.http.utils.NettyTransport.socketChannel())   // HTTP/2 stream channels aren't socket types
        .handler(new SecureProxyInitializer(ts, inboundChannel,
                "https".equalsIgnoreCase(ts.getTargetSystem().getScheme()), messageKey))
        .option(ChannelOption.AUTO_READ, false)
        .option(ChannelOption.ALLOCATOR, AppServer.ALLOCATOR)
        .option(ChannelOption.TCP_NODELAY, true)
        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, ts.getTargetSystem().connectTimeoutMillis());   // proxy_connect_timeout

    if (messageKey != null) ts.setShared(true);
    HostGroup hg = ts.pickHost(failed);
    if (failed != null) {
      // retry: prefer a host we haven't just failed to reach
      for (int i = 0; i < 4 && hg != null && failed.contains(hg); i++) hg = ts.pickHost(failed);
      if (hg == null || failed.contains(hg)) {   // no other backend to try
        com.scaleguard.server.http.router.CircuitBreaker cb = com.scaleguard.server.http.router.CircuitBreaker.of(ts.getTargetSystem());
        if (cb != null) cb.record(false);
        if (com.scaleguard.server.http.cache.LastGood.serve(inboundChannel, ts, "upstream-error", rec)) {
          io.netty.util.ReferenceCountUtil.release(msg);
          return;
        }
        if (rec != null) rec.finish(502, AccessRecord.NO_BACKEND);
        handleConnectionError(ts, ctx);
        io.netty.util.ReferenceCountUtil.release(msg);
        inboundChannel.close();
        return;
      }
    }
    ts.setSelectedHost(hg);
    final HostGroup chosen = hg;
    if (failed == null && messageKey == null && reuse(ts, ctx, (FullHttpRequest) msg, hg, rec)) return;
    ChannelFuture f;
    if (hg != null) {
      ts.setTargetHost(hg.getHost() + ":" + hg.getPort());
      // Use thread-safe overload — passes targetHost as a parameter instead of mutating
      // the shared inboundHandler.host field, which would race across Netty I/O threads.
      inboundHandler.reset(msg, hostFor(msg, hg, hg.getHost()), ts.getTargetSystem().getIncludeHeaders());
      logger.debug("Connecting to {}:{}", hg.getHost(), hg.getPort());
      f = b.connect(hg.getHost(), Integer.parseInt(hg.getPort()));
    } else if (ts.getTargetSystem().getHost() == null || ts.getTargetSystem().getPort() == null) {
      // Every backend in the group is down (BestHostSelector logs that, throttled) and the target has no
      // fallback address of its own: a clean 503 — not a NumberFormatException with a stack trace per request.
      com.scaleguard.server.http.router.CircuitBreaker cb = com.scaleguard.server.http.router.CircuitBreaker.of(ts.getTargetSystem());
      if (cb != null) cb.record(false);
      if (com.scaleguard.server.http.cache.LastGood.serve(ctx.channel(), ts, "upstream-error", rec)) {
        io.netty.util.ReferenceCountUtil.release(msg);
        return;
      }
      if (rec != null) rec.finish(503, AccessRecord.NO_BACKEND);
      DefaultResponseHandler.getInstance().handleFailure(ctx,
              "No backend available for " + ts.getTargetSystem().getGroupId() + " (all down, ejected or at their connection limit)", HttpResponseStatus.SERVICE_UNAVAILABLE);
      io.netty.util.ReferenceCountUtil.release(msg);
      return;
    } else {
      ts.setTargetHost(ts.getTargetSystem().getHost() + ":" + ts.getTargetSystem().getPort());
      // Thread-safe: pass host as parameter instead of writing shared inboundHandler.host field
      inboundHandler.reset(msg, ts.getTargetSystem().getHost(), ts.getTargetSystem().getIncludeHeaders());
      try {
        f = b.connect(ts.getTargetSystem().getHost(), Integer.parseInt(ts.getTargetSystem().getPort()));
      } catch (Exception e) {
        // Port parse failure or bootstrap misconfiguration — reject immediately
        logger.error("Invalid backend configuration for [{}]: {}", ts.getTargetSystem().getGroupId(), e.getMessage(), e);
        if (rec != null) rec.finish(502, AccessRecord.NO_BACKEND);
        handleConnectionError(ts, ctx);
        return;
      }
    }

    outboundChannel = f.channel();
    targetSystem = ts;
    outboundKeyed = messageKey != null || ts.getLastGoodKey() != null;
    if (rec != null) {
      rec.backend = ts.getTargetHost();
      rec.handedOn(false);
      AccessLog.expectResponse(outboundChannel, rec);   // the next response on this connection completes it
    }
    final com.scaleguard.server.security.LoginGuard.Attempt attempt = loginAttempt;
    com.scaleguard.server.security.LoginGuard.expect(outboundChannel, attempt);

    f.addListener((ChannelFutureListener) future -> {
      if (future.isSuccess()) {
        BackendPool.open(future.channel(), chosen, inboundChannel);   // open connections per host: what LEAST_CONNECTIONS balances on
        inboundChannel.config().setAutoRead(true);
        if (rec != null) rec.connected();
        outboundChannel.writeAndFlush(msg).addListener(BackendPool.REQUEST_SENT);
      } else {
        // Use future.cause() — NOT future.get().
        // Calling get() inside operationComplete() re-throws as ExecutionException,
        // which Netty's DefaultPromise catches and logs as a noisy WARN per connection.
        // future.cause() returns the failure directly without throwing.
        Throwable cause = future.cause();
        PassiveHealthManager.getInstance().recordFailure(chosen, "connect failed: " + (cause != null ? cause.getMessage() : "unknown"));
        logger.debug("Failed to connect to backend {} [{}]: {}", ts.getTargetHost(),
                ts.getTargetSystem().getGroupId(), cause != null ? cause.getMessage() : "unknown error");
        java.util.Set<HostGroup> tried = failed == null ? new java.util.HashSet<>() : failed;
        if (chosen != null) tried.add(chosen);
        AccessLog.withdraw(future.channel(), rec);
        com.scaleguard.server.security.LoginGuard.withdraw(future.channel(), attempt);
        if (chosen != null && tried.size() <= ts.getTargetSystem().connectRetries() && inboundChannel.isActive()) {
          handleNewOutboundChannel(ts, ctx, msg, messageKey, tried, rec);
          return;
        }
        com.scaleguard.server.http.router.CircuitBreaker cb = com.scaleguard.server.http.router.CircuitBreaker.of(ts.getTargetSystem());
        if (cb != null) cb.record(false);
        io.netty.util.ReferenceCountUtil.release(msg);
        if (com.scaleguard.server.http.cache.LastGood.serve(inboundChannel, ts, "upstream-error", rec)) return;
        if (rec != null) rec.finish(502, AccessRecord.NO_BACKEND);
        handleConnectionError(ts, ctx);
        inboundChannel.close();
      }
    });
  }

  /** Sends the request over a connection an earlier HTTP/2 or HTTP/3 request left open, if there is one. */
  private boolean reuse(RouteTarget ts, ChannelHandlerContext ctx, FullHttpRequest msg, HostGroup hg, AccessRecord rec) {
    if (ts.getTargetSystem().keepaliveConnections() == 0 || !BackendPool.repeatable(msg)) return false;
    String host = hg != null ? hg.getHost() : ts.getTargetSystem().getHost(), port = hg != null ? hg.getPort() : ts.getTargetSystem().getPort();
    if (host == null || port == null || SecureProxyInitializer.needsWholeResponse(ts, null)) return false;
    ts.setTargetHost(host + ":" + port);
    String key = BackendPool.key(ts, ctx.channel());
    Channel ch = key == null ? null : BackendPool.take(key, hg, ctx.channel());
    if (ch == null) return false;
    outboundChannel = ch;
    targetSystem = ts;
    outboundKeyed = false;
    inboundHandler.reset(msg, hostFor(msg, hg, host), ts.getTargetSystem().getIncludeHeaders());
    if (rec != null) {
      rec.backend = ts.getTargetHost();
      rec.handedOn(true);
      AccessLog.expectResponse(ch, rec);
    }
    final com.scaleguard.server.security.LoginGuard.Attempt attempt = loginAttempt;
    com.scaleguard.server.security.LoginGuard.expect(ch, attempt);
    // the body is empty, so a second copy of the request is only its head
    FullHttpRequest again = new io.netty.handler.codec.http.DefaultFullHttpRequest(msg.protocolVersion(), msg.method(), msg.uri(),
            io.netty.buffer.Unpooled.EMPTY_BUFFER, msg.headers().copy(), msg.trailingHeaders().copy());
    ch.pipeline().addLast("response-timeout", new ResponseTimeoutHandler(ts.getTargetSystem().readTimeoutMillis()));
    ch.pipeline().addLast(new ScaleGuardBackendHandler(ts, ctx.channel(), null).ifStale(() -> {
      AccessLog.withdraw(ch, rec);
      com.scaleguard.server.security.LoginGuard.withdraw(ch, attempt);
      if (ctx.channel().isActive()) handleNewOutboundChannel(ts, ctx, again, null, new java.util.HashSet<>(), rec);
      else if (rec != null) rec.finish(502, AccessRecord.ERROR);     // the client left
    }));
    ch.writeAndFlush(msg).addListener(BackendPool.REQUEST_SENT);
    return true;
  }

  private void handleConnectionError(RouteTarget ts, final ChannelHandlerContext ctx) {
    String target;
    HostGroup hg = ts.getSelectedHost();   // the host that actually failed (selecting again could name another)
    if (hg != null) {
      target = hg.getHost() + ":" + hg.getPort();
    } else {
      target = ts.getTargetSystem().getGroupId();
    }
    DefaultResponseHandler.getInstance().handleFailure(ctx,
            "Service unavailable — could not connect to backend: " + target,
            HttpResponseStatus.BAD_GATEWAY);
  }

  public void handleExistingOutboundChannel(final ChannelHandlerContext ctx, Object msg, RouteTarget ts) {
    // Same backend as the kept-alive connection (selecting again could pick a different host than we're connected to)
    HostGroup hg = targetSystem.getSelectedHost() != null ? targetSystem.getSelectedHost() : ts.getTargetSystem().getHostGroup();
    ts.setSelectedHost(hg);
    String targetHost = hg != null ? hg.getHost() : ts.getTargetSystem().getHost();
    inboundHandler.reset(msg, hostFor(msg, hg, targetHost), ts.getTargetSystem().getIncludeHeaders());
    if (current != null) {
      current.backend = hg != null ? hg.getHost() + ":" + hg.getPort() : targetHost;
      current.handedOn(true);
      AccessLog.expectResponse(outboundChannel, current);
    }
    com.scaleguard.server.security.LoginGuard.expect(outboundChannel, loginAttempt);
    // The client connection reads on its own (auto-read), so nothing has to happen after a successful write; a failed
    // write closes the backend connection, whose handler then answers the client. One shared listener, no allocation.
    outboundChannel.writeAndFlush(msg).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) {
    if (BackendPool.stillFor(outboundChannel, ctx.channel())) closeOnFlush(outboundChannel);
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
    // Connection-reset and peer-closed events are normal; log at DEBUG to avoid noise
    if (cause instanceof java.io.IOException || cause instanceof io.netty.handler.codec.PrematureChannelClosureException) {
      // (the second: a client that left, or was cut off for sending too slowly, in the middle of a request)
      logger.debug("Channel I/O exception (client likely disconnected): {}", cause.getMessage());
    } else {
      logger.error("Unexpected channel exception, closing connection: {}", cause.getMessage(), cause);
    }
    closeOnFlush(ctx.channel());
  }
}
