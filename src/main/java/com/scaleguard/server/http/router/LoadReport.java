package com.scaleguard.server.http.router;

/**
 * How busy a backend says it is, from the ORCA response header that Envoy and Google Cloud also read:
 * {@code endpoint-load-metrics: TEXT cpu_utilization=0.42, mem_utilization=0.61}.
 *
 * @param load   0 (idle) to 1 (full), smoothed; what {@code LEAST_LOADED} balances on
 * @param cpu    last reported CPU, or -1
 * @param memory last reported memory, or -1
 * @param nanos  when it arrived ({@link System#nanoTime()})
 */
public record LoadReport(double load, double cpu, double memory, long nanos) {

    public static final String HEADER = "endpoint-load-metrics";
    /** After this long without a report the load is unknown: the server may have stopped reporting. */
    static final long STALE_NANOS = 10_000_000_000L;
    private static final double SMOOTHING_NANOS = 1_000_000_000d;
    /** A healthy server often sits at 80% memory, so memory only counts once it is nearly gone. */
    private static final double MEMORY_PRESSURE = 0.9;
    private static final int MAX_LENGTH = 1024;

    /** Parses a header value on top of the previous report, or returns null when it holds nothing usable. */
    static LoadReport parse(String header, LoadReport previous, long now) {
        // shortcut: only the text form; add JSON and binary when a backend that sends them needs support
        if (header == null || header.length() > MAX_LENGTH) return null;
        String text = header.strip();
        if (text.regionMatches(true, 0, "TEXT ", 0, 5)) text = text.substring(5);
        double app = -1, cpu = -1, memory = -1;
        for (String metric : text.split(",")) {
            int eq = metric.indexOf('=');
            if (eq < 0) continue;
            double value = number(metric.substring(eq + 1).strip());
            if (value < 0) continue;
            switch (metric.substring(0, eq).strip()) {
                case "application_utilization" -> app = value;
                case "cpu_utilization", "cpu" -> cpu = value;
                case "mem_utilization", "mem" -> memory = value;
                default -> { }
            }
        }
        if (app < 0 && cpu < 0 && memory < 0) return null;
        // the application's own figure wins over CPU, as in ORCA
        double load = Math.max(app >= 0 ? app : Math.max(cpu, 0), memory >= MEMORY_PRESSURE ? memory : 0);
        if (previous != null && previous.isFresh(now)) {
            // weighted by time, so a server answering thousands of requests a second isn't smoothed away or jumpy
            double keep = Math.exp(-Math.max(0, now - previous.nanos) / SMOOTHING_NANOS);
            load = previous.load * keep + load * (1 - keep);
        }
        return new LoadReport(load, cpu, memory, now);
    }

    boolean isFresh(long now) {
        return now - nanos < STALE_NANOS;
    }

    /** 0..1, or -1 for anything that isn't a sensible share. A little over 1 is allowed: ORCA reports above a CPU limit so. */
    private static double number(String s) {
        try {
            double v = Double.parseDouble(s);
            return v >= 0 && v <= 10 ? Math.min(v, 1) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
