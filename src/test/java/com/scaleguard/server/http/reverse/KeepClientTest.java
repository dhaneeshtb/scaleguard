package com.scaleguard.server.http.reverse;

import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** A visitor's connection may outlive its server connection only when the last answer ended by its own length. */
public class KeepClientTest {
    private static HttpResponse head(int status, String... headers) {
        HttpResponse r = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status));
        for (int i = 0; i < headers.length; i += 2) r.headers().set(headers[i], headers[i + 1]);
        return r;
    }

    @Test
    public void anAnswerThatEndsByClosingStillClosesTheVisitorsConnection() {
        assertTrue(ScaleGuardBackendHandler.ownLength(head(200, "Content-Length", "12")));
        assertTrue(ScaleGuardBackendHandler.ownLength(head(200, "Transfer-Encoding", "chunked")));
        assertTrue(ScaleGuardBackendHandler.ownLength(head(204)));
        assertTrue(ScaleGuardBackendHandler.ownLength(head(304)));
        assertTrue("a known length with Connection: close is still a known length", ScaleGuardBackendHandler.ownLength(head(200, "Content-Length", "5", "Connection", "close")));
        assertFalse("no length and not chunked: the body ends when the server closes", ScaleGuardBackendHandler.ownLength(head(200)));
        assertFalse(ScaleGuardBackendHandler.ownLength(head(200, "Connection", "close")));
    }
}
