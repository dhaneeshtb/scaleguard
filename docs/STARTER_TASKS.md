# Starter tasks

Real, self-contained jobs, each checked against the code. Set up with `./dev.sh` ([guide](../CONTRIBUTING.md)), then
comment on the task's issue so nobody else starts the same one. No link on a task? [Open an issue](https://github.com/dhaneeshtb/scaleguard/issues/new?template=good_first_issue.md) for it first.
Finished one? Remove its entry in your pull request.

Paths starting with `…/` are under `src/main/java/com/scaleguard/server/`. Tests go in the same package under `src/test/java`;
[`CircuitBreakerTest`](../src/test/java/com/scaleguard/server/http/router/CircuitBreakerTest.java) is a good one to copy.

## An hour or two

| Task | Skills | Start in | Done when |
|---|---|---|---|
| **[Write a "ScaleGuard in front of my app" guide](https://github.com/dhaneeshtb/scaleguard/issues/33)** for an app you already run (Nextcloud, Grafana, Django, …) | Writing | `docs/` | Someone new can follow it from install to a working HTTPS address |

## A day or a weekend

| Task | Skills | Start in | Done when |
|---|---|---|---|
| **[Test passive health checks](https://github.com/dhaneeshtb/scaleguard/issues/42)**, which take failing backends out of rotation | Java | `…/http/router/PassiveHealthManager.java` | Ejection after repeated failures and the return afterwards are covered without long sleeps |
| **[A native Windows start script](https://github.com/dhaneeshtb/scaleguard/issues/44)** | PowerShell | `dev.sh`, `install.sh` | `.\dev.ps1` does what `./dev.sh` does on a clean Windows machine |
| **[Admin UI: show what Docker discovery found](https://github.com/dhaneeshtb/scaleguard/issues/45)** | React, TypeScript | `GET /docker` ([guide](DOCKER.md)), `admin-ui/src/pages/` | A card lists the routes made from labels and the containers that were skipped, and fits a phone screen |
| **[Recognise more devices and browsers in Analytics](https://github.com/dhaneeshtb/scaleguard/issues/46)** | SQL, Java | `…/analytics/Devices.java`, `DevicesTest` | Each new kind has a real User-Agent in the test |
| **[Bot check: let DuckDuckBot through by its published addresses](https://github.com/dhaneeshtb/scaleguard/issues/47)** | Java | `…/analytics/Crawlers.java`, `CrawlersTest` | DuckDuckBot passes from its own addresses and is refused from others |
| **[Assistant: let it propose the AI crawler policy](https://github.com/dhaneeshtb/scaleguard/issues/48)** | Java | `…/assistant/AssistantTools.java`, `ChangesTest` | The assistant shows the policy and proposes changes that apply and undo |
| **[Backlinks: show every linking page of a website](https://github.com/dhaneeshtb/scaleguard/issues/50)** | SQL, React | `…/analytics/SeoAnalytics.java`, `admin-ui/src/pages/traffic/Seo.tsx` | A website's row opens to its linking pages, with a test for the query |

## Bigger, with room to own it

Comment on the issue to agree on the shape first.

| Project | Skills | Why it matters |
|---|---|---|
| **[Country rules on any route](https://github.com/dhaneeshtb/scaleguard/issues/49)** | Java, React | Allow or refuse by country on a whole route; today only login pages can |
| **[Docker discovery: follow Docker's event stream](https://github.com/dhaneeshtb/scaleguard/issues/51)** | Java | A new container reachable in under a second, without polling |
| **[PROXY protocol for raw TCP routes](https://github.com/dhaneeshtb/scaleguard/issues/52)** | Java, Netty | TCP routes behind a layer-4 balancer still see the balancer's address |
| **[Sign-in: rules by group, and the visitor's groups in a header](https://github.com/dhaneeshtb/scaleguard/issues/53)** | Java, OpenID Connect | Teams manage access by group, not by lists of addresses |
| **[Verify signed bots (Web Bot Auth)](https://github.com/dhaneeshtb/scaleguard/issues/54)** | Java, cryptography | How AI agents are starting to prove who they are; names can be copied |
| **[Firewall rules that update themselves](https://github.com/dhaneeshtb/scaleguard/issues/55)** | Java | Protection for a new vulnerability shouldn't wait for someone to import rules |
| **["Under attack" mode](https://github.com/dhaneeshtb/scaleguard/issues/56)** | Java | Turns on the bot check by itself during a flood, and off again after |
| **[Export traces and logs (OpenTelemetry), and security events to a SIEM](https://github.com/dhaneeshtb/scaleguard/issues/57)** | Java | Teams with an observability stack need the logs there |
| **[ScaleGuard as an MCP server](https://github.com/dhaneeshtb/scaleguard/issues/58)** | Java | Outside AI assistants operate ScaleGuard through the same preview, approval and undo |
| **[Admin roles and a separate admin port](https://github.com/dhaneeshtb/scaleguard/issues/59)** | Java, React | One shared password on the public port fails most security reviews |
| **[Helm chart](https://github.com/dhaneeshtb/scaleguard/issues/60)** | Kubernetes | Makes ScaleGuard installable on a cluster. [`docs/CLUSTER.md`](CLUSTER.md) explains how nodes find each other |
| **[Performance-aware routing](PERFORMANCE_ROUTING.md)** | Java and bytecode | Routing by reported load works with any language. Next: the Java agent for WebFlux and Netty |
| **[Traffic engineering](TRAFFIC_ENGINEERING.md)** | Java | Statistical outlier ejection and Peak-EWMA balancing are designed and each mostly touches one tested class |
