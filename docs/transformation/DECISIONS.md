# Decisions to take before building

Each is a proposal with a recommendation. None is decided. Status changes to *accepted* or *rejected* when the owner
says so; the plan is then adjusted.

## ADR 1: Tenants

**Status:** proposed. **Blocks:** every phase.

**Context.** The roadmap scopes everything by tenant. The code has none: one admin, one set of routes, one set of
agents ([assessment](ASSESSMENT.md#assumed-by-the-roadmap-absent-in-the-code)).

**Options.**
1. *Single-tenant, stated plainly.* One installation serves one organisation. Isolation between organisations is by
   running separate installations. Remove tenant wording from the roadmap's acceptance tests.
2. *Tenants as a first-class entity.* A tenant column on every table, tenant derived from the signed-in user on every
   admin call, agents and routes owned by a tenant. Touches all 34 tables, every admin endpoint, the cluster ledger
   and the console.

**Recommendation:** option 1 now. Option 2 is several months on its own and puts every existing installation through
a data migration; nothing in today's use asks for it. Revisit if ScaleGuard is to be offered as a hosted service.

## ADR 2: Users and roles

**Status:** proposed. **Blocks:** Phase 1 acceptance ("role-based controls"), Phase 4.

**Context.** One admin account; its password also derives the key that signs admin tokens
([risk 1](RISKS.md)).

**Recommendation:** add named admin users with three fixed roles (owner, operator, viewer), stored in the existing
configuration database, with the existing single admin kept as the owner so no installation is locked out. Fixed
roles, not a permission editor. This is independent of tenants and worth doing whatever ADR 1 decides.

## ADR 3: Who defines what runs on a machine

**Status:** proposed. **Blocks:** Phase 3 workloads, agent self-update.

**Context.** Today the commands live in `apps.json` on the machine; the server can only name an application and one
of four actions. That is the agent's main safety property. Phase 3 wants the server to send a workload definition
(image, command, limits).

**Options.**
1. *Keep the rule.* The machine's owner lists applications; the server scales among them. Already built.
2. *Server-defined workloads, opted into per machine.* A machine that sets `"workloads": true` accepts signed
   definitions restricted to container images from registries it lists, pinned by digest, with limits. Machines that
   don't set it behave as today.

**Recommendation:** option 2, as a separate runtime adapter, off by default on both sides. It must not weaken
option 1 for machines that don't opt in.

## ADR 4: The private network

**Status:** proposed. **Blocks:** Phase 2.

**Recommendation:** WireGuard (kernel on Linux, `wireguard-go` elsewhere), managed by a small separate helper that
holds the only elevated privilege. The server distributes public keys and allowed addresses and never sees traffic
or private keys. The existing agent tunnel stays as the way to publish one application; the two are different
products and should stay visibly different. Before any code: a design document of its own and two Linux test
machines on separate networks, which the current development machine cannot provide.

## ADR 5: Agent transport

**Status:** proposed.

**Context.** The roadmap asks for mutual TLS. The agent uses ordinary TLS with every message signed by a device key,
a pinned server key, timestamps and nonces.

**Recommendation:** keep it. It gives the properties mutual TLS is wanted for (device identity, replay protection,
refusal of a look-alike server) and works through ordinary HTTPS proxies and load balancers, which client
certificates often do not. Record it as a deliberate deviation.

## ADR 6: Where agent state is kept

**Status:** proposed. **Blocks:** the roadmap's 1,000-agent target.

**Context.** Agents, groups and the instruction log are one JSON document rewritten on each change.

**Recommendation:** move to tables (`agents`, `agent_instructions`, `app_groups`) through the existing `DBManager`
and ledger capture, with a one-time import of the document and the document kept readable for roll-back during one
release. Do it before adding more agent features, not after.

## ADR 7: Services

**Status:** proposed.

**Recommendation:** stay one Java server plus the agent. The only new process the roadmap justifies is the network
helper of ADR 4, because it needs privileges the agent should not have. No split into seven services.

## ADR 8: Where the work lands

**Status:** proposed.

**Context.** The roadmap says a branch per phase and nothing published without permission. The project's practice is
to commit to main and publish a rolling release on request.

**Recommendation:** keep main for slices that are additive and off by default, as the December 2026 agent work was.
Use a branch for Phase 2 and for the storage move of ADR 6, where a half-finished state on main would be harmful.
Releases stay on explicit request.

## ADR 9: Order of phases

**Status:** proposed.

**Recommendation:** not the roadmap's order. Foundations and cheap security gaps first, the private network late:
decisions, agent completion, replay safeguards, observability, workloads, private network, repair. Reasons and
detail in [PLAN.md](PLAN.md).
