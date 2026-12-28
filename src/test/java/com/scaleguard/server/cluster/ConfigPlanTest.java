package com.scaleguard.server.cluster;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.utils.JSON;
import org.junit.Test;

import static org.junit.Assert.*;

public class ConfigPlanTest {

    private static String row(String payload, long saved) {
        return JSON.object().put("id", "h1").put("name", "g").put("payload", payload).put("mts", saved).toString();
    }

    @Test
    public void savingWithoutAChangeIsNoChange() {
        JsonNode a = ConfigPlan.normal(ConfigPlan.SERVERS, row("{\"id\":\"h1\",\"host\":\"a\",\"port\":\"80\"}", 1));
        JsonNode b = ConfigPlan.normal(ConfigPlan.SERVERS, row("{\"id\":\"h1\",\"host\":\"a\",\"port\":\"80\",\"weight\":1,\"active\":true,\"maxConns\":null}", 2));
        assertEquals(a, b);
    }

    @Test
    public void aChangeNamesItsFieldsAndHidesSecrets() {
        ObjectNode t = ConfigPlan.describe(ConfigPlan.TARGETS, "t", JSON.parse("{\"groupId\":\"g\",\"includeHeaders\":{\"X-Api-Key\":\"abc123\"}}"),
                JSON.parse("{\"groupId\":\"g\",\"includeHeaders\":{\"X-Api-Key\":\"def456\"},\"retries\":3}"));
        assertEquals("update", t.path("action").asText());
        assertEquals(2, t.path("fields").size());
        assertFalse(t.toString(), t.toString().contains("abc123") || t.toString().contains("def456"));
        ObjectNode s = ConfigPlan.describe("system_properties", "functions.secret.X", JSON.parse("{\"value\":\"abc123\"}"), JSON.parse("{\"value\":\"def456\"}"));
        assertFalse(s.toString().contains("abc123"));
    }

    @Test
    public void aBlankFieldSavedByTheConsoleIsNotAChange() {
        ObjectNode t = ConfigPlan.describe(ConfigPlan.TARGETS, "t", JSON.parse("{\"groupId\":\"g\"}"),
                JSON.parse("{\"groupId\":\"g\",\"retries\":-1,\"tlsServerName\":\"\",\"slowStartSeconds\":30}"));
        assertEquals("[{\"field\":\"slowStartSeconds\",\"before\":null,\"after\":\"30\"}]", t.path("fields").toString());
    }

    @Test
    public void theServersOwnNotesStayOutOfTheHistory() {
        assertTrue(ConfigPlan.covers("system_properties", "ratelimit.enabled"));
        for (String k : new String[]{"alerts.state", "guard.state", "guard.settings", "oauth.keys", "sites.s3"}) assertFalse(k, ConfigPlan.covers("system_properties", k));
        assertFalse(ConfigPlan.covers("certificate_orders", "x"));
        assertFalse(ConfigPlan.covers("oauth_refresh_tokens", "x"));
    }
}
