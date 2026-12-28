package com.scaleguard.server.system;

import com.scaleguard.server.db.SystemProperty;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AutoCertificatesTest {

    /** Servers set up before the switch was stored have no value: they keep getting certificates. */
    @Test
    public void onUnlessSwitchedOff() {
        assertTrue(SystemAdapter.autoCertificates(List.of()));
        assertTrue(SystemAdapter.autoCertificates(List.of(property("true"))));
        assertFalse(SystemAdapter.autoCertificates(List.of(property("false"))));
    }

    private static SystemProperty property(String value) {
        SystemProperty p = new SystemProperty();
        p.setId("autoCertificates");
        p.setName("autoCertificates");
        p.setValue(value);
        return p;
    }
}
