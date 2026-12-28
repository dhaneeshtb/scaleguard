package com.scaleguard.server.alerts;

import com.scaleguard.server.alerts.AlertTracker.Event;
import com.scaleguard.server.alerts.AlertTracker.Problem;
import com.scaleguard.utils.JSON;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class AlertTrackerTest {

    private static final Problem DOWN = new Problem("server:1", "Server a:80 is down", "why", 60_000);

    private static List<String> kinds(List<Event> e) {
        return e.stream().map(Event::kind).toList();
    }

    private static List<String> step(AlertTracker t, long at, Problem... p) {
        return kinds(t.step(List.of(p), Set.of(), Set.of(), at));
    }

    @Test
    public void oneMessageWhenItStartsAndOneWhenItEnds() {
        AlertTracker t = new AlertTracker();
        assertEquals(List.of(), step(t, 0, DOWN));                    // may be a restart: wait a minute
        assertEquals(List.of("started"), step(t, 60_000, DOWN));
        assertEquals(List.of(), step(t, 90_000, DOWN));
        assertEquals(List.of(), step(t, 120_000));                    // back for a moment…
        assertEquals(List.of(), step(t, 150_000, DOWN));              // …and down again: still the same problem
        assertEquals(List.of(), step(t, 240_000));
        List<Event> end = t.step(List.of(), Set.of(), Set.of(), 270_000);
        assertEquals(List.of("ended"), kinds(end));
        assertEquals("Resolved after 5 min: Server a:80 is down", end.get(0).headline());
        assertEquals(List.of(), step(t, 600_000));
    }

    @Test
    public void shortBlipIsNotReported() {
        AlertTracker t = new AlertTracker();
        step(t, 0, DOWN);
        assertEquals(List.of(), step(t, 30_000));
        assertEquals(List.of(), step(t, 300_000));
        assertEquals(List.of(), step(t, 330_000, DOWN));              // counted from here again
    }

    @Test
    public void saysSoWhenAProblemGetsWorse() {
        AlertTracker t = new AlertTracker();
        assertEquals(List.of("started"), step(t, 0, new Problem("certificate:a", "expires soon", "", 0)));
        assertEquals(List.of("started"), step(t, 30_000, new Problem("certificate:a", "has expired", "", 0)));
        assertEquals(List.of(), step(t, 60_000, new Problem("certificate:a", "has expired", "", 0)));
    }

    @Test
    public void remindsOnceADay() {
        AlertTracker t = new AlertTracker();
        step(t, 0, DOWN);
        step(t, 60_000, DOWN);
        assertEquals(List.of("ongoing"), step(t, 60_000 + AlertTracker.REMIND_MS, DOWN));
        assertEquals(List.of(), step(t, 90_000 + AlertTracker.REMIND_MS, DOWN));
    }

    @Test
    public void aFailedCheckResolvesNothingAndASwitchedOffRuleIsSilent() {
        AlertTracker t = new AlertTracker();
        step(t, 0, DOWN);
        step(t, 60_000, DOWN);
        assertEquals(List.of(), kinds(t.step(List.of(), Set.of("server"), Set.of(), 900_000)));
        assertEquals(1, t.save().size());
        assertEquals(List.of(), kinds(t.step(List.of(), Set.of(), Set.of("server"), 930_000)));
        assertEquals(0, t.save().size());
    }

    @Test
    public void aRestartAnnouncesNothingTwice() {
        AlertTracker t = new AlertTracker();
        step(t, 0, DOWN);
        step(t, 60_000, DOWN);
        AlertTracker after = AlertTracker.restore(t.save(), 500_000);
        assertEquals(List.of(), step(after, 530_000, DOWN));
        assertEquals(List.of("ended"), step(after, 660_000));
    }

    @Test
    public void manyProblemsFitOneMessage() {
        List<Event> many = new ArrayList<>();
        for (int i = 0; i < 80; i++) many.add(new Event("started", "server:" + i, "Server 10.0.0." + i + ":80 is down", "Its health check is failing.", 0, 1));
        String text = AlertSender.text(many);
        assertTrue(text.length() < 2000);
        assertTrue(text, text.contains("more. See Alerts"));
    }

    @Test
    public void refusesUnsafeOrIncompleteChannels() throws Exception {
        for (String bad : List.of(
                "{'type':'webhook','name':'x','secret':'file:///etc/passwd'}", "{'type':'webhook','name':'x'}", "{'type':'sms','name':'x'}",
                "{'type':'email','name':'x','host':'m','from':'a@b.co','to':'nobody'}",
                "{'type':'email','name':'x','host':'m','from':'a@b.co','to':'c@d.co','user':'u'}",
                "{'type':'email','name':'x','host':'m','from':'a@b.co','to':'c@d.co','user':'u','secret':'p','security':'none'}"))
            assertThrows(bad, IllegalArgumentException.class, () -> AlertSettings.check(JSON.parse(bad.replace('\'', '"')), null));
        // a saved password isn't sent to another server
        String old = "{'type':'email','host':'m','user':'u','secret':'enc'}", in = "{'type':'email','name':'x','host':'%s','from':'a@b.co','to':'c@d.co','user':'u'}";
        assertEquals("enc", AlertSettings.check(JSON.parse(in.formatted("m").replace('\'', '"')), JSON.parse(old.replace('\'', '"'))).get("secret").asText());
        assertThrows(IllegalArgumentException.class, () -> AlertSettings.check(JSON.parse(in.formatted("evil").replace('\'', '"')), JSON.parse(old.replace('\'', '"'))));
    }
}
