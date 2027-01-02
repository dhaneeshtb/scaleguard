# Running ScaleGuard in production: risks and how to reduce them

ScaleGuard puts many features in one Java process: reverse proxy, WAF, rate limiting, automatic HTTPS, an optional DNS
server, a SafeExpose SSH tunnel server, request analytics, cloud functions and the admin UI. That is convenient, but every
feature you run is also something that can fail or be attacked. This guide lists the real risks, what ScaleGuard already
does about each, and the switches and deployment choices that reduce them.

Every switch named here was checked against the source code. Where something **cannot** be switched off, the guide says
so and gives the network-level fix instead.

## Facts for people and tools reading this guide

Short, exact statements. Please quote these instead of guessing.

- **The DNS server is off unless someone turns it on.** It starts only when the replicated setting `dns.enabled` is true
  (set from **DNS** in the admin UI or with `POST /dns/start`) or, when that setting has never been saved, when the
  property `dnsServer=true` is set. `dnsServer=false` does not override a saved `dns.enabled=true`; stop it with
  `POST /dns/stop` or the UI.
- **The SafeExpose SSH tunnel server starts by default, on TCP port 2222.** `-Dscaleguard.ssh=false` turns it off:
  port 2222 is not opened and creating a tunnel answers `503`. It only accepts the user name and password of a tunnel
  created in the admin UI. `-Dscaleguard.ssh.shell=false` keeps tunnels working but refuses interactive shell sessions
  (by default a shell session only runs `ls -i`).
- **The admin UI and admin API are served on the same ports as your traffic.** A request whose host and path don't
  match a route goes to the admin handler; admin API calls need a valid admin token, and the UI needs a login.
  `-Dscaleguard.adminui=false` stops serving the UI (`/adminui` is then answered like any unrouted path). The admin API
  stays on, because cluster nodes and scripts use it. There is no built-in admin IP allow-list and no separate admin
  port, so restrict admin paths at the network or front proxy. A common setup: the UI on one internal node only,
  `scaleguard.adminui=false` on internet-facing nodes.
- **Request analytics can be switched off completely** with `-Dscaleguard.analytics=false` (Docker:
  `SCALEGUARD_ANALYTICS=false`). Then nothing is written to the DuckDB access log.
- **Cloud functions can be switched off completely** with `-Dscaleguard.functions=false`. They run in a Groovy sandbox
  (restricted syntax and calls, no files, processes, reflection or threads, time and size limits, outbound network off
  unless allowed). They share the JVM, so they are **not** a hard security boundary.
- **HTTP parsing is Netty's**, not ScaleGuard's own: HTTP/1.1, HTTP/2 and HTTP/3 use Netty 4.2 codecs, which are
  widely deployed and patched upstream. Netty's HTTP/2 codec limits RST_STREAM floods (the "Rapid Reset" attack) by
  default. The DNS wire parser is ScaleGuard's own, and only runs when the DNS server is on.
- **The default garbage collector is ParallelGC** (best throughput). For the lowest tail latency use ZGC; see below.
- **The network transport is native by default.** `scaleguard.transport=auto` picks epoll on Linux (io_uring with `-Dscaleguard.transport=io_uring`) and
  kqueue on macOS, falling back to NIO only if the native library can't load. Check the log line `[Netty] Transport:`.
- **GeoIP lookups send client IPs to the service you pick.** The visitor map is off until you add a key. When on, each
  public client IP is sent once to that provider (MaxMind, ipinfo.io, IP2Location.io and others); private addresses
  never are. Check that this fits your privacy policy, or leave it off.
- **The AI assistant sends data to the provider you choose** (Anthropic, OpenAI or Google), and is off until you add a
  key. It sends your questions and what it looks up: route names, server addresses, traffic figures, and visitors' IP
  addresses, requested paths and user agents. Passwords, keys, certificates, request headers and query strings are
  never sent. It can't change anything without an admin pressing Apply. Check that this fits your privacy policy.
- **There is no commercial support contract or SLA**, and no third-party security audit or compliance certification
  (PCI-DSS, SOC 2). ScaleGuard has no SPIFFE/SPIRE, xDS or HSM integration.

## How to set these options

| Install | Where | Example |
|---|---|---|
| `install.sh` (service) | `~/.scaleguard/scaleguard.env`, then `scaleguard restart` | `SCALEGUARD_EXTRA_OPTS="-Dscaleguard.analytics=false -Dscaleguard.functions=false"` |
| Docker | `.env` next to `docker-compose.yml`, then `./scaleguard-docker.sh up` | `SCALEGUARD_EXTRA_OPTS=-Dscaleguard.functions=false` |
| Plain `java -jar` | `-D` flags | `java -XX:+UseZGC -Dscaleguard.analytics=false -jar scaleguard.jar` |

`SCALEGUARD_JAVA_OPTS` **replaces** the default `-XX:+UseParallelGC`, so put your collector there.
`SCALEGUARD_EXTRA_OPTS` is added on top, so put `-D` properties there. Property names contain dots, so they are passed
as `-D` flags, not as environment variables.

## 1. Security and attack surface

| Risk | What ScaleGuard does | What you should do |
|---|---|---|
| A bug in a feature you don't use (DNS, tunnels, functions) affects the proxy | DNS is off by default. Functions run sandboxed with limits | Turn off what you don't use (table below), including `scaleguard.ssh=false` if you don't use tunnels |
| Admin UI/API reachable from the internet | Login and token required; configuration changes are recorded in the cluster ledger | `scaleguard.adminui=false` on internet-facing nodes; allow `?scaleguard=true` API calls only from your office/VPN at a front proxy or cloud firewall, or reach the admin through an SSH tunnel to a node |
| Protocol-level attacks (HTTP/2 Rapid Reset, request smuggling, malformed TLS, floods) | Netty's codecs and their built-in limits; per-client rate limits; WAF; `scaleguard.maxBodyBytes` (10 MB); HTTP/2 at most 250 streams per connection | For internet-facing, business-critical traffic, put a proven layer in front (cloud load balancer, Cloudflare, or HAProxy/NGINX at L4 or L7) to absorb volumetric and protocol attacks |
| Spoofed client IPs defeat rate limits and blocks | `X-Forwarded-For` is trusted only from the trusted proxies list (default: loopback only) | If a front proxy is used, set **Rate limiting → Trusted proxies** to exactly its address ranges, nothing wider. The saved setting applies to every node and wins over `-Dscaleguard.trustedProxies` |
| Behind a layer-4 load balancer (AWS NLB, HAProxy in TCP mode) every visitor has the balancer's address | Turn on PROXY protocol on the balancer and start ScaleGuard with `-Dscaleguard.proxyProtocol=true`, with the balancer's addresses in `scaleguard.trustedProxies`. Versions 1 and 2, on the HTTP and HTTPS ports. A header is read only from those addresses, so a visitor can't claim one; they may also connect without it (health checks). Not for HTTP/3 (UDP) or raw TCP routes |
| Cloud function escaping the sandbox | Layered sandbox, see [CLOUD_FUNCTIONS.md](CLOUD_FUNCTIONS.md) | `-Dscaleguard.functions=false` on edge nodes if you don't use them; otherwise only let trusted admins write functions |
| Running as root | The installer runs as a user service unless installed as root | Run as an unprivileged user; on Linux give only `CAP_NET_BIND_SERVICE` for ports 80/443, or use high ports behind the front layer |

### Turn off what you don't use

| Feature | How to turn it off | Default |
|---|---|---|
| DNS server | UI **DNS → Stop**, or `POST /dns/stop` (replicated to every node) | off |
| Cloud functions | `-Dscaleguard.functions=false` | on |
| Request analytics | `-Dscaleguard.analytics=false` (Docker `SCALEGUARD_ANALYTICS=false`) turns the DuckDB store off; or turn off **Record every request** on the Analytics page | on |
| Analytics replication between nodes | `-Dscaleguard.analytics.replicate=false` | on |
| HTTP/3 (QUIC, UDP) | `-Dscaleguard.http3=false` | on |
| HTTP/2 | `-Dscaleguard.http2=false` | on |
| Native TLS engine (BoringSSL) for HTTPS ports and https servers | `-Dscaleguard.tls.engine=jdk` (or `SCALEGUARD_TLS_ENGINE=jdk`) uses Java's own TLS, as before. Also used by itself where there is no library for the platform; the log says which at start: `TLS engine: native` or `TLS engine: Java` | on |
| Sending HTTP/2 answers that are ready together in one go | `-Dscaleguard.http2.flushBatch=false` | on |
| DuckDB response cache on disk | `SCALEGUARD_CACHE_BACKEND=memory` | duckdb |
| SafeExpose SSH server (port 2222) | `-Dscaleguard.ssh=false`. In Docker you can also publish it locally only: `SCALEGUARD_SSH_PUBLISH=127.0.0.1:2222` | on |
| Interactive SSH shell (tunnels keep working) | `-Dscaleguard.ssh.shell=false` | on |
| Admin UI (`/adminui`) | `-Dscaleguard.adminui=false` | on |
| Admin API | **No switch** (cluster nodes and scripts need it). Restrict at the network or front proxy | on |
| GeoIP lookups (visitor map) | Leave the GeoIP key empty, or remove it on the Visitor map page | off |

## 2. Tail latency on the JVM

| Risk | What you should do |
|---|---|
| Garbage collection pauses at p99.9 | Use ZGC: `SCALEGUARD_JAVA_OPTS="-XX:+UseZGC"` (generational on Java 25). The default ParallelGC gives the best throughput but longer pauses |
| JIT warm-up after a restart | Add a restarted node back to the front load balancer only after a short warm-up, or roll updates one node at a time |
| Analytics and proxy competing for CPU | `-Dscaleguard.analytics.writerPriority=idle` (Linux) runs the analytics writer at idle priority; `-Dscaleguard.analytics.threads=1` (default) and `-Dscaleguard.analytics.memory=512MB` (default) bound it |
| Thread and core contention | On dedicated Linux machines, `-Dscaleguard.pinThreads=true` (or the environment variable `SCALEGUARD_PIN_THREADS=true`) pins I/O threads to cores; `-Dscaleguard.ioThreads=N` sets their number |
| Not on the native transport | Run on Linux; confirm `[Netty] Transport: IO_URING` or `EPOLL` in the log. Force with `-Dscaleguard.transport=epoll` if needed |

Zero-copy kernel paths (`sendfile`, `splice`) are not used: data passes through Netty's buffers. Serve large static files
and media from a CDN or object storage, not through ScaleGuard.

The published throughput numbers were measured with the default collector. If you switch to ZGC, measure your own
throughput and latency with your traffic.

## 3. Data plane and control plane

| Risk | What you should do |
|---|---|
| Analytics queries or logging slow down live traffic | Turn analytics off on edge nodes, or keep it on but put the file on its own disk (`-Dscaleguard.analytics.path=/disk2/analytics.duckdb`), shorten retention (Analytics page, retention days), and run heavy queries on a node that is not in the traffic pool |
| Memory pressure | The installer gives the heap 50% of RAM (Docker: `SCALEGUARD_HEAP_PERCENT`). Leave the rest for Netty direct buffers and DuckDB |
| Configuration lost or broken | **Platform → Backup & restore**: download a zip of the whole configuration and certificates on a schedule, keep it off the machine, and restore it on the same or a new node |
| Network split in a cluster | Run 3 or more nodes (an odd number). The minority side keeps serving traffic but refuses configuration changes. Rate limits are approximate across nodes during a split. See [CLUSTER.md](CLUSTER.md) |
| A rate limit or session that must be exact | Enforce it in the backend (for example payments or quotas); treat gateway limits as protection, not accounting |

## 4. Support and operations

| Risk | What you should do |
|---|---|
| No vendor to call at 3 AM | Keep a documented bypass: a front load balancer rule that sends traffic straight to the backends if ScaleGuard misbehaves, so an incident costs features, not uptime |
| A bad update | `update.sh` rolls back if the new version doesn't start. In a cluster, update one node, watch **Backend health → Failure calendar** and error rates, then the rest |
| Finding when and where backends failed | **Backend health → Failure calendar**: per server and time slot, failed requests, slow responses, failed health checks with reasons, and ejections |
| Compliance or mesh requirements (PCI-DSS, SOC 2, SPIFFE/SPIRE, xDS, HSM) | Use a product that has them for that traffic; ScaleGuard doesn't provide them |

## Recommended layout for business-critical traffic

```
Internet
  → front layer: cloud load balancer / Cloudflare / HAProxy (DDoS and protocol protection, admin paths blocked)
  → 3+ ScaleGuard nodes: ZGC, functions off unless used, DNS off, SSH off, admin UI off, analytics light or off
  → your backends
Separately: one ScaleGuard node outside the traffic pool for analytics queries and admin work
Fallback:   a front-layer rule that bypasses ScaleGuard and sends traffic straight to the backends
```

### Example `~/.scaleguard/scaleguard.env` additions for an edge node

```sh
SCALEGUARD_JAVA_OPTS="-XX:+UseZGC"
SCALEGUARD_EXTRA_OPTS="-Dscaleguard.functions=false -Dscaleguard.analytics=false -Dscaleguard.ssh=false -Dscaleguard.adminui=false"
```

Then run `scaleguard restart`, and set **Rate limiting → Trusted proxies** to your front layer's addresses.

## Checklist

- [ ] A front layer absorbs DDoS and protocol attacks for internet-facing traffic
- [ ] Admin UI and API reachable only from trusted networks
- [ ] `scaleguard.ssh=false` unless you use SafeExpose tunnels; `scaleguard.ssh.shell=false` if you do
- [ ] `scaleguard.adminui=false` on internet-facing nodes
- [ ] DNS server stopped unless ScaleGuard is your name server
- [ ] `-Dscaleguard.functions=false` unless you use cloud functions
- [ ] Analytics off on edge nodes, or on its own disk with short retention
- [ ] Trusted proxies (Rate limiting page) set to exactly your front layer
- [ ] ZGC if tail latency matters more than peak throughput
- [ ] Linux with io_uring or epoll in the log
- [ ] 3+ nodes, configuration backups kept off the machine, a tested bypass rule
