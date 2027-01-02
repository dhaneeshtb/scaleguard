# ScaleGuard Admin API

Everything the admin UI does goes through this API, so anything you can click you can also script.
A machine-readable version is in [`openapi.yaml`](openapi.yaml) (OpenAPI 3.0). Import it into Postman,
Insomnia or Swagger UI.

- [Conventions](#conventions)
- [Authentication](#authentication)
- [Routing configuration](#routing-configuration): source systems, target systems, host groups, quick mapping
- [Configuration history, preview and automatic undo](#configuration-history-preview-and-automatic-undo)
- [Backend health](#backend-health)
- [Rate limiting](#rate-limiting)
- [Web application firewall](#web-application-firewall), including [OWASP CRS import and anomaly scoring](#owasp-crs-import-and-anomaly-scoring)
- [Request analytics](#request-analytics): access logs, dashboards and SQL over the built-in DuckDB
- [Cluster](#cluster): multi-node high availability
- [DNS](#dns) and [tunnels](#tunnels)
- [Certificates](#certificates)
- [App security: OAuth 2.0](#app-security-oauth-20): apps, clients, token settings (guide: [OAUTH.md](OAUTH.md))
- [Cloud functions](#cloud-functions): sandboxed Groovy scripts as a route target (guide: [CLOUD_FUNCTIONS.md](CLOUD_FUNCTIONS.md))
- [Async engines and queue events](#async-engines-and-queue-events)
- [Dynamic registration](#dynamic-registration)
- [System settings](#system-settings)
- [Public endpoints](#public-endpoints): health, metrics, stats
- [Protocols: HTTP/2, HTTP/3 and gRPC](#protocols-http2-http3-and-grpc)

## Conventions

| | |
|---|---|
| Base URL | Any ScaleGuard listener, e.g. `http://localhost:8081` or `https://lb.example.com` |
| `?scaleguard=true` | Append to every admin call. It forces the request to the admin API even when the `Host` header matches one of your proxied routes (otherwise the request would be proxied to that route's backend). On a host name with no route it's optional. |
| Body | JSON. Only `POST` bodies are read; `DELETE` takes the id in the path. |
| Auth header | `Authorization: <token>` or `Authorization: Bearer <token>` |
| Errors | Non-2xx with `{"message": "..."}` (DNS uses `{"error": "..."}`). `403` = missing or invalid token. |
| Rate limit | Admin calls are limited to `scaleguard.adminRateLimit` per client IP (default 3000/min, 10 s burst). Over it: `429` with `Retry-After`. |
| CORS | Allowed from any origin on the plain-HTTP listener (the hosted admin UI calls the API cross-origin). |

```bash
SG=http://localhost:8081
TOKEN=$(curl -s -X POST "$SG/signin?scaleguard=true" \
  -d "{\"username\":\"$SCALEGUARD_ADMIN_USER\",\"password\":\"$SCALEGUARD_ADMIN_PASSWORD\"}" | jq -r .token)
curl -s "$SG/backends?scaleguard=true" -H "Authorization: $TOKEN"
```

## Authentication

### `POST /signin`
No auth. Body `{"username": "...", "password": "..."}` → `{"token": "<JWT>"}`.
A wrong user name or password gets `401` with `{"message": "invalid user name or password"}`.
Credentials come from `SCALEGUARD_ADMIN_USER` / `SCALEGUARD_ADMIN_PASSWORD` (or `-DadminUser` / `-DadminPassword`).
Tokens are valid for `scaleguard.tokenTtlHours` (default 168 h = 7 days).

Every sign-in attempt, successful or not, is recorded in the admin audit history (never the password).

### `GET /audit`
Admin sign-in history, newest first. Query: `range` = `24h` | `7d` | `30d` (default) | `90d` | `all`, `outcome` = `success` | `failure` (default both),
`q` = text matched against user, IP, browser and node, `limit` (default 200, max 1000).
→ `{"rows": [{"ts", "user", "ok", "reason", "ip", "userAgent", "node", "city", "region", "country", "country_code", "org"}], "success": n, "failure": n, "keepDays": 365}`.
`reason` on a failure is `Wrong password`, `Unknown user name` or `Malformed sign-in request`. The place fields appear when GeoIP and analytics are on.
Stored in the configuration database (shared by every node on Postgres; per node on SQLite) and kept `scaleguard.adminAuditDays` days (default 365).

## Docker discovery

`GET /docker` (token needed) says what [Docker discovery](DOCKER.md) found: `{"enabled", "checkedAt", "routes": [{"host", "path", "containers", "servers"}], "skipped", "error"?}`.
Off unless ScaleGuard is started with `-Dscaleguard.docker=true`.

## AI assistant

Answers questions about this gateway and proposes changes, including writing and changing [cloud functions](CLOUD_FUNCTIONS.md), using your own Claude, ChatGPT or Gemini key. The model can
look things up by itself; a change runs only through `…/apply`, which an admin calls. All calls need a token.

| Call | What it does |
|---|---|
| `GET /assistant/settings` | `{"configured", "provider", "model", "dailyTokenLimit", "usedToday", "providers": {"anthropic": {"label", "defaultModel", "keyHint"}, …}}`. Only the end of a saved key is ever returned |
| `POST /assistant/settings` | `{"provider": "anthropic"\|"openai"\|"gemini", "model"?, "apiKey"?, "dailyTokenLimit"?}`. A new key or model is tried with one small request before it is saved. `{"removeKey": "openai"}` deletes a key |
| `POST /assistant/code` | `{"instruction", "code", "runs"?}` → `{"code"?, "summary", "error"?, "model"}`: a cloud function's code rewritten as asked, for the function editor. Saves nothing. No `code` when it only answered a question or declined; `error` when its code still doesn't compile |
| `POST /assistant/chat` | `{"message", "conversationId"?, "context"?}` (`context`: one line saying what the admin has open, at most 300 characters) → the conversation, with `"running": true` while it is being answered |
| `GET /assistant/conversations/{id}` | `{"id", "running", "provider", "model", "items": [{"type": "user"\|"assistant"\|"step"\|"error", "text"} or {"type": "change", "change": {"n", "status", "steps", "warnings", "error", "logId"}}]}`. Poll it about once a second while `running` |
| `POST /assistant/conversations/{id}/stop` | Stops after the step in progress |
| `POST /assistant/conversations/{id}/changes/{n}/apply` | Runs a proposed change: all of it or nothing. 409 when the configuration changed since it was proposed, or a step failed (the ones before are taken back) |
| `POST /assistant/conversations/{id}/changes/{n}/cancel` | Declines it |
| `GET /assistant/changes` | Up to 200 changes, newest first: `{"id", "ts", "user", "ip", "node", "request", "steps", "status", "error", "undoneAt", "undoneBy"}` |
| `POST /assistant/changes/{id}/undo` | Puts the old values back; 400 when the same settings were changed again since |

- **Keys** are encrypted (AES-256-GCM) with a key derived from the admin credentials, and every node of a cluster can use
  them. After changing the admin password, enter the AI key again.
- **Limits.** `dailyTokenLimit` (default 2,000,000) counts per node and UTC day; input that Claude re-reads from its cache
  isn't counted. An answer in progress may go slightly over it. Conversations live in the memory of the node that runs
  them and end when it restarts or after a day unused.
- **Change log** is kept in the configuration database for `scaleguard.adminAuditDays` days (default 365); per node on SQLite.
- **Models.** Any model of the provider that supports tools can be entered. Claude Opus 5.6, the default for Claude, needs an
  Anthropic account with the standard 30-day data retention; with zero data retention, enter `claude-opus-5-5`.
- **Outgoing connections** go to `api.anthropic.com`, `api.openai.com` or `generativelanguage.googleapis.com`.
  `-Dscaleguard.assistant.baseUrl=…` sends them to a gateway of your own instead.

## Platform Insights

Every recommendation in one list, most urgent first. Fixed rules look for problems every minute, without AI and at no
cost. When an AI key is saved, a small model adds a likely cause. Nothing changes until an admin applies it. All calls need a token.

| Call | What it does |
|---|---|
| `GET /insights` | `{"checkedAt", "findings": [{"key", "kind": "attack"\|"traffic"\|"server"\|"risk"\|"setup", "severity": 1–3, "title", "detail", "action", "cause", …}], "earlier", "applied", "ai", …}`. Severity 1 is the most urgent. `action` is the button's text; without it there is nothing to apply |
| `POST /insights/check` | `{"range": "24h"\|"7d"\|"30d"}` starts the [AI report](#the-ai-report); poll `GET /insights` until `check.running` is false |
| `POST /insights/plan` | `{"key"}` → the exact change with its warnings and a `plan` id. Changes nothing |
| `POST /insights/apply` | `{"plan"}` runs it: all of it or nothing. 409 when the configuration changed since |
| `POST /insights/undo` | `{"id"}` of an applied change puts the old values back |
| `POST /insights/dismiss` | `{"key"}` hides a finding for a day, setup advice for 30 days. `"hide": false` shows it again |
| `POST /insights/settings` | Changes only what is given: `{"ai", "model", "everyMinutes", "dailyTokens", "dailyCheck"}` |
| `POST /insights/explain` | Asks the AI now; the daily limit still applies |

| Found | When (in the last 10 minutes unless stated) |
|---|---|
| Attacks | A visitor with 20 firewall hits, 30 refused sign-ins or 30 different missing pages; 5 failed admin sign-ins |
| Heavy traffic | One visitor sends at least 3,000 requests, 40% of a route's and 10 times the next one; a route gets 3 times its highest for this hour (needs 3 days of history) |
| Servers | Down, going up and down, or failing requests while the others on the route are fine |
| Failure risks | Memory growing until full, memory or CPU nearly full (both need [load reports](LOAD_REPORTING.md)), routes failing or getting slower, objectives at risk, certificates not renewed |
| Setup | Routes without a firewall, certificate, health check or second server; no global rate limit, alerts or analytics; pages that fail for Google or Bing |

### The AI report

**Run AI insights** on the page (`POST /insights/check`) goes through the stored request log, admin sign-ins, health history and server load of the
last 24 hours, 7 days or 30 days, whenever you ask. `"dailyCheck": true` also runs it once a day over 7 days. The result is `check` in the view:
`{"at", "range", "requests", "summary", "items": [{"severity", "route", "title", "what", "fix", "facts": [1, 4]}], "facts": [{"key", "kind", "severity", "route", "text", "action"}], "capacity": [{"route", "servers", "perHour", "cpu", "memory", "add"}], "quiet", "skipped", "aiError"}`.

| It looks for | Counted over the whole period |
|---|---|
| Attacks | Firewall hits per route and whether they were blocked; addresses that attack, guess passwords or scan slowly over days; sign-in guessing spread over many addresses |
| Refused access | 401 and 403 answers, rate limits, blocks; failed admin sign-ins per address, and whether one got in afterwards |
| Failures | Failed requests per route with their kind and worst hour; the server behind most of them; servers that went down or were taken out |
| Servers to add | Processor and memory of a route's servers (needs [load reports](LOAD_REPORTING.md)), answers that get slower in busy hours, traffic growth, routes with one server. `add` is how many more bring the busiest resource to 60%; `-1` = the servers don't report |

- **Fixes you can approve.** A figure with `action` has a button on the page (`POST /insights/plan` with its `key`, then `apply`), undone under
  "Applied from here": block an attacking address for 24 hours, switch a firewall that only logs to blocking, take a failing server out while
  others are left. Fixed rules offer these, never the AI. Adding servers and anything about admin sign-ins is linked to its page instead.
- **ScaleGuard counts, the AI judges.** Each of the AI's points lists the counted figures it rests on, and one that names none is dropped.
  Without an AI key the report has the figures only.
- **What the AI gets:** the figures with route names, server addresses and firewall rule names. Visitors are "Visitor 1"; their addresses,
  requested paths and browsers are never sent. It has no tools. A block it leads to is the fixed rule's, previewed and applied by an admin.
- **Cost.** One request to the AI per report, about 1,500 to 4,000 tokens, within the daily limit. On one core of an Apple M2 Pro, 30 days
  with 3 million requests took 3 seconds. ScaleGuard can't start servers: it says how many to add, you add them on the Traffic page.
- **Limits.** It sees what the request log kept (the analytics retention), and only the last hour of processor and memory.

- **Effect on speed.** Measured on one core of an Apple M2 Pro with 10 routes: a check took 0.13 s of processor time at 50 requests a second and 0.34 s at 300,
  so 0.2% and 0.6% of one core. Requests don't wait for it, nor for the AI, which runs at its provider.
- **What the AI gets:** the findings as text, with route and server names. Visitors are "Visitor A"; their addresses, requested
  paths and browsers are never sent. It has no tools, so it can't change anything. Setup advice isn't sent.
- **Cost.** It is asked only when something new turns up, at most once every 6 hours (`everyMinutes`, 360; from 15 to 1,440), up to 100,000 tokens a day
  (`dailyTokens`). The default for a Claude key is Claude Haiku 5.5; for ChatGPT and Gemini, enter a small model. `{"ai": false}` turns it off.
- **Never suggested for blocking:** private networks, trusted proxies and exempt addresses. Visitors that say they are a search
  engine are listed without a button.

## Alerts

Messages when something goes wrong and when it is over. Off until a channel is added. All calls need a token and answer
with the same view: `{"channels", "rules", "open", "recent", "analytics"}`.

| Call | What it does |
|---|---|
| `GET /alerts` | Channels with how their last message went (`delivery`: `{"ts", "error"}`), rules, open problems and the last 100 alerts |
| `POST /alerts/channels` | `{"type": "webhook", "name", "secret": "https://…"}` or `{"type": "email", "name", "host", "port": 587, "security": "starttls"\|"ssl"\|"none", "user"?, "secret"?, "from", "to": "a@x.com, b@x.com"}`. Sends a test message and saves the channel only if that worked. With the `id` of a channel it is replaced; leave `secret` out to keep the saved one. At most 10 |
| `POST /alerts/channels/{id}/test` | Sends a test message; 400 says why it failed |
| `DELETE /alerts/channels/{id}` | Removes it |
| `POST /alerts/rules` | Changes only what is given, for example `{"certificate": {"on": true, "days": 14}, "node": {"on": false}}` |

| Rule | Raised when | Limit (default) |
|---|---|---|
| `server` | A server in use fails its health check, or is taken out after failed requests, for a minute | – |
| `pressure` | A server that [reports its load](LOAD_REPORTING.md) has had its processor or memory this full for 5 minutes. Dips shorter than 2 minutes don't end it | `percent` (90, from 50) |
| `certificate` | The certificate an HTTPS route serves expires soon, or has expired. Renewal normally starts well before this, so it means it isn't working | `days` (14) |
| `errors` | This share of a route's requests failed in 5 minutes, out of at least 50. Needs request analytics | `percent` (10) |
| `slo` | A route with an availability objective (`sloTarget`) uses its error budget 14.4 times too fast over both 1 hour and 5 minutes, or 6 times over both 6 hours and 30 minutes, with at least 50 requests and 5 failures. Needs request analytics | the route's `sloTarget` |
| `attack` | This many requests were blocked in 5 minutes by the firewall, rate limits or IP blocks. Needs request analytics | `blocked` (500) |
| `signin` | This many sign-ins to the admin console failed in 10 minutes | `failures` (5) |
| `node` | A cluster node has been unreachable for a minute | – |
| `agent` | A control agent that was connected has not called in for a minute, or a tunnel to one of its applications has no connection | – |
| `undo` | A change was [undone automatically](#configuration-history-preview-and-automatic-undo) in the last hour | – |

- **Messages.** Checked every 30 seconds; everything that changed in a round is one message. A problem counts as over once it
  has been gone for 2 minutes, and is repeated once a day while it lasts. A failed delivery is retried after 15 seconds and a minute.
- **Webhook body:** `{"text", "content", "node", "time", "events": [{"kind": "started"|"ongoing"|"ended", "type", "key", "title", "detail", "since", "ts"}]}`.
  Slack shows `text`, Discord shows `content`.
- **Secrets** (webhook addresses, mail passwords) are encrypted with a key derived from the admin credentials and never returned.
  After changing the admin password, edit each channel and enter its secret again; until then it shows as not delivering.
- **Clusters.** The master checks and sends. Without Postgres, `signin` counts the sign-ins on the master only.
- **What it can't tell you:** that ScaleGuard itself is down when it is the only node. Watch `/healthz` from outside for that.

## Routing configuration

A request is matched to a **source system** (host + port + base path), which points at a **target system**
(load-balancing settings), which spreads traffic over the **host groups** sharing its `groupId` (the backends).

| Method | Path | Description |
|---|---|---|
| `GET` | `/config` | All source systems: `{"sourcesystems": [...]}` |
| `GET` | `/config/{type}` | All records of a type: `{"<type>": [...]}`. `type` = `sourcesystems`, `targetsystems` or `hostgroups` |
| `GET` | `/config/{type}/{id}` | One record, same envelope |
| `POST` | `/config/{type}` | Create (no `id`) or update (with `id`). Updates are partial: fields you leave out keep their values. Returns the saved record, including a generated `id`. |
| `DELETE` | `/config/{type}/{id}` | Delete |
| `POST` | `/config/renewcert/{sourceId}` | Re-issue the route's certificate now |
| `POST` | `/config/quickmapping` | Create a source, target and host group in one call (below) |

Changes take effect immediately; no restart.

### Source system (route)

| Field | Type | Notes |
|---|---|---|
| `id` | string | Generated on create |
| `name` | string | Display name |
| `host` | string | Host name to match, e.g. `api.example.com` |
| `port` | string | Listener port, e.g. `"443"` |
| `scheme` | `http` \| `https` | |
| `basePath` | string | Path prefix to match, default `/` |
| `target` | string | `groupId` of the target system |
| `autoProcure` | boolean | Order a Let's Encrypt certificate automatically |
| `certificateId` | string | Use an existing certificate |
| `async` / `asyncEngine` | boolean / string | Deliver requests through an async engine (Kafka / embedded queue) |
| `secappid` | string | Require an OAuth 2.0 access token issued for this app (see [App security](#app-security-oauth-20)). Requests without one get `401` |
| `oauthScopes` | string | Space-separated scopes the token must carry on this route; otherwise `403 insufficient_scope`. Blank = any valid token |
| `tokenIssuer`, `tokenAudience`, `tokenJwksUrl` | string | Accept access tokens of your own sign-in service on this route ([guide](OAUTH.md#tokens-from-another-issuer)). `tokenAudience` is required with `tokenIssuer`; `tokenJwksUrl` is found automatically when blank. Blank issuer = off |
| `httpsRedirect` | boolean | HTTPS routes, default `false`. Visitors of the same host and path over plain HTTP get `308` to this route, even if an HTTP route matches too. Not for `/.well-known/`, the admin console, or requests that arrive with `X-Forwarded-Proto: https` |
| `hstsDays` | integer | `Strict-Transport-Security: max-age` in days (0–730) on this route's HTTPS answers, unless the backend sends its own. `0` = off (default). Browsers can't be told to forget it over HTTP, so start small |
| `sloTarget` | number | Share of requests that must succeed, in percent (90–99.99). Raises the `slo` [alert](#alerts) when it is at risk. `0` = none (default) |
| `jwtKeylookup`, `headerLookup`, `keyLookupMap` | | Route by JWT claim or header value |
| `tunnel` | boolean | Route served through an SSH tunnel |
| `rateLimit` | integer | Requests/min per client for this route. Omit or `-1` = use the default, `0` = unlimited |
| `http2` | boolean | Default `true`. HTTP/2 for this host: ALPN `h2` on HTTPS (decided per SNI name), h2c on HTTP. nginx `http2 on` |
| `http3` | boolean | Default `true`, HTTPS only. HTTP/3 over QUIC on the same UDP port, advertised with `Alt-Svc`. When off, the QUIC handshake for this name is refused and no `Alt-Svc` is sent. nginx `listen … quic` + `http3 on` |
| `ipAllow` | string | Comma-separated IPs/CIDRs. When set, only these clients may use the route; others get `403` (nginx `allow …; deny all`) |
| `ipDeny` | string | Comma-separated IPs/CIDRs refused on this route (client or connecting peer), in addition to the gateway blocklist (nginx `deny`) |
| `loginGuard` | object | Login protection for apps with their own sign-in: brute-force slow-down, automatic blocks, bot check, country rule and webhook alerts on the login paths. Off unless `loginGuard.enabled` is `true`. Fields and behaviour: [LOGIN_PROTECTION.md](LOGIN_PROTECTION.md) |
| `signIn` | object | Sign-in with an OpenID Connect provider in front of the route, for applications without a login of their own. Off unless `signIn.enabled` is `true`. Fields and behaviour: [SIGN_IN.md](SIGN_IN.md) |
| `crawlers` | object | AI and SEO-tool crawlers this route refuses: `{"aiTraining", "aiSearch", "aiAssistants", "seoTools"}`, each `allow` (default) or `block`. Search engines are never refused. See [BOT_CHECK.md](BOT_CHECK.md#ai-crawlers) |
| `botCheck` | object | Browser check (invisible puzzle or CAPTCHA) for the route or some of its paths. Off unless `botCheck.enabled` is `true`. Fields, and the CAPTCHA keys at `/botcheck`: [BOT_CHECK.md](BOT_CHECK.md) |
| `grpc` | boolean | Default `true` (needs HTTP/2). Proxy `application/grpc` calls end to end over HTTP/2. When off, gRPC calls get status `12 UNIMPLEMENTED`. nginx `grpc_pass` |

A request that arrives over a protocol its route has turned off (e.g. HTTP/2 to a name that shares a connection with
another host) gets `421 Misdirected Request`, which makes clients retry on a fresh connection.

### Target system

| Field | Type | Notes |
|---|---|---|
| `id`, `name` | string | |
| `groupId` | string | Referenced by source systems' `target` |
| `hostGroupId` | string | `groupId` of the host groups (backends) to use |
| `scheme` | `http` \| `https` \| `tcp` | Protocol to the backends. For gRPC, `https` = TLS (ALPN h2), `http` = h2c |
| `basePath` | string | |
| `lbStrategy` | `ROUND_ROBIN` \| `LEAST_CONNECTIONS` \| `WEIGHTED` \| `ACTIVE_STANDBY` \| `LEAST_LOADED` \| `SESSION_AFFINITY` | Default `ROUND_ROBIN`. `LEAST_LOADED` needs [load reports](#load-reports) |
| `affinityKey` | `ip` \| `cookie` \| `header:NAME` | How `SESSION_AFFINITY` recognises a visitor. Default `ip`. See [below](#session-affinity-and-slow-start) |
| `slowStartSeconds` | integer | A new or returning server gets back to its full share over this time (at most 3600). `-1` = off (default). nginx `slow_start` |
| `keepaliveConnections` | integer | Idle connections kept open per server and processor core (at most 1000), reused by HTTP/2 and HTTP/3 clients. Not set or `-1` = the default, 512 (`-Dscaleguard.keepaliveConnections`); `0` = none, every such request opens its own. nginx `keepalive`. See [below](#reusing-server-connections) |
| `enableCache`, `cachedResources` | boolean, list | Response caching (`cachedResources[].ttl` in seconds). `cachedResources[].collapse: true` sends one request to the backend when many clients miss the same item at once; the others wait for its answer, 5 seconds at most, per node |
| `includeHeaders` / `excludeHeaders` | object | Headers to add to / remove from proxied requests |
| `connectTimeoutMs` | integer | Connect timeout per backend. `-1` = default (`scaleguard.connectTimeoutMs`, 5000). nginx `proxy_connect_timeout` |
| `readTimeoutSeconds` | integer | How long a backend that owes a response may stay silent before the client gets `504`. `-1` = default (`scaleguard.readTimeoutSeconds`, 60). nginx `proxy_read_timeout` |
| `retries` | integer | Connect failures retried on another backend. `-1` = default (`scaleguard.connectRetries`, 1), `0` = off. nginx `proxy_next_upstream` |
| `tlsVerify` | boolean | `https` targets: verify the backend certificate against the JVM trust store and the server name. Default `false` (nginx `proxy_ssl_verify off`) |
| `tlsServerName` | string | `https` targets: SNI name sent and verified, instead of each backend's host (nginx `proxy_ssl_name`). Empty = backend host |
| `circuitBreaker` | boolean | Circuit breaker (Hystrix style), see below. Default off |
| `cbErrorPercent`, `cbMinRequests`, `cbWindowSeconds`, `cbOpenSeconds` | integer | Open when ≥ `cbErrorPercent`% (50) of ≥ `cbMinRequests` (20) requests in the last `cbWindowSeconds` (10, ≤ 120) failed; stay open `cbOpenSeconds` (30). `-1` = default |
| `serveLastGood` | boolean | Answer with the last good response for the same request while the circuit is open or the upstream fails. Default off |
| `lastGoodTtlSeconds` | integer | How long a last good response may be served. `-1` = default (86400) |

**Circuit breaker and last good responses.** With `circuitBreaker` on, every upstream answer counts: `5xx`, timeouts,
refused connections and connections closed before answering are failures. When the failure share in the window reaches
`cbErrorPercent` (and at least `cbMinRequests` requests were seen) the circuit **opens**: requests are not sent upstream
for `cbOpenSeconds`. Then one trial request goes through; success closes the circuit, failure opens it again.
With `serveLastGood` on, ScaleGuard keeps the last `2xx` answer per request key and serves it instead of an error — while
the circuit is open, and whenever the upstream fails (circuit on or not). The key is the cache key: method, URI with
query, Host, the matching cache rule's `keyLookupHeaders`, and a checksum of the request body, so different bodies
never share an answer. Every GET/HEAD is covered; for other methods add a cache rule (with `enableCache` off, rules
only select calls for the fallback; with it on they also cache). Fallback answers carry
`X-ScaleGuard-Fallback: circuit-open | upstream-error` and `X-ScaleGuard-Fallback-Age` (seconds). With no stored
answer, an open circuit returns `503` with `Retry-After` and `X-ScaleGuard-Circuit: open`. Answers are kept in the
response cache (in memory, or DuckDB with `cache.backend=duckdb`) and circuit state is per node. Analytics outcomes:
`fallback`, `circuit_open`. State: `GET /backends` → `circuits`; close one now: `POST /backends/circuits/{targetId}/reset`.

Backends receive HTTP/1.1 with keep-alive whatever the client used (HTTP/1.1, HTTP/2 or HTTP/3); gRPC goes to the
backends over HTTP/2 (h2c for `http`, h2 over TLS for `https`) — the nginx `proxy_pass` + `grpc_pass` model. TLS
handshake failures and backends that close before answering return `502` with the reason.

### Session affinity and slow start

With `"lbStrategy": "SESSION_AFFINITY"` the same visitor always gets the same server. `affinityKey` says who is the same visitor:

- `ip`: the client's address. Everyone behind one office or mobile network address shares a server.
- `cookie`: ScaleGuard sets a cookie named `sg_affinity` (random id, `HttpOnly`, `SameSite=Lax`, `Secure` over HTTPS). Use this for
  apps that keep sign-ins in memory. Answers that are cached for everyone never carry it.
- `header:NAME`: requests with the same header value share a server, for example `header:X-Tenant`. Without the header, requests are spread evenly.

When a server goes down only its visitors move, and they come back when it does. A server's `weight` counts. A server with over 1.25
times the average connections (and over 50) is passed over for new connections. gRPC, WebSocket and TCP routes work too, but a
visitor without the cookie can't be given one there.

**Slow start** (`slowStartSeconds`) works with every strategy. A server that was added, switched on, passes its health check again or
is let back in after failing starts at 10% of its usual share and grows to all of it.

### Reusing server connections

An HTTP/1.1 client keeps one connection through ScaleGuard to a server. Over HTTP/2 and HTTP/3 a browser sends many requests at
once; without reuse each would open its own connection to the server and close it again. Up to `keepaliveConnections` (512 unless set) stay open per server
and processor core and serve the next requests, which saves connecting, and the TLS handshake for `https` servers.

When a server closes its connection (its own keep-alive ran out, or it answered with `Connection: close`), the visitor's connection
stays open and their next request opens a new one to the server; only an answer that ends by the server closing still closes the
visitor's. `-Dscaleguard.keepClientOnBackendClose=false` closes the visitor's connection whenever the server's closes, as before.

- Requests with a body, and methods other than `GET`, `HEAD` and `OPTIONS`, always open a new connection: a server may close an idle one just as
  it is used, and only these can safely be sent again. That happens on its own, once.
- Not used for responses that are cached or copied to a mirror with a condition, or for backends that keep state per connection, such as NTLM sign-in: leave it off for those.
- An idle connection is closed after 60 seconds, or when the server closes it. gRPC has had shared connections all along.

### Host group (backend)

An update may leave fields out: they keep their value.

| Field | Type | Notes |
|---|---|---|
| `id` | string | |
| `groupId` | string | Target systems pick backends by this |
| `scheme`, `host`, `port` | string | Backend address |
| `health` | string | Health-check URL polled every `host.health.interval.seconds` (default 10). Any 2xx = healthy |
| `weight` | integer | For `WEIGHTED` (default 1) |
| `type` | `Active` \| `Standby` | For `ACTIVE_STANDBY` |
| `priority` | integer | Lower = preferred within a tier |
| `active` | boolean | Default `true`. `false` = takes no traffic (nginx `down`) |
| `type` | `Active` \| `Standby` | `Standby` servers are backups: used only when no active server can take the request, with any strategy (nginx `backup`) |
| `maxConns` | integer | Max open connections from ScaleGuard to this server; when reached, requests go elsewhere (or `503` if all are full). `0`/`-1` = unlimited. nginx `max_conns` |
| `maxFails` | integer | Failed requests in a row before passive health checking ejects this server. `-1` = the [Backend health](#backend-health) setting. nginx `max_fails` |
| `failTimeoutSeconds` | integer | First ejection length for this server (doubles on repeats). `-1` = the Backend health setting. nginx `fail_timeout` |

```bash
curl -s -X POST "$SG/config/hostgroups?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"groupId":"orders-hosts","scheme":"http","host":"10.0.0.11","port":"8080","health":"http://10.0.0.11:8080/health"}'
curl -s -X POST "$SG/config/targetsystems?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"groupId":"orders","name":"Orders API","scheme":"http","hostGroupId":"orders-hosts","lbStrategy":"LEAST_CONNECTIONS"}'
curl -s -X POST "$SG/config/sourcesystems?scaleguard=true" -H "Authorization: $TOKEN" \
  -d '{"name":"orders","host":"orders.example.com","port":"443","scheme":"https","basePath":"/","target":"orders","autoProcure":true}'
```

### Quick mapping

`POST /config/quickmapping` with `{"sourceURL": "https://app.example.com", "targets": ["http://10.0.0.5:3000", "http://10.0.0.6:3000"], "name": "app", "tunnel": false}`
creates host groups `h-<name>`, target `t-<name>` and source `s-<name>`. Fails if the name is taken.

## Configuration history, preview and automatic undo

Console: **Configuration history**. Covers routes, targets, servers, DNS records, cloud functions, apps, clients, async engines and
settings. Certificates, hosted sites, sign-in keys and tokens don't go back in time. History comes from the
[configuration ledger](#cluster), so it isn't kept with a shared PostgreSQL database; the file works everywhere.

| Endpoint | What it does |
|---|---|
| `GET /history?before=` | Changes, newest first: `{"available", "since", "changes": [{"to", "before", "ts", "node", "items": [change]}], "next"?}`. Pass `next` as `before` for older ones |
| `GET /history/file` | `{"routes": […], "targets": […], "servers": […]}`, the same objects as in [Routing configuration](#routing-configuration) |
| `POST /history/plan` | What would change → `{"plan": "<id>", "changes": [change]}`. Nothing is changed |
| `POST /history/apply` | The same body; makes the change. With `"plan": "<id>"` it answers `409` if the result would no longer be what was previewed |
| `GET`, `POST /history/guard` | Automatic undo: `{"enabled": true}` → `{"enabled", "unavailable", "undone": [{"ts", "route", "reason", "changes"}]}` |

A **change** is `{"table", "key", "name", "action": "create"|"update"|"delete", "fields": [{"field", "before", "after"}]}`. Field values
are given for routes, targets and servers only, with secrets hidden.

The body of `plan` and `apply` is one of:

- `{"to": <before or to of a change>}`: the whole configuration as it was then.
- `{"to": …, "rows": [{"table", "key"}]}`: only these, to undo one change.
- `{"file": {…}}`: match this file. A section it leaves out is not touched; **in a section it has, whatever isn't listed is removed**.
  Items without an `id` are matched by host, port and path (routes), `groupId` (targets) or group, host and port (servers).
  Applying the same file twice changes nothing the second time. Unknown fields and routes without their target are refused.

All rows are written in one transaction, on every node, and recorded as a new change, so going back can itself be undone.

```bash
curl -s "$SG/history/file?scaleguard=true" -H "Authorization: $TOKEN" > sg.json          # edit it, then
jq '{file: .}' sg.json | curl -s -X POST "$SG/history/plan?scaleguard=true" -H "Authorization: $TOKEN" -d @-
jq '{file: .}' sg.json | curl -s -X POST "$SG/history/apply?scaleguard=true" -H "Authorization: $TOKEN" -d @-
```

The file can hold header values such as API keys: treat it as a secret.

**Automatic undo** is off until you turn it on and needs request analytics. After a route, its target or its servers change, the master
compares that route's requests with the 10 minutes before. With at least 50 requests on both sides it takes the change back when at
least 5 requests failed and the failure rate rose by 5 points and doubled, or when the 95th percentile tripled and rose by 500 ms.
Changes less than a minute apart count as one and are taken back together. It stops watching after 10 minutes, and never judges
its own undo. Rate limits and firewall rules aren't watched. The `undo` [alert](#alerts) tells you.

## Backend health

ScaleGuard polls each backend's `health` URL (active checks) and watches real requests (passive checks).
After `consecutiveFailures` failed requests in a row a backend is **ejected**. A failed request is a
connection error or reset, a status in `failureStatuses`, or gRPC `UNAVAILABLE`. An ejected backend gets no
traffic for `baseEjectionSeconds`, doubling on each repeat up to `maxEjectionSeconds`. If every backend of a
target is ejected, they are used anyway (panic mode). A failed connect is retried once on another backend.

| Method | Path | Description |
|---|---|---|
| `GET` | `/backends` | Settings, summary and per-host state |
| `POST` | `/backends/settings` | Update settings (partial) |
| `POST` | `/backends/{hostId}/reset` | Put an ejected host back into rotation now |
| `POST` | `/backends/{hostId}/profile` | Record a [Java profile](LOAD_REPORTING.md#record-a-profile-from-the-console) of the server: `{"port": 9911, "secret": "…", "seconds": 30}` (1 to 60). Answers with the `.jfr` file when it is done |

```json
POST /backends/settings
{"enabled": true, "consecutiveFailures": 5, "baseEjectionSeconds": 10, "maxEjectionSeconds": 300, "failureStatuses": "502,503,504"}
```

`GET /backends` → `{"settings": {...}, "summary": {"hosts": 2, "ejected": 1, "down": 0}, "hosts": [ ... ]}`. Each host has:
`id`, `groupId`, `address`, `healthUrl`, `targets`, `state` (`healthy` | `probing` | `ejected` | `down`),
`activeCheck` (`none` | `passing` | `failing`), `ejectedForSeconds`, `ejections`, `totalEjections`,
`consecutiveFailures`, `requests`, `failures`, `lastFailure`, `lastFailureAt` (epoch ms) and `activeConnections`.
`probing` means the ejection has ended and the host is back in rotation, but one more failure ejects it again.
`load`, `cpu`, `memory` and `gcPause` (time paused for garbage collection) are percentages from the server's own
[load reports](#load-reports), and `lockWait` is the number of threads waiting for locks. Each is `null` without a recent report.
The [Java agent](LOAD_REPORTING.md) sends the last two.
`circuits` lists targets with a circuit breaker: `targetId`, `name`, `state` (`closed` | `open` | `half_open`),
`requests`, `failures`, `errorPercent` (current window), `retryInSeconds`, `opens`, `shortCircuited`, `serveLastGood`
and `settings`. `POST /backends/circuits/{targetId}/reset` closes a circuit now.

### Load reports

How to set up your servers: [LOAD_REPORTING.md](LOAD_REPORTING.md).

A backend can say how busy it is in a response header, the text form of ORCA that Envoy and Google Cloud also use:

```
endpoint-load-metrics: TEXT cpu_utilization=0.42, mem_utilization=0.61
```

- Values are shares from 0 to 1. `cpu` and `mem` are accepted as short names. `application_utilization`, when sent, is used
  instead of CPU. Memory only counts from 0.9 up. `named_metrics.gc_pause` (a share) and
  `named_metrics.lock_wait` (waiting threads) are shown but not used for routing. Anything else is ignored.
- Targets with `"lbStrategy": "LEAST_LOADED"` send more requests to servers with more room. A server's report counts for
  10 seconds; when either of the two servers compared has none, open connections decide.
- With `LEAST_LOADED`, a client connection that is kept open can move to a less busy server between two requests, so don't use
  it for backends that keep state per connection, such as NTLM sign-in.
- The header is removed from responses of `LEAST_LOADED` targets. Other targets pass it on, as before.

## Rate limiting

Token bucket per client IP per route. A client over the limit gets `429` with `Retry-After`; gRPC calls get status `8 RESOURCE_EXHAUSTED`.

| Method | Path | Description |
|---|---|---|
| `GET` | `/ratelimit` | `{"settings", "stats", "routes"}` |
| `POST` | `/ratelimit` | Update settings (partial) |

```json
POST /ratelimit
{"enabled": true, "perMinute": 6000, "burstSeconds": 10, "trustedProxies": "127.0.0.0/8,::1/128,10.0.0.0/8"}
```

- `perMinute`: 1 to 10,000,000. `burstSeconds`: 1 to 3600. A client can send `perMinute / 60 × burstSeconds` requests at once (at least 10).
- `trustedProxies`: comma-separated IPs or CIDRs. `X-Forwarded-For` is only believed from these peers.
- Per-route overrides: set `rateLimit` on the source system.
- `clusterMode` (only matters in a [cluster](#cluster)): `shared` (default) — one budget for the whole cluster, nodes exchange per-client spend every 500 ms;
  `strict` — one budget that is never exceeded: every 100 ms (`scaleguard.cluster.strictRateSyncMs`) each node takes a slice of the
  client's remaining tokens in proportion to where its requests arrive; a client that moves node may be refused for up to ~100 ms;
  `divided` — each node allows `limit ÷ live nodes`; `local` — each node counts on its own.
- `stats`: `allowed`, `rejected`, `trackedClients`, `limitedClients[]` (`client`, `route`, `rejected`, `limitPerMinute`, `lastRejectedSecondsAgo`).

### Blocked and exempt addresses

Gateway-wide IP access lists (IPv4/IPv6 addresses and CIDR ranges), shared by all routes and cluster nodes.

| Method | Path | Description |
|---|---|---|
| `POST` | `/ratelimit/protect` | Protection against floods; only what is given changes, everything is off by default: `{"autoBlock", "strikes" (30), "windowSeconds" (60), "blockSeconds" (300), "maxBlockSeconds" (86400), "slowClients", "headerSeconds" (30), "bodySeconds" (60), "maxConnsPerIp" (0 = no cap), "maxConns" (0 = no limit, all addresses together), "idleSeconds" (0 = never; a connection with no request under way and none being answered is closed after this long)}`. `autoBlock`: an address refused `strikes` times within the window (rate limit or firewall) goes on the blocked list for `blockSeconds`, doubling each time up to the maximum; never an exempt address or a trusted proxy. `slowClients`: a connection whose request headers take longer than `headerSeconds`, or whose body pauses longer than `bodySeconds`, is closed (HTTP/1.1 only). `GET /ratelimit` returns the settings and counters under `protect` |
| `POST` | `/ratelimit/feeds` | Reputation lists: `{"name", "url", "hours"? (24), "on"? (true)}` adds a published list of attacking addresses (plain text, one IPv4 address or CIDR range per line), or changes one by its `url`: only what is given changes, so `{"url", "on": false}` switches a list off (kept with its saved copy, not fetched, not used) and `{"url", "hours": 6}` changes how often it is fetched. An address on a list is refused with 403 on its first request (routed traffic only; never an exempt address or a trusted proxy; private and reserved ranges in a list are ignored). `POST /ratelimit/feeds/remove` `{"url"}`, `POST /ratelimit/feeds/refresh` (`{"url"}` for one list, empty for all). `GET /ratelimit/feeds/entries?url=&q=&limit=` shows what is in a list (`matched`, `entries`; `q` filters), `GET /ratelimit/feeds/check?ip=` says which lists an address is on and whether it is refused. None is set by default. `GET /ratelimit` returns them under `feeds`: `lists` (`on`, `hours`, `entries`, `skipped`, `fetchedAt`, `nextFetch`, `refused`, `error`), `ranges`, `refused`. Each node fetches for itself and keeps the last good copy on disk |
| `POST` | `/ratelimit/access` | Add entries: `{"list": "blocked" \| "exempt", "values": "203.0.113.7, 198.51.100.0/24", "note": "…", "ttlSeconds": 3600}` |
| `POST` | `/ratelimit/access/remove` | Remove one: `{"list": "blocked" \| "exempt", "value": "198.51.100.0/24"}` |

- **blocked**: refused with `403` (gRPC `7 PERMISSION_DENIED`, analytics outcome `ip_blocked`). Matched against the real client
  address *and* the connecting peer, so a proxy or CDN edge can be blocked as a whole. Like nginx `deny`.
- **exempt**: never rate limited. Matched against the real client address only (X-Forwarded-For counts only from trusted proxies).
- `values` takes several entries separated by commas, spaces or new lines; anything that isn't an IP/CIDR → `400` listing it.
  `ttlSeconds` > 0 makes a temporary entry that expires by itself; `0` = permanent. Re-adding an entry replaces it.
- Applies to proxied traffic (HTTP/1.1, HTTP/2, HTTP/3, gRPC), not the admin API, so you can't lock yourself out.
- `GET /ratelimit` returns them under `access`: `{"blocked": [{"value", "note", "addedAt", "expiresAt"}], "exempt": [...],
  "blockedRequests", "recentlyBlocked": [{"client", "requests", "lastSecondsAgo"}]}`.
- Per route: `ipAllow` / `ipDeny` on the source system (below).

## Web application firewall

21 built-in rules (SQL injection, XSS, path traversal, command injection, SSRF, Log4Shell, scanners, …) plus your
own regex rules. The WAF is off per route until you enable it. Blocked HTTP requests get `403` with an
`X-ScaleGuard-Incident` header; blocked gRPC calls get status `7 PERMISSION_DENIED`.

| Method | Path | Description |
|---|---|---|
| `GET` | `/waf` | `{"rules", "routes", "stats", "events"}`: all rules with hit counts, each route's policy, totals, recent events |
| `POST` | `/waf/policy/{sourceId}` | Save a route's policy |
| `POST` | `/waf/rules` | Create or update a custom rule |
| `DELETE` | `/waf/rules/{id}` | Delete a custom rule |
| `POST` | `/waf/test` | Dry-run a request against a policy |

Policy:
```json
{"enabled": true, "mode": "block", "inspectBody": true, "maxBodyBytes": 65536,
 "rules": {"sqli-union": {"enabled": true, "action": "block"}, "scanner-ua": {"enabled": false}}}
```
`mode`: `block` (enforce) or `detect` (log only). `rules` holds per-rule overrides; rules not listed use their defaults.
`action` per rule: `block` or `log`.

Custom rule:
```json
{"id": "no-internal", "name": "Block /internal", "description": "Internal endpoints",
 "pattern": "^/internal/", "targets": ["PATH"], "action": "BLOCK"}
```
`targets`: any of `PATH`, `QUERY`, `HEADERS`, `USER_AGENT`, `BODY`. Patterns are Java regexes matched against
normalised input (URL-decoded up to 3 times, HTML entities decoded, SQL comments removed). Invalid regexes → `400`.

Test:
```json
POST /waf/test
{"sourceId": "s1", "uri": "/search?q=' OR '1'='1", "headers": {"User-Agent": "curl/8"}, "body": null}
→ {"blocked": true, "matches": [{"ruleId": "sqli-tautology", ...}]}
```
Pass `"policy": {...}` instead of `sourceId` to test an unsaved policy. The response also has `score` (the anomaly score in `anomaly` mode).

### OWASP CRS import and anomaly scoring

Import the [OWASP Core Rule Set](https://coreruleset.org/) (or any ModSecurity `SecRule` files) and score requests
the way CRS does: every matching rule adds its severity (critical 5, error 4, warning 3, notice 2) and the request is
blocked once the total reaches the route's threshold.

| Method | Path | Description |
|---|---|---|
| `POST` | `/waf/rulesets` | Import (or replace) a rule set |
| `DELETE` | `/waf/rulesets/{name}` | Delete a rule set; routes using it stop using it |

```json
POST /waf/rulesets
{"name": "crs-4", "files": {"REQUEST-942-APPLICATION-ATTACK-SQLI.conf": "<file contents>", "sql-errors.data": "<file contents>"}}
→ {"imported": 189, "byParanoia": {"1": 120, ...}, "byCategory": {...}, "skipped": {"libinjection operator": 6, ...}, "examples": [...], "waf": {...}}
```
Upload the `REQUEST-9xx-*.conf` files plus the `.data` files they reference with `@pmFromFile`. Supported operators:
`@rx`, `@pm`, `@pmFromFile`, `@contains`, `@beginsWith`, `@endsWith`, `@streq`. Rules using other operators
(libinjection, negations, IP matching), file uploads or multipart bodies are skipped and counted in `skipped`.
Imported patterns run with a per-match time budget (`scaleguard.waf.matchBudgetMicros`, default 20000) so a slow
regex can't stall the proxy.

Policy fields for scoring:
```json
{"enabled": true, "mode": "anomaly", "anomalyThreshold": 5, "paranoiaLevel": 1, "ruleSets": ["crs-4"], ...}
```
- `mode`: `block` (any blocking rule blocks), `anomaly` (sum severities, block at `anomalyThreshold`) or `detect` (log only).
- `paranoiaLevel` 1–4: imported rules above this level don't run. Level 1 is safe for most sites; 2+ needs tuning.
- `ruleSets`: imported sets enabled on this route, on top of the built-in and custom rules.

## Request analytics

Every proxied request (HTTP/1.1, HTTP/2, HTTP/3 and gRPC) is written to an embedded DuckDB database on the node
(`scaleguard.analytics.path`, default `~/.scaleguard/analytics.duckdb`), off the request path. Admin and health
calls aren't recorded. Responses carry an `X-Trace-Id` header (the W3C `traceparent` trace id, kept from the client
if it sent one) so a request can be found in the log. Disable with `-Dscaleguard.analytics=false`.

| Method | Path | Description |
|---|---|---|
| `GET` | `/analytics/summary` | Totals, time series and top lists for the dashboard, and `devices`, `platforms` (Android, iPhone, iPad, Windows, macOS, …) and `browsers`: `[{"name", "requests", "visitors"}]`, read from each request's User-Agent and counted per visitor address. Crawlers and scripts are kinds of device and have no platform or browser |
| `GET` | `/analytics/logs` | Access log rows, newest first, with filters and paging |
| `GET` | `/analytics/export` | The same rows as CSV or NDJSON (up to 100,000) |
| `POST` | `/analytics/query` | Read-only SQL over the `access_log` view |
| `GET`/`POST` | `/analytics/settings` | `{"enabled", "retentionDays"}` plus storage `status`, this `node` and cluster `replication` status |
| `GET`/`POST` | `/analytics/geoip` | IP location: `{"enabled", "provider", "apiKey", "dailyLimit"}`. Services: `ipgeolocation`, `ipinfo`, `ipapico`, `ipapicom` (no key needed), `ipstack`, `ip2location`, `maxmind-geolite`, `maxmind-geoip2` (key = `accountId:licenseKey`). Each public IP is looked up once and kept in the analytics table `ip_geo`; private addresses are never sent. The key is never returned, only `apiKeyHint` |
| `GET` | `/analytics/geo?range=24h` | Requests per located place (`lat`, `lon`, city, country, counts, top `hosts`, `apis`, `topIps`, `orgs`) for the visitor map |
| `GET` | `/analytics/seo?range=24h` | The SEO & AEO report for routes with `seo` on (`route`, `platform` and `goals` narrow it): `totals`, `platforms` (with `crawlBytes`, the data served to each platform's crawlers), `content`, `bots`, `leads`, and `backlinks`: `[{"domain", "visits", "visitors", "readOn", "pages", "topPage", "linkingPages", "topFrom", "lastSeen", "prevVisits", "pageRows"}]` (`pageRows`: every linking page of that website, `[{"page", "host", "landing", "visits", "visitors", "lastSeen"}]`, 1000 in all), the other websites people arrived from. `readOn` = visitors who opened a second page; `topFrom` is the linking page without its query string. Search engines, AI assistants and your own hosts are not backlinks. A referrer can be made up |
| `GET` | `/analytics/crawlers` | Every crawler ScaleGuard recognises: `{"crawlers": [{"name", "category", "owner"}]}` |
| `GET` | `/analytics/replicate` | Used by other cluster nodes: rows of `origin` (default this node) after `after` (seq), up to `limit` (≤ 50,000), plus this node's `cursors` per origin |

Common query parameters: `range` (`15m`, `1h`, `6h`, `24h`, `7d`, `30d`), `route` (source system id) and `node`.

**In a cluster every node has every node's requests, and they flow through the master.** Each node writes the
requests it served to its own DuckDB file and numbers them. Every 2 s (`scaleguard.analytics.replicateMs`):
- the **master** copies each other node's new rows (`GET /analytics/replicate?origin=<node>&after=<seq>` on that node);
- every **other node** copies all nodes' rows from the master alone (`origin=<each node>` on the master), so a request
  served anywhere reaches every node in about two copy intervals;
- while no master is elected, nodes copy straight from each other so no node goes dark.

No extra database is involved.
- A node that was offline, or joins later, catches up by itself, back-filling up to the retention window.
- Requests are never counted twice.
- `node=<name>` filters to the requests that node served, including nodes that have since left.
- `GET /analytics/settings` → `replication` shows the `master`, the `route` this node copies by, each origin's rows
  copied, `via` (the master or the node itself), how far behind it is, the last copy and any error.
- `-Dscaleguard.analytics.replicate=false` turns it off. Each node then keeps only its own log, and `node=<name>` is
  forwarded to that node instead.
- Every node stores the whole cluster's rows, so a node's analytics write load grows with the cluster's total traffic.

- `summary` → `totals` (`requests`, `rps`, `errors4xx`, `errors5xx`, `wafBlocked`, `rateLimited`, `clients`, `bytesIn`, `bytesOut`, `avgMs`, `p50`, `p95`, `p99`),
  `series` (per-bucket counts and latency), `routes`, `paths`, `clients`, `backends`, `statuses`, `outcomes`, `protocols`, `wafRules`, `status`.
- `logs` filters: `status` (`2xx`…`5xx` or an exact code), `outcome` (`proxied`, `rate_limited`, `waf_blocked`, `auth_denied`, `no_backend`, `error`, `cancelled`, `fallback`, `circuit_open`),
  `ip`, `method`, `trace`, `q` (text in path or query), `limit` (≤ 500), `before` (cursor from `next`). → `{"rows": [...], "next": <cursor|null>}`.
- `export`: add `format=csv` or `format=ndjson`.

```json
POST /analytics/query
{"sql": "SELECT path, count(*) AS n, quantile_cont(duration_ms, 0.95) AS p95 FROM access_log WHERE ts > now() - INTERVAL 1 HOUR GROUP BY 1 ORDER BY n DESC LIMIT 10"}
→ {"columns": ["path", "n", "p95"], "rows": [["/api/orders", 5123, 41.7], ...], "truncated": false, "ms": 12}
```
Only one read statement (`SELECT`, `WITH`, `FROM`, `SUMMARIZE`, `DESCRIBE`, `PIVOT`) is allowed; it runs in a
transaction that is always rolled back, with file access disabled, a 15 s timeout and at most 1,000 rows.
Columns: `ts` (UTC), `trace_id`, `client_ip`, `method`, `host`, `path`, `query`, `protocol`, `route_id`, `route_name`,
`backend`, `status`, `grpc_status`, `bytes_in`, `bytes_out`, `duration_ms`, `outcome`, `waf_rule`, `user_agent`, `referer`, `tls`, `node`,
and where the time went for requests a backend answered (else empty): `gateway_ms` (ScaleGuard's own checks), `connect_ms`
(new backend connection with TLS, 0 when one was reused), `server_ms` (until the backend's answer began); the rest of
`duration_ms` is passing the answer on. `server_gc` is the share of time (0–1) the backend's JVM was paused for garbage
collection, from its [load report](LOAD_REPORTING.md).

## Traffic record & replay (migrations)

Record the real API traffic a route gets — full request and the backend's response — and replay it against another
server (the system you are migrating to), comparing every answer. Recordings live in the analytics DuckDB (tables
`traffic_recordings`, `traffic_captures`, `traffic_replays`, `traffic_replay_results`, also readable from
`POST /analytics/query`), so `-Dscaleguard.analytics=false` turns this off too. Access-log retention does not apply:
a recording stays until deleted. Recording is per node: a node records the traffic it proxies.

| Method | Path | Description |
|---|---|---|
Two server settings: `-Dscaleguard.traffic.retentionDays=N` removes the stored requests of stopped recordings after N days (default 0: kept until the recording is deleted), and `-Dscaleguard.traffic.replayTargets=host,host:port` limits where recorded requests may be sent (default: anywhere).

| `GET` | `/traffic` | Recordings (with `captures` counts), the last 50 replays, recorder stats (`active`, `queuedBytes`, `dropped`) |
| `POST` | `/traffic/recordings` | Start: `{"name", "routeId"?, "pattern"? (regex on the path), "methods"? ("GET,POST"), "redact"? (true stores `[redacted]` for the values of credential headers such as Authorization and Cookie, and of query, form and JSON fields named like a password, token, secret or key; default false), "maxBodyBytes"? (default 1 MiB, ≤ 16 MiB), "maxRequests"? (default 100,000; 0 = no limit)}` → `{"id"}` |
| `POST` | `/traffic/recordings/{id}/stop` | Stop recording (it also stops by itself at `maxRequests`) |
| `DELETE` | `/traffic/recordings/{id}` | Delete it with its captures and replays |
| `GET` | `/traffic/recordings/{id}/captures` | Captured exchanges, oldest first after `after` (seq), or newest first with `order=desc` before `before` (seq); `limit` (≤ 500). Bodies as text, or `{"base64"}` when not UTF-8. Filters: `q` (text in the path), `client` (an IP prefix, or part of a city, region or country name, or a country code), `method`, `status` (`404` or `5xx`). `summary=true` leaves out headers and bodies (adds `req_bytes`, `resp_bytes`); `count=true` returns `{"total"}` instead |
| `GET` | `/traffic/recordings/{id}/captures/{seq}` | One captured exchange in full. Like every capture row it carries the client: `client_ip`, and `city`, `region`, `country`, `country_code`, `org`, `lat`, `lon` once IP location has placed it |
| `POST` | `/traffic/recordings/{id}/captures/{seq}/send` | Send one captured request to `target` (`http(s)://host:port`), as recorded or edited (`method`, `uri`, `headers` as `[[name, value]]`, `body` as text; `timeoutSeconds`). Returns the response (`status`, `headers`, `body`, `durationMs`), `matches` and `comparison` against the recorded response, or `error` |
| `POST` | `/traffic/replays` | Replay: `{"recordingId", "target": "http://new:8080", "concurrency"? (4, ≤ 64), "ignoreFields"? ["id","updatedAt"], "setHeaders"? {"Authorization": "Bearer …"}, "methods"? ("GET"), "timeoutSeconds"? (30)}` → `{"id", "requests"}` |
| `GET` | `/traffic/replays/{id}` | Totals (`state`, `total`, `matched`, `mismatched`, `errors`) and `results`: `result` (`match`/`mismatch`/`error`), `after`, `limit` (≤ 500) |
| `POST` | `/traffic/replays/{id}/cancel` | Stop a running replay |

- What is recorded: proxied HTTP/1.1, HTTP/2 and HTTP/3 requests that the backend answered (not gRPC, WebSockets,
  cached answers, or requests ScaleGuard itself refused). Headers are the client's own, before ScaleGuard adds
  `X-Forwarded-*`; the response is the backend's, before redirect rewriting.
- Bodies above `maxBodyBytes` are cut: a request cut that way isn't replayed (`error`), a response cut that way is
  compared on status only. If the database can't keep up, captures are dropped and counted (`dropped`), never slowing traffic.
- Comparison: status first, then the body — equal bytes, or equal as JSON after removing `ignoreFields` at any depth
  (gzip is decompressed). A mismatch says where: `status 200 → 404`, `JSON differs at $.items[0].price`, or
  `body differs`. The new server's headers and body (first 64 KB) are kept for mismatches.
- Replays send each request in recorded order to `target` + the original path and query, with the recorded headers
  (minus `Host`, `Content-Length` and hop-by-hop headers) and `setHeaders` on top. Redirects aren't followed.
  **Replays send writes (POST/PUT/DELETE) too**: point them at a test copy, or limit with `"methods": "GET"`.

```bash
curl -XPOST "$SG/traffic/recordings?scaleguard=true" -H "Authorization: $TOKEN" -d '{"name":"orders api","routeId":"s1","pattern":"^/api/"}'
curl -XPOST "$SG/traffic/replays?scaleguard=true" -H "Authorization: $TOKEN" \
     -d '{"recordingId":"9a84d1c0","target":"http://new-orders:8080","ignoreFields":["id","createdAt"]}'
curl "$SG/traffic/replays/0e9fb4dc?scaleguard=true&result=mismatch" -H "Authorization: $TOKEN"
```

## Request mirroring (keep two systems in sync)

Built in, like Envoy's `request_mirror_policies`, with store-and-forward on top. A target's `mirrors` list sends a copy
of each request it proxies to other systems; clients only ever get the primary's answer. Set mirrors in the target
editor (**Mirroring** section) or in the target JSON, and watch delivery on the **Mirroring** page.

```json
"mirrors": [
  { "name": "new-system", "target": "t-backup", "durable": true, "methods": "POST,PUT,PATCH,DELETE" },
  { "name": "shadow", "url": "http://canary:8080", "pattern": "^/api/", "percent": 10 }
]
```

| Field | Default | Meaning |
|---|---|---|
| `name` | required | Unique per target. |
| `target` | — | An existing target's id instead of `url`: each copy goes to that target's best healthy host (its scheme, port and base path), so its health checks and load balancing apply. If it has no available host, durable copies wait and direct ones count as failed. A target never mirrors to itself. |
| `url` | required | Base URL; the request's path and query are appended. |
| `methods` | all | Comma-separated methods to mirror. |
| `pattern` | all | Regex on the path. |
| `percent` | 100 | Share of matching requests mirrored. |
| `onPrimary` | `accepted` | Which of the primary's answers get a copy: `success` (2xx only: a pure backup that never gets a write the primary didn't commit), `accepted` (below 400) or `any`. Requests the primary never served (blocked, cached, circuit open) are never mirrored. Applies to every mode: a sync/strict mirror is skipped too, and the client gets the primary's answer. Legacy `onlyIfPrimaryOk: false` means `any`. |
| `durable` | false | `false`: fire and forget (at most `scaleguard.mirror.maxInFlight`, 512, per mirror in flight; the rest are dropped and counted). `true`: copies are stored in the analytics DuckDB (`mirror_queue`) and delivered one at a time in arrival order. 2xx/3xx = delivered and removed. 4xx = rejected, kept for inspection, delivery goes on. 5xx, 408, 429 and connection errors are retried with backoff (up to 30 s) and hold the queue, so order is kept and a system that is down catches up when it's back. Survives restarts (at-least-once). |
| `mode` | `async` | When the client gets its answer (active/backup): `async` = right after the primary answers; the backup is sent in the background and its failures never reach the client. `sync` = the answer waits for the backup, but a backup failure is ignored (counted; a durable mirror queues the failed copy for retry). `strict` = the answer waits for the backup, and a backup failure (error, timeout, 5xx, or 4xx where the primary succeeded) turns the answer into `502` with `X-ScaleGuard-Mirror-Failed: <name>: <reason>`. The primary has already handled the request then, so clients should only retry idempotent requests. A paused mirror never holds or fails clients. |
| `transport` | `embedded` | Durable copies go through `embedded` (this node's DuckDB queue) or `kafka`: produced to a topic keyed by the mirror, so all of a mirror's copies share one partition and keep the broker's order across every ScaleGuard node. One consumer per mirror (group `scaleguard-mirror.<key>`, one node at a time) delivers them in order. A copy to retry is not committed (the consumer seeks back to it), so nothing overtakes it. Idempotent producer, `acks=all`. |
| `kafkaEngine` | — | Kafka: id or name of an Async Engine of type kafka (its `brokers` are used). |
| `topic` | `scaleguard-mirror.<targetId>.<name>` | Kafka topic. Needs auto-create, or create it first. |
| `ledger` | false | Durable only: hash-chained ledger of every mirrored write (below). |
| `maxAttempts` | 0 (never give up) | Durable: attempts before a copy is set aside as dead. |
| `timeoutSeconds` | 10 | Per delivery. |
| `disabled` | false | Keep the mirror configured but send nothing. |

`sync` and `strict` add the backup's response time to every matching request (up to its `timeoutSeconds`), and the
backend responses of such targets are read whole (not streamed) so they can be held. Analytics records strict failures
with the outcome `mirror_failed`.

Copies carry `X-ScaleGuard-Mirror: <name>` (a request carrying it is never mirrored again, so chains can't loop) and
`X-Forwarded-Host` with the original host. Hop-by-hop headers are dropped.

Per node: each node mirrors and queues the traffic it proxies. Requests copied but not yet written are held in memory up
to `scaleguard.mirror.queueBytes` (256 MB); beyond that copies are dropped and counted.

```
GET  /traffic/mirrors                                   every mirror: waiting, lag (age of the oldest waiting copy), delivered,
                                                        rejected, failed tries, differs-from-primary, dead, dropped, last error, recent problems
POST /traffic/mirrors/{targetId:name}/pause             durable: keep storing, stop delivering (persists across restarts); fire and forget: drop
POST /traffic/mirrors/{targetId:name}/resume
POST /traffic/mirrors/{targetId:name}/retry             rejected and dead copies go back in the queue, in their original order
POST /traffic/mirrors/{targetId:name}/skip              set the oldest waiting copy aside as dead (one that keeps failing)
POST /traffic/mirrors/{targetId:name}/purge?state=      delete stored copies: all, or pending | rejected | dead
GET  /traffic/mirrors/{targetId:name}/ledger?last=&after=&limit=&verify=   ledger entries and the chain check
POST /traffic/mirrors/{targetId:name}/ledger-reset      start a new chain
GET  /traffic/mirrors/{targetId:name}/queue?state=&after=&limit=   stored copies with headers and body
```

URL-encode the key (`t1%3Anew-system`).

### Recovery

Every durable copy has a stable `Idempotency-Key` (`<targetId>:<name>#<seq>` embedded, `<targetId>:<name>@<partition>:<offset>`
Kafka; a client's own key is kept), so a backup that honours it applies a retried copy once. Rejected (4xx) and dead
copies from either transport are kept in `mirror_queue`. **Retry** puts them back for delivery, in their original order,
and **Skip head** sets aside one that blocks the queue.

### Ledger (blockchain-style consistency check)

With `ledger: true`, each copy gets an entry in `mirror_ledger`, in delivery order:
`hash = sha256(prevHash, seq, method, uri, sha256(body), primaryStatus)`, starting from 64 zeros. The copy carries it as
`X-ScaleGuard-Ledger-Seq`, `X-ScaleGuard-Ledger-Hash` and `X-ScaleGuard-Ledger-Prev`. A backup that stores the last hash
it applied can refuse a gap or a reordering (`Prev` ≠ its last hash) and ends up with the same chain as ScaleGuard.

`GET /traffic/mirrors/{key}/ledger?last=50` recomputes the whole chain and reports:
- `intact`: every entry matches its fields and its predecessor, with no gaps. An edited, removed or reordered entry is
  reported, for example `#2 was altered`.
- `inSync`: intact, and every entry was delivered with the primary's status class (nothing pending, rejected or dead).
- the outcome counts, the number diverged, and the head (`headSeq`, `headHash`).

`POST /traffic/mirrors/{key}/ledger-reset` deletes the chain and starts a new one.

What it does not do: it can't make two independent systems commit atomically. The primary has already applied a request
before the mirror sees it (strict mode turns a mirror failure into a 502, it can't undo the primary). The guarantee is
that both systems are fed the same writes, in the same order, at least once, keyed for exactly-once application, with a
tamper-evident record that proves which ones each side took. The ledger is kept by the node that delivers. With Kafka,
that's whichever node holds the partition, so if the partition moves, each node holds part of the chain.

To move to a new system: mirror writes durably to it, wait until **Waiting** is 0 and nothing is rejected, check reads
with [record & replay](#traffic-record--replay-migrations), then switch the target's host group.

## Cluster

ScaleGuard nodes form a cluster without any shared database. Full guide: [CLUSTER.md](CLUSTER.md).

```
# on each node: the other voting nodes (use 3 or more), and how they reach this one
-Dscaleguard.cluster.peers=10.0.0.11:80,10.0.0.12:80  -Dscaleguard.cluster.advertise=http://10.0.0.10:80
```

- **Master election**: the voting nodes (this node + `scaleguard.cluster.peers`) elect a master by majority vote,
  Raft-style (terms, one vote per term, a candidate needs a ledger at least as complete as the voter's). A master that
  can't reach a majority steps down. With 3 nodes, losing any one re-elects in about 3–6 s.
- **Configuration ledger**: every change is appended to a DuckDB ledger (`~/.scaleguard/ledger.duckdb`) as the full row,
  chained by SHA-256 to the previous entry. Admin changes (`POST`/`PUT`/`DELETE`) sent to any node are made on the
  master; the node answers after it has applied the master's entry, so it reads its own write. Nodes pull missing
  entries from each other within milliseconds, verify every link and apply rows last-writer-wins by hybrid logical
  clock. A copy whose hash doesn't match is refused and fetched from another node.
- **No master** (no majority reachable): changes are refused with `503`; traffic keeps flowing on the current
  configuration.
- **Refresh tokens** are issued, redeemed and revoked on the master, so a token can't be used twice on two nodes.
- **Rate limits**: per-client spend is pushed node to node; see `clusterMode` under [Rate limiting](#rate-limiting).
- **Analytics**: flow through the master to every node; see [Request analytics](#request-analytics).
- **Disaster recovery**: nodes started with `scaleguard.cluster.dr=true` (and the primary nodes as peers) are standbys:
  they copy configuration and analytics, serve traffic, follow the master, but never vote and keep their own
  rate-limit budgets. `POST /cluster/dr/promote` turns the DR site into the primary.

| Method | Path | Description |
|---|---|---|
| `GET` | `/cluster` | Mode, master, election, members, ledger chains, DR status and sync status |
| `POST` | `/cluster/resync` | Reload everything on this node from its store now (ledger mode: also pull missing entries) |
| `GET` | `/cluster/ledger/verify` | Re-hash every chain on this node → `{"ok", "chains": [{"origin", "node", "entries", "ok", "problem"?}], "tookMs"}` |
| `POST` | `/cluster/dr/promote` | On a DR standby: promote the DR site. `{"force": true}` promotes even while the primary master answers (409 otherwise) |
| `GET` | `/cluster/ledger?origin=&after=&limit=` | Node to node: entries of one chain |
| `POST` | `/cluster/gossip`, `/cluster/vote`, `/cluster/rates`, `/cluster/dr/join`, `/cluster/oauth/{issue,redeem,revoke}` | Node to node: membership, election, rate limits, DR promotion, refresh tokens |

`GET /cluster` (ledger mode) → `{"mode": "ledger", "enabled", "master", "liveNodes", "self", "nodes": [{"node", "address",
"alive", "leader", "dr", "ledgerEntries", "lastSeenMs", "info": {...}}], "election": {"role", "term", "master", "quorum",
"voters", "elections", "lastElection"}, "ledger": {"origin", "genesis", "entries", "rows", "chains": [{"origin", "node",
"seq", "hash"}], "inSync", "diverged": [], "lastPullError"?, "dr": {"standby", "primaryNodes", "standbyNodes",
"lagEntries", "lastReplicatedAt", "promotedAt"?}}, "sync": {...}}`

Settings: `scaleguard.nodeName` (default `<hostname>:<http port>`), `scaleguard.cluster.advertise` (URL other nodes use
to reach this node's admin API), `scaleguard.cluster.peers`, `scaleguard.cluster.dr`, `scaleguard.cluster.quorum`
(override the majority, e.g. `1` for a 2-node cluster that accepts split-brain risk), `scaleguard.cluster.heartbeatMs`
(1000), `scaleguard.cluster.nodeTimeoutMs` (5000), `scaleguard.ledger.path`, `scaleguard.ledger.baseline=true` (merge
this node's existing configuration into a cluster it joins), `scaleguard.cluster=false` to opt out. All nodes must use
the same admin credentials (nodes call each other with tokens signed by them).

**PostgreSQL mode** (earlier releases) still works: with `~/.scaleguard/postgres.properties` and no
`scaleguard.cluster.peers`, nodes share the database, a PostgreSQL advisory lock picks the leader and
`LISTEN/NOTIFY` spreads changes. Force either mode with `scaleguard.cluster.mode=ledger|postgres`.

## DNS

Authoritative DNS for your zones plus forwarding for allowed clients. Start and stop it from the DNS page or `POST /dns/start` (`dnsServer=true` is only the default until that is set). Record types: A, AAAA, CNAME, MX, TXT, NS, SRV, CAA, PTR. `POST /dns {"name":"app.example.com","type":"zone"}` declares a domain served by this server: SOA/NS come from the configured name servers, and the domain and every name below it answer with the public IPs of all connected nodes (round-robin) unless an address record of its own exists; delete it with `DELETE /dns/{id}`. A value is checked against its type (`400 {"error"}` if it doesn't fit): MX `10 mail.example.com`, SRV `10 5 5060 sip.example.com`, CAA `0 issue letsencrypt.org`.

| Method | Path | Description |
|---|---|---|
| `GET` | `/dns` | All records grouped by name |
| `GET` | `/dns/status` | `{"enabled", "running", "port"}`: desired state (cluster-wide) and whether this node's server is up |
| `GET` | `/dns/test[?domain=app.example.com]` | With a domain: server running, answers for the domain, public NS delegation points at our name servers, their glue/A records match our IPs and answer on port 53. Returns `{domain, ok, checks:[{name, ok, detail}], instructions:[...]}`. Without `domain`: tests the whole configuration and returns `{ok, checks, domains:[<the per-domain result above>]}`: server running, name servers, detected IPs, forwarders, every cluster node's DNS state, and every declared domain. Cannot prove port 53 is open from the internet |
| `POST` | `/dns/start`, `/dns/stop` | Set the desired state; saved as `dns.enabled` and replicated, so every connected node starts/stops its server. `500` if the start fails here (e.g. port in use) |
| `GET` | `/dns/settings` | `{settings, defaults}`: effective server settings (port, forwarders, recursion, allowed clients, cache, rate limit, advertised IPs, name servers, blocked domains) |
| `POST` | `/dns/settings` | `{"dnsRateLimit": "50", …}` (any subset; blank = default). Validated, saved as `dns.settings`, replicated; every node restarts its DNS server to apply. `400` on a bad value, `500` if the restart fails here |
| `GET` | `/dns/stats` | Server counters (queries, cache hits, upstream timeouts, rate-limited, …) |
| `POST` | `/dns` | Add a record |
| `DELETE` | `/dns/{id}` | Delete a record |
| `DELETE` | `/dns/cache` | Clear the forwarding cache |

```json
POST /dns
{"name": "api.example.com", "type": "a", "ip": "203.0.113.10", "ttl": 300}
```
`type`: `base` (zone apex: makes ScaleGuard authoritative for the zone), `a`, `aaaa`, `txt`, `cname`, `mx`, `ns`
or `record`. `ttl` 1 to 604800 (default from the server config).

## Tunnels

| Method | Path | Description |
|---|---|---|
| `GET` | `/tunnel` | DNS records of tunnelled services |
| `POST` | `/tunnel` | `{"name", "port", "host", "baseDNS"}`: expose a service through an SSH tunnel as `https://name.<domain>`. Domain: `baseDNS` if sent, else the `scaleguard.tunnel.domain` setting, else the first served domain (DNS page, "Domains served"), else a base record, else the server's host name. The response also carries `fqdn`, `systemPort`, the tunnel's SSH `username`/`password`, and `sshHost` / `sshPort` (where to open the SSH tunnel). `503` when the server runs with `-Dscaleguard.ssh=false` |
| `DELETE` | `/tunnel/{id}` | Remove a tunnelled service |

The SSH server uses the JDK's own crypto, so tunnels work on Oracle JDK and GraalVM as well as OpenJDK. `-Dorg.apache.sshd.security.provider.BC.enabled=true` switches back to BouncyCastle.

## Certificates

| Method | Path | Description |
|---|---|---|
| `GET` | `/certificates` | All certificates and orders. `problem` says why the last verification failed |
| `POST` | `/certificates` | Order: `{"domainNames": ["example.com", "*.example.com"], "challengeType": "http" \| "dns"}` |
| `GET`/`POST` | `/certificates/{id}/verify` | Complete the challenge. Returns `{"status": "..."}` |
| `POST` | `/certificates/{id}/renew` | Orders a new certificate and verifies it in the background. The current one stays in use until the new one is issued |
| `GET` | `/certificates/{id}/download` | Certificate and key material |
| `DELETE` | `/certificates/{id}` | Delete |

Certificates are renewed about 30 days before they expire and verified without anyone's help. If a renewal fails, ScaleGuard
tries again every 12 hours and the old certificate stays in use. A wildcard name (`*.example.com`) can only be verified through DNS, with a new TXT
record each time: add the record that the console shows under Challenge Info, and ScaleGuard finishes by itself within a minute of seeing it.

`-Dscaleguard.acme.directory=https://acme-staging-v02.api.letsencrypt.org/directory` uses another ACME authority than Let's Encrypt, for tests or an internal one.

## App security: OAuth 2.0

Routes with `secappid` require `Authorization: Bearer <access token>`. Apps stand for the APIs you protect; clients are
the services that call them. The full guide, with the token flow and samples, is in [OAUTH.md](OAUTH.md).

| Method | Path | Description |
|---|---|---|
| `GET` | `/apps` | Apps, each with its `clients` |
| `POST` | `/apps` | `{"name", "description"}` |
| `DELETE` | `/apps/{id}` | Deletes the app **and its clients** |
| `GET` | `/clients` | Clients (never includes secrets; `secretHint` shows the last characters, `activeRefreshTokens` the live refresh tokens) |
| `POST` | `/clients` | Create: `{"appid", "name", "description"?, "clientid"?, "scopes"?: [..], "expiry"?: epoch ms (0 = never), "accessTokenTtlSeconds"?, "refreshTokenTtlSeconds"?, "refreshTokens"?: true, "enabled"?: true, "clientsecret"?}`. Returns `201 {"client", "client_secret", "credentials": {...}}`. **The secret is only in this response.** `clientid` is generated when omitted; `clientsecret` imports an existing secret (≥ 24 characters), otherwise one is generated. `404` if the app doesn't exist |
| `POST` | `/clients/{id}` | Update `name`, `description`, `expiry`, `scopes`, token lifetimes (`-1` = default), `refreshTokens`, `enabled`. Disabling revokes its refresh tokens |
| `POST` | `/clients/{id}/secret` | Rotate the secret. Returns `201` with the new `client_secret` (shown once). The old secret and every token issued so far stop working |
| `POST` | `/clients/{id}/revoke` | Revoke every access and refresh token issued to the client so far |
| `DELETE` | `/clients/{id}` | Delete the client (its tokens stop working) |
| `GET` | `/oauth` | `{"settings", "keys": [{kid, created, retired?, active}], "endpoints"}` |
| `POST` | `/oauth/settings` | `{"accessTokenTtlSeconds", "refreshTokenTtlSeconds", "issuer", "pathPrefix", "legacyHeaders"}` (any subset). `400` with a message when out of range |
| `POST` | `/oauth/keys/rotate` | New RS256 signing key; older keys keep verifying for 7 days |

`{id}` is the client's record `id` or its `clientid`.

### Token endpoints

Public: the client authenticates with HTTP Basic (`client_id:client_secret`) or form fields `client_id` + `client_secret`.
They're served on the admin port and on every route with `secappid`, under `/oauth2` (configurable). Bodies are
`application/x-www-form-urlencoded` (JSON is also accepted). Responses carry `Cache-Control: no-store`. Errors are
`{"error", "error_description"}` with the RFC 6749 codes: `invalid_request`, `invalid_client` (`401`), `invalid_grant`,
`unauthorized_client`, `unsupported_grant_type`, `invalid_scope`.

| Method | Path | Description |
|---|---|---|
| `POST` | `/oauth2/token` | `grant_type=client_credentials` (`scope` optional, defaults to all allowed) or `grant_type=refresh_token&refresh_token=…`. Returns `{"access_token", "token_type": "Bearer", "expires_in", "scope", "refresh_token"?, "refresh_token_expires_in"?}` |
| `POST` | `/oauth2/revoke` | RFC 7009: `token=…` (access or refresh). Always `200` |
| `POST` | `/oauth2/introspect` | RFC 7662: `token=…`. Allowed for clients of the same app, or with an admin token. `{"active": false}` or `{"active": true, "client_id", "scope", "aud", "exp", …}` |
| `GET` | `/oauth2/jwks` | RFC 7517 public keys |
| `GET` | `/.well-known/oauth-authorization-server` | RFC 8414 metadata |

## Cloud functions

Groovy functions that answer a route directly (target scheme `function`). Guide, sandbox model and review checklist:
[CLOUD_FUNCTIONS.md](CLOUD_FUNCTIONS.md). Functions and secrets replicate to every node like other configuration.

| Method & path | Purpose |
|---|---|
| `GET /functions` | `{enabled, functions[], secrets[], limits, defaults}`; secret values are never returned |
| `POST /functions` | create; body = function (below). 400 with `{"message"}` on invalid settings, compile errors or sandbox violations |
| `GET /functions/{id}` | the function plus `routes[]` (routes using it) and `stats` |
| `POST /functions/{id}` | update (hot reload; runs in flight finish on the old version) |
| `DELETE /functions/{id}` | delete; 409 while a route still uses it |
| `POST /functions/check` | `{"code"}` → `{ok, error}`, nothing saved |
| `POST /functions/{id}/test` | `{method, path, query, headers, body}` → `{status, headers, body, error, detail, logs, ms, runId}` |
| `GET /functions/{id}/runs` | last 50 runs on this node with logs |
| `POST /functions/{id}/attach` | `{"sourceId"}` makes the function that route's target |
| `POST /functions/{id}/cache` | `{enabled, ttl, pattern, methods, keyHeaders}` response caching on the function's target (same rules as `cachedResources`, see Target system) |
| `PUT /functions/secrets/{name}` | `{"value"}` write-only gateway secret; `DELETE` removes it |

Function fields: `name`, `description`, `code`, `enabled`, `methods` (empty = any), `timeoutMs`, `maxRequestBytes`,
`maxResponseBytes`, `maxConcurrent`, `maxMemoryMb`, `networkEnabled` (default false), `allowedHosts`
(`[http://|https://]host[:port]`, `*.` wildcard), `allowPrivateNetworks`, `maxHttpCalls`, `maxHttpBytes`, `secrets[]`, `config{}`.

A route is attached with `attach`, with `POST /config/quickmapping` (`{"name", "sourceURL", "functionId"}` instead of `targets`), or by setting a route's `target` to a target system whose `scheme` is `function` and
`host` is the function id). Settings: `scaleguard.functions` (false = off), `.threads`, `.maxTimeoutMs`, `.maxBodyBytes`.
Failures seen by clients: 405 (method), 413 (request too large), 502 (response too large), 503 (disabled / busy), 504 (time limit), 500.

## Sites

Static websites, uploaded as a zip or deployed from GitHub (target scheme `site`). Guide: [SITES.md](SITES.md).

| Method & path | Purpose |
|---|---|
| `GET /sites` | `{github, s3, clustered, domain, sites[]}`; keys are never returned |
| `POST /sites` | create; body = site (below), without `repo` for one you upload; `subdomain` also gives it a default address. 400 with `{"message"}` when the repository, branch or settings can't be used |
| `GET /sites/{id}` | the site with `deploys[]`, `live` (deploy id), `error` and `routes[]` |
| `POST /sites/{id}` | update; `repo` and `storage` can't change |
| `DELETE /sites/{id}` | delete the site, its stored files, default addresses and workflow file; 409 while another route uses it |
| `GET /sites/domain` | `{domain, ready}`: default addresses are `{name}.{domain}` (the system hostname; null when there is none); `ready` when their DNS reaches this server |
| `POST /sites/{id}/upload` | one part of a zip, for a site without `repo`: `{uploadId (32 hex digits), offset, data (base64)}`, in order, each under the 10 MB body limit. The last part also has `name` (the file name), which checks and publishes the zip |
| `POST /sites/{id}/address` | `{"subdomain"}` serves the site at `{subdomain}.{domain}`; the route is deleted with the site |
| `POST /sites/{id}/deploy` | deploy the branch again; 409 for an uploaded site |
| `POST /sites/{id}/live` | `{"deployId"}` serves that deploy (rollback) |
| `POST /sites/{id}/attach` | `{"sourceId"}` makes the site that route's target |
| `POST /sites/github/manifest` | `{returnUrl, apiUrl, org}` → `{action, manifest}`, the form a browser posts to GitHub |
| `POST /sites/github/connect` | `{"code"}` GitHub returned; `DELETE /sites/github` disconnects |
| `GET /sites/github/repos` | repositories the app may use |
| `POST /sites/github/detect` | `{repo, branch, rootDir}` → suggested build settings |
| `POST /sites/github/webhook` | called by GitHub, authenticated by its signature |
| `POST /sites/s3` | `{endpoint, region, bucket, prefix, accessKey, secretKey}`, tried before saving; `DELETE` removes it |

Site fields: `name`, `repo` (`owner/name`), `branch`, `rootDir`, `build`, `installCommand`, `buildCommand`, `outputDir`, `spa`,
`storage` (`local` or `s3`). Give it an address with `POST /config/quickmapping` (`{"name", "sourceURL", "siteId"}`) or `attach`.

## Storage Manager (data sharing, S3 proxy)

Partners use the S3 API with keys issued here; the real bucket's credentials stay on the server (target scheme `s3`).
Guide: [S3_PROXY.md](S3_PROXY.md). No answer holds a bucket's secret; a partner key's secret is in the answer to its creation only.

| Method | Path | Description |
|---|---|---|
| `GET` | `/s3proxy` | `{"connections", "shares", "keys", "rights", "endpoints"}` (every change below answers with the same) |
| `POST` | `/s3proxy/connections` | A storage. S3: `{"id"?, "type": "s3", "name", "endpoint", "region", "bucket", "accessKey", "secretKey"}`. SFTP server: `{"type": "sftp", "host", "port", "user", "secretKey"? (password), "privateKey"?, "path"?, "hostKey"?}` (an empty `hostKey` is read from the server and saved). FTP server: `{"type": "ftp", "host", "port", "user", "secretKey", "path"?, "tls": "explicit"\|"implicit"\|"none", "tlsVerify"?, "allowPlain"?}` (`none` needs `allowPlain: true`). Folder on this server: `{"type": "local", "path": "/mnt/shared"}` (must exist; system folders and ScaleGuard's data folder are refused). With `id`, empty secrets keep the saved ones |
| `DELETE` | `/s3proxy/connections/{id}` | Refused while a share uses it |
| `POST` | `/s3proxy/shares` | `{"name", "connection", "prefix"}`: creates the share, or changes the one with that name |
| `DELETE` | `/s3proxy/shares/{name}` | Also takes the share out of every key |
| `POST` | `/s3proxy/shares/{name}/test` | Lists one name in the real bucket; 400 with what the storage answered |
| `POST` | `/s3proxy/keys` | `{"label", "grants": {"<share>": ["read","write","list","delete"]}, "expires"?}` → the overview plus `"key"` and `"secret"` (shown once) |
| `POST` | `/s3proxy/keys/{id}` | Any of `label`, `grants`, `expires` (epoch ms, 0 = never), `enabled`, `oauthClient`, `sftp` (may use SFTP and SCP), `sshKeys` (authorized_keys lines, ECDSA or RSA) |
| `POST` | `/s3proxy/settings` | `{"sftpPort"}`: port of the SFTP and SCP listener, 0 = off. The overview's `sftp` is `{"port", "running", "fingerprint"}` |
| `DELETE` | `/s3proxy/keys/{id}` | |
| `GET` | `/s3proxy/activity` | Latest 200 partner requests from the access log. Filters: `?key=`, `?share=` |

| `POST` | `/s3proxy/keys/{id}/oauth` | OAuth credentials for the partner in one step: makes (or gives a new secret to) its OAuth client, links it and sets the storage routes without an app to accept its tokens → the overview plus `"oauth": {"client_id", "client_secret", "token_path", "otherApp"}` (secret shown once) |
| `POST` | `/s3proxy/routes` | `{"url", "share"?}`: a new route whose target is the storage (one share at its root, or all shares). It takes the OAuth app the other storage routes ask for, as an attached route does |
| `POST` | `/s3proxy/routes/{sourceId}/certificate` | Switches automatic certificates on for an https storage route and requests one (again). The overview's `endpoints` carry `certificate` (checking, ordering, verifying, issued, failed, none), `certificateMessage` and `autoCertificate` for https routes |
| `POST` | `/s3proxy/detach` | `{"sourceId"}`: the route stops serving the storage. It goes back to the target it had before `attach` (and loses the OAuth app the storage set on it), or is left without a target when it had none |
| `POST` | `/s3proxy/attach` | `{"sourceId", "share"?}`: makes the storage the target of an existing route (one share at its root, or all shares without `share`) |

The storage is a route target (scheme `s3`; target host `s3proxy` = all shares under `/{share}/`, or a share's name = that share at `/`).
A new route: `POST /config/quickmapping` with `{"name", "sourceURL", "s3proxy": true, "share"?}`. The overview's `endpoints` are
those routes (`sourceId`, `url`, `share`, `app`), its `routes` the others (for attaching).

**The same calls for every storage** (on the address, signed in with `-u keyId:secret` or a bearer token, HTTPS only):
`GET /{share}/{folder}/` lists as JSON, `GET /{share}/{file}` downloads, `PUT` uploads (name ending in `/` = folder),
`POST` saves the body as a file (generated name when the address is a folder), `DELETE` removes (`?recursive=true` for a
folder with contents). Details: [S3_PROXY.md](S3_PROXY.md#one-way-to-manage-files-whatever-holds-them).

**OAuth instead of an S3 key.** Set the address's route `secappid` to an app and give a key `oauthClient` (the client id of one
of that app's clients, also accepted on create). That client then gets a token from `/oauth2/token` on the address and sends plain
requests with `Authorization: Bearer …` (`GET`/`HEAD`/`PUT`/`DELETE /{share}/{object}`, `GET /{share}?list-type=2`), with the
key's rights. Tokens are refused over plain HTTP. S3-signed requests keep working on the same address.

## Control agents

Start, stop and restart applications on other machines through agents that connect out to this server. Guide and the
security model: [CONTROL_AGENT.md](CONTROL_AGENT.md).

| Method | Path | Description |
|---|---|---|
| `GET` | `/agents` | `{"agents": [{"id", "name", "hostname", "os", "enabled", "online", "seen", "metrics": {"cpu", "cores", "memUsed", "memTotal", "diskUsed", "diskTotal"}, "apps": [{"name", "actions", "status", "running", "address", "tunnel", "cpu", "mem"}]}], "activity": [...]}` (`metrics` and an application's `cpu`/`mem` are what the agent last reported: percent and bytes; `tunnel`: the machine allows reaching it through the agent) |
| `POST` | `/agents/tokens` | `{"name"}` → the overview plus `"token"`: a one-time enrolment key (15 minutes, shown once). The overview's `"fingerprint"` (of this server's signing key) goes into the agent's command with it |
| `POST` | `/agents/{id}/instruct` | `{"app", "action"}` with action `start`, `stop`, `restart` or `status`; only what the agent offers. Recorded with the admin and address |
| `POST` | `/agents/settings` | `{"approval": true}`: a newly enrolled agent waits for an admin (`{"approved": true}` on the agent) before anything is sent to it or it is given a tunnel. Off by default; agents already enrolled are not affected |
| `POST` | `/agents/instructions/{id}/cancel` | Stops an action: one not collected yet is withdrawn, one the agent has is ended by the agent on its next call (exit 130). State `cancelled` |
| `POST` | `/agents/{id}/rotate` | Asks the agent to change its key. It does so with its next call; the overview shows `rotating` until it has, then `keyChanged` |
| `POST` | `/agents/{id}` | `{"enabled"?, "zone"?, "approved"?}` (`zone`: the place the machine is in; copies are spread over places) |
| `DELETE` | `/agents/{id}` | Its key stops working |

Application groups (one application kept at a set number of copies across agents): `POST /agents/groups`
`{"app", "count", "hostGroup"?, "newRoute"?, "heal"?, "members": [{"agentId", "app"?, "address"?, "tunnel"?}], "paused"?, "auto"?: {"min", "max", "target", "cpu", "memory"}}` (`heal`: restart a copy that is running but has failed the route's health check for that many seconds, 10 to 3600, 0 = off; `newRoute`: an address such as `https://shop.example.com`, for which a route named after the application is made; a member's `app`: the copy's name on that machine when it has several, e.g. `shop.9001`; `tunnel`: requests reach that copy through its agent instead of `address`; `auto`: scale
by load, `target` = requests in progress per copy, `cpu`/`memory` = percent of the machines running a copy, each 0 = off; `min` 0 lets it stop when idle and start on a request) creates or changes one (only the fields sent
change); `POST /agents/groups/{app}/restart` restarts the running copies one machine at a time; `DELETE /agents/groups/{app}`.
The overview lists them under `groups` (with `running`, `note` and each member's state; a tunnelled member has `tunnelUp`, whether its agent's connections are there) and the host groups to choose from under `hostGroups`.

Instruction states in `activity`: `pending`, `sent`, `running`, `done`, `expired` (never collected), `lost` (collected, never
started), `timeout` (started, no answer), `cancelled` (stopped by an admin). Agents themselves call `POST /agentlink/enroll`, `/agentlink/poll` (the answer carries
`next`, the milliseconds until the next call, and `tunnels`, the applications to keep a tunnel open for), `/agentlink/result`, `/agentlink/rotate` (a new key, `{"newKey", "proof"}`, in a message signed with the current one) and `/agentlink/tunnel` (a signed `{"payload", "sig"}` with `app`; answered `101` on HTTP/1.1, after which the connection carries the application's bytes). Between cluster nodes: `POST /agentlink/relay` (signed in as a node; a connection for a tunnelled application, handed to the node that holds the agent's connections) and `POST /cluster/agentlink` with `op: "load"` (what a node's proxy sees of the application groups) (no admin sign-in: a one-time
token for enrolment, an Ed25519 signature of the enrolled key for the rest).

## Async engines and queue events

| Method | Path | Description |
|---|---|---|
| `GET` | `/asyncengines` | Configured engines |
| `POST` | `/asyncengines` | `{"id"?, "name", "type", "description", "payload": {...}}` (type e.g. `kafka` or `embedded`) |
| `DELETE` | `/asyncengines/{id}` | Delete an engine |
| `GET` | `/queueevents` | Last 200 queued events, newest first. Filters: `?status=pending\|dispatching\|success\|failed\|dead`, `?engineId=` |
| `GET` | `/queueevents/{id}` | One event |

## Dynamic registration

Lets backends add or remove themselves (e.g. from a container start script).

| Method | Path | Body |
|---|---|---|
| `POST` | `/register/{targetGroupId}/bind` | Host group JSON (`host`, `port`, `scheme`, `health`, …) |
| `POST` | `/register/{targetGroupId}/unbind` | Same host group JSON |

## System settings

| Method | Path | Description |
|---|---|---|
| `GET` | `/systems` | Stored system properties |
| `POST` | `/systems/configure` | `{"hostName": "lb.example.com", "autoCertificates"?}`: set the server's own host name. `autoCertificates: false` stops requesting and renewing its certificate; left out, the saved choice stays (on by default) |
| `POST` | `/systems` | Save system properties |

## Public endpoints

No auth.

| Method | Path | Description |
|---|---|---|
| `GET` | `/health` | `{"status": "healthy"}` |
| `GET` | `/healthz` | Uptime, route counts, reachable hosts, memory, cache, enabled protocols (`protocols.http3.udpPorts`). `503` if no backend is reachable |
| `GET` | `/metrics` | Prometheus text format. With control agents: `scaleguard_agent_connected{agent}`, `scaleguard_agent_cpu_percent`, `scaleguard_agent_memory_used_bytes` / `_total_bytes`, `scaleguard_agent_disk_used_bytes` / `_total_bytes`, `scaleguard_app_copies{app,state="wanted"\|"running"}`, `scaleguard_agent_tunnel_connected{agent,app}` (on the node that keeps the agents) |
| `GET` | `/stats` | Per-route request counts and response times |
| `GET` | `/info` | Version |
| `GET` | `/adminui/` | Admin UI |
| `GET` | `/.well-known/acme-challenge/{token}` | ACME HTTP-01 responses |
| `POST` | `/oauth2/token`, `/oauth2/revoke`, `/oauth2/introspect` | OAuth 2.0 token service (client authentication, see [above](#token-endpoints)) |
| `GET` | `/oauth2/jwks`, `/.well-known/oauth-authorization-server` | Token signing keys and discovery metadata |

## Protocols: HTTP/2, HTTP/3 and gRPC

- **HTTPS listener**: ALPN offers `h2` and `http/1.1`; browsers and gRPC clients get HTTP/2 automatically.
- **HTTP/3 (QUIC)**: every HTTPS port is also served over UDP on the same port number, with the same certificates
  (picked per SNI). HTTPS responses carry `Alt-Svc: h3=":443"; ma=86400`, so browsers switch to HTTP/3 on their
  next request. HTTP/3 requests go through the same routing, WAF, rate limits, caching and analytics
  (`protocol = 'HTTP/3'`); backends still receive HTTP/1.1. Open the UDP port in your firewall
  (`docker run -p 443:443 -p 443:443/udp`). Settings: `scaleguard.http3=false` turns it off;
  `scaleguard.http3.retry=true` requires QUIC address validation (protects against spoofed-source floods, costs one
  round trip per new connection); `scaleguard.http3.maxStreams` (default 256 concurrent requests per connection);
  `scaleguard.http3.idleTimeoutSeconds` (60); `scaleguard.http3.congestion` (`cubic`, `bbr`, `reno`);
  `scaleguard.http3.sockets` (UDP sockets per port on Linux, default one per core). gRPC over HTTP/3 isn't supported;
  gRPC clients use HTTP/2.
- **HTTP listener**: HTTP/1.1 and HTTP/2 with prior knowledge (h2c), as used by gRPC without TLS.
- Plain HTTP/2 requests are proxied to backends over HTTP/1.1, exactly like HTTP/1.1 requests.
- **gRPC** (`content-type: application/grpc*`) is proxied message by message to the backends over HTTP/2:
  unary, client streaming, server streaming and bidirectional calls, with trailers passed through.
  Routing, client auth, rate limits and the WAF (path and headers) apply. When ScaleGuard itself refuses a call, it
  answers with a gRPC status: `12 UNIMPLEMENTED` (no route), `8 RESOURCE_EXHAUSTED` (rate limited),
  `7 PERMISSION_DENIED` (WAF or auth), `14 UNAVAILABLE` (backend unreachable).
- Settings: `-Dscaleguard.http2=false` turns HTTP/2 off; `-Dscaleguard.http2.maxConcurrentStreams` (default 250);
  `-Dscaleguard.http2.flushBatch=false` sends every answer on its own, as before.
- TLS on the HTTPS ports uses the native library (BoringSSL) where there is one for the platform (Linux and macOS, x86-64 and ARM64);
  `-Dscaleguard.tls.engine=jdk` keeps Java's own TLS.
