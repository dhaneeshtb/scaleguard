package com.scaleguard.server.cluster;

import com.scaleguard.server.cluster.ConfigGuard.Traffic;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class ConfigGuardTest {

    @Test
    public void onlyAClearlyWorseRouteIsJudgedWorse() {
        Traffic good = new Traffic(1000, 5, 80);
        assertNotNull(ConfigGuard.worse(good, new Traffic(60, 30, 80)));
        assertNotNull("much slower", ConfigGuard.worse(good, new Traffic(60, 0, 900)));
        assertNull("too few requests after", ConfigGuard.worse(good, new Traffic(40, 40, 80)));
        assertNull("too few requests before", ConfigGuard.worse(new Traffic(10, 0, 80), new Traffic(500, 500, 80)));
        assertNull("a handful of failures", ConfigGuard.worse(good, new Traffic(1000, 20, 80)));
        assertNull("it was failing before too", ConfigGuard.worse(new Traffic(1000, 400, 80), new Traffic(1000, 500, 80)));
        assertNull("three times nothing is nothing", ConfigGuard.worse(new Traffic(1000, 0, 5), new Traffic(1000, 0, 40)));
    }

    @Test
    public void changesLessThanAMinuteApartAreOneChange() {
        List<Ledger.Entry> newestFirst = List.of(at(500), at(470), at(415), at(300));
        assertEquals(3, ConfigGuard.lastChange(newestFirst).size());
    }

    private static Ledger.Entry at(long seconds) {
        return new Ledger.Entry("o", "n", seconds * 1_000_000, ConfigPlan.ROUTES, "r", null, "{}");
    }
}
