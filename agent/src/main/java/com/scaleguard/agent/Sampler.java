package com.scaleguard.agent;

import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;

/** Measures twice a second on a thread of its own. */
public final class Sampler {

    private Sampler() { }

    public static void start(Instrumentation inst) {
        inst.addTransformer(new ServletHeader());
        background(Sampler::measure);
        background(() -> {          // on its own, as starting Flight Recorder can take seconds
            try {
                JvmEvents.start();
            } catch (Throwable t) { // no Flight Recorder in this Java, or no place for its files
                System.err.println("ScaleGuard agent: reporting CPU only, Flight Recorder isn't available: " + t);
            }
        });
    }

    private static void background(Runnable work) {
        Thread t = new Thread(work, "scaleguard-agent");
        t.setDaemon(true);
        t.start();
    }

    private static void measure() {
        try {
            // not Flight Recorder's CPU event: in a container that one measures against the whole machine
            var os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            os.getCpuLoad();        // each call covers the time since the one before, so the first says nothing
            while (true) {
                Thread.sleep(500);
                Load.set(os.getCpuLoad(), JvmEvents.memory, JvmEvents.gcPause, JvmEvents.lockWait);
            }
        } catch (Throwable t) {
            Load.set(-1, -1, 0, 0);
            System.err.println("ScaleGuard agent: stopped reporting: " + t);
        }
    }
}
