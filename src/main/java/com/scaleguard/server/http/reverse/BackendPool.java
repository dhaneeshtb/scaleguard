package com.scaleguard.server.http.reverse;

import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RouteTarget;
import com.scaleguard.server.http.router.TargetSystem;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.FastThreadLocal;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Connections to servers that have answered an HTTP/2 or HTTP/3 request and wait for the next one (nginx {@code keepalive}).
 * Such a request has a client channel of its own, so without this each one opens a connection. Off unless the target sets
 * {@code keepaliveConnections}. HTTP/1.1 clients keep their own connection to a server, as ever.
 *
 * <p>Every event loop has its own, so there is nothing to lock: a request, its server connection and this all run on one loop.
 */
final class BackendPool {

    private static final long IDLE_SECONDS = 60;
    /** The client channel a connection is working for; null while it waits. Not set where nothing is reused. */
    private static final AttributeKey<Channel> OWNER = AttributeKey.valueOf("sg.pool.owner");
    private static final AttributeKey<Boolean> SENT = AttributeKey.valueOf("sg.pool.sent");
    /** The server whose open connections this one counts towards; not while it waits. */
    private static final AttributeKey<HostGroup> COUNTED = AttributeKey.valueOf("sg.pool.counted");

    private static final FastThreadLocal<Map<String, ArrayDeque<Channel>>> WAITING = new FastThreadLocal<>() {
        @Override
        protected Map<String, ArrayDeque<Channel>> initialValue() {
            return new HashMap<>();
        }
    };

    /** The whole request is out: a server may answer before that, and then the rest would end up in the next request. */
    static final ChannelFutureListener REQUEST_SENT = f -> {
        if (f.isSuccess()) f.channel().attr(SENT).set(true);
        else f.channel().close();
    };

    private BackendPool() {}

    /** Connections with the same key can stand in for each other; null when this request's connection isn't to be kept. */
    static String key(RouteTarget rt, Channel inbound) {
        TargetSystem t = rt == null ? null : rt.getTargetSystem();
        if (t == null || t.keepaliveConnections() == 0 || rt.getTargetHost() == null) return null;
        if (!(inbound instanceof io.netty.handler.codec.http2.Http2StreamChannel) && !com.scaleguard.server.http.h3.Http3Listener.isHttp3(inbound)) return null;
        return t.getId() + '|' + t.getScheme() + '|' + rt.getTargetHost() + '|' + t.getTlsVerify() + '|' + t.getTlsServerName();
    }

    /** Only requests that may be sent twice: the server can close a waiting connection just as we use it. */
    static boolean repeatable(FullHttpRequest r) {
        return (HttpMethod.GET.equals(r.method()) || HttpMethod.HEAD.equals(r.method()) || HttpMethod.OPTIONS.equals(r.method()))
                && !r.content().isReadable() && !r.headers().contains(HttpHeaderNames.EXPECT);
    }

    static void open(Channel ch, HostGroup hg, Channel inbound) {
        ch.attr(OWNER).set(inbound);
        if (hg == null) return;
        count(ch, hg);
        ch.closeFuture().addListener(c -> count(ch, null));
    }

    private static void count(Channel ch, HostGroup hg) {
        HostGroup before = ch.attr(COUNTED).getAndSet(hg);
        if (before != null) before.decrementConnections();
        if (hg != null) hg.incrementConnections();
    }

    /** False once the connection has been handed back: the client channel that used it must leave it alone. */
    static boolean stillFor(Channel ch, Channel inbound) {
        return ch == null || !ch.hasAttr(OWNER) || ch.attr(OWNER).get() == inbound;
    }

    static Channel take(String key, HostGroup hg, Channel inbound) {
        ArrayDeque<Channel> q = WAITING.get().get(key);
        for (Channel ch; q != null && (ch = q.pollLast()) != null; ) {      // the one used last is the likeliest to be alive
            Waiting w = ch.pipeline().get(Waiting.class);
            if (w == null || !ch.isActive()) continue;
            ch.pipeline().remove(w);
            ch.attr(SENT).set(null);
            ch.attr(OWNER).set(inbound);
            count(ch, hg);
            return ch;
        }
        return null;
    }

    /** Keeps the connection for the next request, if there is room and nothing is under way on it any more. */
    static boolean keep(Channel ch, String key, int max) {
        if (!ch.isActive() || !Boolean.TRUE.equals(ch.attr(SENT).get())) return false;
        ArrayDeque<Channel> q = WAITING.get().computeIfAbsent(key, k -> new ArrayDeque<>());
        if (q.size() >= max) return false;
        ch.attr(OWNER).set(null);
        count(ch, null);
        ch.pipeline().remove(ResponseTimeoutHandler.class);
        ch.pipeline().remove(ScaleGuardBackendHandler.class);
        ch.pipeline().addLast(new Waiting(key));
        q.addLast(ch);
        ch.read();      // notices when the server closes it
        return true;
    }

    private static final class Waiting extends ChannelInboundHandlerAdapter {
        private final String key;
        private Future<?> expiry;

        Waiting(String key) {
            this.key = key;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            expiry = ctx.executor().schedule(() -> { ctx.close(); }, IDLE_SECONDS, TimeUnit.SECONDS);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            expiry.cancel(false);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ReferenceCountUtil.release(msg);
            drop(ctx);      // nobody asked: never let it become the answer to someone's request
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            drop(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            drop(ctx);
        }

        private void drop(ChannelHandlerContext ctx) {
            Map<String, ArrayDeque<Channel>> all = WAITING.get();
            ArrayDeque<Channel> q = all.get(key);
            if (q != null && q.remove(ctx.channel()) && q.isEmpty()) all.remove(key);
            ctx.close();
        }
    }
}
