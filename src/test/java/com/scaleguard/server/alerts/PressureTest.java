package com.scaleguard.server.alerts;

import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RouteTable;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PressureTest {

    @Test
    public void onlyNearlyFullServersThatReport() {
        HostGroup busy = host("busy", "TEXT cpu=0.95, mem=0.5"), full = host("full", "TEXT cpu=0.1, mem=0.91"), fine = host("fine", "TEXT cpu=0.89"), silent = host("silent", null);
        List<HostGroup> mine = List.of(busy, full, fine, silent);
        RouteTable.getInstance().getHostGroups().addAll(mine);
        try {
            List<AlertTracker.Problem> p = AlertWatcher.pressure(90);
            assertEquals(List.of("pressure:busy", "pressure:full"), p.stream().map(AlertTracker.Problem::key).sorted().toList());
            assertTrue(p.get(0).detail().startsWith("Processor at 95%. It has") && p.get(1).detail().startsWith("Memory at 91%. It has"));
        } finally {
            RouteTable.getInstance().getHostGroups().removeAll(mine);
        }
    }

    private static HostGroup host(String id, String report) {
        HostGroup h = new HostGroup();
        h.setId(id);
        h.setHost(id);
        h.setPort("1");
        h.setGroupId("g");
        if (report != null) h.reportLoad(report);
        return h;
    }
}
