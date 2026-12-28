package com.scaleguard.server.http.utils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Opt-in CPU pinning for the I/O event loops (nginx {@code worker_cpu_affinity auto}): loop N stays on core N, so the
 * scheduler never moves a busy loop and its warm caches to another core. {@code -Dscaleguard.pinThreads=true} or
 * {@code SCALEGUARD_PIN_THREADS=true}; Linux only (elsewhere it logs once and does nothing).
 *
 * <p>Cores are taken from the ones this process may run on ({@code Cpus_allowed_list}), so it composes with
 * {@code taskset} and Docker's {@code --cpuset-cpus}; {@code -Dscaleguard.pinCpus=2-5} (or {@code SCALEGUARD_PIN_CPUS=2-5}) picks them explicitly. With more
 * loops than cores, loops wrap around. Leave a core outside the set for GC and background threads.
 *
 * <p>Pinning calls {@code sched_setaffinity} through the FFM API; the jar's manifest has
 * {@code Enable-Native-Access: ALL-UNNAMED}, so add {@code --enable-native-access=ALL-UNNAMED} only when running
 * from a classpath instead of {@code java -jar}.
 */
public final class ThreadPinning {

    private static final Logger LOG = LoggerFactory.getLogger(ThreadPinning.class);

    public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("scaleguard.pinThreads",
            System.getenv().getOrDefault("SCALEGUARD_PIN_THREADS", "false")));

    private static volatile boolean warned;

    private ThreadPinning() {}

    /** Parses a Linux CPU list ("0-3,6,8-9") into core numbers, in order. */
    static List<Integer> parseCpuList(String s) {
        List<Integer> out = new ArrayList<>();
        if (s == null) return out;
        for (String part : s.trim().split(",")) {
            part = part.trim();
            if (part.isEmpty()) continue;
            int dash = part.indexOf('-');
            int a = Integer.parseInt(dash < 0 ? part : part.substring(0, dash).trim());
            int b = dash < 0 ? a : Integer.parseInt(part.substring(dash + 1).trim());
            for (int c = a; c <= b; c++) out.add(c);
        }
        return out;
    }

    /** The cores to pin to: -Dscaleguard.pinCpus / SCALEGUARD_PIN_CPUS, else those this process is allowed to use (empty if unknown). */
    static List<Integer> cores() {
        String explicit = System.getProperty("scaleguard.pinCpus", System.getenv("SCALEGUARD_PIN_CPUS"));
        if (explicit != null && !explicit.isBlank()) return parseCpuList(explicit);
        try {
            for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (line.startsWith("Cpus_allowed_list:")) return parseCpuList(line.substring(line.indexOf(':') + 1));
            }
        } catch (Exception ignored) {
            // not Linux
        }
        return List.of();
    }

    /** Wraps a thread factory so the n-th thread it makes pins itself to the n-th core before running (no-op unless ENABLED). */
    public static ThreadFactory pinning(ThreadFactory tf) {
        if (!ENABLED) return tf;
        List<Integer> cores = cores();
        if (cores.isEmpty()) {
            warnOnce("Thread pinning is on but has no effect here: it needs Linux");
            return tf;
        }
        AtomicInteger next = new AtomicInteger();
        return r -> {
            int core = cores.get(next.getAndIncrement() % cores.size());
            return tf.newThread(() -> {
                pinCurrentThread(core);
                r.run();
            });
        };
    }

    /** Pins the calling thread to one core with sched_setaffinity(2), called through FFM. Returns whether it worked. */
    static boolean pinCurrentThread(int core) {
        try (Arena arena = Arena.ofConfined()) {
            MethodHandle setAffinity = Affinity.SET;
            if (setAffinity == null) {
                warnOnce("Thread pinning is on but has no effect here: sched_setaffinity needs Linux");
                return false;
            }
            MemorySegment state = arena.allocate(Affinity.STATE);
            MemorySegment mask = arena.allocate(Affinity.MASK_BYTES);           // cpu_set_t, zeroed: 1024 cores
            mask.set(ValueLayout.JAVA_BYTE, core / 8, (byte) (1 << (core % 8)));
            int rc = (int) setAffinity.invokeExact(state, 0, (long) Affinity.MASK_BYTES, mask);   // pid 0 = this thread
            if (rc == 0) {
                LOG.info("{} pinned to CPU {}", Thread.currentThread().getName(), core);
                return true;
            }
            warnOnce("Couldn't pin " + Thread.currentThread().getName() + " to CPU " + core
                    + " (sched_setaffinity errno " + (int) Affinity.ERRNO.get(state, 0L) + ")");
        } catch (Throwable e) {
            warnOnce("Couldn't pin I/O threads to CPUs: " + e);
        }
        return false;
    }

    /** Looked up on first use, so the restricted FFM call (and its native-access warning) only happens with pinning on. */
    private static final class Affinity {
        static final int MASK_BYTES = 128;
        static final StructLayout STATE = Linker.Option.captureStateLayout();
        static final VarHandle ERRNO = STATE.varHandle(MemoryLayout.PathElement.groupElement("errno"));
        static final MethodHandle SET = lookup();

        private static MethodHandle lookup() {
            try {
                Linker linker = Linker.nativeLinker();
                // int sched_setaffinity(pid_t pid, size_t cpusetsize, const cpu_set_t *mask)
                return linker.defaultLookup().find("sched_setaffinity").map(fn -> linker.downcallHandle(fn,
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS),
                        Linker.Option.captureCallState("errno"))).orElse(null);
            } catch (Throwable e) {
                return null;   // not Linux, or native access denied
            }
        }
    }

    private static void warnOnce(String msg) {
        if (warned) return;
        warned = true;
        LOG.warn(msg);
    }
}
