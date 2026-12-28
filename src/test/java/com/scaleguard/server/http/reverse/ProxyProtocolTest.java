package com.scaleguard.server.http.reverse;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import org.junit.Test;

import static org.junit.Assert.*;

public class ProxyProtocolTest {

    private static final String REQUEST = "GET / HTTP/1.1\r\nHost: a\r\n\r\n";

    private static String rest(EmbeddedChannel ch) {
        StringBuilder s = new StringBuilder();
        for (ByteBuf b; (b = ch.readInbound()) != null; b.release()) s.append(b.toString(CharsetUtil.UTF_8));
        return s.toString();
    }

    @Test
    public void aTrustedBalancersHeaderGivesTheVisitorsAddress() {
        EmbeddedChannel ch = new EmbeddedChannel(new ProxyProtocol.Detect(c -> true));
        ch.writeInbound(Unpooled.copiedBuffer("PROXY TCP4 203.0.113.77 10.0.0.1 51234 443\r\n" + REQUEST, CharsetUtil.UTF_8));
        assertEquals("203.0.113.77", ch.attr(ProxyProtocol.CLIENT).get().getAddress().getHostAddress());
        assertEquals(51234, ch.attr(ProxyProtocol.CLIENT).get().getPort());
        assertEquals("the request itself goes on untouched", REQUEST, rest(ch));
        assertNull("and the handlers are gone", ch.pipeline().get("proxy-protocol-read"));
    }

    @Test
    public void theBinaryFormWithIpv6() {
        ByteBuf b = Unpooled.buffer();
        b.writeBytes(new byte[]{0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A, 0x21, 0x21, 0x00, 36});      // v2, PROXY, TCP over IPv6, 36 bytes follow
        byte[] src = new byte[16], dst = new byte[16];
        src[0] = 0x20; src[1] = 0x01; src[2] = 0x0d; src[3] = (byte) 0xb8; src[15] = 7;
        dst[15] = 1;
        b.writeBytes(src).writeBytes(dst).writeShort(4000).writeShort(443);
        b.writeCharSequence(REQUEST, CharsetUtil.UTF_8);
        EmbeddedChannel ch = new EmbeddedChannel(new ProxyProtocol.Detect(c -> true));
        ch.writeInbound(b);
        assertEquals("2001:db8:0:0:0:0:0:7", ch.attr(ProxyProtocol.CLIENT).get().getAddress().getHostAddress());
        assertEquals(REQUEST, rest(ch));
    }

    @Test
    public void aHeaderInPiecesAndATrustedPeerWithoutOne() {
        EmbeddedChannel ch = new EmbeddedChannel(new ProxyProtocol.Detect(c -> true));
        ch.writeInbound(Unpooled.copiedBuffer("PROXY TCP4 198.51.", CharsetUtil.UTF_8));
        assertNull(ch.attr(ProxyProtocol.CLIENT).get());
        ch.writeInbound(Unpooled.copiedBuffer("100.9 10.0.0.1 1 80\r\n" + REQUEST, CharsetUtil.UTF_8));
        assertEquals("198.51.100.9", ch.attr(ProxyProtocol.CLIENT).get().getAddress().getHostAddress());
        assertEquals(REQUEST, rest(ch));

        EmbeddedChannel plain = new EmbeddedChannel(new ProxyProtocol.Detect(c -> true));
        plain.writeInbound(Unpooled.copiedBuffer(REQUEST, CharsetUtil.UTF_8));
        assertNull("a health check without a header is an ordinary connection", plain.attr(ProxyProtocol.CLIENT).get());
        assertEquals(REQUEST, rest(plain));
    }

    @Test
    public void nobodyElseCanClaimAnAddress() {
        EmbeddedChannel ch = new EmbeddedChannel(new ProxyProtocol.Detect(c -> false));
        String sent = "PROXY TCP4 203.0.113.77 10.0.0.1 51234 443\r\n" + REQUEST;
        ch.writeInbound(Unpooled.copiedBuffer(sent, CharsetUtil.UTF_8));
        assertNull(ch.attr(ProxyProtocol.CLIENT).get());
        assertEquals("the header is left for the HTTP parser, which refuses it", sent, rest(ch));
    }
}
