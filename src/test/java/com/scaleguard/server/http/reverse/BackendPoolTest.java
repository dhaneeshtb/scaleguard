package com.scaleguard.server.http.reverse;

import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.buffer.Unpooled;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** Reusing a server connection must never mix up two requests' answers. */
public class BackendPoolTest {

    private final EmbeddedChannel client = new EmbeddedChannel();

    private EmbeddedChannel served(boolean requestSent) {
        EmbeddedChannel ch = new EmbeddedChannel(new ResponseTimeoutHandler(60_000), new ScaleGuardBackendHandler(client, null, null));
        BackendPool.open(ch, null, client);
        if (requestSent) {
            ch.writeAndFlush(Unpooled.buffer(1).writeByte(1)).addListener(BackendPool.REQUEST_SENT);
            ch.releaseOutbound();
        }
        return ch;
    }

    @Test
    public void isHandedToTheNextRequestOnly() {
        EmbeddedChannel ch = served(true), next = new EmbeddedChannel();
        assertTrue(BackendPool.keep(ch, "a", 1));
        assertFalse("the first client must not close it any more", BackendPool.stillFor(ch, client));
        assertNull("another server's", BackendPool.take("b", null, next));
        assertSame(ch, BackendPool.take("a", null, next));
        assertTrue(BackendPool.stillFor(ch, next));
        assertNull("taken", BackendPool.take("a", null, next));
    }

    @Test
    public void isNotKeptWhileTheRequestIsStillGoingOutOrThereIsNoRoom() {
        assertFalse(BackendPool.keep(served(false), "c", 1));
        assertTrue(BackendPool.keep(served(true), "c", 1));
        assertFalse(BackendPool.keep(served(true), "c", 1));
    }

    @Test
    public void unexpectedDataOrACloseEndsIt() {
        EmbeddedChannel talks = served(true), closes = served(true);
        BackendPool.keep(talks, "d", 2);
        BackendPool.keep(closes, "d", 2);
        talks.writeInbound(Unpooled.buffer(1).writeByte(1));
        assertFalse(talks.isActive());
        closes.close();
        assertNull(BackendPool.take("d", null, client));
    }

    @Test
    public void onlyRepeatableRequestsUseOne() {
        assertTrue(BackendPool.repeatable(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/")));
        assertFalse(BackendPool.repeatable(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/")));
        assertFalse(BackendPool.repeatable(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/", Unpooled.buffer(1).writeByte(1))));
    }

    @Test
    public void aStaleConnectionSendsTheRequestAgainAndIsNotCalledAFailure() {
        int[] again = {0};
        EmbeddedChannel ch = new EmbeddedChannel(new ScaleGuardBackendHandler(client, null, null).ifStale(() -> again[0]++));
        ch.pipeline().fireExceptionCaught(new java.io.IOException("Connection reset"));
        assertEquals(1, again[0]);
        assertTrue("the client goes on waiting", client.isActive());
    }
}
