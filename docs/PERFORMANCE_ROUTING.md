# Proposal: performance-aware routing

**Status: proposal, not built yet.** Comments and contributors are welcome: [open an issue](https://github.com/dhaneeshtb/scaleguard/issues/new)
with "Performance routing" in the title. Each phase below is useful on its own and can be picked up separately.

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

So balancing on reported load is proven. What we would add:

1. **An agent that needs no code change**, so applications report without being rewritten.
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
endpoint-load-metrics: TEXT cpu_utilization=0.42, mem_utilization=0.61, named_metrics.gc=0.03
```

- No extra port, connection or firewall rule, and any language can send it. **An application can take part without an agent.**
- ScaleGuard removes the header before the client sees it. A client can't fake it: only backend responses are read.
- Published descriptions differ on key names (`cpu` or `cpu_utilization`) and spacing, so the parser accepts both.
- An idle server sends no responses and so no reports. That is fine: see "Old reports" below.

### 2. The agent

| Agent | For | How |
|---|---|---|
| **Java agent** | JVM applications, Java 17 or newer | `java -javaagent:scaleguard-agent.jar -jar app.jar`. Reads JFR in-process with [event streaming](https://openjdk.org/jeps/349) and adds the header to responses |
| **Proxy agent** | Node, Python, Go, PHP, anything else | A small process beside the application. ScaleGuard sends requests to it, it passes them on and adds the header, with CPU and memory from the operating system or the container's own limits |

What the Java agent would watch:

| Signal | JFR event | Tells us |
|---|---|---|
| CPU of the process and the machine | `jdk.CPULoad` | How much room is left |
| Memory left after a collection | `jdk.GCHeapSummary` | Real memory pressure. Used heap alone always looks high just before a collection |
| Time spent paused | `jdk.GCPhasePause` | Whether requests are being stalled |
| Lock contention | `jdk.JavaMonitorEnter` | A server that is slow with an idle CPU |
| Pinned virtual threads | `jdk.VirtualThreadPinned` (Java 21 or newer) | The same, for virtual threads |

### 3. Choosing a server

A new strategy, `LEAST_LOADED`, next to today's four in
[`BestHostSelector`](../src/main/java/com/scaleguard/server/http/router/BestHostSelector.java):

1. Take the servers that are healthy and in use, exactly as today.
2. Pick **two at random** and send the request to the one with the lower score. Always choosing the single best server would
   send every request to it at once until its next report. Two random choices avoid that.
3. Score = the highest of CPU, memory pressure and pause time, smoothed over a few seconds, plus a share for the requests
   already on their way to that server.

Rules that must hold whatever is reported:

- **Old reports don't count.** After 10 seconds without one, a server's load is unknown. When either of the two servers
  compared is unknown, open connections decide, as in `LEAST_CONNECTIONS`.
- **Load never takes a server out.** It gets fewer requests, never none, so a wrong report can't cause an outage. Taking servers
  out stays the job of [health checks](API.md#backend-health).
- **Nonsense is ignored:** values that are negative, not a number or absurdly large, and headers that are too long.
- **Nothing changes unless chosen.** Existing strategies don't read the reports.

### 4. Seeing it

- **Backend health** shows CPU, memory and pauses per server, and the share of traffic each one got.
- **[Alerts](API.md#alerts)** gain "server under pressure", for example 90% CPU for 5 minutes.
- **Profile now** *(phase 4)*: record 60 seconds of JFR on one server from the console and download it. A recording can contain
  class names, file paths, SQL text and command-line secrets, so it is off by default, allowed per server by whoever runs
  that server, and logged.

## Phases

| Phase | What | Skills | Done when |
|---|---|---|---|
| **1. Header and strategy** | Read and strip the header, `LEAST_LOADED`, load on the Backend health page. Works with any app that sends the header | Java, a little React | With one of three servers slowed down, it gets clearly less traffic and p95 latency beats `ROUND_ROBIN` and `LEAST_CONNECTIONS` in a benchmark anyone can rerun |
| **2. Java agent** | A separate small jar with no dependencies the application could clash with | Java, JFR, bytecode | A Spring Boot app and a plain servlet app report with no code change. Added CPU and latency are measured and published |
| **3. Proxy agent** | One small binary for every other language | Go or Rust, or Java native image | A Node and a Python app report from inside a container with a CPU limit |
| **4. Profiling and alerts** | Pressure alerts, "Profile now" | Java, security, React | The permission, logging and size limits above are tested |

Phase 1 comes first: if routing on load doesn't beat `LEAST_CONNECTIONS` in the benchmark, the agents aren't worth building.

## Not part of this

- **Starting and stopping servers.** The load figures would be a good input for that later.
- **Replacing an APM tool.** No code-level tracing, no long-term storage of JVM metrics.

## Open questions

1. Which frameworks should the Java agent support first? Servlet containers and Netty cover most of them.
2. Should a server be able to ask for a complete stop (`drain`) while it shuts down, as in HAProxy?
3. Is JFR's cost acceptable at your traffic? [Red Hat](https://docs.redhat.com/en/documentation/red_hat_build_of_openjdk/17/html/using_jdk_flight_recorder_with_red_hat_build_of_openjdk/openjdk-flight-recorded-overview)
   gives typically under 1% for its default profile. That isn't a measurement of this agent, which phase 2 must provide.
4. HTTP/2, HTTP/3 and gRPC backends: gRPC reports load in trailers, which needs its own reader.

## Where to start in the code

| Part | File |
|---|---|
| Choosing a server | [`http/router/BestHostSelector.java`](../src/main/java/com/scaleguard/server/http/router/BestHostSelector.java) |
| What is known about a server | [`http/router/HostGroup.java`](../src/main/java/com/scaleguard/server/http/router/HostGroup.java) |
| Where a backend's response headers arrive | `onHead` in [`http/reverse/ScaleGuardBackendHandler.java`](../src/main/java/com/scaleguard/server/http/reverse/ScaleGuardBackendHandler.java), and [`http/h2/GrpcProxyHandler.java`](../src/main/java/com/scaleguard/server/http/h2/GrpcProxyHandler.java) for gRPC |
| Backend health API and page | [`http/router/BackendHealthRoute.java`](../src/main/java/com/scaleguard/server/http/router/BackendHealthRoute.java), [`admin-ui/src/pages/traffic/BackendHealth.tsx`](../admin-ui/src/pages/traffic/BackendHealth.tsx) |

Set up with `./dev.sh`; see [CONTRIBUTING](../CONTRIBUTING.md).
