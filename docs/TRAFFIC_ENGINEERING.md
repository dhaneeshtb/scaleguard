# Traffic engineering in ScaleGuard

What decides where a request goes and what happens when a server struggles: each mechanism by its engineering name, how it
works, and where the code is. [Built](#built) is in the current code. [Planned](#planned) is a proposal, in the order we would build it.

## Built

| Mechanism | How it works | Code |
|---|---|---|
| **Power-of-two-choices balancing on reported load** (`LEAST_LOADED`) | Compares two random servers by `(open connections + 1) / (1 − load)`. Load comes from the servers in ORCA response headers, smoothed over about 1 s and ignored after 10 s | [`BestHostSelector`](../src/main/java/com/scaleguard/server/http/router/BestHostSelector.java), [`LoadReport`](../src/main/java/com/scaleguard/server/http/router/LoadReport.java) |
| **JVM-aware load** | A Java agent reports CPU, heap after garbage collection, pause share and lock waits with no code change. Load = `1 − (1 − CPU) × (1 − pause share)` | [`agent/`](../agent), [guide](LOAD_REPORTING.md) |
| **Keep-alive rebalancing** | With `LEAST_LOADED`, an open client connection moves to a less busy server between two requests once the gap is over 20 points, with probability `gap × 0.2` so they don't all leave at once | `shouldMove` in [`BestHostSelector`](../src/main/java/com/scaleguard/server/http/router/BestHostSelector.java) |
| **Consecutive-failure outlier ejection** | 5 failures in a row take a server out for 10 s, doubling up to 300 s. After that, one failure ejects it again and one success clears it | [`PassiveHealthManager`](../src/main/java/com/scaleguard/server/http/router/PassiveHealthManager.java) |
| **Panic routing** | When passive ejection has removed every server, those that still pass their health check are used anyway | [`BestHostSelector`](../src/main/java/com/scaleguard/server/http/router/BestHostSelector.java) |
| **Three-state circuit breaker** | Closed, open, half-open, per target. Opens at 50% failures of at least 20 requests in a rolling 10 s window of one-second buckets; one trial request closes it | [`CircuitBreaker`](../src/main/java/com/scaleguard/server/http/router/CircuitBreaker.java) |
| **Stale-on-error fallback** (`serveLastGood`) | While the circuit is open or the upstream fails, answers with the last good `2xx` for the same request, marked with its age | [API](API.md#target-system) |
| **Connection-level bulkhead** (`maxConns`) | A server at its limit is skipped; when all are full the client gets `503` instead of waiting | [`HostGroup`](../src/main/java/com/scaleguard/server/http/router/HostGroup.java) |
| **Traffic shadowing** (mirroring) | Sends a share of live requests to a second system, fire-and-forget or through a durable, ordered queue. Clients only see the primary | [`TrafficMirror`](../src/main/java/com/scaleguard/server/analytics/TrafficMirror.java) |
| **Demand-weighted distributed rate limiting** | Token buckets whose budget is split between the nodes of a cluster by an EWMA of each node's demand (`strict` mode) | [`RateLimitManager`](../src/main/java/com/scaleguard/server/http/router/RateLimitManager.java) |

Weighted, least-connections, round-robin and active/standby balancing, and routing by host, path, header and JWT claim, are in the
[API reference](API.md#source-system-route).

## Planned

None of this is built yet. Defaults are starting points taken from the linked projects, to be tested here. Everything would be off
until chosen, and nothing would add a blocking call to the request path.

### 1. Session affinity by rendezvous hashing

- **Gap:** no strategy keeps a user on one server, so applications that hold sessions in memory can't be balanced safely.
- **How:** score every server with a hash of (key, server) and take the highest. Removing a server only moves that server's users.
  The key is a signed cookie, a header, a JWT claim (tenant) or the client IP.
- **Guard:** *bounded load*. A server above 1.25 × the average connections is passed over, so one large tenant can't sink it.
- **Why not Maglev:** its lookup table pays off with very many servers. Rendezvous hashing is a few lines and exact for up to about a hundred.
- **Size:** small. **Code:** a sixth strategy in `BestHostSelector`, with the key passed in from the request.

### 2. Progressive delivery: sticky canary with automatic rollback

- **Gap:** shadowing tests a new version without users; there is no way to give it 1% of them.
- **How:** a target gets a second version and a percentage. `hash(client) mod 10000` decides, so a client stays on its version while the
  share grows: 1 → 5 → 20 → 50 → 100%.
- **Rollback:** each step compares the canary's 5xx rate and p95 with the stable version over the same minutes. Clearly worse, with
  enough requests to tell, sends everyone back and raises an alert.
- **Blue-green** is the same feature with one step, 0 → 100%.
- **Others** need a second tool for the analysis, such as [Argo Rollouts](https://docs.api7.ai/ingress-controller/canary-releases/argo-rollouts)
  or [Flagger](https://docs.flagger.app/tutorials/gatewayapi-progressive-delivery). ScaleGuard already records every request.
- **Size:** medium.

### 3. Slow-start ramp

- **Gap:** a server that returns gets its full share at once, with cold caches and, on the JVM, uncompiled code.
- **How:** its weight grows as `max(10%, elapsed / window)`, 30 s by default, as in
  [Envoy](https://www.envoyproxy.io/docs/envoy/latest/intro/arch_overview/upstream/load_balancing/slow_start) and
  [Contour](https://projectcontour.io/docs/1.28/config/slow-start/). In nginx it is part of the
  [commercial subscription](https://nginx.org/en/docs/http/ngx_http_upstream_module.html).
- **Size:** small. **Code:** the time a server came back is kept in `HostGroup`; the strategies scale by it.

### 4. Statistical outlier ejection

- **Gap:** ejection needs failures *in a row*. A server failing 15% of requests, or answering in 900 ms while the others take 35 ms, stays in.
- **How:** every 10 s compare each server with its peers. **Success rate:** eject below `mean − 1.9 × standard deviation`, with at
  least 5 servers and 100 requests each, [as Envoy does](https://www.envoyproxy.io/docs/envoy/latest/api-v3/config/cluster/v3/outlier_detection.proto).
  **Latency:** eject when its p95 is over 3 × the median of the others for three checks running. This also works with 3 servers.
- **Guard:** *maximum ejection percent*, so a slow database that hurts every server doesn't empty the pool.
- **Size:** medium. **Code:** a periodic task beside `PassiveHealthManager`, never in the request path.

### 5. Peak-EWMA latency balancing

- **Gap:** `LEAST_LOADED` needs servers that report. This finds the fast ones by watching.
- **How:** two random servers, lowest `peak EWMA latency × (active requests + 1)` wins. The average jumps up at once on a slow answer
  and decays slowly, so a stall is noticed immediately.
- **Evidence:** in [Linkerd's 2016 experiment](https://linkerd.io/2016/03/16/beyond-round-robin-load-balancing-for-latency/), with a 1 s
  timeout, about 95% of requests succeeded with round robin, 99% with least loaded and 99.9% with peak EWMA. One controlled test, so we would repeat it with [`BalancingBench`](../dev-tools/java/BalancingBench.java).
- **Guard:** a server that fails fast looks fast ([Envoy warns of this](https://www.envoyproxy.io/docs/envoy/latest/api-v3/config/contrib/load_balancing_policies/peak_ewma/peak_ewma)), so failures count as slow answers.
- **Size:** small to medium.

### 6. Adaptive concurrency limits with priority load shedding

- **Gap:** `maxConns` is a number someone has to guess, and it is wrong again after the next release.
- **How:** a gradient controller, [as in Envoy](https://www.envoyproxy.io/docs/envoy/latest/configuration/http/http_filters/adaptive_concurrency_filter):
  `gradient = (lowest latency + buffer) / current latency`, `limit = gradient × limit + √limit`. Rising latency lowers the limit
  before errors start.
- **Shedding:** above the limit, low-priority routes get `503` with `Retry-After` first; checkout and sign-in go last.
- **This is the honest form of "predictive" balancing:** it reacts to the earliest sign of saturation, and can be explained and tested.
- **Size:** large.

### 7. Idempotent retries under a retry budget

- **Today:** only a refused connection is retried, when nothing has been sent yet. That can't repeat an order.
- **How:** also retry `502`, `503` and `504` for GET and HEAD, on another server, with jitter.
- **Guard:** the two belong together. Retries stay under 20% of active requests with a floor of 3, the
  [defaults in Envoy](https://www.envoyproxy.io/docs/envoy/latest/api-v3/config/cluster/v3/circuit_breaker.proto), so they can't multiply an outage.
- **Size:** medium.

### Not planned

| Idea | Why not now |
|---|---|
| Machine-learned traffic prediction | Hard to explain when it is wrong at 3 a.m. Adaptive concurrency gives most of the benefit |
| Routing on the request body | The whole body has to be held and parsed before the first byte goes on, which costs memory and latency on every request |
| Choosing a server by the client's country | Helps only with servers in several regions, where DNS should already send clients to the nearest gateway |
| Separate thread pools per tenant | The proxy never blocks a thread, so limits on connections and rate do this job |

## Take part

Items 1, 3 and 5 are self-contained and mostly touch `BestHostSelector`, which has unit tests to copy from.
Say which one you'd like in [Discussions](https://github.com/dhaneeshtb/scaleguard/discussions/categories/ideas), and see [CONTRIBUTING](../CONTRIBUTING.md).
