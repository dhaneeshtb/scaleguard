package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.assistant.SystemCheck.Hour;
import com.scaleguard.utils.JSON;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class SystemCheckTest {

    private static ObjectNode report() {
        ObjectNode r = JSON.object().put("range", "7d").put("requests", 900);
        r.withArrayProperty("facts").addObject().put("kind", "attack").put("routeId", "id-1").put("route", "Shop").put("client", "203.0.113.9").put("alias", "Visitor 1")
                .put("text", "203.0.113.9 sent 24 requests").put("aiText", "Visitor 1 sent 24 requests").put("action", "Block for 24 hours");
        r.withArrayProperty("facts").addObject().put("kind", "access").put("text", "6 failed").put("aiText", "6 failed");
        return r;
    }

    @Test
    public void theAiGetsNoAddresses() {
        String q = SystemCheck.question(report());
        assertFalse(q, q.contains("203.0.113.9"));
        assertTrue(q, q.contains("R1 Shop") && q.contains("1. [R1, attack] Visitor 1 sent 24 requests Offered button: Block for 24 hours.") && q.contains("2. [system, access]"));
    }

    @Test
    public void onlyStatementsWithCountedFactsAreKept() {
        ObjectNode r = report();
        assertTrue(SystemCheck.explain(r, "```json\n{\"summary\": \"Visitor 1 attacks R1.\", \"items\": ["
                + "{\"route\": \"R1\", \"urgency\": 9, \"title\": \"Attack by Visitor 1\", \"what\": \"w\", \"facts\": [1, 1, 7], \"fix\": \"f\"},"
                + "{\"route\": \"R1\", \"title\": \"Invented\", \"what\": \"w\", \"facts\": [7]}, {\"title\": \"No facts\"}]}\n```"));
        assertEquals("203.0.113.9 attacks Shop.", r.path("summary").asText());
        assertEquals(1, r.path("items").size());
        assertEquals("Shop", r.at("/items/0/route").asText());
        assertEquals(3, r.at("/items/0/severity").asInt());
        assertEquals("[1]", r.at("/items/0/facts").toString());
        assertFalse(SystemCheck.explain(report(), "Sorry, no."));
        assertFalse("found something but says nothing about it", SystemCheck.explain(report(), "{\"summary\": \"All fine\", \"items\": []}"));
    }

    @Test
    public void serversToAdd() {
        assertEquals("2 at 90% become 3 at 60%", 1, SystemCheck.toAdd(2, 0.9, 0.4, false));
        assertEquals("memory counts too", 2, SystemCheck.toAdd(3, 0.2, 0.95, false));
        assertEquals(0, SystemCheck.toAdd(2, 0.3, 0.5, false));
        assertEquals("slow with an idle processor: servers don't help", 0, SystemCheck.toAdd(2, 0.2, 0.5, true));
        assertEquals("not reported", -1, SystemCheck.toAdd(2, -1, -1, false));
        assertEquals(1, SystemCheck.toAdd(2, -1, -1, true));
    }

    @Test
    public void slowerWhenBusyAndGrowing() {
        List<Hour> h = new ArrayList<>();
        for (int i = 0; i < 24 * 8; i++) h.add(new Hour(i, i % 24 > 16 ? 600 : 100, i % 24 > 16 ? 600 : 100, 0, i % 24 > 16 ? 900 : 100));
        assertArrayEquals(new double[]{900, 100}, SystemCheck.busyAndQuiet(h), 0);
        assertArrayEquals("too few hours", new double[2], SystemCheck.busyAndQuiet(h.subList(0, 10)), 0);
        assertEquals("the same every day", 1, SystemCheck.growth(h, 0, 24 * 8), 0.05);
        List<Hour> more = h.stream().map(x -> x.hour() < 24 * 4 ? x : new Hour(x.hour(), x.n() * 2, x.served() * 2, 0, x.p95())).toList();
        assertEquals(2, SystemCheck.growth(more, 0, 24 * 8), 0.1);
        assertEquals("one day says nothing", 0, SystemCheck.growth(h.subList(0, 24), 0, 24), 0);
    }

    @Test
    public void whenItRuns() {
        long day = 86_400_000L, now = 100 * day;
        ObjectNode s = JSON.object(), last = JSON.object().put("at", now - day / 2);
        assertNull(Insights.checkDue(s, last, now));
        assertEquals("30d", Insights.checkDue(s.put("checkAt", now - 1000).put("checkRange", "30d"), last, now));
        assertNull("done", Insights.checkDue(s, last.put("at", now - 500), now));
        s.put("dailyCheck", true).put("checkAt", 0);
        assertNull(Insights.checkDue(s, last, now));
        assertEquals("7d", Insights.checkDue(s, last.put("at", now - day), now));
    }
}
