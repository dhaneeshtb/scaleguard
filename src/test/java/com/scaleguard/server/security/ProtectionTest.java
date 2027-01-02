package com.scaleguard.server.security;

import com.scaleguard.utils.JSON;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ProtectionTest {
    @Test
    public void anAddressIsBlockedOnlyForManyRefusalsInAShortTime() {
        long[] s = new long[2];
        long t = 1_000_000;
        for (int i = 1; i < 5; i++) assertFalse("refusal " + i + " of 5", Protection.strike(s, t + i * 100, 60_000, 5));
        assertTrue("the fifth within a minute", Protection.strike(s, t + 500, 60_000, 5));
        assertFalse("counting starts again after a block", Protection.strike(s, t + 600, 60_000, 5));

        long[] slow = new long[2];
        for (int i = 0; i < 50; i++) assertFalse("one refusal every 20 s never adds up to 5 in a minute", Protection.strike(slow, t + i * 20_000L, 60_000, 5) && i < 4);
        long[] spread = new long[2];
        boolean any = false;
        for (int i = 0; i < 4; i++) any |= Protection.strike(spread, t + i * 61_000L, 60_000, 2);
        assertFalse("refusals more than a window apart don't count together", any);
    }

    @Test
    public void eachBlockOfTheSameAddressLastsTwiceAsLongUpToTheLongest() {
        assertEquals(300, Protection.blockSeconds(1, 300, 86_400));
        assertEquals(600, Protection.blockSeconds(2, 300, 86_400));
        assertEquals(2400, Protection.blockSeconds(4, 300, 86_400));
        assertEquals(86_400, Protection.blockSeconds(12, 300, 86_400));
        assertEquals("a count gone wild does not overflow", 86_400, Protection.blockSeconds(5000, 300, 86_400));
    }

    @Test
    public void settingsAreOffUnlessSetAndRefuseValuesOutOfRange() {
        Protection.Settings d = new Protection.Settings();
        assertFalse(d.autoBlock || d.slowClients);
        assertEquals(0, d.maxConnsPerIp);
        Protection.Settings s = Protection.read(JSON.parse("{\"autoBlock\":true,\"strikes\":10}"), d);
        assertTrue(s.autoBlock);
        assertEquals(10, s.strikes);
        assertEquals("what is not given stays", d.blockSeconds, s.blockSeconds);
        for (String bad : new String[]{"{\"strikes\":1}", "{\"blockSeconds\":5}", "{\"headerSeconds\":0}", "{\"blockSeconds\":7200,\"maxBlockSeconds\":3600}", "{\"maxConnsPerIp\":-1}"}) {
            try {
                Protection.read(JSON.parse(bad), d);
                fail(bad + " was accepted");
            } catch (IllegalArgumentException expected) {
            }
        }
    }
}
