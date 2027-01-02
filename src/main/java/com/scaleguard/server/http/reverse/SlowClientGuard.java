package com.scaleguard.server.http.reverse;

import com.scaleguard.server.security.Protection;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.LastHttpContent;

import java.net.InetSocketAddress;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Keeps a client from holding connections open by sending very slowly (the "slowloris" kind of attack), and caps how
 * many connections one address may have. Added to a new connection only when switched on ({@link Protection}).
 * <ul>
 *   <li>A request's headers must arrive whole within {@code headerSeconds}, counted from the connection opening or
 *       from the request's first byte. A client that trickles a byte every few seconds is still cut off.</li>
 *   <li>Inside a request body, no more than {@code bodySeconds} may pass without any data. A large upload on a slow
 *       line is fine as long as it keeps coming.</li>
 * </ul>
 * A connection that is idle between requests is left alone, and so is one that stops speaking HTTP/1.1: an upgrade
 * (WebSocket, tunnel) or HTTP/2, which has its own limits. Like ResponseTimeoutHandler it reads no clock per read: the
 * reads only set flags and bump a counter, and one timer per connection looks at them every {@link #TICK_SECONDS}.
 */
public final class SlowClientGuard extends ChannelDuplexHandler {
    static final String NAME = "slow-guard", MARK = "slow-mark";
    static final int TICK_SECONDS = 5;

    private final int headerTicks, bodyTicks, maxConns;
    private String ip;
    private boolean counted, off;
    private volatile boolean inHeader = true, inBody;      // a new connection owes its first request
    private int reads, seenReads, waited;
    private ScheduledFuture<?> timer;

    private SlowClientGuard(Protection.Settings s) {
        this.headerTicks = Math.max(1, s.slowClients ? s.headerSeconds / TICK_SECONDS : Integer.MAX_VALUE / 2);
        this.bodyTicks = Math.max(1, s.slowClients ? s.bodySeconds / TICK_SECONDS : Integer.MAX_VALUE / 2);
        this.maxConns = s.maxConnsPerIp;
        this.off = !s.slowClients;
    }

    /** Adds the guard to a new connection when protection asks for it. One field read otherwise. */
    public static void addTo(ChannelPipeline p) {
        Protection.Settings s = Protection.settings();
        if (s.slowClients || s.maxConnsPerIp > 0) p.addLast(NAME, new SlowClientGuard(s));
    }

    /** The connection speaks HTTP/1.1: watch where requests begin and end. Call right after the codec is added. */
    public static void http1(ChannelPipeline p) {
        SlowClientGuard g = (SlowClientGuard) p.get(NAME);
        if (g != null && !g.off) p.addLast(MARK, g.new Marker());
    }

    /** The connection turned out to be something else (HTTP/2): the time limits no longer apply; the connection cap stays. */
    public static void standDown(ChannelPipeline p) {
        SlowClientGuard g = (SlowClientGuard) p.get(NAME);
        if (g != null) g.stop();
    }

    private void stop() {
        off = true;
        if (timer != null) timer.cancel(false);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        if (maxConns > 0 && ctx.channel().remoteAddress() instanceof InetSocketAddress a && a.getAddress() != null) {
            ip = a.getAddress().getHostAddress();
            counted = true;
            if (!Protection.opened(ip, maxConns)) {
                ctx.close();
                return;
            }
        }
        if (!off) timer = ctx.executor().scheduleAtFixedRate(() -> tick(ctx), TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        super.channelActive(ctx);
    }

    private void tick(ChannelHandlerContext ctx) {
        if (off) return;
        boolean slow = false;
        if (inHeader) slow = ++waited > headerTicks;
        else if (inBody) {
            if (reads != seenReads) waited = 0;
            else slow = ++waited > bodyTicks;
            seenReads = reads;
        }
        if (slow) {
            Protection.slowClosed();
            stop();
            ctx.close();
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        reads++;
        if (!inHeader && !inBody && !off) {     // the first bytes of the next request on a kept-alive connection
            waited = 0;
            inHeader = true;
        }
        super.channelRead(ctx, msg);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        release();
        super.channelInactive(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        release();      // the connection was taken over (an agent tunnel): its limits end here
    }

    private void release() {
        if (timer != null) timer.cancel(false);
        if (counted) {
            counted = false;
            Protection.closed(ip);
        }
    }

    /** Sits after the HTTP codec and tells the guard where a request's headers end and where the request ends. */
    private final class Marker extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof HttpRequest r) {
                inHeader = false;
                inBody = true;
                waited = 0;
                // an upgrade or a CONNECT turns the connection into something that is not request and answer
                if (r.headers().contains(HttpHeaderNames.UPGRADE) || "CONNECT".equals(r.method().name())) stop();
            }
            if (msg instanceof LastHttpContent) {
                inBody = false;
                waited = 0;
            }
            super.channelRead(ctx, msg);
        }
    }
}
