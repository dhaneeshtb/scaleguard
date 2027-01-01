# ScaleGuard transformation: Phase 0

The audit and plan asked for by the transformation roadmap (Connect, Secure, Scale, Observe and Heal). Phase 0 is
read-only: these documents describe the code as it is and propose what to change. **Nothing is built until a phase is
approved.**

| Document | What it holds |
|---|---|
| [ASSESSMENT.md](ASSESSMENT.md) | What the repository is today, the current-versus-target table, and the test baseline |
| [DECISIONS.md](DECISIONS.md) | The decisions to take before building (architecture decision records), each with a recommendation |
| [RISKS.md](RISKS.md) | Risk register, including weaknesses found in existing code |
| [PLAN.md](PLAN.md) | The ordered backlog: phases, slices, acceptance tests, effort, rollback |

Audited at commit `068fd0b` on 1 January 2027.

## How sure each statement is

- **Verified**: read in the source or observed in a test run for this audit; the file is named.
- **Not found**: searched for and not found. That is weaker than proven absent; the search is named.
- **Not done**: the roadmap asks for it and this audit did not do it. These are listed at the end of the assessment.

## The three decisions that block everything else

1. Tenants: build multi-tenancy, or declare ScaleGuard single-tenant ([ADR 1](DECISIONS.md#adr-1-tenants)).
2. May the server define what runs on a machine, or only name what the machine already lists ([ADR 3](DECISIONS.md#adr-3-who-defines-what-runs-on-a-machine)).
3. Where the work lands: a branch per phase, or main as today ([ADR 8](DECISIONS.md#adr-8-where-the-work-lands)).
