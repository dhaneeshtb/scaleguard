package com.scaleguard.server.http.router;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class IpRangesTest {
    @Test
    public void linesOfAPublishedListAreReadAsTheirPublishersWriteThem() {
        IpRanges r = new IpRanges.Builder()
                .add("; Spamhaus DROP List").add("# comment").add("")
                .add("203.0.113.0/24 ; SBL1234").add("198.51.100.7 # seen today").add("198.51.100.8").add("192.0.2.128/25")
                .add("2001:db8::/32").add("not-an-address").add("999.1.1.1").add("1.2.3.4/40")
                .build();
        assertEquals(4, r.entries);
        assertEquals("IPv6, rubbish and impossible lines are left out and counted", 4, r.skipped);
        assertTrue(r.contains("203.0.113.0") && r.contains("203.0.113.255") && r.contains("198.51.100.7") && r.contains("192.0.2.200"));
        assertFalse(r.contains("203.0.114.0") || r.contains("203.0.112.255") || r.contains("198.51.100.9") || r.contains("192.0.2.127"));
        assertFalse("an IPv6 or odd client address is simply not on the list", r.contains("::1") || r.contains("unknown") || r.contains(null));
        assertEquals("the two neighbouring single addresses are one range", 3, r.size());
    }

    @Test
    public void aListCanNeverCutOffPrivateNetworksOrHalfTheInternet() {
        IpRanges r = new IpRanges.Builder().add("10.0.0.0/8").add("192.168.1.0/24").add("127.0.0.1").add("172.16.0.0/12").add("100.64.0.0/10")
                .add("0.0.0.0/0").add("8.0.0.0/7").add("224.0.0.0/4").add("8.8.8.0/24").build();
        assertEquals(1, r.entries);
        assertEquals(8, r.skipped);
        assertTrue(r.contains("8.8.8.8"));
        assertFalse(r.contains("10.1.2.3") || r.contains("192.168.1.5") || r.contains("127.0.0.1") || r.contains("9.9.9.9"));
    }

    @Test
    public void overlappingRangesMergeAndALargeListIsStillFound() {
        IpRanges.Builder b = new IpRanges.Builder().add("5.0.0.0/16").add("5.0.128.0/17").add("5.1.0.0/16");
        for (int i = 0; i < 50_000; i++) b.add("45." + (i >> 8 & 255) + "." + (i & 255) + ".7");
        IpRanges r = b.build();
        assertTrue(r.contains("5.0.200.1") && r.contains("5.1.255.255") && r.contains("45.100.50.7") && r.contains("45.195.79.7"));
        assertFalse(r.contains("5.2.0.0") || r.contains("45.100.50.8") || r.contains("4.255.255.255"));
        assertEquals("three overlapping or adjacent ranges became one", 50_001, r.size());
        assertEquals(-1, IpRanges.ipv4("1.2.3"));
        assertEquals(-1, IpRanges.ipv4("1.2.3.4.5"));
        assertEquals(16909060L, IpRanges.ipv4("1.2.3.4"));
    }
}
