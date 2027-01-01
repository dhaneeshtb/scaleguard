# Risk register

Likelihood and impact are judgements, not measurements. "Existing" means the weakness is in the code today,
independent of the roadmap.

## Existing weaknesses found during the audit

| # | Finding | Where | Impact | Proposed handling |
|---|---|---|---|---|
| 1 | The key that signs admin tokens is derived from the admin user name and password (`SECRET_KEY` = their Base64). Someone who knows the password can already sign in, so the real gaps are that tokens cannot be revoked without changing the password and that a token of any lifetime can be made offline. The same derived key is what cluster nodes use to sign in to each other and what seals stored secrets (`derivedKey`), so replacing it is a cluster and storage change, not a sign-in change alone | `http/auth/AuthUtils` | Medium (first rated High; lowered on a closer look) | A random signing key kept sealed in the configuration database, rotated independently of the password; existing tokens stay valid for one lifetime. Part of ADR 2 |
| 2 | One admin account, no roles | `AuthUtils.isTokenValid` | Medium | ADR 2 |
| 3 | Traffic recordings keep complete request and response headers and bodies, including credentials, unencrypted, until the recording is deleted | `analytics/TrafficRecorder` (`headersJson`, `traffic_captures`) | High where recordings are used on real traffic | Phase B of the plan: redaction on by default for `Authorization`, `Cookie`, `Set-Cookie` and configured fields; retention |
| 4 | Replay sends recorded requests to whatever URL it is given, write methods included unless the operator filters methods for that run | `analytics/TrafficReplayer` | High if pointed at a live system | Phase B: target allowlist; writes blocked unless the run is explicitly marked as a sandbox |
| 5 | Nodes sign in to each other with an admin token, and the tunnel relay accepts any valid admin token | `cluster/MasterRouter`, `agents/AgentTunnels.relay` | Low today (an admin already controls everything); grows with roles | A node credential distinct from admin tokens once ADR 2 lands |
| 6 | Agent state is one document rewritten on every change | `agents/AgentStore.persist` | Medium: slow and contention-prone beyond tens of agents | ADR 6 |
| 7 | macOS agent binaries are not signed or notarised; a browser download is killed by the system | release files | Low (a `curl` download works; documented) | Apple Developer signing when an account is available |

Findings 1, 3 and 4 are worth fixing whether or not the roadmap goes ahead.

## Risks of the transformation

| # | Risk | Likelihood | Impact | Mitigation |
|---|---|---|---|---|
| 8 | A change for a new module alters behaviour of existing routes | Medium | High | Every new capability off by default; one field read on the request path when unused (the pattern used for scale to zero and tunnels); the earlier end-to-end checks rerun per slice; full suites before each commit |
| 9 | Retro-fitting tenants corrupts or mixes existing data | High if attempted | High | ADR 1: do not attempt it now |
| 10 | Server-defined workloads turn the agent into a remote shell | Medium | High | ADR 3: opt-in per machine, images by digest from listed registries, no free-form command without the machine's consent |
| 11 | The private network needs privileges, kernel features and network conditions that cannot be tested on the development machine | High | High | ADR 4: own design, Linux test machines, a helper separate from the agent; no claim of support for a platform that was not tested |
| 12 | Scope: seven product areas, one maintainer | High | Medium | One vertical slice at a time, each independently useful; stop after each phase |
| 13 | The hot path slows down as features accumulate | Medium | Medium | A performance baseline before Phase A; compare builds alternately under identical load; investigate any change over 5% |
| 14 | A rolling release tag replaces files in place, so there is no earlier version to roll back to | Medium | Medium | Versioned release tags before Phase A ships anything that migrates data |
| 15 | An AI repair feature acts on untrusted log content | Medium | High | Phase G only: advisory first, isolated worktrees, no production credentials, deterministic health gates |
| 16 | New dependencies (WireGuard tooling, a container client) add licence and maintenance burden | Medium | Low | Each justified in its phase's design; the agent stays standard-library only unless a phase shows why not |

## Unresolved questions

- Is ScaleGuard ever to be offered to several organisations from one installation? (ADR 1)
- Which machines are available for Linux and network testing? (Phase F)
- Is there an Apple Developer account for signing the macOS agent? (Risk 7)
- What hardware and load define the performance baseline? (Risk 13)
