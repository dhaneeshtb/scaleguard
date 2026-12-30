package com.scaleguard.server.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.utils.NettyTransport;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Reaching an application on a machine this server cannot connect to, through that machine's control agent
 * (docs/CONTROL_AGENT.md, "Through the agent"). The agent connects out and leaves a few connections waiting
 * ({@code POST /agentlink/tunnel}, signed like every agent message). For each tunnelled application this server listens
 * on a port of its own loopback address, and that port is the backend the route sends requests to: a connection the
 * proxy opens there is joined to one waiting agent connection, byte for byte. So routing, health checks, WebSockets and
 * the rest work as for any backend, and nothing of the request path knows about tunnels.
 * <p>
 * shortcut: the listeners exist on the node that keeps the agents (the master) only, so in a cluster the other nodes
 * see this backend as down; relay between nodes when tunnelled routes must be served by every node.
 */
public final class AgentTunnels {
    public static final String PATH = "/agentlink/tunnel";
    private static final Logger LOG = LoggerFactory.getLogger(AgentTunnels.class);
    static final Map<String, Tunnel> TUNNELS = new ConcurrentHashMap<>();
    /** Waiting agent connections kept per application; more are closed. */
    static final int MAX_WAITING = 32;
    private static EventLoopGroup group;

    private AgentTunnels() {}

    static String key(String agentId, String app) {
        return agentId + "\n" + app;
    }

    static final class Tunnel {
        final String what;
        Channel listener;
        int port;
        private final ArrayDeque<Channel> agents = new ArrayDeque<>(), visitors = new ArrayDeque<>();

        Tunnel(String what) {
            this.what = what;
        }

        /** A connection the agent opened: joined to a request that is waiting for one, else kept for the next. */
        synchronized void agent(Channel a) {
            for (Channel v; (v = visitors.poll()) != null; ) {
                if (v.isActive()) {
                    join(v, a);
                    return;
                }
            }
            if (agents.size() >= MAX_WAITING) a.close();
            else agents.add(a);
        }

        /** A connection the proxy opened to this application: joined to a waiting agent connection, or waits a little for one. */
        synchronized void visitor(Channel v) {
            for (Channel a; (a = agents.poll()) != null; ) {
                if (a.isActive()) {
                    join(v, a);
                    return;
                }
            }
            visitors.add(v);
            v.eventLoop().schedule(() -> {
                boolean late;
                synchronized (this) {
                    late = visitors.remove(v);
                }
                if (late) v.close();
            }, 10, TimeUnit.SECONDS);
        }

        synchronized void gone(Channel c) {
            agents.remove(c);
            visitors.remove(c);
        }

        synchronized int waiting() {
            agents.removeIf(c -> !c.isActive());
            return agents.size();
        }

        synchronized void close() {
            if (listener != null) listener.close();
            agents.forEach(Channel::close);
            visitors.forEach(Channel::close);
            agents.clear();
            visitors.clear();
        }

        private static void join(Channel visitor, Channel agent) {
            visitor.pipeline().get(Relay.class).peer = agent;
            agent.pipeline().get(Relay.class).peer = visitor;
            visitor.config().setAutoRead(true);
        }
    }

    /** Passes what one side sends to the other, and stops reading from a side while the other can't take more. */
    static final class Relay extends ChannelInboundHandlerAdapter {
        private final Tunnel tunnel;
        private final boolean visitor;
        volatile Channel peer;

        Relay(Tunnel tunnel, boolean visitor) {
            this.tunnel = tunnel;
            this.visitor = visitor;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            if (visitor) tunnel.visitor(ctx.channel());
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            Channel p = peer;
            if (p == null) {        // an agent connection speaks only after it was given a request
                ReferenceCountUtil.release(msg);
                ctx.close();
                return;
            }
            p.writeAndFlush(msg);
            if (!p.isWritable()) ctx.channel().config().setAutoRead(false);
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            Channel p = peer;
            if (p != null) p.config().setAutoRead(ctx.channel().isWritable());
            ctx.fireChannelWritabilityChanged();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            tunnel.gone(ctx.channel());
            Channel p = peer;
            if (p != null && p.isActive()) p.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    /** The backend address of a tunnelled application: this server's own loopback port for it, opened on first use. */
    static synchronized String address(String agentId, String app) throws Exception {
        String k = key(agentId, app);
        Tunnel t = TUNNELS.get(k);
        if (t == null) {
            if (group == null) group = NettyTransport.newGroup(2, "sg-agent-tunnel");
            Tunnel made = new Tunnel(app);
            made.listener = new ServerBootstrap().group(group).channel(NettyTransport.serverChannel())
                    .childOption(ChannelOption.AUTO_READ, false)        // nothing is read from the proxy until an agent connection is there to take it
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new Relay(made, true));
                        }
                    }).bind(InetAddress.getByName("127.0.0.1"), 0).sync().channel();
            made.port = ((InetSocketAddress) made.listener.localAddress()).getPort();
            TUNNELS.put(k, t = made);
            LOG.info("Agent tunnel for {} listens on 127.0.0.1:{}", app, made.port);
        }
        return "127.0.0.1:" + t.port;
    }

    /** Whether the agent has a connection waiting: the application can be sent a request right now. */
    static boolean ready(String agentId, String app) {
        Tunnel t = TUNNELS.get(key(agentId, app));
        return t != null && t.waiting() > 0;
    }

    /** Closes every tunnel that is not wanted any more. */
    static void keep(Set<String> keys) {
        TUNNELS.entrySet().removeIf(e -> {
            if (keys.contains(e.getKey())) return false;
            e.getValue().close();
            LOG.info("Agent tunnel for {} closed", e.getValue().what);
            return true;
        });
    }

    /**
     * An agent offers a connection for one application. Accepted only with the agent's signature (as every agent
     * message), for an application an admin put behind a tunnel, and on a plain HTTP/1.1 connection, which from here on
     * carries the application's bytes instead of HTTP.
     */
    public static void upgrade(ChannelHandlerContext ctx, FullHttpRequest req) {
        int status = 400;
        Tunnel found = null;
        try {
            if (ctx.pipeline().get("http1-codec") != null && req.content().readableBytes() <= 8192) {
                JsonNode in = AgentStore.JSON.readTree(req.content().toString(StandardCharsets.UTF_8));
                String payload = in.path("payload").asText("");
                AgentStore.Agent a = AgentStore.get().verify(payload, in.path("sig").asText(""));
                found = TUNNELS.get(key(a.id, AgentStore.JSON.readTree(payload).path("app").asText("")));
                status = found == null ? 404 : 101;
            }
        } catch (SecurityException e) {
            status = 401;
        } catch (Exception e) {
            status = 400;
        }
        FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
        if (found == null) {
            r.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0).set(HttpHeaderNames.CONNECTION, "close");
            ctx.writeAndFlush(r).addListener(ChannelFutureListener.CLOSE);
            return;
        }
        take(ctx, found);
    }

    /** Answers 101 and turns the connection into a waiting end of the tunnel. */
    static void take(ChannelHandlerContext ctx, Tunnel tunnel) {
        FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.SWITCHING_PROTOCOLS);
        r.headers().set(HttpHeaderNames.UPGRADE, "sg-tunnel").set(HttpHeaderNames.CONNECTION, "Upgrade");
        ctx.writeAndFlush(r).addListener(f -> {
            if (!f.isSuccess()) {
                ctx.close();
                return;
            }
            // from here the connection is the tunnel: everything that spoke HTTP leaves, TLS stays
            Channel ch = ctx.channel();
            for (ChannelHandler h : new ArrayList<>(ch.pipeline().toMap().values())) if (!(h instanceof SslHandler)) ch.pipeline().remove(h);
            ch.pipeline().addLast("tunnel", new Relay(tunnel, false));
            ch.config().setAutoRead(true);
            tunnel.agent(ch);
        });
    }
}
