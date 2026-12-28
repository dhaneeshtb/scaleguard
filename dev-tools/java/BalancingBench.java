import com.scaleguard.server.http.reverse.AppServer;
import com.scaleguard.server.http.router.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Compares balancing strategies through the real proxy when one of three servers is slowed down by something else on it.
 *
 * Each simulated server has 4 cores; a request needs one core for about 10 ms and waits in line when all are taken. On the
 * third server other work takes most cores after a short start. Servers report their load in endpoint-load-metrics.
 * Requests arrive at random at a fixed rate, whether or not earlier ones are done, and latency counts from the time a
 * request was due, so a slow server can't hide by slowing the test down.
 *
 *   javac -d $OUT -cp $SG_JAR java/BalancingBench.java
 *   java -Duser.home=$(mktemp -d) -Dport=8081 -Dscaleguard.rateLimit=2000000000 -cp $OUT:$SG_JAR BalancingBench [rounds] [secs] [req/s] [taken cores]
 */
public class BalancingBench {
    static final int CORES = 4;
    static final TargetSystem target = new TargetSystem();

    static class Backend {
        final ServerSocket ss = new ServerSocket(0, 1000);
        final Semaphore cores = new Semaphore(CORES, true);
        final AtomicInteger busy = new AtomicInteger();
        final LongAdder served = new LongAdder();
        volatile int taken;
        volatile double cpu;

        Backend() throws IOException {
            Thread.startVirtualThread(() -> { while (true) try { Socket s = ss.accept(); Thread.startVirtualThread(() -> serve(s)); } catch (IOException e) { return; } });
            Thread.startVirtualThread(() -> {      // CPU use as a real agent would sample it: averaged, and a little late
                double sum = 0;
                for (int i = 1; ; i++) {
                    sum += Math.min(1, (busy.get() + taken) / (double) CORES);
                    if (i % 50 == 0) { cpu = sum / 50; sum = 0; }
                    try { Thread.sleep(5); } catch (InterruptedException e) { return; }
                }
            });
        }

        void take(int n) throws InterruptedException {
            while (taken < n) { cores.acquire(); taken++; }
            while (taken > n) { cores.release(); taken--; }
        }

        void serve(Socket s) {
            try (s) {
                s.setTcpNoDelay(true);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
                OutputStream out = s.getOutputStream();
                for (String l; (l = in.readLine()) != null; ) {
                    if (!l.isEmpty()) continue;       // end of the request head; there are no bodies here
                    cores.acquire();
                    busy.incrementAndGet();
                    try { Thread.sleep(ThreadLocalRandom.current().nextInt(5, 16)); } finally { busy.decrementAndGet(); cores.release(); }
                    served.increment();
                    out.write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nendpoint-load-metrics: TEXT cpu_utilization=" + cpu + "\r\n\r\nok").getBytes());
                    out.flush();
                }
            } catch (Exception ignored) { }
        }
    }

    record Result(double p50, double p95, double p99, long errors, long[] served) { }

    static Result run(List<Backend> backends, String strategy, boolean keepAlive, int secs, int rate, int taken) throws Exception {
        target.setLbStrategy(strategy);
        backends.get(2).take(0);
        Queue<Double> ms = new ConcurrentLinkedQueue<>();
        LongAdder errors = new LongAdder();
        BlockingDeque<Socket> pool = new LinkedBlockingDeque<>();
        Random rnd = new Random(42);
        long[] before = null;
        long start = System.nanoTime(), due = start, warm = start + 3_000_000_000L, end = warm + secs * 1_000_000_000L;
        CountDownLatch open = new CountDownLatch(1);
        Phaser running = new Phaser(1);
        boolean slowed = false;
        while (due < end) {
            due += (long) (-Math.log(1 - rnd.nextDouble()) * 1e9 / rate);
            long wait = due - System.nanoTime();
            if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
            if (!slowed && due > start + 1_000_000_000L) { slowed = true; Thread.startVirtualThread(() -> { try { backends.get(2).take(taken); } catch (InterruptedException e) { } }); }
            if (before == null && due > warm) before = backends.stream().mapToLong(b -> b.served.sum()).toArray();
            final long at = due;
            running.register();
            Thread.startVirtualThread(() -> {
                Socket s = null;
                try {
                    s = keepAlive ? pool.pollFirst() : null;
                    if (s == null) { s = new Socket("localhost", 8080); s.setTcpNoDelay(true); s.setSoTimeout(20_000); s.setSoLinger(true, 0); /* no TIME_WAIT: local ports run out */ }
                    s.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost:8080\r\n\r\n".getBytes());
                    String head = "";
                    byte[] buf = new byte[4096];
                    while (!head.endsWith("\r\n\r\nok")) {
                        int n = s.getInputStream().read(buf);
                        if (n < 0) throw new IOException("closed after: " + head);
                        head += new String(buf, 0, n);
                    }
                    if (!head.startsWith("HTTP/1.1 200")) throw new IOException(head);
                    if (strategy.equals("LEAST_LOADED") == head.contains("endpoint-load-metrics")) throw new IOException("load header wrong for " + strategy);
                    if (at > warm) ms.add((System.nanoTime() - at) / 1e6);
                    if (keepAlive) { pool.addFirst(s); s = null; }
                } catch (Exception e) {
                    if (errors.sum() == 0) System.out.println("  first error: " + e);
                    errors.increment();
                } finally {
                    if (s != null) try { s.close(); } catch (IOException ignored) { }
                    running.arriveAndDeregister();
                }
            });
        }
        running.arriveAndAwaitAdvance();
        for (Socket s : pool) s.close();
        long[] served = new long[3];
        for (int i = 0; i < 3; i++) served[i] = backends.get(i).served.sum() - before[i];
        double[] v = ms.stream().mapToDouble(d -> d).sorted().toArray();
        return new Result(v[v.length / 2], v[(int) (v.length * .95)], v[(int) (v.length * .99)], errors.sum(), served);
    }

    public static void main(String[] a) throws Exception {
        int rounds = a.length > 0 ? Integer.parseInt(a[0]) : 3, secs = a.length > 1 ? Integer.parseInt(a[1]) : 5;
        int rate = a.length > 2 ? Integer.parseInt(a[2]) : 450, taken = a.length > 3 ? Integer.parseInt(a[3]) : 3;
        List<Backend> backends = List.of(new Backend(), new Backend(), new Backend());
        RouteTable.setLoader(new SystemLoader() {
            public List<HostGroup> loadHostGroups() {
                List<HostGroup> l = new ArrayList<>();
                for (Backend b : backends) {
                    HostGroup h = new HostGroup();
                    h.setId(UUID.randomUUID().toString()); h.setScheme("http"); h.setHost("127.0.0.1"); h.setPort("" + b.ss.getLocalPort());
                    h.setGroupId("h1"); h.setType("active"); h.setActive(true);
                    l.add(h);
                }
                return l;
            }
            public List<TargetSystem> loadTargets(List<HostGroup> hgs) {
                target.setId("t1"); target.setName("bench"); target.setGroupId("t1"); target.setScheme("http"); target.setBasePath("/");
                target.setHostGroupId("h1"); target.setHostGroups(new ArrayList<>(hgs));
                return List.of(target);
            }
            public List<SourceSystem> loadSources() {
                SourceSystem s = new SourceSystem();
                s.setId("s1"); s.setName("bench"); s.setScheme("http"); s.setHost("localhost"); s.setPort("8080"); s.setBasePath("/"); s.setTarget("t1");
                return new ArrayList<>(List.of(s));
            }
        });
        new AppServer().start();
        Thread.sleep(1500);
        run(backends, "ROUND_ROBIN", false, 1, 300, 0);          // warm up the JVM
        System.out.printf("%d req/s, 3 servers of %d cores, other work takes %d cores of server 3; middle of %d rounds of %d s%n", rate, CORES, taken, rounds, secs);
        System.out.printf("%-12s %-18s %8s %8s %8s %7s  %s%n", "connections", "strategy", "p50 ms", "p95 ms", "p99 ms", "errors", "share of requests per server");
        String[] names = {"ROUND_ROBIN", "LEAST_CONNECTIONS", "LEAST_LOADED"};
        Map<String, List<Result>> all = new TreeMap<>(Comparator.reverseOrder());
        for (int r = 0; r < rounds; r++) for (String n : names) for (boolean keep : new boolean[]{false, true})
            all.computeIfAbsent(String.format("%-12s %-18s", keep ? "kept open" : "new", n), k -> new ArrayList<>()).add(run(backends, n, keep, secs, rate, taken));
        all.forEach((name, l) -> {
            l.sort(Comparator.comparingDouble(Result::p95));
            Result m = l.get(l.size() / 2);
            long sum = Arrays.stream(m.served).sum();
            System.out.printf("%s %8.1f %8.1f %8.1f %7d  %s%n", name, m.p50, m.p95, m.p99, l.stream().mapToLong(Result::errors).sum(),
                    Arrays.stream(m.served).mapToObj(x -> Math.round(100d * x / sum) + "%").toList());
        });
        System.exit(0);
    }
}
