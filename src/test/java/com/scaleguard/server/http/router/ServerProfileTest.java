package com.scaleguard.server.http.router;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ServerProfileTest {

    @Test
    public void signsTheWayTheAgentChecks() throws Exception {     // the same value is in the agent's ProfilerTest
        assertTrue(ServerProfile.sign("a-secret-of-16-chars", "1", 1).startsWith("dc938e939cdfb5e02098045f9dca45e1"));
    }
}
