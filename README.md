<div align="center">

# ScaleGuard

### The open-source application gateway

**Load balancer · Reverse proxy · WAF · Rate limiting · Auto-TLS · HTTP/2, HTTP/3 & gRPC · Analytics · Clustering · DNS · Tunnels**\
One process replaces the five or six tools you put in front of your services today.

[![Build Status](https://github.com/dhaneeshtb/scaleguard/actions/workflows/ci.yml/badge.svg)](https://github.com/dhaneeshtb/scaleguard/actions)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)
[![Java 25+](https://img.shields.io/badge/Java-25%2B-blue.svg)](https://openjdk.org/)
[![Netty 4.2](https://img.shields.io/badge/Netty-4.2%20·%20io__uring-0aa.svg)](https://netty.io/)
[![OpenAPI](https://img.shields.io/badge/API-OpenAPI%203-6ba539.svg)](docs/openapi.yaml)
[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg)](http://makeapullrequest.com)
[![GitHub Stars](https://img.shields.io/github/stars/dhaneeshtb/scaleguard?style=social)](https://github.com/dhaneeshtb/scaleguard)

[**Quick start**](#-quick-start) · [**Features**](#-what-you-get) · [**Performance**](#-performance) · [**Comparison**](#-how-it-compares) · [**API docs**](docs/API.md) · [**Roadmap**](#%EF%B8%8F-roadmap)

</div>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/images/overview-light.png">
    <img src="docs/images/overview-dark.png" alt="ScaleGuard admin UI: overview with live topology, route performance and traffic insights" width="100%">
  </picture>
</p>

---

## Why an application gateway?

Putting a service on the internet usually means stitching together a load balancer, a reverse proxy, a certificate
client, a WAF, a rate limiter, a DNS provider and a dashboard, then keeping their configs in sync.

**ScaleGuard is all of that in one process**, configured live from a web UI or a REST API, with no reloads and no
config files. It runs as a single JAR on a laptop, a VM or a container.

```mermaid
flowchart LR
    C([Clients<br/>browsers · apps · gRPC]) --> T
    subgraph SG [ScaleGuard]
        direction LR
        T[TLS + ALPN · QUIC<br/>HTTP/1.1 · HTTP/2 · HTTP/3 · h2c] --> M[Router<br/>host · path · header · JWT]
        M --> R[Rate limiter<br/>per client · per route]
        R --> W[WAF<br/>per-route policy]
        W --> L[Load balancer<br/>6 strategies<br/>active + passive health]
        L -.-> AN[(Analytics<br/>DuckDB)]
    end
    L --> B1[(Service A)]
    L --> B2[(Service B)]
    L --> B3[(gRPC service)]
    SG -.-> A[ACME<br/>auto certificates]
    SG -.-> D[Authoritative DNS]
    SG -.-> S[SSH tunnels<br/>SafeExpose]
```

---

## ⚡ Quick start

Requires **Java 25+** (the installer tells you how to get it if it is missing).

**One command on macOS or Linux** (no Docker):

```bash
curl -fsSL https://raw.githubusercontent.com/dhaneeshtb/scaleguard/main/install.sh | sh
scaleguard status        # also: start | stop | restart | logs | password
```

**Update** to the latest release; settings, login and data are kept, and the previous version comes back if the new one doesn't start:

```bash
curl -fsSL https://raw.githubusercontent.com/dhaneeshtb/scaleguard/main/update.sh | sh
```

It installs the server and the admin UI under `~/.local/share/scaleguard`, asks for (or generates) an admin password, saves
the settings in `~/.scaleguard/scaleguard.env` (readable only by you), and starts it on port 8080. Everything ScaleGuard keeps is in that one
folder, `~/.scaleguard`: the settings, the DuckDB files (`cache.duckdb`, `analytics.duckdb`), the SQLite store, certificates and the log. Options: `--port`,
`--https-port`, `--user`, `--service` (start at login/boot via systemd or launchd), `--uninstall [--purge]`. From a checkout,
`./install.sh` builds the jar and UI itself (needs Java 25, Maven and Node.js). Maintainers: `./make-release.sh` builds
`dist/scaleguard.jar` (+ checksum) to attach to a GitHub release, which is what the one-liner downloads.

Or by hand:

```bash
git clone https://github.com/dhaneeshtb/scaleguard.git && cd scaleguard
(cd admin-ui && npm ci && ./build.sh)     # the admin UI goes into the jar, so build it first (needs Node.js)
mvn clean install -DskipTests

export SCALEGUARD_ADMIN_USER=admin
export SCALEGUARD_ADMIN_PASSWORD='choose-a-strong-password'
java -DadminUser=$SCALEGUARD_ADMIN_USER -DadminPassword=$SCALEGUARD_ADMIN_PASSWORD \
     -jar target/scaleguard-1.0-SNAPSHOT.jar
```

Open **http://localhost/adminui/** and sign in. Add a route, point it at your backends, and you're serving.
Want to change the code instead? `./dev.sh` does all of this on port 8080 with throwaway data.

<details>
<summary><b>Docker (one command)</b></summary>

```bash
./scaleguard-docker.sh                 # builds the image and starts ScaleGuard; creates .env with a generated admin password
./scaleguard-docker.sh up --postgres   # ...and keep the configuration in a PostgreSQL container
./scaleguard-docker.sh up --dns        # ...and publish port 53 (UDP + TCP) and turn the DNS server on
./scaleguard-docker.sh logs | status | down | reset
```

Open **http://localhost/adminui/**; the login is in `.env`. Needs Docker with Compose v2 running. Everything is configured by
environment variables in `.env` (see [`.env.example`](.env.example)); `docker compose up -d --build` does the same once `.env` exists.

| Variable | Meaning |
|---|---|
| `SCALEGUARD_ADMIN_USER` / `SCALEGUARD_ADMIN_PASSWORD` | admin login; the password is required, there is no default |
| `SCALEGUARD_DB_URL`, `_DB_USER`, `_DB_PASSWORD` | PostgreSQL for the configuration store (a `jdbc:postgresql://…` URL). Empty = SQLite in the data volume. `--postgres` starts one for you |
| `SCALEGUARD_CACHE_BACKEND`, `_L1_CACHE_SIZE` | response cache: `duckdb` (default, persisted in the volume) or `memory` |
| `SCALEGUARD_ANALYTICS` | `false` turns the DuckDB request analytics off |
| `SCALEGUARD_DNS`, `_DNS_PROXY`, `_DNS_PUBLISH` | DNS server on/off, upstream resolvers, host port for DNS (default 53) |
| `SCALEGUARD_HTTP_PUBLISH`, `_HTTPS_PUBLISH`, `_SSH_PUBLISH` | host ports for HTTP, HTTPS (+ HTTP/3 on UDP) and SafeExpose tunnels (2222) |
| `SCALEGUARD_EXTRA_OPTS` | any extra JVM flags, e.g. `-Dscaleguard.http3=false` |

Data (configuration, certificates, and the DuckDB files `cache.duckdb` and `analytics.duckdb`) lives under `/data`, a mounted volume
(`scaleguard-data` by default; set `SCALEGUARD_DATA_DIR=./data` to keep it in a host folder). The container warns at start if `/data`
is not a mount. On a Linux host where
`systemd-resolved` already uses port 53, set `SCALEGUARD_DNS_PUBLISH` to a free port before `--dns`.

Plain `docker run` works too:

```bash
docker build -f docker/Dockerfile -t scaleguard .
docker run -p 80:80 -p 443:443 -p 443:443/udp -v scaleguard-data:/data \
  -e SCALEGUARD_ADMIN_USER=admin -e SCALEGUARD_ADMIN_PASSWORD='choose-a-strong-password' \
  scaleguard
```
</details>

<details>
<summary><b>One API call instead of the UI</b></summary>

```bash
TOKEN=$(curl -s -X POST "http://localhost/signin?scaleguard=true" \
  -d "{\"username\":\"$SCALEGUARD_ADMIN_USER\",\"password\":\"$SCALEGUARD_ADMIN_PASSWORD\"}" | jq -r .token)

# app.example.com → two backends, certificate ordered automatically
curl -s -X POST "http://localhost/config/quickmapping?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"name":"app","sourceURL":"https://app.example.com","targets":["http://10.0.0.5:3000","http://10.0.0.6:3000"]}'
```
</details>

---

## ✨ What you get

### Traffic
| | |
|---|---|
| **Layer-7 load balancing** | Round-robin, least-connections, weighted, session affinity (by IP address, cookie or header), active/standby (multi-cluster disaster recovery) and **least-loaded**: power-of-two-choices on the CPU, memory and JVM pause time that servers report ([setup](docs/LOAD_REPORTING.md)), with agents for Java and for every other language that need no code change. Slow start eases a returning server back in. Per target |
| **Routes from Docker labels** | `docker run --label scaleguard.host=shop.example.com …` and the container has a route; more containers with the same label share the traffic, and the route goes when they stop. Opt-in per container, off by default, and routes made by hand are never touched. [Guide](docs/DOCKER.md) |
| **Routing** | By host name, port, path prefix, header value or JWT claim |
| **HTTP/2, HTTP/3 and gRPC** | ALPN `h2` on TLS, h2c on plain HTTP, and HTTP/3 over QUIC on every HTTPS port (advertised with `Alt-Svc`, same certificates, multi-core UDP listeners). Each can be switched per route, like nginx's per-server `http2` / `http3` / `grpc_pass`. gRPC unary, client-, server- and bidirectional streaming proxied message by message, trailers intact, over pooled HTTP/2 backend connections |
| **WebSockets and TCP** | WebSocket proxying that completes the backend handshake before answering the client (so fast first frames and slow links such as tunnels work), relays frames with back-pressure and passes on the backend's refusals and sub-protocol; raw TCP routes |
| **Caching** | Per-route response cache with TTLs. Can send the backend one request when many clients miss the same item at once |
| **Static sites** | Host a finished website without a web server: upload a zip and it opens at its own address with HTTPS, or connect GitHub and every push goes live. Earlier versions are kept, so you can roll back. [Guide](docs/SITES.md) |
| **Storage Manager (file gateway)** | One way to manage files wherever they are: S3 buckets, existing SFTP and FTP servers and local or mounted folders all answer the same REST calls (list, download, upload, post JSON as a file, delete). The storage is a route target, so certificates, rate limits, firewall and sign-in apply as for any route. Give partners access to one folder with keys or OAuth credentials you issue here in one step. They use the AWS CLI or any S3 tool, SFTP or SCP, or plain HTTPS with a ScaleGuard OAuth token; your AWS credentials and bucket names never leave the server. Per-partner rights, end dates, and a log of every request. [Guide](docs/S3_PROXY.md) |
| **Control agents** | Start, stop and restart applications on other machines from the admin UI. A small agent (Linux, macOS) on each machine connects out to ScaleGuard, so private networks work, and only runs what its own configuration lists; every message is signed both ways and every action is recorded. [Guide and security model](docs/CONTROL_AGENT.md) |
| **Applications across machines** | Keep a set number of copies of an application running across those machines, with the load balancer following. Self-healing (a copy that stops, hangs, or loses its machine is replaced or restarted), rolling restarts, scaling on requests, CPU or memory, and down to zero with the first request waking it. A route can reach an application on a laptop or private server through its agent, with no port opened there |
| **Cloud functions** | Answer a route with a small **Groovy** program instead of a backend: pick a function as a route's target (or in Quick Mapping) and it replies to any URL pattern and HTTP method, with `method`, `path`, `headers`, `query` and the parsed `body` as ready-made variables. Auth, rate limits, WAF, IP rules, CORS, analytics and the response cache (with TTLs) apply like for any target. Runs in a sandbox: no files, processes, reflection, threads or system access, a hard time limit, bounded memory and output, and **outbound network calls off unless you enable them** per function, with an optional host allow-list and SSRF protection (private ranges, redirects, DNS rebinding). Secrets are write-only and exposed per function. Editor, test panel, run logs and examples in the admin UI. [Guide and sandbox limits](docs/CLOUD_FUNCTIONS.md) |
| **Async delivery** | Hand requests to Kafka or an embedded durable queue, with retries and an event audit API |
| **Traffic mirroring** | Copy live requests to a second system (a new version, a staging copy, an analytics sink) while clients only ever see the primary's answer. Per target: share of traffic (percent), methods, path regex, and which primary answers qualify (2xx, under 400, or any). **Fire and forget** or **durable**: copies queued in embedded DuckDB or Kafka and delivered in order with retries, so a secondary that is down catches up later. Modes `async` (default), `sync` and `strict` (the client's answer waits for the copy, and fails if it fails), plus an optional hash-chained ledger of every mirrored write. Like Envoy's `request_mirror_policies`, with store-and-forward |
| **Record & replay** | Built for migrations: record real requests and the responses they got (by route, path regex and method, bodies capped), then replay them against the new system in the recorded order and compare every answer: status, then body byte-for-byte or as JSON with ids and timestamps ignored at any depth. Set headers for the target (a new token), choose concurrency, and see each mismatch with the recorded and the new body side by side |

### Protection
| | |
|---|---|
| **Web application firewall** | 21 built-in rules (SQL injection, XSS, path traversal, command injection, SSRF, Log4Shell, scanners and more) plus your own regex rules, plus **OWASP Core Rule Set import** with CRS-style anomaly scoring and paranoia levels. Enable per route; block, score or detect-only; tune each rule; dry-run any request. Inputs are normalised (multi-pass URL decoding, HTML entities, SQL comments) and patterns are ReDoS-safe |
| **IP blocking & allow-lists** | Block IPs, networks (CIDR) or a whole proxy/CDN edge gateway-wide, permanently or for 1 hour, 24 hours, 7 days or 30 days, in one click from the rate-limited clients, the analytics client list or the visitor map (every IP of a place at once). Blocked requests get `403` straight from memory before any other work, the list applies on every cluster node, and each block is counted in analytics. Exempt monitoring and office networks from limits, and give any route its own allow/deny list |
| **Sign-in in front of a route** | For an application with no login of its own: visitors sign in with Google, Microsoft Entra, Okta, Keycloak or any OpenID Connect provider before they reach it, limited to the addresses and domains you list. The application needs no change and gets the visitor in `X-Forwarded-Email`. Per route and off by default. [Guide](docs/SIGN_IN.md) |
| **Login protection** | For apps that keep their own sign-in, per route and off by default: IPs that keep failing to sign in are slowed down (`429`) and then blocked on every route and node, IPs that keep tripping the firewall are blocked, a browser bot check and an allow/deny country rule guard the login pages, and Slack/Teams/Discord webhooks are told when it happens. Users sign in exactly as before. [Guide](docs/LOGIN_PROTECTION.md) |
| **Bot check** | An invisible puzzle or a CAPTCHA (Turnstile, hCaptcha, reCAPTCHA) in front of any route or some of its paths. Search engines proved by their network always get through, so the site stays in search results. Visitors pass once and go straight through for 12 hours. Per route and off by default. [Guide](docs/BOT_CHECK.md) |
| **Admin sign-in audit** | Every sign-in to the admin console, successful or failed: who, when, from which IP and place, which browser and which node, with the reason for each failure. Filter by result or search, and block an IP that keeps failing from its row. Kept 365 days; passwords are never recorded. |
| **Rate limiting** | Token bucket per client per route, smooth across minute boundaries, `429` + `Retry-After`. Per-route overrides; trusted-proxy aware, so spoofed `X-Forwarded-For` can't dodge it. In a cluster, one budget across all nodes (`strict` mode: never exceeded, steady per-client throughput) |
| **OAuth 2.0 for APIs** | Built-in authorization server: client credentials and rotating refresh tokens, RS256 JWT access tokens checked at the edge, per-route required scopes, revocation, introspection, JWKS and discovery. Or check the tokens of your own sign-in service (Google, Entra, Auth0, Okta, Keycloak, any OpenID Connect issuer) on a route. Secrets are stored hashed and downloadable once at creation, with ready-to-run samples. [Guide](docs/OAUTH.md) |
| **Admin API safety** | Token auth, separate admin rate limit so a strict setting can't lock you out |

### Resilience
| | |
|---|---|
| **Active health checks** | Every backend's health URL polled in parallel, every 10 s by default or at each server's own interval (1 s to 1 h), with the status codes that count as healthy set per server (for example `200-399` or `204`) |
| **Outlier ejection** (passive health checks) | Watches real requests. A backend that fails 5 in a row is ejected within seconds, then probed back with real traffic and exponential back-off. If a whole service is ejected it keeps serving rather than failing everything |
| **Circuit breaker** | Three states (closed, open, half-open) per service, over a rolling error window. While it is open, clients can get the last good response instead of an error, marked with its age |
| **Connect retries** | A request whose backend refuses the connection is retried on another backend before the client sees an error |
| **Upstream controls** | Per service: connect and response timeouts (`504` on a silent backend), retry count, backend TLS verification and SNI name. Per server: max connections, failures before ejection, ejection time, backup and drain (down) — the nginx `proxy_*` and `server` parameters, editable in the UI |
| **Failure calendar** | An X-ray of backend failures: every server's row, slot by slot over the last hour to 7 days, coloured by failure rate or by slowness against its own usual p95. Hover a slot for its requests, failures, 5xx, timeouts, p95, failed health checks with the exact error, ejections, and requests refused because no server was available; a "worst moments" list jumps to them |
| **gRPC-native errors** | When the gateway refuses a call, gRPC clients get a proper status (`UNAVAILABLE`, `RESOURCE_EXHAUSTED`, `PERMISSION_DENIED`, `UNIMPLEMENTED`), not an HTML error page |

### Edge services
| | |
|---|---|
| **Automatic TLS** | Let's Encrypt certificates ordered and renewed for every route (HTTP-01 or DNS-01 challenges), picked per connection by SNI. Renewal follows the time the certificate authority asks for (ACME Renewal Information). A renewal is checked by itself and retried if it fails, and the certificate in use stays until the new one is ready. HTTPS redirect and HSTS per route |
| **Authoritative DNS** | Host your zones on the gateway itself: A, AAAA, CNAME, TXT, MX, NS, with EDNS0, TCP fallback, response rate limiting, and caching forwarders for allowed networks |
| **SafeExpose tunnels** | Self-hosted ngrok alternative: publish a service from a laptop or private network over SSH with automatic TLS, in one command (`./safeexpose 3000`) |

### Operations
| | |
|---|---|
| **Admin UI** | Live traffic, insights, AI assistant, analytics, SEO & AEO, visitor map, routes, backend health and failure calendar, mirroring, record & replay, firewall, rate limits, alerts, cluster, certificates, DNS, sites, cloud functions, configuration history and backup & restore, all editable |
| **Alerts** | An email, Slack or Discord message (or a JSON POST to any URL) when a server goes down or is nearly full, a certificate isn't being renewed, errors spike, a route's availability objective is at risk, an attack is being blocked, someone guesses the admin password or a cluster node disappears, and another when it is over. One message per problem, however long it lasts |
| **Platform Insights** | An AI report you can run any time over the last 24 hours, 7 days or 30 days: attacks (also slow ones spread over days), refused access, failing routes and servers, and how many servers to add, each point with the counted figures behind it. Plus every recommendation in one list, most urgent first: attackers to block, visitors taking all the capacity, failing servers, memory about to run out, slow routes and gaps in the setup. Checked every minute by fixed rules, so it works without AI; with a key, a small model adds the likely cause for very few tokens. You approve each change and can undo it. [What it looks for](docs/API.md#platform-insights) |
| **AI assistant** | Ask in plain words with your own Claude, ChatGPT or Gemini key: put a site online with HTTPS, add, drain or remove servers, change balancing, rate limits and the firewall, block an IP, or find out why a site is slow. You see the exact change first and nothing happens until you press Apply; every change is logged with who approved it and can be undone. Off until you add a key. Details in the [API reference](docs/API.md#ai-assistant) |
| **Configuration history** | See every change, go back to an earlier state with a preview of what changes, and optionally undo a change automatically when errors rise after it. Not available with a shared PostgreSQL database. [Details](docs/API.md#configuration-history-preview-and-automatic-undo) |
| **REST API** | Everything in the UI is scriptable. [Reference](docs/API.md) and [OpenAPI 3 spec](docs/openapi.yaml) |
| **Request analytics** | Every request recorded in a built-in DuckDB: live dashboards (traffic, status classes, p50/p95 latency, top routes, paths, clients, blocked attacks), searchable access logs with CSV/NDJSON export, a latency waterfall that shows where each request spent its time, and a read-only SQL console. W3C `traceparent` support and an `X-Trace-Id` on every response. No external log stack |
| **SEO & AEO analytics** | See your sites the way search engines and AI assistants do, read from the requests the gateway already serves (no tracking script): which crawlers (Googlebot, Bingbot, GPTBot, OAI-SearchBot, ChatGPT-User, ClaudeBot, PerplexityBot and more) fetch which pages and what they get back, visits sent by Google, Bing, ChatGPT, Perplexity, Gemini, Claude and Copilot, **backlinks** (the other websites people arrive from, the page that links to you and how many of its visitors read on), **leads by source** (visitors who later reach a goal such as `POST /contact`), and a **site audit** that compares the sitemap with real crawls and checks each page for status, noindex, canonical, title, description, H1, structured data, text length and speed. Off until you switch routes on, one by one or all at once, on the page itself |
| **Visitor map & GeoIP tracking** | A world map of where requests come from: country, region and city, request counts, blocked attacks and the IPs behind each place. Block or unblock every IP of a place in one step; places with blocked IPs are ringed in red. Locations come from the GeoIP service you choose with your own key (ipgeolocation.io, ipinfo.io, ipapi.co, ip-api.com, ipstack, IP2Location.io, MaxMind GeoLite2 (free) or MaxMind GeoIP2 City). Each public IP is looked up once and kept in the analytics database; private addresses are never sent; lookups run in the background at a capped rate with a daily limit, never on the request path. Off until you add a key |
| **Backup & restore** | Download the whole configuration as one zip: routes, targets, servers, settings, DNS, functions, apps, and certificates with their private keys and the ACME account. Restore it here or on another server, SQLite or PostgreSQL, with a preview of what's inside; it applies live on every node with no restart, and the configuration before the restore is saved first so you can go back |
| **High availability** | Nodes form a cluster with no shared database: they elect a master by majority vote (Raft-style), keep identical configuration through a SHA-256-chained DuckDB ledger (changes go to the master and reach every node in milliseconds; tampered copies are refused), re-elect in about 3–6 s if the master dies, route analytics through the master to every node, and support a **DR standby site** that is promoted with one call. See [docs/CLUSTER.md](docs/CLUSTER.md) |
| **Observability** | Prometheus `/metrics`, `/healthz` (503 when no backend is reachable), per-route `/stats`, firewall and rate-limit event feeds |
| **Zero-reload config** | Every change applies instantly; settings persist to SQLite or Postgres |
| **Fast I/O** | Netty 4.2 with epoll or kqueue picked automatically (io_uring with `-Dscaleguard.transport=io_uring`), SO_REUSEPORT multi-acceptor listeners |

---

## 🚀 Performance

Measured with the harnesses in [`dev-tools/`](dev-tools/README.md) on a **2-vCPU** cloud VM, with the gateway, the
backend and the load generator sharing those two cores, so dedicated hardware will do considerably better.

| Workload | Result |
|---|---|
| HTTP/1.1 reverse proxy, 50 concurrent clients | **~12,000 req/s**, p99 ≈ 13 ms |
| io_uring vs epoll transport | **+45%** with io_uring on 2 vCPUs, the same on 10 cores; epoll is the default, io_uring by `-Dscaleguard.transport=io_uring` |
| WAF enabled on the route | −20–25% throughput |
| gRPC unary through the gateway (h2c / TLS) | **~7,100 / ~5,800 calls/s** on a single client connection |
| DNS (UDP, authoritative answers) | **80,000–110,000 answers/s** |
| WAF test suite | 44/44 attacks blocked, 37/37 legitimate requests allowed |

Reproduce: `dev-tools/go/load.go`, `dev-tools/go/h2check.go … bench=50:8`, `dev-tools/java/LoadGen.java`.

**Head to head, one CPU core each** (October 2026, same backend and `wrk`, 64 keep-alive connections, access logs
off unless noted). The test machine's speed drifts between sessions, so each proxy is shown as a share of NGINX measured
in alternating runs in the same session, with the absolute numbers from one such round:

| Proxy | Requests/s (12-byte body) | vs NGINX | p99 | Requests/s (16 KB body) | vs NGINX |
|---|---:|---:|---:|---:|---:|
| NGINX 1.29 | 55,856 | 100% | 2.6 ms | 41,196 | 100% |
| HAProxy 3.4 | 54,680 | ~98% | 2.7 ms | 41,258 | ~99% |
| **ScaleGuard** | **52,112** | **~93%** | 8.2 ms | **33,918** | **~83%** |
| ScaleGuard + analytics (every request to DuckDB) | — | ~62% | ~30 ms | — | ~58% |
| Envoy 1.39 | — | ~40% | 10.7 ms | — | ~47% |
| Traefik 3.7 | — | ~22% | 23.6 ms | — | ~30% |
| Caddy 2.11 | — | ~18% | 23.1 ms | — | ~22% |

(Envoy, Traefik and Caddy are from the earlier round of the same benchmark.) ScaleGuard is within a few percent of
NGINX for small responses and more than twice Envoy. Its tail latency (JVM garbage collection) and memory
(~200 MB with a 256 MB heap vs ~15–25 MB for NGINX/HAProxy) are where the C proxies are ahead.

**Multi-core scaling** (ARM64, 2 proxy cores with wrk + backend on 2 more, after a 30 s warm-up): 157k req/s for small
responses and 135k req/s for 16 KB, about 12 µs of CPU per request; one core does 67k and 65k. Each core runs its own
event loop with its own `SO_REUSEPORT` listener, so a 4 vCPU / 4 GB server roughly doubles that again. To measure on
your own hardware, see `dev-tools/bench` (`PROXY_CPUS=0-3`).

**Throughput tuning.** The defaults are already tuned for a typical 4 vCPU / 4 GB server:
- **Threads and memory:** one event-loop thread per core (`SCALEGUARD_IO_THREADS`), and a heap of half the machine's
  memory (`SCALEGUARD_HEAP` to override).
- **CPU pinning (optional, Linux):** `SCALEGUARD_PIN_THREADS=true` pins each event loop to its own core, so the
  scheduler never moves a busy loop (and its warm caches) to another core. Pick the cores with
  `SCALEGUARD_PIN_CPUS=2-5` (lists like `0-3,6` work too; `-Dscaleguard.pinCpus` wins if both are set); by default it
  uses the cores the process may run on, so `taskset -c 2-5` or Docker's `--cpuset-cpus=2-5` is enough. Leave one core
  outside the set for GC and background threads. It stops core migrations and most forced context switches, but in our
  tests throughput and latency stayed within run-to-run noise, so it is off by default: measure before turning it on.
  It calls `sched_setaffinity` directly (Java FFM, no extra tools); elsewhere it logs one warning and does nothing.
- **JVM and Netty:** Parallel GC, and Netty's leak detection and per-access buffer checks off. Turn them back on with
  `-Dio.netty.leakDetection.level=SIMPLE` / `-Dio.netty.buffer.checkAccessible=true` when debugging.
- **Response streaming:** backend responses go to the client as they arrive instead of being buffered whole.
- **Request analytics:** records are only queued on the request path. A separate thread writes them to DuckDB once a
  second in a compact format (repeated text stored as integer codes, about 2× cheaper to write). Analytics still costs
  roughly a quarter of peak throughput on a saturated proxy. Turn it off (`-Dscaleguard.analytics=false`) on nodes
  that only need maximum throughput. Virtual threads are used for background and blocking work (admin queries,
certificate renewal, DuckDB writes); the proxy path itself runs on non-blocking Netty event loops, which is faster
than any thread-per-request model.

---

## 📊 How it compares

What you get **out of the box**, without extra modules, plugins or paid tiers. Checked October 2026; corrections welcome.

| | ScaleGuard | NGINX (OSS) | HAProxy (Community) | Traefik Proxy | Caddy | AWS ALB |
|---|:---:|:---:|:---:|:---:|:---:|:---:|
| L7 load balancing & reverse proxy | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| HTTP/2 + gRPC proxying | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| HTTP/3 (QUIC) | ✅ | ✅ | ✅ | ✅ | ✅ | ❌ (CloudFront) |
| Automatic TLS certificates | ✅ | ✅ module | ✅ 3.2+ | ✅ | ✅ | ✅ ACM |
| Web application firewall | ✅ built-in, per route | module | ❌ (Enterprise) | plugin | plugin | paid add-on (AWS WAF) |
| OWASP CRS with anomaly scoring | ✅ import in the UI | module (ModSecurity, EOL) | ❌ (Enterprise) | ❌ (Hub) | plugin | managed rules (paid) |
| Request analytics + SQL, built in | ✅ DuckDB | ❌ logs only | ❌ logs only | ❌ | ❌ | CloudWatch / Athena |
| Multi-node config sync + shared rate limits | ✅ built in (no database) | ❌ (NGINX Plus) | partial (peers) | ❌ (Hub) | ❌ | ✅ managed |
| Per-client rate limiting | ✅ | ✅ | ✅ | ✅ | plugin | via AWS WAF |
| Authoritative DNS server | ✅ | ❌ | ❌ | ❌ | ❌ | separate (Route 53) |
| Self-hosted tunnels (ngrok-style) | ✅ | ❌ | ❌ | ❌ | ❌ | ❌ |
| Web UI that edits configuration | ✅ | ❌ | ❌ | read-only dashboard | ❌ | AWS console |
| Live config changes via API, no reload | ✅ | ❌ (NGINX Plus) | partial (Runtime API) | ✅ | ✅ | ✅ |
| Prometheus metrics | ✅ | exporter | ✅ | ✅ | ✅ | CloudWatch |
| Runs anywhere, open source | ✅ MIT | ✅ | ✅ | ✅ | ✅ | ❌ AWS only |

**Where others are ahead today:** NGINX and HAProxy have decades of production hardening and lower per-request
overhead; Envoy and Traefik integrate deeply with Kubernetes service discovery; AWS ALB is fully managed and
scales without you running anything. ScaleGuard's edge is breadth: a complete, UI-driven gateway with security and
edge services built in, in one process you own.

---

## 🧭 Configuration model

```
Source system (route)          Target system                    Host groups (backends)
host + port + path   ───────▶  load-balancing strategy ───────▶ 10.0.0.5:3000  (health URL, weight)
TLS, WAF, rate limit           cache, headers, scheme           10.0.0.6:3000
```

```bash
# Backends
curl -X POST "http://localhost/config/hostgroups?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"groupId":"orders-hosts","scheme":"http","host":"10.0.0.11","port":"8080","health":"http://10.0.0.11:8080/health"}'
# Load-balancing policy
curl -X POST "http://localhost/config/targetsystems?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"groupId":"orders","scheme":"http","hostGroupId":"orders-hosts","lbStrategy":"LEAST_CONNECTIONS"}'
# Public route with an automatic certificate
curl -X POST "http://localhost/config/sourcesystems?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"name":"orders","host":"orders.example.com","port":"443","scheme":"https","target":"orders","autoProcure":true}'
```

| Strategy | `lbStrategy` | Behaviour |
|---|---|---|
| Round robin | `ROUND_ROBIN` | Even spread across healthy backends (default) |
| Least connections | `LEAST_CONNECTIONS` | Backend with the fewest in-flight connections |
| Weighted | `WEIGHTED` | Proportional to each backend's `weight` |
| Least loaded | `LEAST_LOADED` | Server with the most room, from the CPU and memory it reports ([set up your servers](docs/LOAD_REPORTING.md)) |
| Session affinity | `SESSION_AFFINITY` | Same server for the same visitor, by IP address, cookie or header ([details](docs/API.md#session-affinity-and-slow-start)) |
| Active / standby | `ACTIVE_STANDBY` | Primary cluster first; standby takes over only when every active backend is down |

📘 **Full API reference: [docs/API.md](docs/API.md)** · OpenAPI spec: [docs/openapi.yaml](docs/openapi.yaml)

### Public endpoints

| Endpoint | Description |
|---|---|
| `GET /health` | Liveness: `{"status":"healthy"}` |
| `GET /healthz` | Uptime, routes, backend reachability, memory. `503` if no backend is reachable |
| `GET /metrics` | Prometheus exposition format |
| `GET /stats` | Per-route request counts and response times |
| `GET /adminui/` | Admin UI |

---

## 🖥️ Admin UI

Everything is live: open `/adminui/` on your gateway, or point the hosted build at
[scaleguard.vercel.app](https://scaleguard.vercel.app/sign-in) to your server. Light and dark themes included.

<table>
  <tr>
    <td width="50%"><img src="docs/images/backend-health.png" alt="Backend health: per-backend state, failures, ejections and passive health-check settings"><br><b>Backend health</b>: every backend's live state, failure rate and ejections, with passive health-check settings.</td>
    <td width="50%"><img src="docs/images/firewall.png" alt="Web application firewall: per-route policies, block or detect-only, rule groups"><br><b>Firewall (WAF)</b>: per-route policies, block or detect-only, and every rule switchable.</td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/rate-limiting.png" alt="Rate limiting: default limit, burst, trusted proxies and live list of limited clients"><br><b>Rate limiting</b>: limits, burst and trusted proxies, with the clients being limited right now.</td>
    <td width="50%"><img src="docs/images/route-editor.png" alt="Route editor with live preview of the request path"><br><b>Route editor</b>: guided forms with validation and a live preview of where traffic goes.</td>
  </tr>
</table>

<sub>Screenshots from a demo gateway serving three services (REST, storefront and gRPC) under live traffic.</sub>

To work on the UI: `cd admin-ui && npm install && npm start`. `./build.sh` builds it into `adminui/`, served at `/adminui/`.

## 🔌 SafeExpose: self-hosted tunnels

```bash
curl -fsSL https://raw.githubusercontent.com/dhaneeshtb/scalegurad-safeexpose/main/install.sh | sh   # once; no source, no build
safeexpose 3000                # asks for your ScaleGuard server, user and password the first time
safeexpose 3000 my-app         # or pick the name: https://my-app.<your-domain>
safeexpose 192.168.1.20:3000   # an app on another machine
```

Your local app is live at `https://app-3000.<your-domain>` (or the name you chose) with a real certificate. No port
forwarding, no firewall changes. Ctrl+C removes the tunnel, and it reconnects by itself if the connection drops;
WebSockets (for example a dev server's hot reload) work through it.

- **Install:** needs Java 11+; the installer (and the command) tell you how to install it if it is missing. It downloads a
  prebuilt jar and checks its SHA-256. A PowerShell installer exists for Windows.
- **Login:** asked once (password hidden) and saved to `~/.tunnel_config`, readable only by you. For scripts use
  `SAFEEXPOSE_SERVER` / `SAFEEXPOSE_USER` / `SAFEEXPOSE_PASSWORD`.
- **Public name:** `https://<name>.<domain>`. The domain is `--domain example.com` (or `safeexpose domain example.com`),
  else the server's `scaleguard.tunnel.domain` setting, else the first domain under **DNS → Domains served**, else a DNS
  `base` record, else the server's own host name. Point that domain's DNS at the gateway (a served domain does this for you).
- The client learns the SSH host and port from the server, so nothing is hard-coded.

[SafeExpose docs →](https://github.com/dhaneeshtb/scalegurad-safeexpose)

---

## 🔒 Security

- Admin credentials come from `SCALEGUARD_ADMIN_USER` / `SCALEGUARD_ADMIN_PASSWORD`; never hard-code them.
- Admin API tokens expire (7 days by default, `scaleguard.tokenTtlHours`).
- `X-Forwarded-For` is only trusted from proxies you list, so client IPs used by the WAF and rate limiter can't be spoofed.
- Running it for business-critical traffic? [docs/PRODUCTION.md](docs/PRODUCTION.md) lists the risks of an all-in-one gateway and how to reduce them: which features to switch off (DNS, cloud functions, analytics, the SafeExpose SSH server, the admin UI), how to fence the admin API that shares the traffic ports, the garbage collector for low tail latency, and a recommended layout.
- Report vulnerabilities as described in [SECURITY.md](SECURITY.md).

---

## 🗺️ Roadmap

**Shipped**
- [x] HTTP/HTTPS reverse proxy and 6 load-balancing strategies
- [x] Automatic TLS (Let's Encrypt, HTTP-01 and DNS-01)
- [x] HTTP/2, h2c and gRPC proxying (all streaming modes)
- [x] Per-route web application firewall
- [x] Per-client, per-route rate limiting
- [x] Active and passive health checks, connect retries
- [x] Authoritative DNS server
- [x] SafeExpose SSH tunnels
- [x] Admin UI and OpenAPI-documented admin API
- [x] Prometheus metrics, response caching, Kafka/embedded async delivery
- [x] Netty 4.2 with io_uring
- [x] Request analytics and access logs in built-in DuckDB, queryable from the UI
- [x] OWASP Core Rule Set import and anomaly scoring
- [x] High availability: multi-node clusters with shared config and cluster-wide rate limits
- [x] HTTP/3 (QUIC)
- [x] Platform Insights: every recommendation in one view, with changes to approve, and an AI report on attacks, failures and servers to add
- [x] AI assistant (Claude, ChatGPT, Gemini) that proposes changes for you to approve
- [x] Alerts by email, Slack, Discord or webhook
- [x] Least-loaded balancing: servers report how busy they are, and the ones with more room get more requests
- [x] **Java agent**: servers report CPU, memory and garbage collection pauses with no code change ([setup](docs/LOAD_REPORTING.md))
- [x] **Load agent for every other language**, alerts for servers under pressure, and Java profiles recorded from the console ([setup](docs/LOAD_REPORTING.md))
- [x] **Bot check on any route**: an invisible puzzle or a CAPTCHA ([guide](docs/BOT_CHECK.md))
- [x] **Sign-in in front of a route** with Google, Microsoft or any OpenID Connect provider, for applications without a login ([guide](docs/SIGN_IN.md))
- [x] PROXY protocol v1 and v2, to keep visitors' addresses behind a layer-4 load balancer
- [x] **Routes from Docker labels**: label a container with its host name and it is online ([guide](docs/DOCKER.md))
- [x] Backlinks, and visitors by device, platform and browser
- [x] **AI crawler control**: verified search engines never blocked, AI and SEO-tool crawlers allowed or refused per route, and what each platform takes against the visitors it sends ([guide](docs/BOT_CHECK.md#ai-crawlers))
- [x] Server connections reused across HTTP/2 and HTTP/3 requests
- [x] **Session affinity and slow start**: keep a visitor on one server; ease a returning server back in
- [x] **Trust every change**: configuration history, going back, preview before applying, and automatic undo when errors rise
- [x] **Quick wins of the platform plan**: latency waterfall, availability objectives with burn-rate alerts, HTTPS redirect and HSTS, ACME renewal information, tokens from any issuer, request collapsing
- [x] Static sites from a zip or GitHub, and cloud functions

**Next**
- [ ] **Traffic engineering**: canary with automatic rollback, statistical outlier ejection, Peak-EWMA, adaptive concurrency ([designs, looking for contributors](docs/TRAFFIC_ENGINEERING.md))
- [ ] **Platform**: OpenTelemetry, API keys and quotas, OpenAPI import, Docker and Kubernetes Gateway API discovery, console roles ([architecture proposal](docs/PLATFORM_ARCHITECTURE.md))
- [ ] Helm chart, OpenID Connect sign-in, WebAssembly plugins

Want to help? Pick a [starter task](docs/STARTER_TASKS.md) or
[propose a feature](https://github.com/dhaneeshtb/scaleguard/issues/new?template=feature_request.md).

---

## 🤝 Contributing

**Contributors wanted.** ScaleGuard has mostly been one person's work so far, so there is plenty of room to own a part of it.

```bash
git clone https://github.com/YOUR-USERNAME/scaleguard.git && cd scaleguard
./dev.sh        # builds everything, runs it with throwaway data, prints the address and password
```

| You have | Try |
|---|---|
| An hour or two | A [starter task](docs/STARTER_TASKS.md): each names the file to open and what "done" means |
| A weekend | A new balancing strategy, a Windows start script, tests for passive health checks |
| An itch to own something | The Helm chart, the bot challenge or OpenID Connect sign-in |
| No time to code | [Report a bug](https://github.com/dhaneeshtb/scaleguard/issues/new?template=bug_report.md), [suggest a feature](https://github.com/dhaneeshtb/scaleguard/issues/new?template=feature_request.md), or tell us in [Discussions](https://github.com/dhaneeshtb/scaleguard/discussions) what confused you |

[CONTRIBUTING.md](CONTRIBUTING.md) maps the code by what you know (Java, networking, security, React, DNS, Kubernetes) and covers
tests and pull requests. Test harnesses for the proxy, WAF, HTTP/2, gRPC and DNS are in [`dev-tools/`](dev-tools/README.md).

---

## 🌟 Star history

If ScaleGuard is useful to you, a ⭐ helps others find it.

[![Star History Chart](https://api.star-history.com/svg?repos=dhaneeshtb/scaleguard&type=Date)](https://star-history.com/#dhaneeshtb/scaleguard&Date)

## 📜 License

[MIT](LICENSE). Use it freely in personal and commercial projects.

## 💬 Contact

- 📧 dhaneeshtnair@gmail.com
- 🐛 [Issues](https://github.com/dhaneeshtb/scaleguard/issues) · 💡 [Discussions](https://github.com/dhaneeshtb/scaleguard/discussions)

<div align="center">

**One gateway. Every service. Fully yours.**

</div>
