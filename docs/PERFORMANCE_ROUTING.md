# Performance-aware routing

**Status: all four phases are built**: the `LEAST_LOADED` strategy, which reads load reports; the Java agent and the proxy agent for every other
language, which send them with no code change; and pressure alerts and profiles from the console. Comments and contributors are welcome: [open an issue](https://github.com/dhaneeshtb/scaleguard/issues/new)
with "Performance routing" in the title. Each phase below is useful on its own and can be picked up separately.

## Use it now

1. In the admin console, open a target and set **Load balancing** to **Least loaded**, or send `"lbStrategy": "LEAST_LOADED"`.
2. Java servers: start them with `-javaagent:scaleguard-agent.jar`. Others: have each add this header to its responses, with its
   own numbers from 0 to 1 ([setup guide for the agent, Java, Node.js and Python](LOAD_REPORTING.md)):
   `endpoint-load-metrics: TEXT cpu_utilization=0.42, mem_utilization=0.61`
3. **Backend health** shows how busy each server says it is.

Until servers send the header, it behaves like least connections. Details: [Load reports](API.md#load-reports).

### Does it help?

Three simulated servers of 4 cores, 450 requests a second through ScaleGuard. Other work takes 3 of server 3's cores:

| Client connections | Strategy | p50 | p95 | p99 | Requests to the slowed server |
|---|---|---|---|---|---|
| New for each request | Round robin | 14.7 ms | 2393 ms | 2540 ms | 38% |
| | Least connections | 13.1 ms | 31.3 ms | 42.8 ms | 22% |
| | **Least loaded** | 12.5 ms | **18.3 ms** | 21.9 ms | under 1% |
| Kept open | Round robin | 12.7 ms | 49.6 ms | 61.7 ms | 22% |
| | Least connections | 12.7 ms | 55.0 ms | 62.6 ms | 22% |
| | **Least loaded** | 12.3 ms | **20.0 ms** | 23.5 ms | 2% |

When no server is slowed, the three are level (p95 15.8 to 17.2 ms). These are the middle of 3 short rounds on one laptop with
simulated servers, so expect the pattern, not the exact numbers. Rerun it with
[`BalancingBench`](../dev-tools/java/BalancingBench.java); the commands are at the top of the file.

## The problem

A load balancer sees requests, not machines. Round robin sends the next request to a server whose CPU is at 95% or whose
JVM is about to spend two seconds collecting garbage, because from the outside it still looks healthy. Health checks notice
only once requests fail, which is after users did.

The server knows earlier. This proposal lets it say so, and lets ScaleGuard act on it: **send work to the machine with the
most room, and ease off one that is struggling before it fails.**

## What exists elsewhere

| | What it does | What is left to you |
|---|---|---|
| HAProxy | [`agent-check`](https://git01.mediatek.com/plugins/gitiles/haproxy/+/a2b9dadedde8bffdc5744d771b765bc7647569c7) reads a weight such as `75%` or `drain` from a small server on each backend | Writing or finding the agent, and deciding what the number means |
| Envoy | [Weighted round robin](https://www.envoyproxy.io/docs/envoy/latest/api-v3/extensions/load_balancing_policies/client_side_weighted_round_robin/v3/client_side_weighted_round_robin.proto) from load that backends report in the ORCA format | Making every application send the reports |
| Google Cloud | [Custom metrics](https://docs.cloud.google.com/load-balancing/docs/https/applb-custom-metrics) in the same kind of response header | The same, and it is a cloud service |

So balancing on reported load is proven. What ScaleGuard adds:

1. **An agent that needs no code change** (Java today), so applications report without being rewritten.
2. **JVM signals from Java Flight Recorder**: garbage collection, lock contention and pinned virtual threads. CPU alone misses these.
3. **One place to see it**: routing, the reason for it, alerts and profiling in the same console.

## How it works

```mermaid
flowchart LR
    C([Client]) --> R[ScaleGuard<br/>LEAST_LOADED]
    subgraph M1 [Server A · 35% busy]
        A1[App + agent]
    end
    subgraph M2 [Server B · 90% busy]
        A2[App + agent]
    end
    R -->|most requests| A1
    R -->|a few| A2
    A1 -.->|load, on each response| R
    A2 -.->|load, on each response| R
```

### 1. Reporting load

Load travels as a response header, in the ORCA text form Envoy and Google Cloud also read:

```
endpoint-load-metrics: TEXT cpu_utilization=0.42, mem_utilization=0.61, named_metrics.gc_pause=0.03
```

- No extra port, connection or firewall rule, and any language can send it. **An application can take part without an agent.**
- ScaleGuard removes the header before the client sees it (on `LEAST_LOADED` targets; others pass it on as before). A client can't fake it: only backend responses are read.
- Published descriptions differ on key names (`cpu` or `cpu_utilization`) and spacing, so the parser accepts both.
- An idle server sends no responses and so no reports. That is fine: see "Old reports" below.

### 2. The agent

| Agent | For | How |
|---|---|---|
| **Java agent** ([`agent/`](../agent)) | Servlet applications (Tomcat, Jetty, Undertow, Spring MVC), Java 8 or newer | `java -javaagent:scaleguard-agent.jar -jar app.jar`. Reads JFR in-process with [event streaming](https://openjdk.org/jeps/349) and adds the header to responses |
| **Proxy agent** ([`agent/proxy/`](../agent/proxy)) | Node, Python, Go, PHP, anything else | A small process beside the application. ScaleGuard sends requests to it, it passes them on and adds the header, with CPU and memory from the operating system or the container's own limits |

What the Java agent watches:

| Signal | Source | Tells us |
|---|---|---|
| CPU | `OperatingSystemMXBean`, which knows container limits. `jdk.CPULoad` measures against the whole machine | How much room is left |
| Memory left after a collection | `jdk.GCHeapSummary` | Real memory pressure. Used heap alone always looks high just before a collection |
| Time spent paused | `jdk.GCPhasePause` | Whether requests are being stalled |
| Lock contention | `jdk.JavaMonitorEnter` | A server that is slow with an idle CPU |
| Pinned virtual threads | `jdk.VirtualThreadPinned` (Java 21 or newer) | The same, for virtual threads |

Before Java 14 there is no event streaming: memory and pauses come from the management beans instead, and lock figures are missing.

CPU and pauses together make the load that routing uses. Lock contention is shown but doesn't change routing yet: it is a number of
waiting threads, and nobody has measured yet what number means "full".

### 3. Choosing a server

The `LEAST_LOADED` strategy in
[`BestHostSelector`](../src/main/java/com/scaleguard/server/http/router/BestHostSelector.java):

1. Take the servers that are healthy and in use, as every strategy does.
2. Compare **two at random**. Always choosing the single best server would send every request to it at once until its next
   report.
3. The one with **fewer open connections for the room it has left** wins. Load is the reported CPU, averaged over about a
   second. Memory counts only above 90%, because a healthy server often sits at 80%.
4. A client connection that is kept open normally stays with one server. When that server is clearly busier than another one,
   some of its connections move, between two requests.

Rules that hold whatever is reported:

- **Old reports don't count.** After 10 seconds without one, a server's load is unknown. When either of the two servers
  compared is unknown, open connections decide, as in `LEAST_CONNECTIONS`. That also gives a server nobody has heard from
  a request, and with it the chance to report again.
- **Load never takes a server out.** It gets fewer requests, so a wrong report can't cause an outage. Taking servers
  out stays the job of [health checks](API.md#backend-health).
- **Nonsense is ignored:** values that are negative, not a number or absurdly large, and headers that are too long.
- **Nothing changes unless chosen.** Existing strategies don't read the reports.

### 4. Seeing it

- **Backend health** shows how busy each server is, with its CPU and memory. For servers with the Java agent also
  garbage collection pauses and threads waiting for locks.
- **[Alerts](API.md#alerts)** have "server under pressure": 90% CPU or memory for 5 minutes, or the limit you set.
- **[Profile](LOAD_REPORTING.md#record-a-profile-from-the-console)**: record up to 60 seconds of JFR on one server from the console and download it. Off by
  default, allowed per server by whoever runs that server, and logged.

## Phases

| Phase | What | Skills | Done when |
|---|---|---|---|
| **1. Header and strategy: done** | Read and strip the header, `LEAST_LOADED`, load on the Backend health page. Works with any app that sends the header | Java, a little React | With one of three servers slowed down, it gets clearly less traffic and p95 latency beats `ROUND_ROBIN` and `LEAST_CONNECTIONS` in a benchmark anyone can rerun |
| **2. Java agent: done** for servlet applications | A separate small jar with no dependencies the application could clash with. Next: WebFlux and plain Netty | Java, JFR, bytecode | A Spring Boot app and a plain servlet app report with no code change, and [its cost is measured](LOAD_REPORTING.md#2-report-the-load-from-the-application) |
| **3. Proxy agent: done** | One small binary for every other language, in Go | Go | An app in any language reports from inside a container with a CPU limit |
| **4. Profiling and alerts: done** | Pressure alerts, profiles from the console | Java, security, React | The permission, logging and size limits above are tested |

Phase 1 came first to find out whether routing on load beats `LEAST_CONNECTIONS` at all. It does.

## Not part of this

- **Starting and stopping servers.** The load figures would be a good input for that later.
- **Replacing an APM tool.** No code-level tracing, no long-term storage of JVM metrics.

## Open questions

1. Which framework should the Java agent support next? It covers servlet applications; WebFlux, Vert.x and Micronaut run on Netty.
2. Should a server be able to ask for a complete stop (`drain`) while it shuts down, as in HAProxy?
3. Is JFR's cost acceptable at your traffic? [Red Hat](https://docs.redhat.com/en/documentation/red_hat_build_of_openjdk/17/html/using_jdk_flight_recorder_with_red_hat_build_of_openjdk/openjdk-flight-recorded-overview)
   gives typically under 1% for its default profile. The agent records only four kinds of event; numbers from real traffic are welcome.
4. gRPC libraries report load in binary trailers (`endpoint-load-metrics-bin`). Only the text form is read today, also for gRPC.

## Where to start in the code

| Part | File |
|---|---|
| Choosing a server | [`http/router/BestHostSelector.java`](../src/main/java/com/scaleguard/server/http/router/BestHostSelector.java) |
| What is known about a server | [`http/router/HostGroup.java`](../src/main/java/com/scaleguard/server/http/router/HostGroup.java) |
| Where a backend's response headers arrive | `onHead` in [`http/reverse/ScaleGuardBackendHandler.java`](../src/main/java/com/scaleguard/server/http/reverse/ScaleGuardBackendHandler.java), and [`http/h2/GrpcProxyHandler.java`](../src/main/java/com/scaleguard/server/http/h2/GrpcProxyHandler.java) for gRPC |
| The Java agent | [`agent/`](../agent), with its own build: `mvn -f agent/pom.xml package` |
| The proxy agent | [`agent/proxy/`](../agent/proxy), with its own tests: `cd agent/proxy && go test ./...` |
| Backend health API and page | [`http/router/BackendHealthRoute.java`](../src/main/java/com/scaleguard/server/http/router/BackendHealthRoute.java), [`admin-ui/src/pages/traffic/BackendHealth.tsx`](../admin-ui/src/pages/traffic/BackendHealth.tsx) |

Set up with `./dev.sh`; see [CONTRIBUTING](../CONTRIBUTING.md).
