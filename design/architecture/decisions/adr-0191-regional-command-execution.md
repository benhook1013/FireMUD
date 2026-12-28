# ADR 0191: Regional command execution

## Status

Proposed - Pending Human Review

## Implementation Status

World stores regional move answers. The player path still uses its existing executor until the [regional cutover](../system-architecture-ticks.md#proposed-regional-command-contract).

## Canonical Design

- [Regional commands and recovery](../system-architecture-ticks.md#proposed-regional-command-contract)
- [Redis inventory](../system-architecture-redis.md#regional-command-storage)
- [Gameplay call limits](../system-architecture-overview.md#gameplay-hot-path-policy-canonical)

## Decision Record

- Proposal date: 2026-12-28
- Decision key: `REGIONAL-COMMANDS`
- Primary capability: `GR-1.2` regional execution
- Affected capabilities: `GR-1.4`, `SF-2.2`, `SF-2.3`, `PO-4.2`
- Decision owner: FireMUD human product and architecture owner
- Consultation: [26 December decision inventory](../../project-management/design-alignment/consequential-decision-inventory.md#post-archive-revisions-of-existing-decisions)
- Human review status: Pending
- Human review date: Not yet reviewed
- Human review disposition: Pending
- Review source: `AI-AUTHORED-PENDING`

## Context

The inventory records the 26 December decisions in amendments to existing records. This proposal brings the regional execution changes together for review. The original records and their review history stand. The proposal changes no other executor, session binding or authentication rule.

## Proposed amendment

- Under [ADR 0009](./adr-0009-coordination-redis-ownership-boundary.md) and [ADR 0058](./adr-0058-class-specific-redis-loss-outcomes.md), Game Session saves each waiting command once in PostgreSQL. Redis holds the region lease and optional wake-up hints. Losing a hint cannot lose a command.
- Under [ADR 0052](./adr-0052-redis-liveness-lease-with-durable-executor-fence.md), install the durable fence and revalidate the lease before working. Check the lease before each domain dispatch. Losing it stops the executor.
- Under [ADR 0065](./adr-0065-deterministic-fair-entity-tick-scheduling.md) and [ADR 0071](./adr-0071-durable-tick-commit-before-fenced-coordination-cleanup.md), seal one batch, preserve its order through recovery and commit its results and watermark together. A truly idle tick needs only a fenced watermark commit. Neither path creates Redis staging state to clear.
- Under [ADR 0056](./adr-0056-one-hot-path-fan-out-owner.md), Game Session owns the MOVE deadline, retries and dispatch to World. Game Logic decides the moves using one World read for the batch. This is the sole nested call. Both services count toward the two-participant limit.

## Alternatives and consequences

Keeping a second command queue in Redis would require comparing and recovering two copies after a failure. Having Game Logic also apply movement would split control over the sealed batch and its retries. The regional design instead puts queue traffic on PostgreSQL and makes an unresolved batch block further ticks in that region.

Before cutover, prove bounded selection under load, refusal after lease loss, identical results after a lost World reply and takeover with a sealed batch. Revisit the design if database contention prevents the target cadence. Changing executors requires draining sealed work and fencing the old owner first.
