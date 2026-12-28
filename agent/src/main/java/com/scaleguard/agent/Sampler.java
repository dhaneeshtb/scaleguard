package com.scaleguard.agent;

import com.sun.management.GcInfo;

import java.lang.instrument.Instrumentation;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;

/** Measures twice a second on a thread of its own. */
public final class Sampler {

    /** Set by {@link JvmEvents} once Flight Recorder runs; until then, and without it, the management beans answer. */
    static volatile boolean events;
    static volatile double memory = -1, gcPause, lockWait;

    private Sampler() { }

    public static void start(Instrumentation inst) {
        inst.addTransformer(new ServletHeader());
        background(Sampler::measure);
        // By name, as this class is for Java 14 or newer and must not be touched before. On a thread of its own, as
        // starting Flight Recorder can take seconds.
        background(() -> {
            try {
                ((Runnable) Class.forName("com.scaleguard.agent.JvmEvents").getDeclaredConstructor().newInstance()).run();
            } catch (UnsupportedClassVersionError e) {  // before Java 14
            } catch (Throwable t) { // no Flight Recorder in this Java, or no place for its files
                System.err.println("ScaleGuard agent: no lock figures, Flight Recorder isn't available: " + t);
            }
        });
    }

    /** {@code profile=PORT} lets ScaleGuard record profiles; without it no port is opened. */
    public static void allowProfiles(String args) {
        if (args == null || args.isEmpty()) return;
        background(() -> {
            try {
                if (!args.matches("profile=\\d{1,5}")) throw new IllegalArgumentException("unknown option " + args);
                // by name, as this class is for Java 11 or newer
                Class.forName("com.scaleguard.agent.Profiler").getMethod("start", int.class).invoke(null, Integer.parseInt(args.substring(8)));
            } catch (Throwable t) {
                Throwable why = t instanceof java.lang.reflect.InvocationTargetException ? t.getCause() : t;
                System.err.println("ScaleGuard agent: profiles can't be recorded: "
                        + (why instanceof UnsupportedClassVersionError ? "that needs Java 11 or newer" : why));
            }
        });
    }

    private static void background(Runnable work) {
        Thread t = new Thread(work, "scaleguard-agent");
        t.setDaemon(true);
        t.start();
    }

    @SuppressWarnings("deprecation")    // getSystemCpuLoad: its new name, getCpuLoad, needs Java 14
    private static void measure() {
        try {
            // not Flight Recorder's CPU event: in a container that one measures against the whole machine
            com.sun.management.OperatingSystemMXBean os = (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            os.getSystemCpuLoad();      // each call covers the time since the one before, so the first says nothing
            long at = System.nanoTime(), paused = pausedMillis();
            while (true) {
                Thread.sleep(500);
                if (!events) {
                    long now = System.nanoTime(), total = pausedMillis();
                    gcPause = Math.min(1, (total - paused) * 1e6 / (now - at));
                    at = now;
                    paused = total;
                    memory = heapAfterGc();
                }
                Load.set(os.getSystemCpuLoad(), memory, gcPause, lockWait);
            }
        } catch (Throwable t) {
            Load.set(-1, -1, 0, 0);
            System.err.println("ScaleGuard agent: stopped reporting: " + t);
        }
    }

    private static long pausedMillis() {
        long millis = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans())
            if (pauses(gc.getName())) millis += Math.max(0, gc.getCollectionTime());
        return millis;
    }

    /** Collectors that work beside the application count that time too, under names like these: it isn't a pause. */
    static boolean pauses(String collector) {
        return !collector.contains("Concurrent") && !collector.contains("Cycles") && !collector.equals("ZGC");
    }

    private static double heapAfterGc() {
        GcInfo last = null;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            GcInfo info = ((com.sun.management.GarbageCollectorMXBean) gc).getLastGcInfo();
            if (info != null && (last == null || info.getEndTime() > last.getEndTime())) last = info;
        }
        if (last == null) return -1;
        long used = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            MemoryUsage after = pool.getType() == MemoryType.HEAP ? last.getMemoryUsageAfterGc().get(pool.getName()) : null;
            if (after != null) used += after.getUsed();
        }
        return Math.min(1, (double) used / Runtime.getRuntime().maxMemory());
    }
}
