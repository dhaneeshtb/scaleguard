# Repository assessment

Commit `068fd0b`. See [README](README.md) for what "verified" and "not found" mean here.

## What ScaleGuard is today

One Java program (a single fat JAR) that is gateway, controller, admin API and admin console at once, plus two small
Go programs that run on other machines.

| Part | Where | Verified facts |
|---|---|---|
| Server | `src/main/java/com/scaleguard/server` (25 packages) | Java 25 and Netty 4.2.22 (`pom.xml`), 46 direct dependencies |
| Admin console | `admin-ui/` | React 18, Vite 8, Node 20.19+ or 22.12+ (`admin-ui/package.json`); built into `adminui/` and served by the server |
| Control agent | `agent/control` (Go, standard library only) | Linux and macOS, amd64 and arm64 (`make-release.sh`) |
| Load agents | `agent/proxy` (Go), `agent/src` (Java) | Report load to the server (`docs/LOAD_REPORTING.md`) |
| Storage | SQLite by default, PostgreSQL optional (`db/DBManager`); DuckDB for analytics and the cluster ledger | 34 tables created in code, among them `source_systems`, `target_systems`, `host_groups`, `system_properties`, `admin_audit`, `traffic_captures`, `ledger` |
| Cluster | `cluster/` | Two modes: shared PostgreSQL, or a replicated ledger with an elected master (`docs/CLUSTER.md`) |
| Build and release | `mvn`, `admin-ui/build.sh`, `make-release.sh`, `publish-release.sh`, `.github/workflows/ci.yml` | One rolling release tag (`v2.0.0`) whose files are replaced on each publish |

The request path is described in the repository's `CLAUDE.md` and was not re-derived here: listener, protocol choice
(HTTP/1.1, HTTP/2, HTTP/3, gRPC), then `ScaleGuardFrontendHandler` (client address, route match, rate limit, WAF,
sign-in, proxy).

## Current versus target

| Roadmap area | Exists today (verified) | Missing for the roadmap |
|---|---|---|
| **Gateway** | HTTP/1.1, 2, 3, gRPC, WebSocket and TCP proxying; load balancing with active and passive health; automatic certificates; WAF; rate limiting; circuit breaker; response cache; authoritative DNS | Covered under Phase 4 |
| **Agent** (Phase 1) | `agents/AgentStore`, `AgentLinkRoute`, `agent/control/main.go`: one-time enrolment key (15 minutes), Ed25519 device key made on the machine, server key pinned by fingerprint, every message signed with a timestamp and nonce, outbound HTTPS only, server-paced check-ins with back-off, typed actions `start`/`stop`/`restart`/`status` only, instruction states `pending → sent → running → done / expired / lost / timeout`, an audit log on both sides, switch-off and removal per agent, Agents page | Mutual TLS (signatures over ordinary TLS are used instead); key rotation; an approval step after enrolment; cancelling a running action; service install and uninstall scripts; signed self-update with roll-back; Windows build; state in tables instead of one JSON document (`system_properties` key `agents.config`) |
| **Connect** (Phase 2) | No network-level overlay. Two application-level tunnels exist: through the control agent (`agents/AgentTunnels`, `agent/control/tunnel.go`) and Safe Expose over SSH (`ssh/`) | Everything: WireGuard or similar, address allocation, peer and key distribution, NAT traversal, relay, private DNS, a privileged network helper, access rules between devices |
| **Scale** (Phase 3) | `agents/AppGroups` and `AgentStore.reconcile`: a wanted number of copies across machines, repair when a copy or machine is lost, drain before stop, rolling restart, pause, scaling on requests in progress, CPU and memory with a scale-down wait, placement by place and load, several copies per machine, scale to zero with the waking request held, load counted across cluster nodes, majority brake when most machines vanish | A workload definition sent from the server (image digest, command, resource limits, secret references); a runtime adapter that creates containers; readiness probes beyond "accepts a connection"; rollout history and roll-back; quotas and budgets; cloud provisioning |
| **Security** (Phase 4) | `security/waf` (built-in rules, custom rules, report mode, rule import), `RateLimitManager` (per route and address, cluster modes), `security/oauth` (token service and guard), IP allow and deny lists, admin sign-in audit (`security/AdminAudit`), sign-in and bot protection (`docs/LOGIN_PROTECTION.md`, `docs/BOT_CHECK.md`) | Limits per identity and per tenant; concurrency limits as policy; access rules that combine route, device and user; mobile attestation (Play Integrity, App Attest): not found |
| **Replay** (Phase 5) | `analytics/TrafficRecorder` (record by route, path pattern and methods, body cap, memory budget), `TrafficReplayer` (replay in order with a concurrency cap, an optional method filter and header substitution; compare status and body, JSON with ignored fields), `TrafficMirror` (live mirroring with a policy), Record & replay page | Redaction: the recorder stores the full request and response headers and bodies (`headersJson`, `traffic_captures`), so credentials in headers are kept. No time-based retention: captures go only when their recording is deleted. No target allowlist: the replayer sends to the URL it is given, and replays write methods unless the operator filters methods for that run. No encryption at rest |
| **Observe** (Phase 6) | `/metrics` with 12 metric families (JVM, routes, requests, duration, host reachability and connections); access analytics in DuckDB; trace ids (`TraceContext`, `traceparent`); alerts with nine rules (`server`, `pressure`, `certificate`, `errors`, `slo`, `attack`, `signin`, `node`, `undo`); agent CPU, memory and disk (latest value only) | Metric history for machines; percentile latency in `/metrics` (average, minimum and maximum today); OpenTelemetry export; alert grouping and silencing; metrics for tunnels and agents in `/metrics` |
| **Repair** (Phase 7) | `assistant/`: an assistant that proposes configuration changes, applies approved ones through the admin API and can undo them (`Changes`), platform insights, a cloud-function coder | Works on configuration, not code. No evidence packets, isolated worktrees, test runs on proposed fixes or canary rollout |

## Assumed by the roadmap, absent in the code

| Assumption | Finding |
|---|---|
| Tenants | **Not found.** A search for "tenant" across `src/main/java` returns nothing. No table has a tenant column |
| Users and roles | **Verified absent.** `http/auth/AuthUtils.isTokenValid` accepts exactly one user, the configured admin. There are no roles |
| A device data plane | **Verified absent.** The control agent makes HTTPS calls and relays TCP for listed applications; it has no packet-level component and runs unprivileged |

## Test baseline

Run on 1 January 2027 at `068fd0b`, on macOS 27 (Apple silicon), Java 25.0.4, Maven 3.9.4, Go 1.26.1, Node 22.13.1.

| Suite | Command | Result |
|---|---|---|
| Server | `mvn -o test -DargLine="-Duser.home=<temp> -Dscaleguard.acme.directory=http://127.0.0.1:1/dir"` | 476 tests, 0 failures, 0 errors, 0 skipped, 46 s |
| Control agent | `cd agent/control && go vet ./... && go test ./...` | pass, 10 tests |
| Load agent (Go) | `cd agent/proxy && go vet ./... && go test ./...` | pass, 2 tests |
| Admin console | `cd admin-ui && npx tsc --noEmit && npx vitest run` | types clean; 13 tests in 3 files pass |

No baseline failures. The `-Duser.home` and ACME settings keep a test run away from a real installation and from
Let's Encrypt; they are a convention of this project, not something CI enforces.

Most behaviour is covered by scripted end-to-end harnesses rather than unit tests (`dev-tools/`: proxy, WAF, HTTP/2,
HTTP/3, DNS, OAuth, cluster). They were not all run for this audit.

## Not done in this audit

- **Performance baseline.** The roadmap asks for one before Phase 1. Figures in `CLAUDE.md` come from a different
  machine and are not a baseline for this work.
- **Dependency vulnerability scan.**
- **Line-by-line review.** Each area was surveyed by reading its main classes and searching, not exhaustively.
- **Linux and Windows.** Everything was run on macOS. The Linux agent binaries and the Windows `dev.ps1` were not run.
- **The end-to-end harnesses** other than those run while building the agent features in December 2026.
