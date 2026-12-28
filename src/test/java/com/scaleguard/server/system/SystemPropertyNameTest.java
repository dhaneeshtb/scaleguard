package com.scaleguard.server.system;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class SystemPropertyNameTest {

    /** An empty body (an unknown POST /systems/… action) is refused before it reaches the database. */
    @Test
    public void aPropertyWithoutANameIsRefused() {
        for (String body : new String[]{"{}", "[{\"value\":\"x\"}]", "{\"name\":\" \"}"}) {
            Exception e = assertThrows(IllegalArgumentException.class, () -> new SystemsRoute().handle("POST", "/systems/other", body));
            assertEquals("A system property needs a name.", e.getMessage());
        }
    }
}
