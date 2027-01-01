package com.scaleguard.server.agents;

import com.scaleguard.server.agents.AppGroups.Step;
import com.scaleguard.server.agents.AppGroups.View;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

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

    @Test
    public void theBusiestMeasurementDecidesHowManyCopies() {
        assertEquals("requests alone", 3, AppGroups.need(50, 20, 2, 0, 0, 0, 0, false));
        assertEquals("2 copies at 90% CPU with 60% wanted: 3", 3, AppGroups.need(0, 0, 2, 90, 60, 0, 0, false));
        assertEquals("CPU is fine, memory is not", 4, AppGroups.need(0, 0, 3, 30, 60, 85, 70, false));
        assertEquals("nothing measured asks for nothing", 0, AppGroups.need(0, 20, 0, 0, 60, 0, 0, false));
        assertEquals("a request for a sleeping application asks for one", 1, AppGroups.need(0, 20, 0, 0, 0, 0, 0, true));
        assertEquals("up at once, within the most allowed", 4, AppGroups.next(9, 0, 4, 1, 0, 1000));
        assertEquals("down only after the wait, one at a time", 3, AppGroups.next(0, 0, 4, 3, 10, 1000));
        assertEquals(2, AppGroups.next(0, 0, 4, 3, 1000, 1000));
    }

    @Test
    public void copiesAreSpreadOverPlacesAndGoToTheLeastBusyMachine() {
        AppGroups.View up = new AppGroups.View("a", true, true, false, true, true, false, false, false);
        java.util.function.Function<String, AppGroups.View> down = id -> new AppGroups.View(id, true, false, false, true, true, false, false, false);
        List<AppGroups.View> views = List.of(up, down.apply("b"), down.apply("c"), down.apply("d"));
        // a and b are in the office, c and d in the cloud; c's machine is busy
        List<AppGroups.View> o = AppGroups.order(views, List.of("a", "b", "c", "d"), List.of("office", "office", "cloud", "cloud"), List.of(10.0, 10.0, 85.0, 15.0));
        assertEquals("the next copy goes to the place without one, on its quieter machine", "d", AppGroups.plan(2, o).agentId());
        List<AppGroups.View> plain = AppGroups.order(views, List.of("a", "b", "c", "d"), List.of("", "", "", ""), List.of(0.0, 0.0, 0.0, 0.0));
        assertEquals("with no places and nothing measured, the first machine in the list is still the one", "b", AppGroups.plan(2, plain).agentId());
        AppGroups.View up2 = new AppGroups.View("c", true, true, false, true, true, false, false, false), up3 = new AppGroups.View("b", true, true, false, true, true, false, false, false);
        List<AppGroups.View> three = AppGroups.order(List.of(up, up3, up2), List.of("a", "b", "c"), List.of("office", "office", "cloud"), List.of(0.0, 0.0, 0.0));
        assertEquals("the copy that leaves comes from the place with the most", "b", AppGroups.plan(2, three).agentId());
    }

    @Test
    public void aCopyThatStopsAnsweringIsRestartedButNeverInALoop() {
        AppGroups.View ok = new AppGroups.View("a", true, true, false, true, true, false, false, false), hung = new AppGroups.View("b", true, true, false, true, true, false, false, false);
        List<AppGroups.View> v = List.of(ok, hung);
        long never = Long.MAX_VALUE / 2;
        assertEquals("b", AppGroups.toHeal(v, List.of(0L, 31_000L), List.of(never, never), 30_000, never));
        assertNull("not long enough yet", AppGroups.toHeal(v, List.of(0L, 20_000L), List.of(never, never), 30_000, never));
        assertNull("switched off for the group", AppGroups.toHeal(v, List.of(0L, 31_000L), List.of(never, never), 0, never));
        assertNull("restarted for this two minutes ago: left alone for five", AppGroups.toHeal(v, List.of(0L, 31_000L), List.of(never, 120_000L), 30_000, never));
        assertNull("another copy of the group was restarted seconds ago", AppGroups.toHeal(v, List.of(31_000L, 31_000L), List.of(never, never), 30_000, 10_000));
        assertEquals("all failing together: still only one at a time", "a", AppGroups.toHeal(v, List.of(31_000L, 31_000L), List.of(never, never), 30_000, never));
        AppGroups.View busy = new AppGroups.View("a", true, true, true, true, true, false, false, false);
        assertNull("something else is going on", AppGroups.toHeal(List.of(busy, hung), List.of(0L, 31_000L), List.of(never, never), 30_000, never));
        AppGroups.View gone = new AppGroups.View("c", false, false, false, true, true, false, false, false);
        assertNull("most machines unreachable: nothing is touched", AppGroups.toHeal(List.of(hung, gone, gone), List.of(31_000L, 0L, 0L), List.of(never, never, never), 30_000, never));
        AppGroups.View noStop = new AppGroups.View("b", true, true, false, true, false, false, false, false);
        assertNull("a copy that can't be stopped from here can't be restarted", AppGroups.toHeal(List.of(ok, noStop), List.of(0L, 31_000L), List.of(never, never), 30_000, never));
    }
}
