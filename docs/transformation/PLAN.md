# Ordered plan

Nothing here is started. Each phase stops for approval. Effort is a range for one engineer working with the existing
tooling and is an estimate, not a commitment.

Phases are lettered so they are not confused with the roadmap's numbers; the mapping is in the table.

| Phase | Roadmap phase | What | Depends on | Effort | Risk |
|---|---|---|---|---|---|
| A0 | 0 | Decisions ([DECISIONS.md](DECISIONS.md)), performance baseline, versioned releases | none | 2 to 4 days | Low |
| A | 1 | Finish the agent | A0 | 2 to 3 weeks | Low to medium |
| B | 5 | Replay safeguards | A0 | 1 week | Low |
| C | 4 (part) | Admin users, roles, signing key | A0 | 1 to 2 weeks | Medium |
| D | 6 | Observability for machines and tunnels | A | 1 to 2 weeks | Low |
| E | 3 | Server-defined workloads | A, ADR 3 accepted | 3 to 5 weeks | Medium to high |
| F | 2 | Private network | A, ADR 4 accepted, Linux test machines | 2 to 3 months | High |
| G | 7 | Repair | C, D | 3 to 5 weeks | High |
| (H) | 4 (rest) | Identity-aware policy, attestation | C | not estimated | Medium |

Why this order and not the roadmap's: the private network (roadmap phase 2) is the largest and least testable piece
and nothing else needs it. Replay safeguards and the signing key are small and close weaknesses that exist today
([RISKS.md](RISKS.md), findings 1, 3, 4). Phase 3 is largely built already; what remains depends on a decision.

## Status on 1 January 2027

| Done and on main | Waiting, and for what |
|---|---|
| A1 key change and immediate revocation | **A0 baseline and versioned tags**: a machine and load to measure on; a yes to changing how releases are tagged |
| A3 approval for new agents | **A2 state in tables**: not needed at today's size and a risky migration; worth doing only when the number of agents calls for it |
| A4 install as a service | **A6 signed self-update**: where the release signing key is kept is the owner's call |
| A5 cancel an action | **C users, roles, signing key**: ADR 2; the key is also the cluster's and the secret store's ([RISKS](RISKS.md), finding 1) |
| B replay safeguards | **D, the rest**: metric history, percentiles, alert grouping |
| D agents in `/metrics`, alert rule | **E workloads**: ADR 3 |
| | **F private network**: ADR 4 and two Linux machines on separate networks |
| | **G repair**: after C and D |

Everything done is an option that is off unless used, except two deliberate changes: switching an agent off now takes
effect at once, and the alert rule `agent` is on by default like the other rules (it only sends where a channel is set up).

## A0: before anything is built

- Accept or reject each decision record.
- Performance baseline: fixed machine, fixed load, recorded throughput and p50/p95/p99 with `dev-tools/go/load`, for
  plain proxying and with the WAF on. Stored next to these documents.
- Release tags that are not overwritten (`v2.1.0`, …), so a phase that migrates data has a version to return to.

**Done when:** the decisions are recorded, the baseline file exists, and the next publish creates a new tag.

## A: finish the agent

Slices, each shippable on its own and off the request path:

| Slice | Files | Acceptance | Roll-back |
|---|---|---|---|
| A1 Key rotation and revocation (**built**, see docs/CONTROL_AGENT.md) | `agents/AgentStore`, `AgentLinkRoute`, `agent/control/main.go` | An agent takes a new key without enrolling again; the old key is refused on `/agentlink/poll`, `/result` and `/tunnel`; a revoked agent's open tunnel connections are closed within one check-in | The old key stays accepted until the agent confirms the new one |
| A2 State in tables (ADR 6) | `agents/AgentStore`, `db/`, `cluster/LedgerTables`, `ClusterWiring` | Existing `agents.config` is imported on first start; two nodes agree after a change; a restart loses nothing; 1,000 simulated agents poll without the store being rewritten per poll | The document is still written for one release; a flag reads it instead |
| A3 Approval step (**built**) | `AgentStore`, `AgentRoute`, Agents page | With approval on, an enrolled agent can poll but receives no instruction and opens no tunnel until approved. Off by default | Setting off |
| A4 Service install (**built**; what it writes is tested, it was not run against a real systemd or launchd) | `agent/control`, docs | `install` and `uninstall` create and remove a systemd unit (Linux) or launchd job (macOS) running as an unprivileged user; uninstall leaves no files but the audit log | Manual removal documented |
| A5 Cancel (**built**) | `AgentStore`, agent | A running action can be cancelled; the agent stops the command and reports `cancelled`; a duplicate cancel is harmless | none needed |
| A6 Signed self-update | release scripts, agent | The agent replaces itself only with a file whose signature matches a release key pinned at enrolment, and returns to the previous file if the new one fails to check in. Off by default | The previous binary is kept |

**Smallest first slice: A1.** It is additive, touches nothing on the request path, and the roadmap's Phase 1
acceptance list requires it.

Not planned: mutual TLS (ADR 5), Windows (no test machine).

## B: replay safeguards

**Built** (1 January 2027), each as an option so that nothing existing changes: a recording started with `redact`
(ticked by default on the Record & replay page; off by default for API callers, whose replays rely on recorded
credentials) stores `[redacted]` for credentials; `-Dscaleguard.traffic.retentionDays` removes old stored requests;
`-Dscaleguard.traffic.replayTargets` limits where replays may go. Replays from the page already default to GET only.
Left: compressed bodies are not looked into; nothing is encrypted at rest.

| Slice | Acceptance |
|---|---|
| B1 Redaction | New recordings drop `Authorization`, `Cookie`, `Set-Cookie`, `Proxy-Authorization` and configured headers and JSON fields before anything is stored; a test stores a request with each and finds none in `traffic_captures` or the logs. Existing recordings are unchanged and marked as unredacted |
| B2 Retention | Captures older than a set number of days are deleted; default keeps today's behaviour for existing recordings and applies a limit to new ones |
| B3 Replay targets | A replay to a host outside an allowlist is refused; write methods are skipped unless the run is marked as a sandbox by the operator; both are shown in the run's report |

Roll-back for each: a setting restores the previous behaviour.

## C: admin users, roles and the signing key

Named admin users with owner, operator and viewer roles; a random, sealed, rotatable signing key for admin tokens;
a separate node credential. The existing admin is the first owner. Acceptance: a viewer cannot change anything; a
removed user's token stops working at once; rotating the key does not need a password change; an installation
upgraded from today signs in exactly as before.

## D: observability

**Partly built** (1 January 2027): agents, application groups and tunnels in `/metrics`, and an alert rule (`agent`)
for an agent that stops calling in or a tunnel without connections. Left: metric history for machines, latency
percentiles in `/metrics`, alert grouping.

Machine and application metric history (bounded, in the analytics database), agents and tunnels in `/metrics`,
latency percentiles in `/metrics`, alert rules for "agent gone" and "tunnel down", alert grouping. Acceptance: kill
a test application, see one alert and one recovery, and the history around it.

## E: server-defined workloads

Only if ADR 3 is accepted. A Docker adapter on machines that opt in: image by digest from listed registries, limits,
ports, readiness probe, rollout one machine at a time with roll-back to the previous digest. Acceptance as in the
roadmap's Phase 3, plus: a machine that has not opted in refuses every workload instruction.

## F: private network

Own design document first (ADR 4). Linux to Linux, direct connection, then relay. Acceptance as in the roadmap's
Phase 2. Not started without two Linux machines on separate networks.

## G: repair

Advisory only at first, built on the existing assistant. Acceptance as in the roadmap's Phase 7.

## For every slice

1. State the files, the compatibility risk and the tests before writing code.
2. New behaviour off by default; nothing on the request path beyond one field read when unused.
3. A unit test for each decision, and an end-to-end check on a local server in an isolated folder.
4. The full suites ([baseline](ASSESSMENT.md#test-baseline)) before each commit, and the earlier end-to-end checks
   for the area touched.
5. `docs/API.md` and `docs/openapi.yaml` updated with any endpoint or field.
6. A report: what changed, evidence, what was not checked, how to turn it off.
7. Stop for approval. Publishing is always a separate, explicit request.
