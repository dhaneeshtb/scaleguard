package com.scaleguard.server.http.router;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class HostGroupWatcherTest {

    private static HostGroup host(String scheme, String host, String port, String health) {
        HostGroup h = new HostGroup();
        h.setScheme(scheme);
        h.setHost(host);
        h.setPort(port);
        h.setHealth(health);
        return h;
    }

    @Test
    public void aPathIsProbedOnTheServerItself() {
        assertEquals("https://demo.example.com:443/healthz", HostGroupWatcher.healthUrl(host("https", "demo.example.com", "443", "/healthz")));
        assertEquals("http://10.0.1.12:8080/status", HostGroupWatcher.healthUrl(host("http", "10.0.1.12", "8080", "status")));
        assertEquals("http://10.0.1.12/ping", HostGroupWatcher.healthUrl(host(null, "10.0.1.12", "", " /ping ")));
        assertEquals("http://[2001:db8::1]:9000/h", HostGroupWatcher.healthUrl(host("tcp", "2001:db8::1", "9000", "/h")));
    }

    @Test
    public void aFullUrlIsUsedAsIs() {
        assertEquals("https://status.example.com/up", HostGroupWatcher.healthUrl(host("http", "10.0.1.12", "8080", "https://status.example.com/up")));
    }

    @Test
    public void noHealthSettingMeansNoProbe() {
        assertNull(HostGroupWatcher.healthUrl(host("http", "10.0.1.12", "8080", null)));
        assertNull(HostGroupWatcher.healthUrl(host("http", "10.0.1.12", "8080", "  ")));
    }

    @Test
    public void eachServerUsesItsOwnIntervalWithinBounds() {
        HostGroup h = host("http", "10.0.1.12", "8080", "/h");
        assertEquals(10_000, HostGroupWatcher.intervalMs(h));           // unset: the default
        h.setHealthIntervalSeconds(-1);
        assertEquals(10_000, HostGroupWatcher.intervalMs(h));           // blank in the console is sent as -1
        h.setHealthIntervalSeconds(30);
        assertEquals(30_000, HostGroupWatcher.intervalMs(h));
        h.setHealthIntervalSeconds(999_999);
        assertEquals(3_600_000, HostGroupWatcher.intervalMs(h));        // at most an hour
    }

    @Test
    public void aServerIsDueOnceItsIntervalHasPassed() {
        HostGroup h = host("http", "10.0.1.12", "8080", "/h");
        h.setHealthIntervalSeconds(30);
        long t = 1_000_000;
        h.lastHealthCheck.set(t);
        org.junit.Assert.assertFalse(HostGroupWatcher.due(h, t + 29_999));
        org.junit.Assert.assertTrue(HostGroupWatcher.due(h, t + 30_000));
        h.setHealthIntervalSeconds(5);                                    // a shorter interval applies straight away
        org.junit.Assert.assertTrue(HostGroupWatcher.due(h, t + 5_000));
    }

    @Test
    public void healthyStatusCodes() {
        org.junit.Assert.assertTrue(HostGroupWatcher.statusOk(null, 204));           // blank: any 2xx
        org.junit.Assert.assertFalse(HostGroupWatcher.statusOk("", 301));
        org.junit.Assert.assertTrue(HostGroupWatcher.statusOk("200-399", 301));
        org.junit.Assert.assertFalse(HostGroupWatcher.statusOk("200-399", 404));
        org.junit.Assert.assertTrue(HostGroupWatcher.statusOk(" 200, 401 ", 401));   // e.g. a status page behind a login
        org.junit.Assert.assertFalse(HostGroupWatcher.statusOk("200,401", 204));     // only what's listed
        org.junit.Assert.assertTrue(HostGroupWatcher.statusOk("abc", 200));          // nothing valid: back to 2xx
        org.junit.Assert.assertFalse(HostGroupWatcher.statusOk("abc", 500));
    }
}
