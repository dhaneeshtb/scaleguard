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
}
