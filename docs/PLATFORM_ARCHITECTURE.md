# ScaleGuard as a platform: architecture proposal

**Goal:** one program in front of your applications that **protects** them, **delivers** their traffic and **operates** itself, with
one console, one API and one file to install.

**Status:** a proposal, checked against the code and against how other projects solve the same problems (December 2026). "Built" below
means it is in the current code; everything else isn't built yet. Load balancing, failover and release traffic have their own
document: [Traffic engineering](TRAFFIC_ENGINEERING.md).

## The idea in one paragraph

ScaleGuard already keeps two things most gateways leave to other products: **a hash-chained ledger of every configuration
change** and **a database of every request**. A gateway that knows what changed *and* what happened next can check a change before it goes
live, watch it, and take it back. That is the difference worth building on. A longer feature list is not.

(The ledger is part of the default clustering. Installations on the older shared-PostgreSQL mode don't have it, so the features that need
it would start with the default mode.)

```mermaid
flowchart TB
    subgraph CP [Control plane: may be slow, never in the request path]
        SRC[Providers<br/>console · API · Git · Docker · Kubernetes · DNS] --> REC[Reconciler<br/>validate · diff · approve]
        REC --> LED[(Ledger<br/>every change, hash-chained)]
        LED --> SNAP[Compiler<br/>one immutable snapshot]
        JUDGE[Judge<br/>SLO burn rate · canary · outliers] --> REC
    end
    subgraph DP [Data plane: never blocks]
        IN([Client]) --> TLS[TLS · HTTP/1.1, 2, 3] --> CH[Policy chain<br/>block · limit · authenticate · firewall · transform] --> LB[Balance] --> APP([Your servers])
    end
    SNAP -->|atomic swap| CH
    CH --> LOG[(Request log<br/>DuckDB)]
    LOG --> JUDGE
```

## What only this combination can do

These come first because each joins parts that already exist here, and each would need several products elsewhere.

| Name | What the user gets | How | Reuses | Size |
|---|---|---|---|---|
| **Point-in-time configuration** (event-sourced control plane) | See any past configuration, compare two moments, go back to "yesterday 14:00" | Every ledger entry holds the full row, so replaying entries up to a time rebuilds that state. Going back writes *new* entries; history is never edited | Ledger | Medium |
| **Guarded changes** (automatic rollback on SLO burn) | A change that breaks something undoes itself | After a change, compare the affected routes' error rate and p95 with the 10 minutes before. Clearly worse, with enough requests: undo and alert | Ledger, request log, the assistant's undo, alerts | Medium |
| **Replay-verified releases** | A new version is proven on real traffic before any user sees it | One pipeline: replay recorded requests → shadow live ones → sticky canary → full. Each step has a pass mark | Record & replay, mirroring, planned canary | Medium |
| **Latency waterfall with cause** (built) | "961 ms: gateway 3, connect 8, server 950, of which 400 was garbage collection" | Time stamps at each stage on every request, joined with the Java agent's report | Request log, Java agent | Small |
| **API inventory and drift** | Endpoints that are used but not documented, and documented but unused | Fold real paths into templates (`/orders/{id}`) and compare them with an imported OpenAPI file | Request log | Medium |
| **ScaleGuard as an MCP server** | Any AI assistant can ask about traffic and propose changes | Publish the assistant's existing tools over the Model Context Protocol. Changes still wait for a person | Assistant tools and approvals | Small |

## Foundations to lay first

Without these, each new feature adds its own special case to the request path.

| Name | Today | Proposed | Needed for |
|---|---|---|---|
| **Streaming request pipeline with back-pressure** | HTTP request bodies are collected in memory before they go on, up to 10 MB by default. gRPC and WebSockets already stream | Pass chunks through; collect only when a rule must read the body, up to that rule's limit | Large uploads, lower memory, plugins |
| **Compiled policy chain** | Checks are steps inside one large handler | Each check is a filter with a fixed phase; a route's filters are compiled into an array once, when the configuration changes | API management, transforms, plugins |
| **Immutable configuration snapshot (RCU swap)** | Routes, targets and hosts are separate live collections | Build a complete new snapshot, then swap one reference. A request sees the old configuration or the new one, never a mix | Git, Kubernetes, rollback |
| **Provider interface** | Console, API and self-registration | Every source produces the same model with an owner. A route owned by Git is read-only in the console | Docker, Kubernetes, Git |

## Area by area

### 1. API management
**Built:** OAuth 2.0 server with scopes, client credentials and revocation; rate limits per client and route; header add and remove; routing by header, and by token claim for tokens signed with ScaleGuard's own key.

| Mechanism | How it works | Size |
|---|---|---|
| **JWT validation for any issuer** (built) | Read the issuer's JWKS, cache keys by `kid`, refresh in the background, check signature, issuer, audience and expiry locally | Small |
| **Hashed API keys** | Prefix to find the key, SHA-256 to check it, shown once. Bound to a consumer with its own limits | Small |
| **Calendar quotas** | Daily or monthly counts per consumer in the ledger's store, spent in blocks per node so the hot path stays local | Medium |
| **Contract-first import** | An OpenAPI 3 file creates routes, limits and required scopes, shown as a diff before it applies. Requests can be checked against the schema: report first, then block | Medium |
| **Path and header rewriting** | Compiled templates in the policy chain | Small |

A developer portal comes after these: it has nothing to show without consumers and contracts.

### 2. Security
**Built:** firewall with 21 rules and OWASP Core Rule Set import, IP blocking, login protection with bot check and country rules, request limits.

| Mechanism | How it works | Size |
|---|---|---|
| **Country rules on any route** | Today only for login pages; the lookup already exists | Small |
| **Client certificates (mTLS)** | Per host name: a trusted CA, then the certificate's identity as a header and in rules | Medium |
| **Proof-of-work challenge** | The browser spends a second of CPU for a signed, short-lived pass. No third-party CAPTCHA | Medium |
| **Slow-client defence** | Minimum body rate and header deadline per connection | Small |
| **IP reputation feeds** | Published lists compiled into a prefix trie, refreshed in the background | Small |

A gateway can absorb application-level floods. It can't absorb more traffic than your line carries, so we shouldn't promise "DDoS protection" without saying so.

### 3. Certificates
**Built:** automatic issue and renewal, wildcards by DNS, choice by SNI, expiry alerts, distribution across the cluster, backend verification.

| Mechanism | How it works | Size |
|---|---|---|
| **ACME Renewal Information** (built; [RFC 9773](https://www.rfc-editor.org/rfc/rfc9773.html)) | Ask the CA when to renew instead of a fixed 30 days before expiry. Also renews early when a CA must revoke | Small |
| **HTTPS redirect and HSTS** per route (built) | One switch | Small |
| **TLS policy** | Named levels ("modern", "compatible") for versions and ciphers | Small |
| **Post-quantum key exchange** | X25519MLKEM768 is on by default in [JDK 27](https://openjdk.org/jeps/527). To check with our TLS provider | To be tested |

**Why now:** certificates get shorter. Let's Encrypt's default goes to 64 days in [February 2027 and 45 days in February 2028](https://letsencrypt.org/2025/12/02/from-90-to-45),
and the limit for all public CAs drops to [100 days in March 2027 and 47 in 2029](https://www.digicert.com/blog/tls-certificate-lifetimes-will-officially-reduce-to-47-days).
Renewing by hand stops being practical, which is a reason to switch to a gateway that does it.

### 4. Observability
**Built:** searchable request log with SQL, p50/p95/p99, failure calendar, Prometheus metrics, trace IDs passed on, alerts.

| Mechanism | How it works | Size |
|---|---|---|
| **OpenTelemetry export (OTLP)** | One span per request with the waterfall stages as events, sent in batches in the background, dropped under pressure rather than delayed | Medium |
| **SLOs with multi-window burn-rate alerts** (built) | Alert when the error budget burns 14.4× too fast over both 1 hour and 5 minutes ([Google's method](https://sre.google/workbook/alerting-on-slos/)). Fewer false alarms than a fixed threshold | Small |
| **Tail-based sampling** | Keep every slow or failed trace and a share of the rest | Medium |

### 5. Kubernetes and containers
**Built:** Docker image, self-registration by API.

| Mechanism | How it works | Size |
|---|---|---|
| **Docker discovery** | Watch container events; labels such as `scaleguard.host=shop.example.com` become routes. Containers must opt in | Small |
| **Gateway API controller** | Turn `Gateway`, `HTTPRoute` and `EndpointSlice` into snapshots; publish a [conformance report](https://gateway-api.sigs.k8s.io/guides/implementers-guide/) | Large |

**Why now:** the community Ingress NGINX controller was [retired in March 2026](https://kubernetes.io/blog/2025/11/11/ingress-nginx-retirement/) and gets no more security fixes; the
Kubernetes project recommends moving to the Gateway API. We should implement that and skip the older Ingress annotations.
Start with the core of `HTTPRoute`, not every feature.

### 6. Service discovery
**Built:** authoritative DNS server, self-registration, health checks.

| Mechanism | How it works | Size |
|---|---|---|
| **DNS-based discovery** | Resolve a name on its TTL (A/AAAA, or SRV for ports) into servers, keeping the last good answer if DNS fails | Small |
| **Lease-based registration** | A server must renew every few seconds or it drops out, so crashed servers need no clean-up | Small |
| **Health-aware answers** | Our DNS server returns only the healthy addresses of `orders.internal` | Small |

A full service mesh is not the aim. Consul and Kubernetes do that; we should read from them.

### 7. Identity-aware access
**Built:** SafeExpose tunnels, OAuth tokens for programs, audit of admin sign-ins.

| Mechanism | How it works | Size |
|---|---|---|
| **OpenID Connect sign-in per route** | Off by default. Authorization code flow with PKCE, encrypted session cookie, then the user's name and groups in signed headers to the app | Medium |
| **Expiring share links** | A signed URL opens one tunnel or path for a set time | Small |
| **Roles for the console** | Viewer, operator, admin, checked on the server for every endpoint | Medium |

OpenID Connect covers Google, Microsoft and most company sign-ins. SAML can wait until someone needs it. Applications with their own
sign-in are left alone.

### 8. Releases
See [progressive delivery](TRAFFIC_ENGINEERING.md#2-progressive-delivery-sticky-canary-with-automatic-rollback) and "replay-verified releases" above.

### 9. Configuration as code
**Built:** complete API, backup and restore with preview, the ledger.

| Mechanism | How it works | Size |
|---|---|---|
| **Declarative file with plan and apply** | `scaleguard plan` shows the difference, `apply` makes it so; safe to run twice. The same split as Kong's [decK](https://developer.konghq.com/deck/) | Medium |
| **Git reconciler with drift detection** | Watch a branch, show what differs, then either report or correct it. Secrets stay references, never values | Medium |
| **Policy checks before apply** | Rules such as "no public route without a rate limit" | Small |

A Terraform provider becomes simple once plan and apply exist, and is a good contributor project.

### 10. Edge logic and plugins
**Built:** cloud functions in a sandbox, static sites, webhooks.

| Mechanism | How it works | Size |
|---|---|---|
| **Proxy-Wasm filters** | Plugins in Rust, Go or C++ in a memory-safe sandbox with time and memory limits, using the interface Envoy uses. A [pure-Java host](https://github.com/roastedroot/proxy-wasm-java-host) exists | Large |

Needs the policy chain first.

### 11. Caching and delivery
**Built:** response cache by rule and TTL, last good response when a server fails, compressed static sites.

| Mechanism | How it works | Size |
|---|---|---|
| **Request collapsing** (single-flight, built) | When 1,000 clients miss the same item, one request goes to the server and the rest wait for it | Small |
| **Stale-while-revalidate** ([RFC 5861](https://www.rfc-editor.org/rfc/rfc5861.html)) | Serve the old copy at once and refresh it in the background | Small |
| **Obey the application's `Cache-Control`** | An opt-in mode that follows the HTTP rules instead of our own | Medium |
| **Tag-based purge** | Responses carry tags; purging `product-42` clears every page that used it, on every node | Medium |
| **`Cache-Status` header** ([RFC 9211](https://www.rfc-editor.org/rfc/rfc9211.html)) | Says hit, miss or stale, and why | Small |
| **Compression of proxied responses** | Gzip and Brotli when the server didn't. Off for pages that mix secrets with user input | Small |

A worldwide CDN is locations and contracts, not code. We work well behind one instead.

### 12. AI gateway
**Built:** an assistant that already talks to Claude, ChatGPT and Gemini, with a daily token limit.

| Mechanism | How it works | Size |
|---|---|---|
| **Token budgets** | Limits per team in tokens, not requests: one call can cost 50 tokens or 50,000 | Medium |
| **Provider failover** | The next provider or model when one is slow, limited or down | Medium |
| **Key vault at the edge** | Applications call the gateway; only it holds the provider keys | Small |

[Kong](https://developer.konghq.com/ai-gateway/) and [Envoy AI Gateway](https://aigateway.envoyproxy.io/docs/capabilities/) do this. A small company that wants it without
Kubernetes has fewer choices.

### 13. High availability
**Built:** majority-vote election, split-brain protection, replication, a disaster-recovery site with promotion, backup and restore. A new node
joins and copies everything by itself.

| Mechanism | How it works | Size |
|---|---|---|
| **Connection draining on shutdown** | Report "not ready", stop accepting, finish open requests, then exit | Small |
| **Rolling upgrade** | The master upgrades nodes one at a time and stops at the first unhealthy one | Medium |

### 14. Tenants and governance
**Built:** one administrator, a sign-in audit, and a record of who approved each assistant change.

| Mechanism | How it works | Size |
|---|---|---|
| **Projects as owners** | Every record gets a project; roles, limits and usage reports follow from it | Large |
| **Four-eyes approval** | Chosen changes wait for a second person. The assistant's propose-and-approve flow is the model | Medium |

Roles come first (area 7). Full tenant isolation touches every table and screen, so it should wait for a customer who needs it.

## Order

| Step | Build | Because |
|---|---|---|
| **1. Quick wins** (built) | Latency waterfall · SLO burn-rate alerts · HTTPS redirect and HSTS · ACME renewal information · JWT for any issuer · request collapsing | Each is small and visible, and none needs a foundation |
| **2. Trust every change** | Point-in-time configuration · plan and apply · guarded changes | Our clearest difference, and it makes the later steps safer |
| **3. Foundations** | Snapshot swap · policy chain · streaming bodies | Everything below plugs into them |
| **4. Meet people where they run** | Docker discovery · Gateway API controller | Teams leaving Ingress NGINX are choosing now |
| **5. API management** | API keys · quotas · OpenAPI import · API inventory | Needs the policy chain |
| **6. People and releases** | OpenID Connect sign-in · console roles · replay-verified releases | |
| **Later** | AI gateway · Proxy-Wasm · projects and tenants | When people ask for them |

Session affinity and slow start from [Traffic engineering](TRAFFIC_ENGINEERING.md#planned) would have fitted into step 1 and are still open.

## Rules for every module

1. **Off costs nothing.** A module that isn't used adds no filter, thread or memory.
2. **The request path never waits** for a database, another node or an outside service.
3. **Losing the control plane doesn't stop traffic.** Nodes keep serving their last snapshot.
4. **Everything is in the API first**, then the console.
5. **Existing setups keep working.** New behaviour is chosen, never switched on by an upgrade.
6. **One file to install.** Anything that needs another server stays optional.

## Take part

Most items marked *Small* can be built on their own. Pick one, and say so in
[Discussions](https://github.com/dhaneeshtb/scaleguard/discussions/categories/ideas) before you start. See [CONTRIBUTING](../CONTRIBUTING.md).
