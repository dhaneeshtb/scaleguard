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
}
