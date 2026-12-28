package com.scaleguard.agent;

import org.junit.Test;

import static org.junit.Assert.*;

public class ProfilerTest {

    @Test
    public void aRequestMustBeSignedRecentAndNew() {
        Profiler p = new Profiler("a-secret-of-16-chars");
        long now = 1_800_000_000_000L;
        String t = String.valueOf(now), good = p.sign(t, 30);
        assertFalse(p.allowed(t, 30, new Profiler("another-secret-16-ch").sign(t, 30), now));
        assertFalse("other length", p.allowed(t, 60, good, now));
        assertFalse("too long", p.allowed(t, 61, p.sign(t, 61), now));
        assertFalse("old", p.allowed(t, 30, good, now + 600_000));
        assertFalse(p.allowed(null, 30, good, now) || p.allowed("x", 30, good, now) || p.allowed(t, 30, null, now));
        assertTrue(p.allowed(t, 30, good, now));
        assertFalse("used already", p.allowed(t, 30, good, now));
        assertEquals("ScaleGuard signs the same way (ServerProfileTest)",
                "dc938e939cdfb5e02098045f9dca45e1", p.sign("1", 1).substring(0, 32));
    }
}
