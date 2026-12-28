package com.scaleguard.server.analytics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class BackendTimelineTest {

    @Test
    public void picksTheSmallestSlotThatFitsTheRange() {
        assertEquals(60_000, BackendTimeline.slotFor(3_600_000L));            // 1 h  -> 1 min, 60 columns
        assertEquals(300_000, BackendTimeline.slotFor(6 * 3_600_000L));       // 6 h  -> 5 min, 72
        assertEquals(900_000, BackendTimeline.slotFor(24 * 3_600_000L));      // 24 h -> 15 min, 96
        assertEquals(7_200_000, BackendTimeline.slotFor(7 * 24 * 3_600_000L)); // 7 d  -> 2 h, 84
        for (int h : new int[]{1, 3, 6, 12, 24, 48, 72, 168, 720})
            assertTrue(h + "h", h * 3_600_000L / BackendTimeline.slotFor(h * 3_600_000L) <= BackendTimeline.MAX_SLOTS);
    }
}
