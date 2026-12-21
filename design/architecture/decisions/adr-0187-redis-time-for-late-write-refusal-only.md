# ADR 0187: Redis TIME for late-write refusal only

## Status

Accepted

## Implementation Status

The refusal-only exception is accepted target state. This decision does not qualify clock continuity, an installed control plane, or activation.

## Canonical Design

- [Redis Lua Patterns](../system-architecture-redis-lua-patterns.md)
- [Redis Script Rollout and Compatibility](../system-architecture-redis-script-rollout-and-compatibility.md)

## Decision Record

- Decision date: 2026-12-06
- Decision key: `REDIS-07`
- Primary capability: `SF-2.2` Redis topology, contracts, and safe evolution
- Affected capabilities: `GR-1.3`, `PO-4.4`
- Decision owner: FireMUD human product and architecture owner
- Consultation: human owner approval of the narrow pre-write refusal rule for the region handoff review
- Human review status: Completed
- Human review date: 2026-12-06
- Human review disposition: Accepted
- Review source: `REDIS-07`

## Context

[ADR 0084](./adr-0084-evidence-scoped-redis-lua-compatibility.md) requires deterministic writes. A command can outlive the caller's pre-dispatch check; the script may need to refuse a late write at the point of execution without using time to decide what is written.

## Decision

Before any mutation, a script may read Redis `TIME` only to return an explicit no-mutation refusal at or after its declared cutoff. The sample does not select a mutation, derive keys or values, extend a deadline, or authorize an otherwise refused write. The caller declares the cutoff and any independent lease expiry; a successful script uses those declared values unchanged. All other rules in ADR 0084 remain in force.

## Alternatives Considered

- **Keep the caller-side check only.** This needs no Redis clock, but a submitted command can execute after the caller's check or timeout. A caller cannot refuse that write once the command reaches Redis.
- **Use Redis `TIME` to calculate written values.** This would let execution time change lease expiry or stored timestamps. It weakens the deterministic-write contract rather than just refusing late work.

## Consequences

Required proof covers before, at, and after the cutoff, including that refusal has no write effect and that a successful path writes the same declared values. Redis replication of script effects does not prove clock agreement, continuity, or durability. Exact deployment qualification and explicit activation approval remain separate requirements.

## Reversibility and Revisit Triggers

The exception leaves key identities and successful write values unchanged. A different execution-time guard could replace it if it gives the same explicit no-mutation refusal without changing successful writes. Revisit the choice if a qualified replacement becomes available or deployment evidence cannot establish the clock behavior the cutoff needs. Reconsidering the guard does not extend the cutoff or authorize activation.
