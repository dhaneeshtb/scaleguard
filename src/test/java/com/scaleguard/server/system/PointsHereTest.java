package com.scaleguard.server.system;

import com.sun.net.httpserver.HttpServer;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

/** A hostname whose public IP isn't on any interface (NAT) still counts as this server when HTTP to it comes back here. */
public class PointsHereTest {

    private static HttpServer server(boolean ours) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext(SystemManager.PROBE_PATH, ex -> {
            String token = ex.getRequestURI().getPath().substring(SystemManager.PROBE_PATH.length());
            String a = ours ? SystemManager.probeAnswer(token) : "someone else";
            byte[] b = (a == null ? "not found" : a).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(a == null ? 404 : 200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        s.start();
        return s;
    }

    @Test
    public void probeDecidesWhenTheIpIsNotOnAnInterface() throws Exception {
        String old = System.getProperty("port");
        HttpServer us = server(true), other = server(false);
        try {
            System.setProperty("port", String.valueOf(us.getAddress().getPort()));
            assertTrue("answered by this server", SystemManager.pointsHere("localhost", "203.0.113.7"));
            assertTrue("remembered", SystemManager.pointsHere("nowhere.invalid", "203.0.113.7"));
            System.setProperty("port", String.valueOf(other.getAddress().getPort()));
            assertFalse("another server answers", SystemManager.pointsHere("localhost", "203.0.113.8"));
            assertFalse("nothing listening", SystemManager.pointsHere("nowhere.invalid", "203.0.113.9"));
            assertFalse(SystemManager.pointsHere("localhost", null));
            assertNull("tokens are only valid while a probe runs", SystemManager.probeAnswer("abc"));
        } finally {
            us.stop(0);
            other.stop(0);
            if (old == null) System.clearProperty("port"); else System.setProperty("port", old);
        }
    }
}
