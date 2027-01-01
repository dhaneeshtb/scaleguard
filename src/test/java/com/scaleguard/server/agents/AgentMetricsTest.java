package com.scaleguard.server.agents;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AgentMetricsTest {
    @Test
    public void agentsGroupsAndTunnelsAreWrittenAsPrometheusLines() {
        Map<String, Object> o = Map.of(
                "agents", List.of(
                        Map.of("id", "a1", "name", "box \"one\"", "online", true, "metrics", Map.of("cpu", 12.5, "memUsed", 100L, "memTotal", 400L)),
                        Map.of("id", "a2", "name", "laptop", "online", false, "metrics", Map.of())),
                "groups", List.of(Map.of("app", "shop", "count", 2, "running", 1, "members", List.of(
                        Map.of("agentId", "a2", "app", "shop", "tunnel", true, "tunnelUp", false),
                        Map.of("agentId", "a1", "app", "shop", "tunnel", false)))));
        String text = AgentRoute.metricsText(o);
        assertTrue(text, text.contains("scaleguard_agent_connected{agent=\"box \\\"one\\\"\"} 1\n"));
        assertTrue(text.contains("scaleguard_agent_connected{agent=\"laptop\"} 0\n"));
        assertTrue(text.contains("scaleguard_agent_cpu_percent{agent=\"box \\\"one\\\"\"} 12.5\n") && text.contains("scaleguard_agent_memory_total_bytes{agent=\"box \\\"one\\\"\"} 400\n"));
        assertTrue(text.contains("scaleguard_app_copies{app=\"shop\",state=\"wanted\"} 2\n") && text.contains("scaleguard_app_copies{app=\"shop\",state=\"running\"} 1\n"));
        assertTrue(text.contains("scaleguard_agent_tunnel_connected{agent=\"laptop\",app=\"shop\"} 0\n"));
        assertFalse("a copy reached directly has no tunnel line", text.contains("tunnel_connected{agent=\"box"));
        for (String line : text.split("\n")) assertTrue(line, line.isEmpty() || line.startsWith("# ") || line.matches("[a-z_]+\\{.*} [-0-9.eE]+"));
    }
}
