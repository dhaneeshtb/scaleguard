package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.utils.JSON;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class InsightsTest {

    private static ObjectNode finding(String key, int severity) {
        return new InsightFinder.Finding(key, "attack", severity, InsightFinder.CLIENT + " is sending attacks", "The firewall recognised 40 of its requests.",
                "203.0.113.7", null, null, null).json();
    }

    private static List<double[]> memory(int n, double from, double perMinute, double noise) {
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new double[]{1000 + i, from + i * perMinute + (i % 2 == 0 ? noise : -noise)});
        return out;
    }

    @Test
    public void tellsWhenMemoryRunsOut() {
        assertEquals(21, InsightFinder.minutesToFull(memory(30, 0.5, 0.01, 0.005)), 1.5);
        assertEquals("too few samples", -1, InsightFinder.minutesToFull(memory(10, 0.5, 0.01, 0)), 0);
        assertEquals("steady", -1, InsightFinder.minutesToFull(memory(30, 0.8, 0, 0.01)), 0);
        assertEquals("falling", -1, InsightFinder.minutesToFull(memory(30, 0.8, -0.01, 0)), 0);
        assertEquals("up and down, as with garbage collection", -1, InsightFinder.minutesToFull(memory(30, 0.5, 0.002, 0.1)), 0);
    }

    @Test
    public void risingFailuresAndResponseTimes() {
        assertTrue(InsightFinder.failing(1000, 80, 5000, 50));
        assertFalse("always like this", InsightFinder.failing(1000, 80, 5000, 400));
        assertFalse("too few", InsightFinder.failing(100, 6, 5000, 0));
        assertTrue("no history but clearly bad", InsightFinder.failing(100, 20, 0, 0));
        double none = Double.NaN;
        assertEquals(100, InsightFinder.slower(new double[]{900, 400, 150, 110, 100, 90}), 0);
        assertEquals("one slow moment", -1, InsightFinder.slower(new double[]{900, 100, 100, 110, 100, 90}), 0);
        assertEquals("too little traffic", -1, InsightFinder.slower(new double[]{none, 400, 150, 110, 100, 90}), 0);
        assertEquals("no history", -1, InsightFinder.slower(new double[]{900, 400, 150, none, none, none}), 0);
    }

    @Test
    public void theAiNeverSeesAnAddress() {
        String q = Insights.question(JSON.array().add(finding("client:203.0.113.7", 1)));
        assertFalse(q, q.contains("203.0.113.7") || q.contains("{"));
        assertTrue(q, q.contains("Visitor A is sending attacks"));
        assertEquals("203.0.113.7 is sending attacks", finding("x", 1).path("title").asText());
    }

    @Test
    public void longListsOfNamesAreShortened() {
        assertEquals("a, b", InsightFinder.names(List.of("a", "b", "a")));
        assertEquals("a, b, c and 2 more", InsightFinder.names(List.of("a", "b", "c", "d", "e")));
    }

    @Test
    public void onlyWellFormedAnswersAreUsed() {
        assertNull(Insights.answer("Everything is fine.", 2));
        assertNull(Insights.answer("{\"summary\": \"cut off", 2));
        assertNull(Insights.answer(null, 2));
        JsonNode a = Insights.answer("```json\n{\"summary\":\"S\",\"findings\":[{\"id\":2,\"cause\":\"c\",\"advice\":\"a\"},{\"id\":2},{\"id\":9},{\"id\":0}]}\n```", 2);
        assertEquals("S", a.path("summary").asText());
        assertEquals("unknown and repeated ones are dropped", 1, a.path("findings").size());
    }

    @Test
    public void asksOnlyAboutNews() {
        JsonNode list = JSON.array().add(finding("a", 2));
        ObjectNode known = JSON.object();
        assertTrue(Insights.somethingNew(list, known));
        known.putObject("a").put("severity", 2);
        assertFalse(Insights.somethingNew(list, known));
        assertTrue("more urgent now", Insights.somethingNew(JSON.array().add(finding("a", 1)), known));
        assertFalse(Insights.somethingNew(JSON.array(), known));
    }

    @Test
    public void aProblemThatComesAndGoesIsOne() {
        ObjectNode state = JSON.object();
        assertTrue(Insights.merge(state, List.of(finding("a", 1)), 1_000_000));
        assertFalse(Insights.merge(state, List.of(), 1_060_000));
        assertEquals("still listed", 1, state.path("findings").size());
        assertFalse(Insights.merge(state, List.of(finding("a", 1)), 1_120_000));
        assertEquals(1_000_000, state.at("/findings/0/since").asLong());
        assertTrue(Insights.merge(state, List.of(), 1_120_000 + 300_000));
        assertEquals(0, state.path("findings").size());
        assertEquals(1_120_000, state.at("/ended/0/until").asLong());
    }
}
