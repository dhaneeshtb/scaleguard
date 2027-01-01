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
 * In a cluster the agents' connections end on the node that keeps the agents (the master). Every other node listens on
 * the same loopback port and passes a connection on to the master ({@code POST /agentlink/relay}, signed in as a node),
 * which joins it to an agent connection: so a tunnelled route is served by whichever node a request reaches.
 */
public final class AgentTunnels {
    public static final String PATH = "/agentlink/tunnel", RELAY = "/agentlink/relay";
    private static final Logger LOG = LoggerFactory.getLogger(AgentTunnels.class);
    static final Map<String, Tunnel> TUNNELS = new ConcurrentHashMap<>();
    /** Waiting agent connections kept per application; more are closed. */
    static final int MAX_WAITING = 32;
    private static EventLoopGroup group;
    /** Where the master is, as this node reaches it (null on the master). A field so a test can stand in for the cluster. */
    static java.util.function.Supplier<String> master = com.scaleguard.server.cluster.MasterRouter::masterAddress;

    private AgentTunnels() {}

    static String key(String agentId, String app) {
        return agentId + "\n" + app;
    }

    static final class Tunnel {
        final String what;
        Channel listener;
        int port;
        private final ArrayDeque<Channel> agents = new ArrayDeque<>(), visitors = new ArrayDeque<>();
        /** Every connection the agent has open for this application, waiting or carrying a request. */
        private final Set<Channel> open = ConcurrentHashMap.newKeySet();

        /** Where the application listens on its own machine ("127.0.0.1:3790"): what its redirects may name. */
        volatile String origin = "";
        /** The Host header the application wants instead of the visitor's (apps.json "hostHeader"); empty = the visitor's. */
        volatile String hostHeader = "";
        /** When the agent last opened a connection: under load none may be waiting although the tunnel is up. */
        volatile long lastAgent;
        /** On a node that does not keep the agents: connections are passed to the master, for this agent's application. */
        String relayAgent;

        Tunnel(String what) {
            this.what = what;
        }

        /** A connection the agent opened: joined to a request that is waiting for one, else kept for the next. */
        synchronized void agent(Channel a) {
            lastAgent = System.currentTimeMillis();
            open.add(a);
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
            if (relayAgent != null) {
                toMaster(this, v);
                return;
            }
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

        /** Closes what the agent holds open here: it was switched off, removed, or changed its key. The listener stays. */
        synchronized void dropAgent() {
            open.forEach(Channel::close);
            open.clear();
            agents.clear();
            lastAgent = 0;
        }

        synchronized void gone(Channel c) {
            open.remove(c);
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

        /** Set on a connection to the master until the other side is ready: what arrives meanwhile is kept, in order. */
        private java.util.ArrayDeque<Object> kept;
        private ChannelHandlerContext me;

        Relay(Tunnel tunnel, boolean visitor) {
            this.tunnel = tunnel;
            this.visitor = visitor;
        }

        static Relay keeping() {
            Relay r = new Relay(null, false);
            r.kept = new java.util.ArrayDeque<>();
            return r;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            me = ctx;
        }

        /** Gives a keeping relay its other side, and what was kept for it. */
        void join(Channel to) {
            me.executor().execute(() -> {
                peer = to;
                for (Object m; kept != null && (m = kept.poll()) != null; ) to.write(m);
                kept = null;
                to.flush();
            });
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            if (visitor) tunnel.visitor(ctx.channel());
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            Channel p = peer;
            if (p == null && kept != null) {
                kept.add(msg);
                return;
            }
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
            if (tunnel != null) tunnel.gone(ctx.channel());
            for (Object m; kept != null && (m = kept.poll()) != null; ) ReferenceCountUtil.release(m);
            Channel p = peer;
            if (p != null && p.isActive()) p.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    /**
     * The backend address of a tunnelled application: this server's own loopback port for it, opened on first use.
     * {@code port} is the one it had before (0 for any), so the address stays the same across restarts and nodes.
     */
    static String address(String agentId, String app, int port) throws Exception {
        return "127.0.0.1:" + listen(key(agentId, app), agentId, app, port, false).port;
    }

    /** On a node that does not keep the agents: listen on the same port and pass connections to the node that does. */
    static void relay(String agentId, String app, int port) throws Exception {
        listen(key(agentId, app), agentId, app, port, true);
    }

    static synchronized Tunnel listen(String k, String agentId, String app, int port, boolean relay) throws Exception {
        Tunnel t = TUNNELS.get(k);
        if (t != null && (t.relayAgent != null) == relay && (port == 0 || t.port == port)) return t;
        if (t != null) {            // this node became, or stopped being, the one that keeps the agents
            TUNNELS.remove(k);
            t.close();
        }
        if (group == null) group = NettyTransport.newGroup(2, "sg-agent-tunnel");
        Tunnel made = new Tunnel(app);
        made.relayAgent = relay ? agentId : null;
        ServerBootstrap b = new ServerBootstrap().group(group).channel(NettyTransport.serverChannel())
                .childOption(ChannelOption.AUTO_READ, false)        // nothing is read from the proxy until there is somewhere to send it
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new Relay(made, true));
                    }
                });
        try {
            made.listener = b.bind(InetAddress.getByName("127.0.0.1"), port).sync().channel();
        } catch (Exception e) {
            if (relay || port == 0) throw e;        // a relay must use the port the route's backend names
            made.listener = b.bind(InetAddress.getByName("127.0.0.1"), 0).sync().channel();
        }
        made.port = ((InetSocketAddress) made.listener.localAddress()).getPort();
        TUNNELS.put(k, made);
        LOG.info("Agent tunnel for {} listens on 127.0.0.1:{}{}", app, made.port, relay ? " (passed on to the master)" : "");
        return made;
    }

    /** Passes a connection the proxy opened on this node to the node that holds the agent's connections. */
    private static void toMaster(Tunnel t, Channel v) {
        byte[] body = AgentStore.JSON.createObjectNode().put("agentId", t.relayAgent).put("app", t.what).toString().getBytes(StandardCharsets.UTF_8);
        dialMaster(v.eventLoop(), RELAY, body, true, master -> {
            v.pipeline().get(Relay.class).peer = master.me.channel();
            v.closeFuture().addListener(x -> master.me.close());
            master.join(v);
            v.config().setAutoRead(true);
        }, status -> v.close());
    }

    /**
     * Opens a connection to the master and asks it, over HTTP, to turn that connection into a tunnel end. {@code ok}
     * gets its relay once the master answered 101: it keeps whatever the master sends until it is joined to the other
     * side. {@code failed} gets the status otherwise (503 when the master can't be reached). Both run on {@code loop}.
     */
    private static void dialMaster(io.netty.channel.EventLoop loop, String path, byte[] body, boolean signIn,
                                   java.util.function.Consumer<Relay> ok, java.util.function.IntConsumer failed) {
        String master = null;
        try {
            master = AgentTunnels.master.get();
        } catch (RuntimeException ignored) {
        }
        if (master == null) {
            failed.accept(503);
            return;
        }
        java.net.URI u = java.net.URI.create(master);
        boolean tls = "https".equalsIgnoreCase(u.getScheme());
        int port = u.getPort() > 0 ? u.getPort() : tls ? 443 : 80;
        boolean[] done = {false};
        new io.netty.bootstrap.Bootstrap().group(loop).channel(NettyTransport.socketChannel())
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5000)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) throws Exception {
                        if (tls) {
                            SslHandler h = io.netty.handler.ssl.SslContextBuilder.forClient().build().newHandler(ch.alloc(), u.getHost(), port);
                            javax.net.ssl.SSLParameters p = h.engine().getSSLParameters();
                            p.setEndpointIdentificationAlgorithm("HTTPS");
                            h.engine().setSSLParameters(p);
                            ch.pipeline().addLast(h);
                        }
                        ch.pipeline().addLast("codec", new io.netty.handler.codec.http.HttpClientCodec());
                        ch.pipeline().addLast("whole", new io.netty.handler.codec.http.HttpObjectAggregator(8192));
                        ch.pipeline().addLast("answer", new io.netty.channel.SimpleChannelInboundHandler<FullHttpResponse>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse r) {
                                if (done[0]) return;
                                done[0] = true;
                                if (r.status().code() != 101) {
                                    failed.accept(r.status().code());
                                    ctx.close();
                                    return;
                                }
                                // from here it is the tunnel: bytes that follow the answer at once are kept, not lost
                                Relay kept = Relay.keeping();
                                ctx.pipeline().addLast(kept);
                                ctx.pipeline().remove("whole");
                                ctx.pipeline().remove(this);
                                ctx.pipeline().remove("codec");
                                ok.accept(kept);
                            }

                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) {
                                if (!done[0]) failed.accept(503);
                                done[0] = true;
                            }

                            @Override
                            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                ctx.close();
                            }
                        });
                    }
                }).connect(u.getHost(), port).addListener((io.netty.channel.ChannelFuture f) -> {
                    if (!f.isSuccess()) {
                        if (!done[0]) failed.accept(503);
                        done[0] = true;
                        return;
                    }
                    io.netty.handler.codec.http.FullHttpRequest req = new io.netty.handler.codec.http.DefaultFullHttpRequest(HttpVersion.HTTP_1_1,
                            io.netty.handler.codec.http.HttpMethod.POST, path + "?scaleguard=true", Unpooled.wrappedBuffer(body));
                    req.headers().set(HttpHeaderNames.HOST, u.getHost() + ":" + port).set(HttpHeaderNames.CONNECTION, "Upgrade").set(HttpHeaderNames.UPGRADE, "sg-tunnel")
                            .set(HttpHeaderNames.CONTENT_TYPE, "application/json").set(HttpHeaderNames.CONTENT_LENGTH, body.length);
                    if (signIn) req.headers().set(HttpHeaderNames.AUTHORIZATION, com.scaleguard.server.http.auth.AuthUtils.createJWT(60_000));
                    f.channel().writeAndFlush(req);
                });
    }

    /**
     * Another node of the cluster hands over a connection its proxy opened for a tunnelled application. Accepted only
     * signed in (nodes sign in to each other as admin), and only for a tunnel this node really holds.
     */
    public static void relay(ChannelHandlerContext ctx, FullHttpRequest req) {
        int status = 400;
        Tunnel found = null;
        try {
            if (!com.scaleguard.server.http.auth.AuthUtils.isTokenValid(req.headers().get(HttpHeaderNames.AUTHORIZATION))) status = 401;
            else if (ctx.pipeline().get("http1-codec") != null && req.content().readableBytes() <= 8192) {
                JsonNode in = AgentStore.JSON.readTree(req.content().toString(StandardCharsets.UTF_8));
                found = TUNNELS.get(key(in.path("agentId").asText(""), in.path("app").asText("")));
                if (found != null && found.relayAgent != null) found = null;       // this node passes it on itself: not the place
                status = 404;
            }
        } catch (Exception e) {
            status = 400;
        }
        if (found == null) refuse(ctx, status);
        else take(ctx, found, true);
    }

    private static void refuse(ChannelHandlerContext ctx, int status) {
        FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
        r.headers().set(HttpHeaderNames.CONTENT_LENGTH, 0).set(HttpHeaderNames.CONNECTION, "close");
        ctx.writeAndFlush(r).addListener(ChannelFutureListener.CLOSE);
    }

    /** Whether the agent has a connection waiting: the application can be sent a request right now. */
    static boolean ready(String agentId, String app) {
        Tunnel t = TUNNELS.get(key(agentId, app));
        return t != null && t.waiting() > 0;
    }

    static void origin(String agentId, String app, String address, String hostHeader) {
        Tunnel t = TUNNELS.get(key(agentId, app));
        if (t != null && address != null) t.origin = address;
        if (t != null && hostHeader != null) t.hostHeader = hostHeader;
    }

    /**
     * The Host header for a request to a backend. A tunnel's backend is a port on this server, a name that means nothing
     * to the application at the other end (and some refuse a bare IP address): it gets the host the visitor asked for,
     * as other tunnels do, or the one its apps.json names. Any other backend: {@code usual}. One check when there are no tunnels.
     */
    public static String hostFor(String host, String port, String visitors, String usual) {
        if (TUNNELS.isEmpty() || !"127.0.0.1".equals(host)) return usual;
        for (Tunnel t : TUNNELS.values()) {
            if (!String.valueOf(t.port).equals(port)) continue;
            return !t.hostHeader.isEmpty() ? t.hostHeader : visitors != null && !visitors.isEmpty() ? visitors : usual;
        }
        return usual;
    }

    /** For a backend that is a tunnel's end on this server: the application's own address on its machine; else null. */
    public static String origin(String host, String port) {
        if (TUNNELS.isEmpty() || !"127.0.0.1".equals(host)) return null;
        for (Tunnel t : TUNNELS.values()) if (String.valueOf(t.port).equals(port) && !t.origin.isEmpty()) return t.origin;
        return null;
    }

    /**
     * A redirect an application behind a tunnel sends to its own address (http://localhost:3790/login) is no use to
     * a visitor: it becomes the same path at the public address. Anything else is returned as it is.
     */
    public static String publicLocation(String location, String origin, String publicBase) {
        int colon = origin.lastIndexOf(':');
        if (colon < 0) return location;
        String host = origin.substring(0, colon), port = origin.substring(colon);
        java.util.List<String> hosts = host.equals("127.0.0.1") || host.equals("localhost") || host.equals("0.0.0.0")
                ? java.util.List.of("localhost", "127.0.0.1", "0.0.0.0") : java.util.List.of(host);
        for (String scheme : new String[]{"http://", "https://"}) {
            for (String h : hosts) {
                String own = scheme + h + port;
                if (!location.startsWith(own)) continue;
                String rest = location.substring(own.length());
                if (rest.isEmpty() || "/?#".indexOf(rest.charAt(0)) >= 0) return publicBase + rest;
            }
        }
        return location;
    }

    /** Whether the agent's side of the tunnel is there: a connection waiting, or one opened in the last half minute. */
    static boolean up(String agentId, String app) {
        Tunnel t = TUNNELS.get(key(agentId, app));
        return t != null && (t.waiting() > 0 || System.currentTimeMillis() - t.lastAgent < 30_000);
    }

    /** Closes every tunnel connection of one agent, at once. */
    static void drop(String agentId) {
        TUNNELS.forEach((k, t) -> { if (k.startsWith(agentId + "\n")) t.dropAgent(); });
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
        if (AgentRoute.elsewhere() && ctx.pipeline().get("http1-codec") != null && req.content().readableBytes() <= 8192) {
            // the agent reached a node that does not keep the agents: its connection is passed to the one that does,
            // which checks the signature (this node forwards the message as it came)
            byte[] body = io.netty.buffer.ByteBufUtil.getBytes(req.content());
            dialMaster(ctx.channel().eventLoop(), PATH, body, false, master -> {
                FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.SWITCHING_PROTOCOLS);
                r.headers().set(HttpHeaderNames.UPGRADE, "sg-tunnel").set(HttpHeaderNames.CONNECTION, "Upgrade");
                Channel ch = ctx.channel();
                ctx.writeAndFlush(r).addListener(f -> {
                    if (!f.isSuccess()) {
                        master.me.close();
                        ch.close();
                        return;
                    }
                    for (ChannelHandler h : new ArrayList<>(ch.pipeline().toMap().values())) if (!(h instanceof SslHandler)) ch.pipeline().remove(h);
                    Relay a = new Relay(null, false);
                    a.peer = master.me.channel();
                    ch.pipeline().addLast("tunnel", a);
                    ch.config().setAutoRead(true);
                    master.join(ch);
                });
            }, code -> refuse(ctx, code == 401 || code == 404 ? code : 503));
            return;
        }
        try {
            if (ctx.pipeline().get("http1-codec") != null && req.content().readableBytes() <= 8192) {
                JsonNode in = AgentStore.JSON.readTree(req.content().toString(StandardCharsets.UTF_8));
                String payload = in.path("payload").asText("");
                AgentStore.Agent a = AgentStore.get().verify(payload, in.path("sig").asText(""));
                found = a.approved ? TUNNELS.get(key(a.id, AgentStore.JSON.readTree(payload).path("app").asText(""))) : null;
                status = found == null ? 404 : 101;
            }
        } catch (SecurityException e) {
            status = 401;
        } catch (Exception e) {
            status = 400;
        }
        if (found != null && found.relayAgent != null) {        // an agent reached a node that does not keep the agents: it tries again
            found = null;
            status = 503;
        }
        if (found == null) refuse(ctx, status);
        else take(ctx, found, false);
    }

    /** Answers 101 and turns the connection into an end of the tunnel: an agent's waiting one, or a connection to carry. */
    static void take(ChannelHandlerContext ctx, Tunnel tunnel, boolean visitor) {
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
            ch.config().setAutoRead(!visitor);       // nothing is read from a connection to carry until an agent connection takes it
            if (visitor) tunnel.visitor(ch);
            else tunnel.agent(ch);
        });
    }
}
