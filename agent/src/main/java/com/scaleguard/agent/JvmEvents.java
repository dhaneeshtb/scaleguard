package com.scaleguard.agent;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingStream;

import java.time.Duration;

/**
 * What Java Flight Recorder tells about the JVM, summed up about once a second. Compiled for Java 14, which brought the
 * streaming of events; the rest of the agent is for Java 8. So nothing but the name of this class may be used there.
 */
public final class JvmEvents implements Runnable {

    // only used on the stream's own thread
    private static long paused, waited, since = System.nanoTime();

    @Override
    public void run() {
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
        events.start();     // on this daemon thread: the one startAsync makes would keep a finished application running
    }

    private static void heap(RecordedEvent e) {
        if ("After GC".equals(e.getString("when")))
            Sampler.memory = Math.min(1, (double) e.getLong("heapUsed") / Runtime.getRuntime().maxMemory());
    }

    private static void sumUp() {
        Sampler.events = true;
        long now = System.nanoTime();
        double elapsed = now - since;
        if (elapsed < 900_000_000) return;      // flushes can come in quick bursts: keep adding up
        Sampler.gcPause = Math.min(1, paused / elapsed);
        Sampler.lockWait = waited / elapsed;
        paused = waited = 0;
        since = now;
    }
}
