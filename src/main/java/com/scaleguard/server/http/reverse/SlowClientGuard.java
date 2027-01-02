package com.scaleguard.server.http.reverse;

import com.scaleguard.server.security.Protection;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.LastHttpContent;

import java.net.InetSocketAddress;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Looks after a client's connection itself, as opposed to its requests. Added to a new connection only when one of
 * these is switched on ({@link Protection}):
 * <ul>
 *   <li><b>Slow clients.</b> A request's headers must arrive whole within {@code headerSeconds}, counted from the
 *       connection opening or from the request's first byte (a client that trickles a byte every few seconds is still
 *       cut off); inside a request body no more than {@code bodySeconds} may pass without data.</li>
 *   <li><b>Idle connections.</b> One with no request under way and none being answered is closed after
 *       {@code idleSeconds} (nginx {@code keepalive_timeout}), so forgotten connections don't pile up.</li>
 *   <li><b>Caps.</b> Open connections per address, and in all.</li>
 * </ul>
 * The time limits end when a connection stops speaking HTTP/1.1: an upgrade (WebSocket, tunnel) or HTTP/2, which has
 * its own. Like ResponseTimeoutHandler it reads no clock per read: reads and writes set flags and bump a counter,
 * and one timer per connection looks at them every {@link #TICK_SECONDS}.
 */
public final class SlowClientGuard extends ChannelDuplexHandler {
    static final String NAME = "slow-guard", MARK = "slow-mark";
    static final int TICK_SECONDS = 5;
    private static final int NEVER = Integer.MAX_VALUE / 2;

    private final int headerTicks, bodyTicks, idleTicks, maxPerIp, maxAll;
    private final boolean timed;
    private String ip;
    private boolean countedIp, countedAll, off;
    private boolean inHeader = true, inBody;       // a new connection owes its first request
    private int answering;                          // requests read whose answers are not written out yet
    private int reads, seenReads, waited, idle;
    private ScheduledFuture<?> timer;

    private SlowClientGuard(Protection.Settings s) {
        this.headerTicks = s.slowClients ? Math.max(1, s.headerSeconds / TICK_SECONDS) : NEVER;
        this.bodyTicks = s.slowClients ? Math.max(1, s.bodySeconds / TICK_SECONDS) : NEVER;
        this.idleTicks = s.idleSeconds > 0 ? Math.max(1, s.idleSeconds / TICK_SECONDS) : NEVER;
        this.maxPerIp = s.maxConnsPerIp;
        this.maxAll = s.maxConns;
        this.timed = s.slowClients || s.idleSeconds > 0;
        this.off = !timed;
    }

    /** Adds the guard to a new connection when protection asks for it. A few field reads otherwise. */
    public static void addTo(ChannelPipeline p) {
        Protection.Settings s = Protection.settings();
        if (s.slowClients || s.maxConnsPerIp > 0 || s.idleSeconds > 0 || s.maxConns > 0) p.addLast(NAME, new SlowClientGuard(s));
    }

    /** The connection speaks HTTP/1.1: watch where requests and answers begin and end. Call right after the codec is added. */
    public static void http1(ChannelPipeline p) {
        SlowClientGuard g = (SlowClientGuard) p.get(NAME);
        if (g != null && !g.off) p.addLast(MARK, g.new Marker());
    }

    /** The connection turned out to be something else (HTTP/2): the time limits no longer apply; the caps stay. */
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
        if (maxAll > 0 || maxPerIp > 0) {
            countedAll = true;
            boolean room = Protection.openedOne(maxAll);
            if (room && maxPerIp > 0 && ctx.channel().remoteAddress() instanceof InetSocketAddress a && a.getAddress() != null) {
                ip = a.getAddress().getHostAddress();
                countedIp = true;
                room = Protection.opened(ip, maxPerIp);
            }
            if (!room) {
                ctx.close();
                return;
            }
        }
        if (timed) timer = ctx.executor().scheduleAtFixedRate(() -> tick(ctx), TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        super.channelActive(ctx);
    }

    private void tick(ChannelHandlerContext ctx) {
        if (off) return;
        boolean slow = false, unused = false;
        if (inHeader) slow = ++waited > headerTicks;
        else if (inBody) {
            if (reads != seenReads) waited = 0;
            else slow = ++waited > bodyTicks;
            seenReads = reads;
        } else if (answering <= 0) {
            unused = ++idle > idleTicks;
        }
        if (slow) Protection.slowClosed();
        if (unused) Protection.idleClosed();
        if (slow || unused) {
            stop();
            ctx.close();
        }
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        reads++;
        idle = 0;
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
        if (countedIp) {
            countedIp = false;
            Protection.closed(ip);
        }
        if (countedAll) {
            countedAll = false;
            Protection.closedOne();
        }
    }

    /** Sits after the HTTP codec and tells the guard where a request's headers end, where the request ends, and when it has been answered. */
    private final class Marker extends ChannelDuplexHandler {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof HttpRequest r) {
                inHeader = false;
                inBody = true;
                waited = 0;
                answering++;
                // an upgrade or a CONNECT turns the connection into something that is not request and answer
                if (r.headers().contains(HttpHeaderNames.UPGRADE) || "CONNECT".equals(r.method().name())) stop();
            }
            if (msg instanceof LastHttpContent) {
                inBody = false;
                waited = 0;
            }
            super.channelRead(ctx, msg);
        }

        private boolean interim;    // the answer being written is a 1xx: the real one is still to come

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (msg instanceof HttpResponse r) interim = r.status().code() < 200;
            if (msg instanceof LastHttpContent && !interim) {       // an answer is complete (a long wait for one is not idleness)
                if (answering > 0) answering--;
                idle = 0;
            }
            super.write(ctx, msg, promise);
        }
    }
}
