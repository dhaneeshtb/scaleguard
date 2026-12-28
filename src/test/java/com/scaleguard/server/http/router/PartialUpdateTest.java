package com.scaleguard.server.http.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.lang.reflect.Method;

import static org.junit.Assert.*;

/** An API update that leaves a switch out must not turn it off. */
public class PartialUpdateTest {

    @Test
    public void switchesLeftOutKeepTheirValue() throws Exception {
        Method copy = ConfigManager.class.getDeclaredMethod("copy", Object.class, Object.class);
        copy.setAccessible(true);
        ObjectMapper m = new ObjectMapper();
        SourceSystem saved = new SourceSystem();
        saved.setAutoProcure(true);
        saved.setAsync(true);
        copy.invoke(null, m.readValue("{\"async\":false}", SourceSystem.class), saved);
        assertTrue(saved.isAutoProcure());
        assertFalse(saved.isAsync());
        TargetSystem target = new TargetSystem();
        target.setEnableCache(true);
        copy.invoke(null, m.readValue("{}", TargetSystem.class), target);
        assertTrue(target.isEnableCache());
    }

    @Test
    public void aServerKeepsWeightRoleAndHealth() throws Exception {
        Method copy = ConfigManager.class.getDeclaredMethod("copy", Object.class, Object.class);
        copy.setAccessible(true);
        ObjectMapper m = LocalSystemLoader.mapper;
        HostGroup saved = new HostGroup();
        saved.setWeight(5);
        saved.setPriority(2);
        saved.setLoadFactor(3);
        saved.setActive(false);
        saved.setReachable(false);
        copy.invoke(null, m.readValue("{\"host\":\"10.0.0.9\"}", HostGroup.class), saved);
        assertEquals("10.0.0.9", saved.getHost());
        assertEquals(5, saved.getWeight());
        assertEquals(2, saved.getPriority());
        assertEquals(3, saved.getLoadFactor(), 0);
        assertFalse(saved.isActive());
        assertFalse("a down server stays down until its next check", saved.isActivelyHealthy());
        HostGroup fresh = m.readValue("{}", HostGroup.class);
        assertTrue(fresh.isActive());
        assertEquals(1, fresh.getWeight());
    }
}
