# Starter tasks

Real, self-contained jobs, each checked against the code. Set up with `./dev.sh` ([guide](../CONTRIBUTING.md)), then
comment on the task's issue so nobody else starts the same one. No link on a task? [Open an issue](https://github.com/dhaneeshtb/scaleguard/issues/new?template=good_first_issue.md) for it first.
Finished one? Remove its entry in your pull request.

Paths starting with `…/` are under `src/main/java/com/scaleguard/server/`. Tests go in the same package under `src/test/java`;
[`CircuitBreakerTest`](../src/test/java/com/scaleguard/server/http/router/CircuitBreakerTest.java) is a good one to copy.

## An hour or two

| Task | Skills | Start in | Done when |
|---|---|---|---|
| **[Test trace IDs](https://github.com/dhaneeshtb/scaleguard/issues/28)** | Java | `…/analytics/TraceContext.java` | A valid `traceparent` keeps its ID; a malformed or all-zero one gets a new 32-character ID |
| **[Test OAuth client secrets](https://github.com/dhaneeshtb/scaleguard/issues/29)** | Java, security | `…/security/oauth/Secrets.java` | Hash and match round trip, wrong secret refused, null and unhashed values refused, two hashes of one secret differ |
| **[Make `npm test` work.](https://github.com/dhaneeshtb/scaleguard/issues/32)** The only UI test is the template's sample and fails | React, Vitest | `admin-ui/src/App.test.tsx` | `CI=true npm test` passes with one real test of the sign-in page, and the `ui` job in `.github/workflows/ci.yml` runs it |
| **[Write a "ScaleGuard in front of my app" guide](https://github.com/dhaneeshtb/scaleguard/issues/33)** for an app you already run (Nextcloud, Grafana, Django, …) | Writing | `docs/` | Someone new can follow it from install to a working HTTPS address |

## A day or a weekend

| Task | Skills | Start in | Done when |
|---|---|---|---|
| **Test passive health checks**, which take failing backends out of rotation | Java | `…/http/router/PassiveHealthManager.java` | Ejection after repeated failures and the return afterwards are covered without long sleeps |
| **Add a client-IP hash strategy**, so a visitor keeps reaching the same backend | Java, a little React | `…/http/router/BestHostSelector.java`, then the strategy picker in the admin UI | One IP keeps its backend while it is healthy and moves when it isn't; tests and `docs/API.md` updated |
| **A native Windows start script** | PowerShell | `dev.sh`, `install.sh` | `.\dev.ps1` does what `./dev.sh` does on a clean Windows machine |

## Bigger, with room to own it

Open an issue to agree on the shape first.

| Project | Skills | Why it matters |
|---|---|---|
| **[Performance-aware routing](PERFORMANCE_ROUTING.md)** | Go or Rust for the proxy agent; Java and bytecode for the Java agent | Routing by reported load and the Java agent work. Next: a proxy agent for Node.js, Python and other languages, and the Java agent for WebFlux and Netty |
| **[Traffic engineering](TRAFFIC_ENGINEERING.md)** | Java | Session affinity, slow start and Peak-EWMA balancing are designed and each mostly touches one tested class |
| **[Platform](PLATFORM_ARCHITECTURE.md)** | Java | Many small pieces with a clear edge: HTTPS redirect, request collapsing, SLO alerts, DNS discovery |
| **Helm chart** | Kubernetes | Makes ScaleGuard installable on a cluster. [`docs/CLUSTER.md`](CLUSTER.md) explains how nodes find each other |
| **Bot challenge** (proof of work, per route) | Java, security, a little JavaScript | Stops scrapers without a third-party CAPTCHA |
| **OpenID Connect sign-in** for protected routes | Java, OAuth | The [OAuth 2.0 server](OAUTH.md) issues tokens to apps; people can't sign in through it yet |
| **HTTP/2 connection pooling to backends** | Java, Netty | Each HTTP/2 and HTTP/3 stream currently opens its own backend connection |
