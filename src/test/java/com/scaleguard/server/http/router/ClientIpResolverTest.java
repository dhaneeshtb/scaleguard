package com.scaleguard.server.http.router;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Which address a request is said to come from. Rate limits and IP rules use it, so a client must not be able to choose it.
 *
 * <p>In these tests 10.0.0.0/8 and fd00::/8 are our own proxies, and everything else is the outside world.
 */
public class ClientIpResolverTest {

    private static final String DEFAULT_TRUSTED = "127.0.0.0/8,::1/128";
    private static final String PROXY = "10.0.0.1";
    private static final String CLIENT = "203.0.113.7";

    @Before
    public void trustOurProxies() {
        ClientIpResolver.setTrustedProxies("10.0.0.0/8, fd00::/8");
    }

    @After
    public void resetTrustedProxies() {
        ClientIpResolver.setTrustedProxies(DEFAULT_TRUSTED);
    }

    // ── untrusted peers ──

    @Test
    public void headerFromAnUntrustedPeerIsIgnored() {
        assertEquals(CLIENT, ClientIpResolver.resolve(CLIENT, "198.51.100.1"));
        assertEquals("naming a trusted proxy does not help either", CLIENT, ClientIpResolver.resolve(CLIENT, PROXY));
        assertEquals("2001:db8::1", ClientIpResolver.resolve("2001:db8::1", "198.51.100.1"));
    }

    @Test
    public void nobodyIsTrustedWithAnEmptyList() {
        ClientIpResolver.setTrustedProxies("");
        assertEquals(PROXY, ClientIpResolver.resolve(PROXY, CLIENT));
    }

    // ── chains of trusted proxies ──

    @Test
    public void trustedPeerNamesTheClient() {
        assertEquals(CLIENT, ClientIpResolver.resolve(PROXY, CLIENT));
    }

    @Test
    public void trustedHopsAreSkippedFromTheRight() {
        assertEquals(CLIENT, ClientIpResolver.resolve(PROXY, CLIENT + ", 10.0.0.3, 10.0.0.2"));
    }

    @Test
    public void addressesThatTheClientPutInFrontAreNotReached() {
        // The client sent "X-Forwarded-For: 198.51.100.1, 10.9.9.9", and our proxy added the address it really saw.
        assertEquals(CLIENT, ClientIpResolver.resolve(PROXY, "198.51.100.1, 10.9.9.9, " + CLIENT + ", 10.0.0.2"));
    }

    @Test
    public void leftmostAddressWinsWhenEveryHopIsTrusted() {
        assertEquals("10.0.0.4", ClientIpResolver.resolve(PROXY, "10.0.0.4, 10.0.0.3, 10.0.0.2"));
    }

    // ── what can stand in the header ──

    @Test
    public void portsAreDropped() {
        assertEquals(CLIENT, ClientIpResolver.resolve(PROXY, CLIENT + ":51234"));
        assertEquals("2001:db8::1", ClientIpResolver.resolve(PROXY, "[2001:db8::1]:51234"));
        assertEquals("2001:db8::1", ClientIpResolver.resolve(PROXY, "[2001:db8::1]"));
    }

    @Test
    public void ipv6WithoutAPortKeepsAllItsGroups() {
        assertEquals("2001:db8::1", ClientIpResolver.resolve(PROXY, "2001:db8::1"));
    }

    @Test
    public void ipv6ProxiesAreSkippedToo() {
        assertEquals(CLIENT, ClientIpResolver.resolve("fd00::1", CLIENT + ", [fd00::3]:443, fd00::2"));
    }

    @Test
    public void unknownAndEmptyHopsAreSkipped() {
        assertEquals(CLIENT, ClientIpResolver.resolve(PROXY, CLIENT + ", unknown, , UNKNOWN"));
    }

    @Test
    public void peerIsUsedWhenTheHeaderNamesNobody() {
        for (String header : new String[]{null, "", "   ", "unknown", " , ,", "[2001:db8::1"}) {
            assertEquals("header: " + header, PROXY, ClientIpResolver.resolve(PROXY, header));
        }
    }

    // ── the header for the backend ──

    @Test
    public void chainGoesOnOnlyFromATrustedPeer() {
        assertEquals(CLIENT + ", " + PROXY, ClientIpResolver.forwardedFor(PROXY, " " + CLIENT + " "));
        assertEquals("a forged chain is replaced", CLIENT, ClientIpResolver.forwardedFor(CLIENT, "198.51.100.1"));
        assertEquals(PROXY, ClientIpResolver.forwardedFor(PROXY, null));
        assertEquals(PROXY, ClientIpResolver.forwardedFor(PROXY, " "));
    }
}
