package com.scaleguard.server.agents;

import com.scaleguard.server.agents.AppGroups.Step;
import com.scaleguard.server.agents.AppGroups.View;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public class AppGroupsTest {

    /** agent, online, running; everything else as on a healthy machine that offers start and stop. */
    private static View m(String id, boolean online, boolean running) {
        return new View(id, online, running, false, true, true, false, false, false);
    }

    private static void expect(String kind, String agent, Step s) {
        assertEquals(s.why(), kind, s.kind());
        assertEquals(s.why(), agent, s.agentId());
    }

    @Test
    public void startsOneCopyAtATimeUntilTheCountIsReached() {
        expect("start", "a", AppGroups.plan(2, List.of(m("a", true, false), m("b", true, false), m("c", true, false))));
        expect("start", "b", AppGroups.plan(2, List.of(m("a", true, true), m("b", true, false), m("c", true, false))));
        expect("none", null, AppGroups.plan(2, List.of(m("a", true, true), m("b", true, true), m("c", true, false))));
    }

    @Test
    public void aCopyOnAMachineThatWentAwayIsReplacedOnAnother() {
        expect("start", "c", AppGroups.plan(2, List.of(m("a", true, true), m("b", false, true), m("c", true, false))));
    }

    @Test
    public void tooManyCopiesAreDrainedThenStoppedLastFirst() {
        expect("drain", "c", AppGroups.plan(1, List.of(m("a", true, true), m("b", true, false), m("c", true, true))));
        View draining = new View("c", true, true, false, true, true, true, false, false), drained = new View("c", true, true, false, true, true, true, true, false);
        expect("none", null, AppGroups.plan(1, List.of(m("a", true, true), draining)));
        expect("stop", "c", AppGroups.plan(1, List.of(m("a", true, true), drained)));
        expect("drain", "a", AppGroups.plan(0, List.of(m("a", true, true))));
    }

    @Test
    public void nothingChangesWhileSomethingRunsOrMostMachinesAreSilent() {
        View busy = new View("a", true, false, true, true, true, false, false, false);
        expect("none", null, AppGroups.plan(2, List.of(busy, m("b", true, false))));
        // two of three silent: far more likely this server's network than two machines failing together
        expect("brake", null, AppGroups.plan(3, List.of(m("a", true, true), m("b", false, false), m("c", false, false))));
        // one machine alone has no majority to lose
        expect("start", "a", AppGroups.plan(1, List.of(m("a", true, false))));
        expect("none", null, AppGroups.plan(1, List.of(m("a", false, false))));
    }

    @Test
    public void aMachineWhereStartingJustFailedOrThatCannotStartIsSkipped() {
        View cooling = new View("a", true, false, false, true, true, false, false, true), noStart = new View("b", true, false, false, false, true, false, false, false);
        expect("start", "c", AppGroups.plan(1, List.of(cooling, noStart, m("c", true, false))));
        expect("none", null, AppGroups.plan(1, List.of(cooling, noStart)));
        // a copy whose stop just failed is not asked again straight away: another one goes
        View stuck = new View("b", true, true, false, true, true, false, false, true);
        expect("drain", "a", AppGroups.plan(1, List.of(m("a", true, true), stuck)));
    }

    @Test
    public void theLoadAsksForMoreAtOnceAndForFewerOnlyAfterAWhileOneAtATime() {
        // 45 in progress, 10 each: 5 copies, at once
        assertEquals(5, AppGroups.wanted(45, 10, 1, 8, 2, 0, 180_000));
        assertEquals(8, AppGroups.wanted(500, 10, 1, 8, 2, 0, 180_000));       // never past the most
        assertEquals(1, AppGroups.wanted(0, 10, 1, 8, 1, 999_999, 180_000));    // never under the fewest
        // quiet again: nothing for three minutes, then one copy fewer
        assertEquals(5, AppGroups.wanted(3, 10, 1, 8, 5, 60_000, 180_000));
        assertEquals(4, AppGroups.wanted(3, 10, 1, 8, 5, 180_000, 180_000));
        assertEquals(2, AppGroups.wanted(20, 10, 1, 8, 2, 999_999, 180_000));   // exactly at the target: as it is
        assertEquals(3, AppGroups.wanted(0, 10, 3, 8, 1, 0, 180_000));          // under the fewest: brought up
    }
}
