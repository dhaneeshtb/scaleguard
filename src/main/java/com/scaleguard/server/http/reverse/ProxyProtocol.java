package com.scaleguard.server.http.reverse;

import com.scaleguard.server.http.router.ClientIpResolver;
import com.scaleguard.server.http.utils.AppProperties;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.ProtocolDetectionResult;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyMessageDecoder;
import io.netty.handler.codec.haproxy.HAProxyProtocolVersion;
import io.netty.util.AttributeKey;
import io.netty.util.NetUtil;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.function.Predicate;

/**
 * PROXY protocol v1 and v2 on the HTTP and HTTPS listeners, for running behind a layer-4 load balancer (AWS NLB, HAProxy
 * in TCP mode) that would otherwise hide every visitor behind its own address. Off unless {@code scaleguard.proxyProtocol=true}.
 * A header is read only from a connection whose peer is a trusted proxy ({@code scaleguard.trustedProxies}); from anyone
 * else it isn't looked for, so a visitor can't claim an address. Trusted peers may also connect without one (health checks).
 */
public final class ProxyProtocol {

    /** The visitor's address as the load balancer gave it. Set on the connection; HTTP/2 streams find it on their parent. */
    static final AttributeKey<InetSocketAddress> CLIENT = AttributeKey.valueOf("sg.proxyProtocolClient");
    static final boolean ENABLED = "true".equalsIgnoreCase(AppProperties.get("scaleguard.proxyProtocol"));

    private ProxyProtocol() {}

    /** First in the pipeline, before TLS: the header comes ahead of everything else on the connection. */
    static void addTo(ChannelPipeline p) {
        if (ENABLED) p.addFirst("proxy-protocol", new Detect(ch -> ch.remoteAddress() instanceof InetSocketAddress a && a.getAddress() != null && ClientIpResolver.isTrusted(a.getAddress().getHostAddress())));
    }

    /** The address the load balancer reported for this connection, or null when there was no header. */
    public static InetSocketAddress client(Channel ch) {
        if (!ENABLED) return null;
        for (Channel c = ch; c != null; c = c.parent()) {
            InetSocketAddress a = c.hasAttr(CLIENT) ? c.attr(CLIENT).get() : null;
            if (a != null) return a;
        }
        return null;
    }

    /** Looks at the first bytes of a connection, then gets out of the way. */
    static final class Detect extends ByteToMessageDecoder {
        private final Predicate<Channel> trusted;

        Detect(Predicate<Channel> trusted) {
            this.trusted = trusted;
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            if (!trusted.test(ctx.channel())) {
                ctx.pipeline().remove(this);
                return;
            }
            ProtocolDetectionResult<HAProxyProtocolVersion> r = HAProxyMessageDecoder.detectProtocol(in);
            if (r.state() == io.netty.handler.codec.ProtocolDetectionState.NEEDS_MORE_DATA) return;
            if (r.state() == io.netty.handler.codec.ProtocolDetectionState.DETECTED) {
                ctx.pipeline().addAfter(ctx.name(), "proxy-protocol-read", new Read());
                ctx.pipeline().addAfter(ctx.name(), "proxy-protocol-decode", new HAProxyMessageDecoder());
            }
            ctx.pipeline().remove(this);      // what was read so far goes on to the next handler
        }
    }

    private static final class Read extends SimpleChannelInboundHandler<HAProxyMessage> {
        @Override
        protected void channelRead0(ChannelHandlerContext ctx, HAProxyMessage m) throws Exception {
            String ip = m.sourceAddress();      // null for a load balancer's own checks (LOCAL, UNKNOWN)
            if (ip != null && (NetUtil.isValidIpV4Address(ip) || NetUtil.isValidIpV6Address(ip)))
                ctx.channel().attr(CLIENT).set(new InetSocketAddress(InetAddress.getByName(ip), m.sourcePort()));
            ctx.pipeline().remove(this);
        }
    }
}
