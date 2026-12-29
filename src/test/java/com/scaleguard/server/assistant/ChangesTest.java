package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
    public void crawlerPolicyIsProposedAppliedAndUndone() throws Exception {
        publish();
        String update = "{\"route\":\"" + route().getName() + "\",", list = "{\"search\":\"" + name + "\"}";
        assertTrue(new AssistantTools(ADMIN).run("list_routes", list).contains("\"crawlers\":\"All allowed\""));
        refused("update_route_protection", update + "\"ai_training\":\"allow\"}");
        refused("update_route_protection", update + "\"ai_training\":\"maybe\"}");
        AssistantTools t = propose("update_route_protection", update + "\"ai_training\":\"block\",\"seo_tools\":\"block\",\"ai_search\":\"allow\"}");
        assertEquals("AI crawlers", t.steps.at("/0/rows/0/label").asText());
        assertEquals("All allowed", t.steps.at("/0/rows/0/from").asText());
        assertEquals("Blocked: AI training, SEO tools", t.steps.at("/0/rows/0/to").asText());
        assertTrue(t.warnings.isEmpty());
        assertNull("nothing changes before approval", route().getCrawlers());
        String first = Changes.apply(t.steps, ADMIN, "test");
        assertEquals("block", route().getCrawlers().aiTraining);
        assertEquals("everything else is kept", Integer.valueOf(120), route().getRateLimit());
        assertTrue(new AssistantTools(ADMIN).run("list_routes", list).contains("\"crawlers\":\"Blocked: AI training, SEO tools\""));
        refused("update_route_protection", update + "\"ai_training\":\"block\"}");

        t = propose("update_route_protection", update + "\"ai_training\":\"allow\",\"ai_search\":\"block\"}");
        assertEquals("Blocked: AI training, SEO tools", t.steps.at("/0/rows/0/from").asText());
        assertEquals("a kind that isn't mentioned stays as it is", "Blocked: AI search, SEO tools", t.steps.at("/0/rows/0/to").asText());
        assertEquals("AI answers stop citing the site", 1, t.warnings.size());
        String second = Changes.apply(t.steps, ADMIN, "test");
        Changes.undo(second, ADMIN);
        assertEquals("block", route().getCrawlers().aiTraining);
        assertEquals("allow", route().getCrawlers().aiSearch);
        Changes.undo(first, ADMIN);
        assertTrue(new AssistantTools(ADMIN).run("list_routes", list).contains("\"crawlers\":\"All allowed\""));
    }

    @Test
    public void functionsAreCreatedAttachedEditedAndTakenBack() throws Exception {
        publish();
        String fn = name + "-fn", oldTarget = route().getTarget();
        assertTrue(refused("save_function", "{\"name\":\"" + fn + "\",\"code\":\"return [a: }\"}").contains("compile"));
        assertTrue(refused("save_function", "{\"name\":\"" + fn + "\",\"code\":\"return new File('/etc/passwd').text\"}").contains("compile"));
        refused("save_function", "{\"name\":\"" + fn + "\",\"code\":\"return 1\",\"secrets\":[\"NOPE\"]}");
        AssistantTools t = propose("save_function", "{\"name\":\"" + fn + "\",\"code\":\"return [hello: query.name]\",\"methods\":[\"get\"],\"config\":\"region=eu\",\"route\":\"" + route().getName() + "\"}");
        assertEquals("the admin sees the code", "return [hello: query.name]", t.steps.at("/0/code").asText());
        assertEquals("lists and groups are shown as what they hold", "[\"GET\",\"region=eu\"]", t.steps.at("/0/rows").findValuesAsText("to").subList(0, 2).toString().replace(", ", "\",\"").replace("[", "[\"").replace("]", "\"]"));
        assertNull("nothing changes before approval", Changes.functionNamed(fn));
        String made = Changes.apply(t.steps, ADMIN, "test");
        String id = Changes.functionNamed(fn).path("id").asText();
        assertEquals("fn-" + id, route().getTarget());
        assertEquals("function", target().getScheme());
        assertEquals("eu", Changes.read("function", id).at("/config/region").asText());
        assertEquals("[\"GET\"]", Changes.read("function", id).path("methods").toString());
        refused("save_function", "{\"name\":\"" + fn + "\",\"code\":\"return 1\"}");

        refused("save_function", "{\"function\":\"" + fn + "\",\"methods\":[\"GET\"]}");
        AssistantTools e = propose("save_function", "{\"function\":\"" + fn + "\",\"code\":\"return [hi: 1]\",\"timeout_ms\":2000,\"network_enabled\":true,\"allowed_hosts\":[\"api.example.com\"]}");
        assertEquals("one step with the new code", "return [hi: 1]", e.steps.at("/0/code").asText());
        assertEquals("network and code", 2, e.warnings.size());
        assertTrue(e.steps.at("/0/rows").toString(), e.steps.at("/0/rows").toString().contains("\"from\":\"Any public server\",\"to\":\"api.example.com\"") && e.steps.at("/0/rows").toString().contains("1 line, shown below"));
        String edited = Changes.apply(e.steps, ADMIN, "test");
        ObjectNode now = Changes.read("function", id);
        assertEquals(2000, now.path("timeoutMs").asInt());
        assertTrue(now.path("networkEnabled").asBoolean());
        assertEquals("what wasn't named is kept", "eu", now.at("/config/region").asText());
        assertThrows("the function changed since it was made", IllegalArgumentException.class, () -> Changes.undo(made, ADMIN));
        Changes.undo(edited, ADMIN);
        assertEquals("return [hello: query.name]", Changes.read("function", id).path("code").asText());
        assertFalse(Changes.read("function", id).path("networkEnabled").asBoolean());
        Changes.undo(made, ADMIN);
        assertNull(Changes.functionNamed(fn));
        assertEquals("the route answers from its servers again", oldTarget, route().getTarget());
    }

    @Test
    public void anExistingFunctionIsAttachedToARoute() throws Exception {
        publish();
        String fn = name + "-fn2", oldTarget = route().getTarget();
        Changes.apply(propose("save_function", "{\"name\":\"" + fn + "\",\"code\":\"return 'ok'\"}").steps, ADMIN, "test");
        String id = Changes.functionNamed(fn).path("id").asText();
        assertTrue(new AssistantTools(ADMIN).run("list_functions", "{}").contains(fn));
        assertTrue(new AssistantTools(ADMIN).run("get_function", "{\"function\":\"" + fn + "\"}").contains("return 'ok'"));
        AssistantTools t = propose("attach_function", "{\"function\":\"" + fn + "\",\"route\":\"" + route().getName() + "\"}");
        assertEquals("Function " + fn, t.steps.at("/0/rows/0/to").asText().replace("This function", "Function " + fn));
        String log = Changes.apply(t.steps, ADMIN, "test");
        assertEquals("fn-" + id, route().getTarget());
        Changes.undo(log, ADMIN);
        assertEquals(oldTarget, route().getTarget());
    }

    @Test
    public void theEditorGetsTheLastCodeBlockAndASummary() {
        String[] r = FunctionCoder.parse("It now answers only GET.\n```groovy\nold line\n```\nand then\n```groovy\nreturn [a: 1]\n\n```");
        assertEquals("return [a: 1]\n", r[1]);
        assertTrue(r[0], r[0].startsWith("It now answers only GET."));
        assertNull("declined: nothing to put in the editor", FunctionCoder.parse("A function can't send email.")[1]);
        assertEquals("A function can't send email.", FunctionCoder.parse("A function can't send email.")[0]);
        assertEquals("The code was changed.", FunctionCoder.parse("```\nreturn 1\n```")[0]);
    }

    @Test
    public void thePageContextIsOneLine() {
        assertEquals("", Assistant.where(" "));
        assertEquals("[open: a  b c]\n", Assistant.where("open: a[]b\nc"));
        assertEquals(303, Assistant.where("x".repeat(900)).length());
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
