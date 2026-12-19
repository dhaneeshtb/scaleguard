package com.scaleguard.server.http.reverse;

import com.scaleguard.server.http.router.TargetSystem;
import io.netty.buffer.Unpooled;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * What happens to the client side when the backend closes its connection (an HTTP/1.0 backend such as Python's
 * http.server closes after every response).
 *
 * <p>A client stream (HTTP/2, HTTP/3) is a child channel whose codec ends the response itself; HTTP/3 sends the FIN only
 * once QUIC has actually sent the body. Closing the stream when the backend goes away reset it and dropped whatever QUIC
 * had not sent yet: big pages arrived cut off at a random length. Embedded channels only, no network.
 */
public class BackendCloseTest {

    /** A client-side request stream: a child channel (parent set), like Http2StreamChannel / QuicStreamChannel. */
    private static EmbeddedChannel clientStream() {
        return new EmbeddedChannel(new EmbeddedChannel(), DefaultChannelId.newInstance(), true, false);
    }

    private static EmbeddedChannel backendFor(EmbeddedChannel client) {
        return new EmbeddedChannel(new ScaleGuardBackendHandler(client, (TargetSystem) null, null));
    }

    private static FullHttpResponse page() {
        FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.copiedBuffer("<html>a whole page</html>", StandardCharsets.UTF_8));
        r.headers().set("Content-Length", r.content().readableBytes());
        return r;
    }

    @Test
    public void streamStaysOpenWhenBackendClosesAfterACompleteResponse() {
        EmbeddedChannel client = clientStream(), backend = backendFor(client);
        backend.writeInbound(page());
        backend.close();   // HTTP/1.0 backend: closes right after answering

        Object sent = client.readOutbound();
        assertNotNull("the response reaches the client stream", sent);
        ReferenceCountUtil.release(sent);
        assertTrue("the stream's codec finishes it; closing here would reset an HTTP/3 stream mid-send", client.isActive());
        client.finishAndReleaseAll();
    }

    @Test
    public void streamClosesWhenBackendDiesMidBody() {
        EmbeddedChannel client = clientStream(), backend = backendFor(client);
        backend.writeInbound(new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK));
        backend.writeInbound(new DefaultHttpContent(Unpooled.copiedBuffer("half a pa", StandardCharsets.UTF_8)));
        backend.close();   // gone before the last chunk

        assertFalse("a broken-off response must not look complete", client.isActive());
        client.finishAndReleaseAll();
    }

    @Test
    public void http1ConnectionStillClosesWhenBackendCloses() {
        EmbeddedChannel client = new EmbeddedChannel(), backend = backendFor(client);   // no parent: a connection
        backend.writeInbound(page());
        backend.close();

        assertFalse("unchanged for HTTP/1.1: the client connection follows the backend's", client.isActive());
        client.finishAndReleaseAll();
    }
}
