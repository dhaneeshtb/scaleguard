package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute.Caller;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.utils.JSON;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/** Needs -DargLine=-Duser.home=<tmpdir> so it never writes to the real configuration database. */
public class ChangesTest {

    private static final Caller ADMIN = new Caller("admin", "198.51.100.10");
    private final String name = "t" + Long.toString(System.nanoTime(), 36);

    @Before
    public void isolated() {
        String h = System.getProperty("user.home");
        Assume.assumeTrue("run with -DargLine=-Duser.home=<tmpdir>", h.contains("tmp") || h.contains("test"));
    }

    private static AssistantTools propose(String tool, String args) {
        AssistantTools t = new AssistantTools(ADMIN);
        String r = t.run(tool, args);
        assertFalse(r, r.startsWith("Error"));
        return t;
    }

    private static String refused(String tool, String args) {
        AssistantTools t = new AssistantTools(ADMIN);
        String r = t.run(tool, args);
        assertTrue(r, r.startsWith("Error"));
        assertTrue(t.steps.isEmpty());
        return r;
    }

    private SourceSystem route() {
        return RouteTable.getInstance().getSourceSystsems().stream().filter(s -> (name + "-example-test-http").equals(s.getName())).findFirst().orElse(null);
    }

    private TargetSystem target() {
        return RouteTable.getInstance().getTargetSystems().get(route().getTarget());
    }

    private String publish() throws Exception {
        AssistantTools t = propose("publish_site", "{\"host\":\"" + name + ".example.test\",\"https\":false,\"servers\":[\"10.0.0.1:3000\",\"http://10.0.0.2:3000\"],"
                + "\"rate_limit_per_minute\":120,\"balancing\":\"WEIGHTED\",\"firewall\":\"detect\"}");
        assertNull("nothing changes before approval", route());
        return Changes.apply(t.steps, ADMIN, "test");
    }

    @Test
    public void publishesASiteAndTakesItBack() throws Exception {
        String log = publish();
        assertEquals(Integer.valueOf(120), route().getRateLimit());
        assertEquals("WEIGHTED", target().getLbStrategy());
        assertEquals(2, target().getHostGroups().size());
        String id = route().getId();
        assertEquals("detect", Changes.read("waf", id).path("mode").asText());
        assertEquals("applied", AssistantLog.get(log).path("status").asText());
        assertEquals("admin", AssistantLog.get(log).path("user").asText());
        Changes.undo(log, ADMIN);
        assertNull(route());
        assertNull(RouteTable.getInstance().getHostGroups().stream().filter(h -> h.getGroupId().contains(name)).findFirst().orElse(null));
        assertThrows(IllegalArgumentException.class, () -> Changes.undo(log, ADMIN));
    }

    @Test
    public void editsKeepEverythingElseAndUndoRestoresUnsetValues() throws Exception {
        publish();
        HostGroup first = target().getHostGroups().get(0);
        first.getActiveConnections().set(3);
        AssistantTools t = new AssistantTools(ADMIN);
        t.run("update_server", "{\"server_id\":\"" + first.getId() + "\",\"weight\":5}");
        t.run("update_server", "{\"server_id\":\"" + first.getId() + "\",\"max_connections\":50}");
        t.run("add_servers", "{\"route\":\"" + route().getName() + "\",\"servers\":[\"10.0.0.3:3000\"]}");
        t.run("update_balancing", "{\"route\":\"" + route().getName() + "\",\"read_timeout_seconds\":30,\"circuit_breaker\":true}");
        assertEquals("changes to one server are one step", 3, t.steps.size());
        String log = Changes.apply(t.steps, ADMIN, "test");
        assertEquals(5, first.getWeight());
        assertEquals(3, first.getActiveConnections().get());
        assertTrue(first.isActive());
        assertEquals(3, target().getHostGroups().size());
        assertEquals(30_000, target().readTimeoutMillis());
        assertEquals("WEIGHTED", target().getLbStrategy());
        Changes.undo(log, ADMIN);
        assertEquals(1, first.getWeight());
        assertFalse(first.isAtCapacity());
        assertEquals(2, target().getHostGroups().size());
        assertEquals(60_000, target().readTimeoutMillis());
    }

    @Test
    public void botCheckIsProposedAppliedAndUndone() throws Exception {
        publish();
        assertTrue(new AssistantTools(ADMIN).run("list_routes", "{\"search\":\"" + name + "\"}").contains("\"botCheck\":\"off\""));
        refused("update_route_protection", "{\"route\":\"" + route().getName() + "\",\"bot_check\":\"off\"}");
        AssistantTools t = propose("update_route_protection", "{\"route\":\"" + route().getName() + "\",\"bot_check\":\"captcha\"}");
        assertEquals("Invisible puzzle or CAPTCHA is shown, not JSON", "CAPTCHA", t.steps.at("/0/rows/0/to").asText());
        assertEquals("Off", t.steps.at("/0/rows/0/from").asText());
        assertEquals("browsers only, and no keys yet", 2, t.warnings.size());
        assertNull("nothing changes before approval", route().getBotCheck());
        String log = Changes.apply(t.steps, ADMIN, "test");
        assertTrue(route().getBotCheck().enabled);
        assertEquals("captcha", route().getBotCheck().type);
        assertEquals("everything else is kept", Integer.valueOf(120), route().getRateLimit());
        refused("update_route_protection", "{\"route\":\"" + route().getName() + "\",\"bot_check\":\"captcha\"}");
        Changes.undo(log, ADMIN);
        assertFalse(route().getBotCheck() != null && route().getBotCheck().enabled);
    }

    @Test
    public void refusesWhenTheConfigurationMovedOn() throws Exception {
        publish();
        HostGroup h = target().getHostGroups().get(0);
        AssistantTools t = propose("update_server", "{\"server_id\":\"" + h.getId() + "\",\"weight\":5}");
        h.setWeight(9);
        assertThrows(Changes.Stale.class, () -> Changes.apply(t.steps, ADMIN, "test"));
        assertEquals(9, h.getWeight());
    }

    @Test
    public void aFailedStepRollsBackTheOnesBefore() throws Exception {
        publish();
        HostGroup h = target().getHostGroups().get(0);
        AssistantTools t = propose("update_server", "{\"server_id\":\"" + h.getId() + "\",\"weight\":5}");
        t.steps.addObject().put("op", "create").put("kind", "block").put("name", "x").put("title", "x").putObject("record").put("value", "not an ip");
        assertThrows(IllegalStateException.class, () -> Changes.apply(t.steps, ADMIN, "test"));
        assertEquals(1, h.getWeight());
    }

    @Test
    public void removingAServerStopsItsTraffic() throws Exception {
        publish();
        HostGroup a = target().getHostGroups().get(0), b = target().getHostGroups().get(1);
        AssistantTools t = propose("remove_server", "{\"server_id\":\"" + a.getId() + "\"}");
        assertTrue(t.warnings.isEmpty());
        t.run("update_server", "{\"server_id\":\"" + b.getId() + "\",\"enabled\":false}");
        assertEquals("the last server going is pointed out", 1, t.warnings.size());
        String log = Changes.apply(t.steps, ADMIN, "test");
        assertEquals(java.util.List.of(b), target().getHostGroups());
        assertFalse(b.isActive());
        Changes.undo(log, ADMIN);
        assertEquals(2, target().getHostGroups().size());
        assertTrue(b.isActive());
    }

    @Test
    public void blocksButNeverTheAdmin() throws Exception {
        assertTrue(refused("block_ips", "{\"ips\":[\"198.51.100.0/24\"]}").contains("lock them out"));
        AssistantTools t = propose("block_ips", "{\"ips\":[\"203.0.113.77\"],\"hours\":2}");
        String log = Changes.apply(t.steps, ADMIN, "test");
        assertNotNull(Changes.blocked("203.0.113.77"));
        Changes.undo(log, ADMIN);
        assertNull(Changes.blocked("203.0.113.77"));
    }

    @Test
    public void refusesBadArgumentsAndNeverShowsSecrets() throws Exception {
        publish();
        String r = route().getName();
        refused("publish_site", "{\"host\":\"http://x\",\"servers\":[\"10.0.0.1\"]}");
        refused("publish_site", "{\"host\":\"" + name + ".example.test\",\"https\":false,\"servers\":[\"10.0.0.1\"]}");
        refused("publish_site", "{\"host\":\"b.example.test\",\"servers\":[\"file:///etc/passwd\"]}");
        refused("add_servers", "{\"route\":\"" + r + "\",\"servers\":[\"10.0.0.1:3000\"]}");
        refused("add_servers", "{\"route\":\"" + r + "\",\"servers\":[\"10.0.0.9:3000\"],\"weight\":0}");
        refused("update_balancing", "{\"route\":\"" + r + "\",\"strategy\":\"WEIGHTED\"}");
        refused("update_route_protection", "{\"route\":\"" + r + "\",\"allowed_ips\":[\"nonsense\"]}");
        refused("remove_server", "{\"server_id\":\"nope\"}");
        refused("drop_database", "{}");
        target().getIncludeHeaders().put("Authorization", "very-secret");
        for (String tool : new String[]{"list_routes", "get_protection", "get_certificates"}) {
            String out = new AssistantTools(ADMIN).run(tool, "{}");
            assertFalse(tool + ": " + out, out.startsWith("Error"));
            assertFalse(out.contains("very-secret"));
        }
        JsonNode found = JSON.parse(new AssistantTools(ADMIN).run("list_routes", "{\"search\":\"" + name + "\"}"));
        assertEquals(1, found.path("matching").asInt());
        assertEquals(2, found.at("/routes/0/servers").size());
    }

    @Test
    public void countsTokens() throws Exception {
        long before = AssistantLog.tokensToday();
        AssistantLog.addTokens(5);
        AssistantLog.addTokens(7);
        assertEquals(before + 12, AssistantLog.tokensToday());
    }
}
