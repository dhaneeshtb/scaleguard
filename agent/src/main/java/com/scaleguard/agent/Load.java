package com.scaleguard.agent;

/** The current load report. The rewritten servlet API calls {@link #header()} on every request, so it only reads a field. */
public final class Load {

    public static final String NAME = "endpoint-load-metrics";

    /** Until the first measurement: a report without values, which ScaleGuard ignores. */
    private static volatile String header = "TEXT";

    private Load() { }

    public static String header() {
        return header;
    }

    /**
     * @param cpu      share of the machine's (or container's) CPU in use, below 0 when unknown
     * @param memory   share of the heap still in use after the last garbage collection, below 0 when unknown
     * @param gcPause  share of the time the JVM stood still for garbage collection
     * @param lockWait threads waiting for a lock, on average
     */
    static void set(double cpu, double memory, double gcPause, double lockWait) {
        if (!(cpu >= 0)) {
            header = "TEXT";
            return;
        }
        // CPU is only of use while the JVM isn't standing still, so the room that's left is the product of both
        double busy = 1 - (1 - cpu) * (1 - gcPause);
        header = "TEXT application_utilization=" + round(busy) + ", cpu_utilization=" + round(cpu)
                + (memory >= 0 ? ", mem_utilization=" + round(memory) : "")
                + ", named_metrics.gc_pause=" + round(gcPause) + ", named_metrics.lock_wait=" + round(lockWait);
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000d;
    }
}
