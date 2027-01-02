# ScaleGuard — agent guide

Load balancer / reverse proxy with auto-TLS (ACME), authoritative DNS, WAF, rate limiting, SSH tunnels,
async (Kafka/embedded) delivery and a React admin UI. Single fat JAR, Netty 4.2, Java **25** (`pom.xml`; the README's one "Java 11+" is about the separate SafeExpose client).
Read this first; it's written to save you from re-discovering the codebase.

## Layout
```
src/main/java/com/scaleguard/server/
  http/reverse/     AppServer (main, listeners), ScaleGuardFrontendHandler (per-request pipeline),
                    InboundMessageHandler (route match, X-Forwarded-*), DefaultResponseHandler (admin API dispatch,
                    internal endpoints), RequestRoutingContexts (admin route table), SecureProxyInitializer, Websocket
  http/h2/          HTTP/2 + gRPC: ProtocolPipelines (builds HTTP/1.1 & HTTP/2 pipelines), CleartextProtocolDetector (h2c
                    prior-knowledge vs HTTP/1.1), AlpnHandler (TLS: h2 vs http/1.1), StreamDispatcher (per stream: gRPC vs
                    plain), GrpcProxyHandler (frame-by-frame gRPC relay), Http2ClientPool (h2 backend connections)
  http/h3/          HTTP/3: Http3Listener (QUIC on every TLS port over UDP; SO_REUSEPORT sockets + QuicCodecDispatcher;
                    streams → Http3FrameToHttpObjectCodec → same frontend), QuicSniContexts (per-SNI BoringSSL contexts from
                    CertificateStore), AltSvcHandler (adds Alt-Svc on TLS HTTP/1.1 + HTTP/2), RetryTokenHandler (opt-in)
  analytics/        AccessLogStore (DuckDB writer + read-only query), AccessRecord, AccessLog (backend response pairing),
                    TraceContext (traceparent / X-Trace-Id), AnalyticsRoute (/analytics/*)
  cluster/          ClusterManager (mode switch; Postgres mode: config versions + LISTEN/NOTIFY, advisory-lock leader),
                    Ledger (DuckDB hash-chained change log, LWW by HLC), LedgerTables (capture/apply replicated rows),
                    PeerMesh (gossip membership, Raft-style master election, ledger pulls, DR standby/promotion),
                    MasterRouter (admin writes → master), ClusterWiring (reload hooks per scope), RateLimitSync (DB or
                    peer push), NodeForwarder, ClusterRoute (/cluster/*)
  http/router/      RouteTable (in-memory routes), ConfigManager (CRUD for sources/targets/host groups),
                    SourceSystem / TargetSystem / HostGroup, RateLimitManager, ClientIpResolver, HostGroupWatcher (active
                    health polls), PassiveHealthManager (ejects failing backends), BackendHealthRoute (/backends), BestHostSelector
  http/utils/       NettyTransport (io_uring/epoll/kqueue/NIO selection), CidrSet, AppProperties
  security/         RateLimitRoute (/ratelimit), waf/ (WafEngine, BuiltInRules, WafPolicy, WafRoute → /waf, CrsImporter (SecRule → WafRule))
  dns/              DnsServer, DNSAddressBook (zones), UpstreamResolver, DnsWire, DnsCache, DnsRateLimiter, DnsConfig, DNSRoute
  db/               DBManager<T> (reflection SQL over SQLite or Postgres), *DB singletons, SystemPropertyDB (key/value settings)
  certificates/     ACME ordering/renewal          system/  hostname config     application/  security apps & clients
src/main/java/io/netty/handler/ssl/CertificateStore.java   (lives in Netty's package on purpose; keep it there)
admin-ui/           React 18 + Vite + Tailwind — see admin-ui/CLAUDE.md
adminui/            built UI served by the JAR at /adminui (output of admin-ui/build.sh)
dev-tools/          test harnesses + load tools — see dev-tools/README.md
```

## Request flow (HTTP)
Listener: `ServerInitializer` (plain: `CleartextProtocolDetector`) / `SSLServerInitializer` (TLS + ALPN: `AlpnHandler`) pick
HTTP/1.1 or HTTP/2 (`-Dscaleguard.http2=false` turns HTTP/2 off). HTTP/1.1: HttpServerCodec → aggregator → CORS → frontend.
HTTP/2: Http2FrameCodec → Http2MultiplexHandler → per stream `StreamDispatcher`:
- `content-type: application/grpc*` (not grpc-web) → `GrpcProxyHandler`: route/rate-limit/WAF(headers+path)/client-auth on the
  headers, then frames relayed as-is to the backend over HTTP/2 (`Http2ClientPool`, one connection per backend per event loop,
  h2c or TLS+ALPN). Refusals are trailers-only gRPC statuses: 12 no route, 8 rate limited, 7 WAF/auth, 14 backend down.
- anything else → Http2StreamFrameToHttpObjectCodec → aggregator → same frontend handler as HTTP/1.1 (backend stays HTTP/1.1).
HTTP/3: `Http3Listener` binds UDP on each TLS port; each QUIC request stream → Http3FrameToHttpObjectCodec → aggregator → the same
frontend handler. The codec sends FIN after LastHttpContent. One backend TCP connection per stream (same as HTTP/2 today).

Frontend handler, **ScaleGuardFrontendHandler.channelRead**:
1. `ClientIpResolver.resolve(peer, X-Forwarded-For)` — XFF trusted only from `trustedProxies`
2. `InboundMessageHandler.matchTarget` → `RouteTarget` (null = internal/admin request)
3. `RateLimitManager.getInstance().check()` → 429 + Retry-After
4. `WafEngine.getInstance().inspect()` (per-route policy) → 403 + X-ScaleGuard-Incident
5. internal → `DefaultResponseHandler.handle`; else proxy to host group (cache / async / tcp variants)

## Admin API conventions
Full reference: `docs/API.md` + `docs/openapi.yaml` (OpenAPI 3.0). **Update both when you add or change an endpoint.**
- Every admin call carries `?scaleguard=true`; first path segment selects the route:
  `RequestRoutingContexts.routesMap` (`/ratelimit`, `/waf`, `/dns`, `/apps`, `/systems`, …) or the
  `/config/{sourcesystems|targetsystems|hostgroups}` branch in DefaultResponseHandler.
- Auth: `POST /signin?scaleguard=true {"username","password"}` → `{"token"}`; send it in `Authorization` (raw or `Bearer `).
  Token lifetime `scaleguard.tokenTtlHours` (default 168).
- Admin user/password: `-DadminUser` / `-DadminPassword` (or SCALEGUARD_ADMIN_USER / _PASSWORD).
- New admin endpoint = implement `RequestRoute`, register in `RequestRoutingContexts`. Return JSON via
  `RequestRoutingResponse.succes(...)` / `.response(status, body)`.

## Settings
- Static config: `AppProperties.get(key)` = application.properties ← env vars ← `-D` system properties.
- UI-editable settings persist in `system_properties` via `SystemPropertyDB` (id = name), e.g. `ratelimit.*`,
  `waf.policy.<sourceId>`, `waf.customRules`. Load once at startup, keep in memory, write-through on change.
- Notable keys: `port`/`sport` (HTTP/HTTPS, default 80/443), `scaleguard.transport` (auto = epoll on Linux, kqueue on macOS; io_uring only by name),
  `scaleguard.acceptors`, `scaleguard.ioThreads` (default = cores), `scaleguard.rateLimit` (first-run default, per min), `scaleguard.adminRateLimit` (3000/min),
  `scaleguard.trustedProxies`, `scaleguard.http2` (default true), `scaleguard.http2.maxConcurrentStreams` (250),
  `scaleguard.tls.engine` (jdk = Java TLS), `scaleguard.http2.flushBatch`, `scaleguard.http3` (default true) + `scaleguard.http3.{retry,maxStreams,idleTimeoutSeconds,congestion,sockets}`,
  `scaleguard.analytics` (false disables) + `.path/.retentionDays/.threads/.memory/.queue/.flushMs/.batch/.writerPriority/.replicate/.replicateMs`, `scaleguard.traceHeaders`,
  `scaleguard.nodeName`, `scaleguard.cluster` (false opts out), `scaleguard.cluster.{mode,peers,dr,quorum,advertise,pollMs,heartbeatMs,nodeTimeoutMs,rateSyncMs,strictRateSyncMs}`,
  `scaleguard.ledger.{path,baseline,testHooks}`,
  `scaleguard.waf.{guard,matchBudgetMicros,cacheEntries}`, `dnsServer=true` + `dns*` keys (documented in DnsConfig.java).

## Build & run
```
mvn clean install -DskipTests            # fat jar: target/scaleguard-1.0-SNAPSHOT.jar
cd admin-ui && npm install && ./build.sh # builds UI into ../adminui
./run.sh | ./run.sh stop | ./run.sh status
```
Data (SQLite DB, certs, licence) lives in `~/.scaleguard` (LicenceUtil.dataDir()).

## Gotchas (each cost real time)
- **Jackson here can't serialise Java records** ("No serializer found …"). Convert records to Maps before
  `JSON.toString`. Records are fine internally.
- **`ConfigManager.copy()` copies only non-null fields.** To clear an optional value send a sentinel
  (e.g. `rateLimit: -1` = use default), not null. Updates persist the *merged* object.
- **Netty channels must match the event loop's transport.** Always use `NettyTransport.socketChannel()` /
  `serverChannel()` / `datagramChannel()` / `newGroup()`; never hard-code `Nio*Channel` (that broke WebSockets on epoll).
- `DBManager` builds SQL by string concatenation; all values go through `DBManager.sqlValue()` (quote-escaping). Keep it that way.
- Rate limiting applies to admin/internal requests too, but with its own fixed limit (`scaleguard.adminRateLimit`) so UI settings can't lock admins out.
- WAF patterns: no nested quantifiers (ReDoS); inputs are normalised (URL-decoded ×3, HTML entities, SQL comments) and capped at 8 KB/field.
  Run `dev-tools/py/waf_test.py` after any rule change — it must stay 44/44 attacks, 37/37 benign.
- `ScaleGuardFrontendHandler` releases `msg` in `finally` unless forwarded — keep ownership rules intact when adding early returns.
- HTTP/2 streams are child channels: don't use `ctx.channel().getClass()` for outbound bootstraps, check TLS with
  `ProtocolPipelines.isTls(ch)` (the SslHandler is on the parent), and don't write `FileRegion`s to them
  (HttpStaticFileServerHandler adds a ChunkedWriteHandler for TLS/HTTP/2).
- Backend health: `HostGroup.isReachable()` = active check passing AND not passively ejected. `isActivelyHealthy()` is the
  poll result only. `BestHostSelector` falls back to actively-healthy hosts when all are ejected (panic mode). Record request
  outcomes with `PassiveHealthManager.recordStatus/recordFailure/recordSuccess(rt.getSelectedHost(), …)`. Use
  `RouteTarget.getSelectedHost()` for the backend of a request; calling `getHostGroup()` again picks a *new* host.
  Connect failures are retried once on another host (`scaleguard.connectRetries`).
- `ConfigManager.copy()` skips static/transient fields, so runtime state on HostGroup (passive health) survives edits.
- Per-route protocols (`SourceSystem.http2/http3/grpc`, null = on): ALPN is chosen per SNI in `SSLServerInitializer`
  (`RouteTable.http2Allowed`), QUIC refuses names with HTTP/3 off in `QuicSniContexts` (a context without h3 ALPN — returning
  null would fall back to the default certificate), `AltSvcHandler` advertises per Host, and the frontend answers 421 when a
  request still arrives over a disabled protocol. Upstream settings live on TargetSystem (`connectTimeoutMs`, `readTimeoutSeconds`
  → `ResponseTimeoutHandler` 504, `retries`, `tlsVerify`, `tlsServerName` via `UpstreamTls`) and HostGroup (`maxConns`,
  `maxFails`, `failTimeoutSeconds`, `active`=down, `type` Standby=backup). Optional numbers use -1 for "default".
- IP access lists: `AccessLists` (gateway-wide `blocked` / `exempt`, stored as JSON in `ratelimit.blocked` / `ratelimit.exempt`,
  reloaded with the `system_properties/ratelimit` cluster scope) and `SourceSystem.ipAllow/ipDeny`. Checked in the frontend and
  `GrpcProxyHandler` for routed traffic only (never the admin API); exempt is checked inside `RateLimitManager.check`.
- Connections: a server closing ITS connection no longer closes the visitor's when the last answer ended by its own length
  (`ScaleGuardBackendHandler.ownLength`; the hop-by-hop `Connection: close` is not passed on). Server connections are reused for
  HTTP/2 and HTTP/3 requests by default (`TargetSystem.keepaliveConnections`: null or -1 = 512 waiting per server and I/O thread, 0 = none; too few for the requests under way at once means a connection opened and closed per request: 32 halved HTTP/2 throughput at 200 at once). With 24 routes or more,
  `RouteTable.findTarget` looks only at the routes of the request's host (`byHost`, rebuilt on change and every second) and falls
  back to the whole list on a miss, so the list always has the last word. Test backends need a large accept queue for bursts.
- TLS engine: `ServerTls` puts a `SniHandler` named "tls" on HTTPS connections when netty-tcnative (BoringSSL) loads; it becomes the
  `SslHandler` (same name) once the client has named its host, with one `SslContext` per certificate and per "HTTP/2 allowed"
  (weak map by `CertificateInfo`, so a renewed certificate gets a new one). `-Dscaleguard.tls.engine=jdk` (sets
  `io.netty.handler.ssl.noOpenSsl` in `ServerTls.choose`) or a platform without the library keeps the Java engine in
  `SSLServerInitializer.javaEngine`. With the library present every `SslContextBuilder` without a provider is native too (backends).
  Before the handshake ends there is no `SslHandler` in the pipeline: ask `ProtocolPipelines.isTls` (cached per channel), and read the
  chosen protocol with `SslHandler.applicationProtocol()` first (AlpnHandler). Keep `tcnative.version` at what Netty's own pom names.
  Measuring against NGINX: scratch `linux/bench.sh` style, inside Linux (Docker needs `--security-opt seccomp=unconfined` for io_uring),
  CPU µs per request from /proc, alternate the two, and take the SECOND 10 s reading: Java is still warming after a minute of load.
- Flood protection (`security/Protection`, settings JSON in `ratelimit.protect`, all off by default): `Protection.refused(ip)` is called
  only where a routed request is refused (429, firewall 403) and, after enough of them, adds an expiring entry to the blocked list from
  its own thread (`AccessLists.add` writes the database). `SlowClientGuard` is added at connection init only when switched on: header
  time and body pauses by flags and one timer per connection, no clock per read; it stands down for HTTP/2 and upgrades. Loopback is a
  trusted proxy by default, so neither the cap nor a block applies to it: test from another address.
- Reputation lists (`security/ReputationLists`, settings in `ratelimit.feeds`, none by default): each list is fetched on the
  `sg-reputation` thread, kept in `<data dir>/reputation/`, and all of them are one `IpRanges` (merged sorted IPv4 ranges, one binary
  search, private and reserved ranges dropped on reading) swapped in whole. `listed(ip)` sits next to `AccessLists.isBlocked` in the
  frontend and `GrpcProxyHandler`: one field read while no list is set. Each node fetches for itself.
- Hot path (every request) has been profiled with async-profiler (`asprof -e cpu -i 1ms -o collapsed`): no streams, no
  per-route string building, no work for features no route uses (see `RouteTable.hasKeyLookupRoutes`), no timer
  schedule/cancel per keep-alive request (`ResponseTimeoutHandler` leaves its timer running). Netty leak detection is off
  unless `io.netty.leakDetection.level` is set. Calling `read()` on the backend before the client write completes broke
  keep-alive (6 req/s) — keep read-after-write in `ScaleGuardBackendHandler`.
- Responses are streamed: `SecureProxyInitializer` adds an `HttpObjectAggregator` on the backend side only for routes with
  response caching; `ScaleGuardBackendHandler.stream` forwards head + chunks (flushed once per socket read) and reads the
  backend again only after the client accepted the last write (back-pressure). If the backend fails mid-body the client
  connection is closed (no second response). Check with `dev-tools/py/edge_backend.py` behind LbHarness (chunked,
  HEAD/204, redirects, backend dying mid-body, slow backend) plus big files and a rate-limited client against NGINX. `-Dscaleguard.streamResponses=false` restores whole-response buffering.
- `ResponseTimeoutHandler` reads no clock on the hot path: a counter of reads/writes, checked by a timer every timeout/4
  (fires between 1× and 1.25× the timeout). Netty buffer checks (`io.netty.buffer.checkAccessible/checkBounds`) default to
  false in `AppServer`'s static block and on the run.sh / Dockerfile command lines.
- Analytics storage: `access_log_rows` (repeated text as integer codes into `access_log_dims`, trace id as two BIGINTs)
  behind the view `access_log_raw` (the original column list) and `access_log`. Pre-upgrade data was renamed
  `access_log_v1` and is UNIONed in until retention empties it. Query `access_log_raw`/`access_log`, never the tables.
- Analytics replication (cluster): each node numbers its own rows (`access_log_rows.seq`, per origin = `node` column);
  `AnalyticsReplicator` (virtual thread, every `scaleguard.analytics.replicateMs`) pulls `GET /analytics/replicate?after=`
  from `ClusterManager.livePeers()` and `AccessLogStore.importRows` appends them. Cursors = max(seq) per origin from the
  table, so restarts/new nodes catch up and nothing is duplicated. With replication on, `?node=` filters locally
  (`node = ?`) instead of forwarding. Test: `clustertest/repl_test.py`-style (2 nodes sharing a route port, kill one,
  add a third).
- Performance work: compare builds with CPU µs per request, alternating old/new builds (A/B), never single runs — this
  kind of VM varies ±15% run to run. Warm up ≥ 25 s (JIT).
- OAuth (`security/oauth/`): `OAuthServer` serves `/oauth2/{token,revoke,introspect,jwks}` + RFC 8414 metadata, dispatched
  in DefaultResponseHandler before admin routes; `InboundMessageHandler.matchTarget` returns null for those paths on hosts
  whose route has `secappid` (else they'd be proxied). `OAuthGuard.check` runs per request on protected routes (verified
  tokens cached by string; RS256 only, `typ at+jwt`). Client secrets are `Secrets.hash` (salted SHA-256), shown once;
  `ClientInfo` hashes legacy plaintext secrets on load. Client OAuth settings live as JSON in `clientinfos.payload`.
  Refresh tokens: `RefreshTokens` (own table, prepared statements, single-use with family revocation). Keys/settings in
  system_properties `oauth.*` (cluster scope `system_properties/oauth`); revoked access-token jtis reload on `oauth_revocations`.
  End-to-end checks: `/tmp`-style script in dev-tools/py/oauth_test.py (44 checks).
- S3 proxy (`s3proxy/`, docs/S3_PROXY.md): target scheme `s3` → `S3ProxyHandler` (virtual thread per request; the aggregated body is
  copied before `handle` returns). Partner signature checked by `SigV4.verify`, re-signed for the real bucket. Settings and all
  secrets are one JSON in system_properties `s3proxy.config` (secrets in its `sealed` part via `AssistantSettings.encrypt`); cluster
  scope `system_properties/s3proxy`. Access log: outcome `s3`, backend `s3:{share} {key id}` (the activity view filters on it).
  OAuth: on a route with `secappid` the frontend's `OAuthGuard` result is handed to the handler (`oauthClient`; never read from a
  header) and `S3ProxyHandler.signed` lets S3-signed requests past that guard. SFTP/SCP: `SftpGate` (own port, sshd-sftp/-scp) over
  `ShareFiles`, a java.nio file system on the library's `BaseFileSystem`/`BasePath`; the library reaches for local files
  (`Path.toFile`) wherever attributes are missing, so permissions are supplied in `readAttributes` and the SCP opener.
  Storages: `Store` (S3 / `SftpStore` / `FtpStore`, commons-net / `LocalStore`: every name goes through `at()`, which resolves links
  and keeps it inside the folder; `LocalStore.refuse` bars system folders and the data dir) is what the REST calls (`Call.rest`: Basic key:secret or bearer,
  JSON answers) and `ShareFiles` use; the S3 API path talks to S3 directly and answers 501 for other storages. SFTP storages pin
  the host key (`Connection.hostKey`). `SftpClient.readDir` throws `UncheckedIOException`.
  UI name: Storage Manager (`/storage`). Target host `s3proxy` (`S3ProxyStore.ALL`) = all shares under `/{share}/`; any other host =
  that share at `/` (REST only). `RouteTable.findTarget` takes the first route that fits a host, not the longest path.
  Checks: `S3ProxyTest`, and the AWS CLI / boto3 / sftp / scp / curl against a fake bucket, the gate itself as SFTP server and a fake FTP server.
- Control agents (`agents/`, `agent/control` in Go, docs/CONTROL_AGENT.md): `AgentStore` holds agents, the instruction log (also the
  audit record) and this server's sealed Ed25519 key in system_properties `agents.config`. Agents call `/agentlink/*`
  (`AgentLinkRoute`, no admin token: one-time enrolment token, then `{"payload","sig"}` envelopes checked by `AgentStore.verify`:
  signature, ±2 min, nonce). Admins call `/agents/*`. The server only ever names an app and one of start/stop/restart/status; the
  command lines live in the agent's apps.json. Instruction bytes signed: `id\nagentId\napp\naction\nexpires` (same string in
  `accept()` in agent/control/main.go). Keys cross as raw 32-byte Ed25519 (Java adds the SPKI header). Live state (last seen,
  offered apps, nonces) is in memory on the master only: other nodes forward `/agentlink/*` and `GET /agents` with
  `MasterRouter.callMaster("agentlink", …)` (ClusterRoute). Lifecycle pending→sent→running→done | expired | lost | timeout;
  `sweep()` updates it when no agent calls. Cluster check: three nodes as in dev-tools/cluster (start.sh needs setsid: not on macOS).
  Key change (`AgentStore.requestRotation/offerKey/adopt`, agent/control/rotate.go): the agent saves a new key, offers it signed with the
  current one (`/agentlink/rotate`), and uses it only once accepted and saved as its own; `verify` takes either key (`signedBy`) until the
  first message signed with the new one, then `adopt` drops the old. Switching off or removing an agent closes its tunnel connections
  at once (`AgentTunnels.drop`) and marks it not seen.
  Application groups (`AppGroups`, state in the same document): `AgentStore.reconcile()` runs every 3 s on the master, one step per
  group; `AppGroups.plan` is the pure decision (unit-tested). Backends are real HostGroups toggled with `ConfigManager.update`;
  the address is the admin's, never the agent's word. What an agent reports lags an action: `SETTLE_MS` goes by the action meanwhile.
  A member is a machine or one of several copies on it (`Member.app`, from apps.json `ports`; `Member.key()` is its identity in views and
  the rolling list). `AppGroups.need/next/order` (pure): requests, CPU and memory decide the count; copies spread over `Agent.zone`.
  Scale to zero: `AppGroups.asleep(hostGroupId)` is asked in `ScaleGuardFrontendHandler.forward` (one field read when nothing sleeps) and
  the request is held (`hold`) until a copy serves; the last copy stays while `HostGroup.getPassive().requests` still moves.
  Healing (`Group.heal` seconds, `AppGroups.toHeal` pure, `AgentStore.heal`): a copy that runs but does not answer is restarted, one at a
  time, the same copy at most every 5 min. A group's backends have no health check unless one is set on the route, so `AppGroups.failing`
  tries a TCP connect itself (tunnel members: the backend's health only).
  Tunnel (`AgentTunnels`, agent/control/tunnel.go): for a member with `tunnel`, the backend is this server's own loopback port; a
  connection the proxy opens there is joined to a waiting agent connection (`POST /agentlink/tunnel`, signed, answered 101 in
  `DefaultResponseHandler`, then every HTTP handler leaves the pipeline). Agent connections end on the master; other nodes listen on the
  same port (`Member.tunnelPort`) and pass connections on (`dialMaster`, `/agentlink/relay`; a relay keeps bytes that follow the 101 until
  joined). `AgentStore.follow()` runs on non-masters: relays, sleeping routes, and the load report (`ClusterRoute` op `load`). The agent dials only the `address` of an app
  whose apps.json says `"tunnel": true`. Metrics (agent/control/metrics.go): machine and per-app CPU/memory with each poll, kept in `Live` only.
  Autoscaling: `AppGroups.wanted` (pure) from an EWMA of the backends' `activeConnections`, sampled 4×/s on this node only; down after `scaleguard.agents.scaleDownSeconds`.
- Logging: never log per request at INFO (throughput). Throttle (see RateLimitManager) or use DEBUG.
- HTTP/3 streams (`QuicStreamChannel`) have a `QuicStreamAddress` as remote address: get the client with
  `Http3Listener.peer(ch)`, never cast `remoteAddress()` to InetSocketAddress. `closeOnFlush` must not write a ByteBuf to a
  stream channel (its codec only takes HTTP objects).
- Cluster rate-limit modes (`ratelimit.clusterMode`): shared (sync cumulative spend, 500 ms; can overshoot by up to one
  sync interval and then pays it back), strict (every `strictRateSyncMs`=100 ms, `RateLimitSync` also publishes per-bucket
  attempts as `sg_ratelimit_usage.demand`; `RateLimitManager.rebalance()` gives each node `quota = share × tokens`, share ∝
  EWMA of local vs remote attempts; a check needs a token AND a quota token), divided, local. Test: `dev-tools/cluster/rl_test.py`.
- Ledger cluster (default without postgres.properties; docs/CLUSTER.md): a persisted write must be captured —
  `DBManager.published` → `LedgerTables.capture(table, ids)` (reads the row back, appends upsert/delete). Tables written
  with raw SQL register a `LedgerTables.Spec` (static block) and call `capture`/`captureKeys` after the write (see
  FileStorage, RefreshTokens, AccessTokenRevocations) and must be listed in `ClusterWiring`'s `setBuiltIns`. Remote
  entries are applied by delete+insert by key, then `ClusterManager.fireRemote(scopes)` runs the reload hooks. Admin
  non-GET requests are forwarded to the master by `MasterRouter` (hooked in DefaultResponseHandler; `cluster`/`signin`/
  analytics queries stay local); refresh tokens go through `MasterRouter.callMaster`. Election state (term, vote),
  origin, genesis and DR promotion live in `ledger_meta`. Tests: dev-tools/cluster (README there).
- Clustering (Postgres mode): every `DBManager` write bumps a scope in `sg_cluster_config` (SystemPropertyDB: `system_properties/<id prefix>`);
  other nodes run the reloads registered in `ClusterWiring`. A new persisted setting needs a reload hook there, and its reload
  must replace (not merge) in-memory state. `RouteTable.reload()` keeps HostGroup objects (health, connection counts).
  Singleton jobs must check `ClusterManager.isLeader()`.
- Analytics: hot path only enqueues (`AccessRecord.finish`); DuckDB work happens on `sg-access-log-writer`. Admin handlers that
  query DuckDB or call other nodes must use `RequestRoutingResponse.later(...)` (off the I/O thread).

## Verify changes (see dev-tools/README.md for details)
- Compile only: `mvn -q -DskipTests compile`
- Proxy/WAF/rate-limit end-to-end: `LbHarness` + Go backend + `py/waf_test.py`, `py/waf_live.py`, `go/count`
- HTTP/3: `java/H3Client.java` (Netty HTTP/3 client: `H3Client host port path [n] [concurrency] [authority]`), or put
  Envoy in front as an HTTP/1.1 → HTTP/3 forwarder (`http3_protocol_options` upstream) and drive it with wrk
- Cluster: two nodes on one Postgres (`-Duser.home` per node with its own `postgres.properties`, distinct `-Dport` and
  `-Dscaleguard.nodeName`); routes on a shared port are load-balanced between local nodes by SO_REUSEPORT
- HTTP/2 + gRPC: `go/h2backend.go` + `go/h2check.go` (unary, streaming both ways, bidi, 4 MiB, 200 concurrent, WAF/no-route/
  rate-limit/backend-down statuses), over h2c and TLS
- DNS: `DnsHarness` + `py/upstream.py` + `py/test_dns.py` (29 checks)
- Load: `go/load http://localhost:8080/ 50 10`; compare against direct backend to see proxy overhead
- Benchmarks seen on a 2-vCPU box (server + backend + load generator sharing CPUs): proxy ~8–12k req/s
  (io_uring ≈ +45% vs epoll), WAF on ≈ −20–25%, DNS ~80–110k answers/s, gRPC unary via proxy ~7k calls/s h2c,
  ~5.8k TLS (one client connection, 50 concurrent calls).
