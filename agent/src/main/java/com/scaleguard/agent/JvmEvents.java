package com.scaleguard.agent;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;

import java.time.Duration;

/** What Java Flight Recorder tells about the JVM, summed up about once a second. */
final class JvmEvents {

    static volatile double memory = -1, gcPause, lockWait;

    // only used on the stream's own thread
    private static long paused, waited, since = System.nanoTime();

    private JvmEvents() { }

    static void start() {
        RecordingStream events = new RecordingStream();
        events.enable("jdk.GCPhasePause");
        events.enable("jdk.GCHeapSummary");
        events.enable("jdk.JavaMonitorEnter").withThreshold(Duration.ofMillis(10)).withoutStackTrace();
        events.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ofMillis(10)).withoutStackTrace();   // Java 21 or newer
        events.setReuse(true);
        events.onEvent("jdk.GCPhasePause", e -> paused += e.getDuration().toNanos());
        events.onEvent("jdk.JavaMonitorEnter", e -> waited += e.getDuration().toNanos());
        events.onEvent("jdk.VirtualThreadPinned", e -> waited += e.getDuration().toNanos());
        events.onEvent("jdk.GCHeapSummary", JvmEvents::heap);
        events.onFlush(JvmEvents::sumUp);
        events.startAsync();
    }

    private static void heap(RecordedEvent e) {
        if ("After GC".equals(e.getString("when")))
            memory = Math.min(1, (double) e.getLong("heapUsed") / Runtime.getRuntime().maxMemory());
    }

    private static void sumUp() {
        long now = System.nanoTime();
        double elapsed = now - since;
        if (elapsed < 900_000_000) return;      // flushes can come in quick bursts: keep adding up
        gcPause = Math.min(1, paused / elapsed);
        lockWait = waited / elapsed;
        paused = waited = 0;
        since = now;
    }
}
