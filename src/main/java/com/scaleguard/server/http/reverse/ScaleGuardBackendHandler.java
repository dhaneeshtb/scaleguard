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

import com.scaleguard.server.http.cache.CacheManager;
import com.scaleguard.server.http.cache.CacheManagers;
import com.scaleguard.server.http.cache.CachedResource;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.LoadReport;
import com.scaleguard.server.http.router.PassiveHealthManager;
import com.scaleguard.server.http.router.RouteLogger;
import com.scaleguard.server.http.router.RouteTarget;
import com.scaleguard.server.http.router.TargetSystem;
import io.netty.buffer.ByteBuf;
import io.netty.channel.*;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ScaleGuardBackendHandler extends ChannelInboundHandlerAdapter {
    private static final Logger logger = LoggerFactory.getLogger(ScaleGuardBackendHandler.class);

    private final Channel inboundChannel;
    private  TargetSystem cacheInfo;
    private String cacheKey;
    private CacheManager cacheManager = CacheManagers.get();

    private RouteTarget rt;
    private boolean timedOut;
    private boolean retired;
    private String tlsFailure;
    /** The backend this connection goes to (fixed for the connection's lifetime). */
    private final HostGroup host;

    /** Streaming: a response whose head has been forwarded but whose last content hasn't arrived yet. */
    private boolean midResponse;
    /** Streaming: its analytics record, finished when the last content arrives. */
    private com.scaleguard.server.analytics.AccessRecord streamRec;
    private int streamStatus;
    /** Streaming: the server leaves the connection open after this response. */
    private boolean reusable;
    /** -Dscaleguard.keepClientOnBackendClose=false: close a visitor's connection whenever its server connection closes, as before. */
    static final boolean KEEP_CLIENT = !"false".equalsIgnoreCase(System.getProperty("scaleguard.keepClientOnBackendClose"));
    /** The last answer said where it ends (a length, chunks, or a status without a body), so it did not need the connection closed to end it. */
    private boolean ownLength;

    static boolean ownLength(io.netty.handler.codec.http.HttpResponse head) {
        int code = head.status().code();
        return io.netty.handler.codec.http.HttpUtil.isContentLengthSet(head) || io.netty.handler.codec.http.HttpUtil.isTransferEncodingChunked(head)
                || code == 204 || code == 304;
    }
    /** Streaming: a head was written in this read batch and needs a flush; a read was already requested. */
    private boolean pendingFlush, readRequested;
    /** Response-time stats for this connection's route and backend (fixed for its lifetime), looked up once. */
    private RouteLogger.RouteStats stats;

    private void logResponseTime() {
        if (rt == null) return;
        if (stats == null) stats = RouteLogger.stats(rt);
        stats.addRT(System.currentTimeMillis() - rt.getStartTime());
    }

    /** Answers held for sync / strict mirrors; a backend close meanwhile closes the client only once they are written. */
    private final java.util.concurrent.atomic.AtomicInteger held = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean closeWhenReleased;

    private void released() {
        if (held.decrementAndGet() == 0 && closeWhenReleased) ScaleGuardFrontendHandler.closeOnFlush(inboundChannel);
    }

    public ScaleGuardBackendHandler(RouteTarget rt, Channel inboundChannel, String cacheKey) {
        this.inboundChannel = inboundChannel;
        this.rt=rt;
        this.host = rt != null ? rt.getSelectedHost() : null;
        this.cacheKey=cacheKey;

    }
    public ScaleGuardBackendHandler(Channel inboundChannel, TargetSystem cacheInfo, String cacheKey) {
        this.inboundChannel = inboundChannel;
        this.cacheInfo=cacheInfo;
        this.cacheKey=cacheKey;
        this.host = null;
    }

    /** On a connection that was kept from an earlier request: sends the request again when the server closed it meanwhile. */
    private Runnable stale;

    ScaleGuardBackendHandler ifStale(Runnable again) {
        stale = again;
        return this;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
        ctx.read();
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, Object msg) {
        stale = null;
        if (!(msg instanceof FullHttpResponse) && msg instanceof io.netty.handler.codec.http.HttpObject) {
            stream(ctx, msg);   // no aggregator in the pipeline: forward head and body as they arrive
            return;
        }
        if(msg instanceof FullHttpResponse) {
            FullHttpResponse response= (FullHttpResponse) msg;
            com.scaleguard.server.analytics.AccessRecord rec = onHead(ctx, response);
            if (rt != null && rt.getLastGoodKey() != null) {
                // serveLastGood: an upstream error is answered with the last good response for the same key
                if (response.status().code() >= 500 && com.scaleguard.server.http.cache.LastGood.serve(inboundChannel, rt, "upstream-error", rec)) {
                    response.release();
                    ctx.channel().read();
                    return;
                }
                com.scaleguard.server.http.cache.LastGood.save(rt, response);
            }
            if (com.scaleguard.server.analytics.TrafficMirror.waitsFor(rec)) {
                // sync / strict mirrors: the client's answer waits until the backup has answered
                int code = response.status().code();
                held.incrementAndGet();
                com.scaleguard.server.analytics.TrafficMirror.sendNow(rec, code).whenComplete((why, err) -> inboundChannel.eventLoop().execute(() -> {
                    String failed = err != null ? err.toString() : why;
                    if (failed != null) {
                        response.release();
                        rec.finish(502, com.scaleguard.server.analytics.AccessRecord.MIRROR_FAILED);
                        sendError(io.netty.handler.codec.http.HttpResponseStatus.BAD_GATEWAY, "Backup system failed (strict mirror " + failed
                                + "). The primary system handled the request.", java.util.Map.of("X-ScaleGuard-Mirror-Failed", failed));
                        ctx.channel().read();
                    } else {
                        respond(ctx, msg, rec);
                    }
                    released();
                }));
                return;
            }
            respond(ctx, msg, rec);
            return;
        }
        respond(ctx, msg, null);
    }

    /** Completes the record and sends the backend's message to the client (caching it when the route caches). */
    private void respond(final ChannelHandlerContext ctx, Object msg, com.scaleguard.server.analytics.AccessRecord rec) {
        Object cachedObject;
        int statusCode;
        if (msg instanceof FullHttpResponse response) {
            if (rec != null) {
                if (rec.capture != null) rec.capture.body(response.content());
                rec.bytesOut = response.content().readableBytes();
                rec.finish(response.status().code());
            }
        }
        if(cacheKey!=null){
            if(msg instanceof ByteBuf){
                cachedObject = ((ByteBuf) msg).duplicate().retain();
                statusCode=-1;
            }else if(msg instanceof FullHttpResponse){
                cachedObject = ((FullHttpResponse) msg).duplicate().retain();
                statusCode = ((FullHttpResponse) msg).status().code();
            }else{
                cachedObject = msg;
                statusCode=-1;
            }
        }else{
            cachedObject=null;
            statusCode=-1;
        }
        inboundChannel.writeAndFlush(msg).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) {
                if (future.isSuccess()) {
                    ctx.channel().read();
                    if(cacheKey!=null && cachedObject!=null && statusCode>=200 && statusCode<300) {
                        // the matching cache rule's TTL
                        int ttl = rt != null && rt.getCacheTtl() > 0 ? rt.getCacheTtl() : 300;
                        if (cacheInfo != null && cacheInfo.getCachedResources() != null
                                && !cacheInfo.getCachedResources().isEmpty()) {
                            ttl = cacheInfo.getCachedResources().get(0).getTtl();
                        }
                        cacheManager.saveFresh(cacheInfo, cacheKey, cachedObject, ttl);
                    }
                    com.scaleguard.server.http.cache.Collapse.done(cacheKey);
                    logResponseTime();
                } else {
                    com.scaleguard.server.http.cache.Collapse.done(cacheKey);
                    logger.debug("Could not deliver the response to the client: {}", future.cause() == null ? "closed" : future.cause().toString());
                    future.channel().close();
                }
            }
        });


    }


    /** Per response head: passive health, analytics trace header, redirect rewriting. Returns the analytics record. */
    private com.scaleguard.server.analytics.AccessRecord onHead(ChannelHandlerContext ctx, io.netty.handler.codec.http.HttpResponse response) {
        PassiveHealthManager.getInstance().recordStatus(host, response.status().code());
        com.scaleguard.server.http.router.CircuitBreaker cb = rt == null ? null : com.scaleguard.server.http.router.CircuitBreaker.of(rt.getTargetSystem());
        if (cb != null) cb.record(response.status().code() < 500);
        com.scaleguard.server.analytics.AccessRecord rec = com.scaleguard.server.analytics.AccessLog.nextResponse(ctx.channel());
        com.scaleguard.server.security.LoginGuard.response(ctx.channel(), response.status().code());
        if (rec != null) rec.answered();
        if (rec != null && rec.capture != null) rec.capture.head(response);   // the backend's own headers, before ours
        String load = host == null ? null : response.headers().get(LoadReport.HEADER);
        if (load != null) {
            host.reportLoad(load);
            LoadReport report = rec == null ? null : host.getLoadReport();
            if (report != null && report.gcPause() >= 0) rec.serverGc = report.gcPause();
            // meant for us, not the client; without LEAST_LOADED it passes, as something in front may be reading it
            if (rt.getTargetSystem().isLeastLoaded()) response.headers().remove(LoadReport.HEADER);
        }
        String affinity = rt == null ? null : rt.takeSetCookie(com.scaleguard.server.http.h2.ProtocolPipelines.isTls(inboundChannel));
        if (affinity != null) response.headers().add(HttpHeaderNames.SET_COOKIE, affinity);
        if (rec != null && rec.traceId != null && com.scaleguard.server.analytics.TraceContext.HEADERS) response.headers().set("X-Trace-Id", rec.traceId);
        String hsts = rt == null ? null : rt.getSourceSystem().hsts();
        if (hsts != null && !response.headers().contains("Strict-Transport-Security")
                && com.scaleguard.server.http.h2.ProtocolPipelines.isTls(inboundChannel)) response.headers().set("Strict-Transport-Security", hsts);
        if (response.status().code() >= 300 && response.status().code() < 400) {
            // Handle Redirect
            String location = response.headers().get(HttpHeaderNames.LOCATION);
            if (location != null) {
                if(rt!=null){
                   String sfqdn =  rt.getSourceSystem().getScheme()+"://"+rt.getSourceSystem().getHost();
                   int port = Integer.valueOf(rt.getSourceSystem().getPort());
                   if(port!=80 && port!=443){
                       sfqdn=sfqdn+":"+port;
                   }
                    HostGroup hg = host != null ? host : rt.getTargetSystem().getHostGroup();
                    if(hg!=null) {
                        String tfqdn = hg.getScheme() + "://" + hg.getHost();
                        int dport = Integer.valueOf(hg.getPort());
                        if (dport != 80 &&  dport != 443) {
                            tfqdn = tfqdn + ":" + dport;
                        }
                        String cLocation = location.replace(tfqdn, sfqdn);
                        // an application behind an agent's tunnel redirects to its own address on its own machine
                        String own = com.scaleguard.server.agents.AgentTunnels.origin(hg.getHost(), hg.getPort());
                        if (own != null) cLocation = com.scaleguard.server.agents.AgentTunnels.publicLocation(cLocation, own, sfqdn);
                        response.headers().set(HttpHeaderNames.LOCATION, cLocation);
                        logger.debug("Redirecting to: {}", location);
                    }
                }
            }
        }
        return rec;
    }

    /**
     * Streaming relay (routes without response caching): the head and each body chunk go to the client as they arrive
     * instead of being collected into one message first — less copying, and large bodies never sit in memory whole.
     * Back-pressure is unchanged: the backend is read again only after the client accepted what was written.
     */
    private void stream(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof io.netty.handler.codec.http.HttpResponse head) {
            if (head.status().code() == 100) {           // 100 Continue: pass on, the real response follows
                inboundChannel.write(msg);
                pendingFlush = true;
                return;
            }
            streamRec = onHead(ctx, head);
            streamStatus = head.status().code();
            midResponse = true;
            reusable = streamStatus >= 200 && io.netty.handler.codec.http.HttpUtil.isKeepAlive(head);
            ownLength = KEEP_CLIENT && ownLength(head);
            if (ownLength && !reusable && streamStatus >= 200) {
                // The server is closing ITS connection after this answer. That is between it and us: the visitor's
                // connection is another one and stays, so it is not told to close (and an HTTP/1.0 answer of known
                // length is passed on as 1.1, which is what lets a connection be kept).
                head.headers().remove(HttpHeaderNames.CONNECTION);
                head.headers().remove("Keep-Alive");
                if (!head.protocolVersion().isKeepAliveDefault()) head.setProtocolVersion(io.netty.handler.codec.http.HttpVersion.HTTP_1_1);
            }
            inboundChannel.write(head);
            pendingFlush = true;
        }
        if (msg instanceof io.netty.handler.codec.http.HttpContent content) {
            if (streamRec != null) {
                streamRec.bytesOut += content.content().readableBytes();
                if (streamRec.capture != null) streamRec.capture.body(content.content());
            }
            if (content instanceof io.netty.handler.codec.http.LastHttpContent) {
                midResponse = false;
                com.scaleguard.server.analytics.AccessRecord rec = streamRec;
                int status = streamStatus;
                streamRec = null;
                pendingFlush = false;
                readRequested = true;
                // handed back before the client gets the end of the response: its channel closes then, and the connection with it
                String key = reusable ? BackendPool.key(rt, inboundChannel) : null;
                reusable = false;
                boolean kept = key != null && BackendPool.keep(ctx.channel(), key, rt.getTargetSystem().keepaliveConnections());
                inboundChannel.writeAndFlush(content).addListener((ChannelFutureListener) f -> {
                    if (f.isSuccess()) {
                        if (rec != null) rec.finish(status);
                        if (!kept) ctx.channel().read();
                        logResponseTime();
                    } else {
                        logger.debug("Could not deliver the response to the client: {}", f.cause() == null ? "closed" : f.cause().toString());
                        f.channel().close();
                        if (!kept) ctx.close();
                    }
                });
            } else {
                // a body chunk: queue it; everything from this socket read is flushed together in channelReadComplete
                inboundChannel.write(content);
                pendingFlush = true;
            }
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        boolean flushed = pendingFlush;
        if (pendingFlush) {          // head and/or body chunks queued during this read: one flush for all of them
            pendingFlush = false;
            inboundChannel.flush();
        }
        if (midResponse && !readRequested) {   // still owe the rest of the response
            if (!flushed || inboundChannel.isWritable()) {
                ctx.read();
            } else {
                // the client is behind: read on once what we just queued has gone out (back-pressure)
                // (an empty content object: HTTP/1.1 writes nothing for it, HTTP/2 and /3 an empty DATA frame)
                inboundChannel.writeAndFlush(new io.netty.handler.codec.http.DefaultHttpContent(io.netty.buffer.Unpooled.EMPTY_BUFFER))
                        .addListener((ChannelFutureListener) f -> { if (f.isSuccess()) ctx.read(); else ctx.close(); });
            }
        }
        readRequested = false;
        ctx.fireChannelReadComplete();
    }

    /** Closes an idle backend connection whose client goes on with another backend. */
    static void retire(Channel backend) {
        ScaleGuardBackendHandler h = backend.pipeline().get(ScaleGuardBackendHandler.class);
        if (h != null) h.retired = true;
        backend.close();
    }

    /** True when every response this connection owes has been passed on. */
    static boolean isIdle(Channel backend) {
        ResponseTimeoutHandler t = backend.pipeline().get(ResponseTimeoutHandler.class);
        ScaleGuardBackendHandler h = backend.pipeline().get(ScaleGuardBackendHandler.class);
        return t != null && t.outstanding() == 0 && h != null && h.held.get() == 0;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (stale != null) {
            Runnable again = stale;
            stale = null;
            again.run();
            return;
        }
        com.scaleguard.server.http.cache.Collapse.done(cacheKey);   // no answer will come: don't keep identical requests waiting
        if (retired) return;   // the client connection stays open
        ResponseTimeoutHandler rth = ctx.pipeline().get(ResponseTimeoutHandler.class);
        boolean owed = !timedOut && rth != null && rth.outstanding() > 0 && inboundChannel.isActive();
        if (owed && !midResponse) {
            com.scaleguard.server.http.router.CircuitBreaker cb = rt == null ? null : com.scaleguard.server.http.router.CircuitBreaker.of(rt.getTargetSystem());
            if (cb != null) cb.record(false);
            if (rt != null && rt.getLastGoodKey() != null) {
                com.scaleguard.server.analytics.AccessRecord rec = com.scaleguard.server.analytics.AccessLog.nextResponse(ctx.channel());
                if (com.scaleguard.server.http.cache.LastGood.serve(inboundChannel, rt, "upstream-error", rec)) {
                    com.scaleguard.server.analytics.AccessLog.failPending(ctx.channel(), 502, com.scaleguard.server.analytics.AccessRecord.ERROR);
                    return;
                }
                if (rec != null) rec.finish(502, com.scaleguard.server.analytics.AccessRecord.ERROR);
            }
        }
        // backend closed before answering: those requests failed
        com.scaleguard.server.analytics.AccessLog.failPending(ctx.channel(), 502, com.scaleguard.server.analytics.AccessRecord.ERROR);
        if (owed) {
            // The backend went away (or its TLS handshake failed) before answering: tell the client with a 502
            // instead of dropping its connection.
            PassiveHealthManager.getInstance().recordFailure(host, tlsFailure != null ? "TLS handshake failed: " + tlsFailure : "connection closed before a response");
            sendError(io.netty.handler.codec.http.HttpResponseStatus.BAD_GATEWAY, tlsFailure != null
                    ? "TLS handshake with the upstream server failed: " + tlsFailure
                    : "The upstream server closed the connection before responding");
            return;
        }
        if (timedOut) return;   // after a 504 the client connection stays usable
        // The server closed a connection nothing was owed on (its own keep-alive ran out, or it said it would close):
        // the visitor keeps theirs, and their next request opens a new one to the server. Only when the last answer
        // ended where its own length said; one that ends by closing must still close the visitor's connection.
        if (ownLength && !midResponse) return;
        // An HTTP/2 or HTTP/3 stream carries only this request and its codec ends it after the last body bytes (HTTP/3:
        // a FIN once QUIC has really sent them). Closing it here reset the stream and dropped what QUIC hadn't sent yet,
        // so big pages arrived cut off. Only a response broken off midway closes the client stream.
        if (!midResponse && inboundChannel.parent() != null
                && !(inboundChannel instanceof io.netty.channel.socket.SocketChannel)) return;
        closeWhenReleased = true;
        if (held.get() == 0) ScaleGuardFrontendHandler.closeOnFlush(inboundChannel);
    }

    /** proxy_read_timeout reached: answer 504 for the overdue request and drop this backend connection. */
    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof io.netty.handler.ssl.SslHandshakeCompletionEvent hs && !hs.isSuccess()) {
            Throwable c = hs.cause();
            while (c != null && c.getCause() != null && c.getCause() != c) c = c.getCause();
            tlsFailure = c == null ? "unknown error" : c.getMessage();
        } else if (evt instanceof io.netty.handler.ssl.SslHandshakeCompletionEvent) {
            com.scaleguard.server.analytics.AccessLog.secured(ctx.channel());
        }
        if (evt != ResponseTimeoutHandler.TIMEOUT) {
            super.userEventTriggered(ctx, evt);
            return;
        }
        timedOut = true;
        stale = null;       // it was sent and is being worked on
        PassiveHealthManager.getInstance().recordFailure(host, "response timeout");
        com.scaleguard.server.http.router.CircuitBreaker cb = rt == null ? null : com.scaleguard.server.http.router.CircuitBreaker.of(rt.getTargetSystem());
        if (cb != null) cb.record(false);
        com.scaleguard.server.analytics.AccessRecord rec = com.scaleguard.server.analytics.AccessLog.nextResponse(ctx.channel());
        if (!midResponse && com.scaleguard.server.http.cache.LastGood.serve(inboundChannel, rt, "upstream-error", rec)) {
            ctx.close();
            return;
        }
        if (rec != null) rec.finish(504, com.scaleguard.server.analytics.AccessRecord.TIMEOUT);
        logger.debug("Backend {} didn't answer in time", host == null ? ctx.channel().remoteAddress() : host.getHost() + ":" + host.getPort());
        sendError(io.netty.handler.codec.http.HttpResponseStatus.GATEWAY_TIMEOUT, "The upstream server didn't respond in time");
        ctx.close();
    }

    private void sendError(io.netty.handler.codec.http.HttpResponseStatus status, String message) {
        sendError(status, message, java.util.Map.of());
    }

    private void sendError(io.netty.handler.codec.http.HttpResponseStatus status, String message, java.util.Map<String, String> headers) {
        if (!inboundChannel.isActive()) return;
        if (midResponse) {
            // part of the backend's response is already on its way to the client: an error response can't follow it,
            // so end the client connection (the client sees a truncated response, as with nginx)
            midResponse = false;
            if (streamRec != null) { streamRec.finish(502, com.scaleguard.server.analytics.AccessRecord.ERROR); streamRec = null; }
            ScaleGuardFrontendHandler.closeOnFlush(inboundChannel);
            return;
        }
        io.netty.buffer.ByteBuf body = io.netty.buffer.Unpooled.copiedBuffer(
                com.scaleguard.utils.JSON.toString(java.util.Map.of("message", message)), io.netty.util.CharsetUtil.UTF_8);
        io.netty.handler.codec.http.FullHttpResponse r = new io.netty.handler.codec.http.DefaultFullHttpResponse(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1, status, body);
        r.headers().set(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE, "application/json");
        r.headers().set(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH, body.readableBytes());
        headers.forEach((k, v) -> r.headers().set(k, v.replaceAll("[\\r\\n]", " ")));
        inboundChannel.writeAndFlush(r);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (stale != null) {    // closed while it waited: says nothing about the server's health
            ctx.close();
            return;
        }
        PassiveHealthManager.getInstance().recordFailure(host, "connection error: " + cause.getMessage());
        logger.debug("Backend connection error: {}", cause.toString());
        ScaleGuardFrontendHandler.closeOnFlush(ctx.channel());
    }


}
