# ADR 0052: Redis Liveness Lease with Durable Executor Fence

## Status

Accepted

## Implementation Status

Current durable ownership remains game-instance-scoped. True region-partitioned lease installation, post-install revalidation, takeover reconciliation, and their focused proof remain partial; the live ownership/fence checks do not establish the complete region-scoped protocol.

The region-scoped `RegionStatus.executorFence` installation described by this ADR is target-state. Current-live durable ownership remains instance-scoped in `RuntimeOwnershipStatus.executorFence`; its opaque generation token is the live stale-writer fence and does not establish that the target region-scoped installation is shipped.

## Canonical Design

- [Tick System and Runtime Design](../system-architecture-ticks.md)

## Decision Record

- Decision date: 2026-07-19
- Decision key: `TICK-02`
- Primary capability: `GR-1.3` Region leases, fencing, and executor coordination
- Affected capabilities: `GR-1.2`, `GR-1.4`, `SF-2.2`, `SF-2.3`, `PO-4.2`
- Decision owner: FireMUD human product and architecture owner
- Consultation: human-led adversarial review of `TICK-02`, including validation, PostgreSQL-only alternative, and independent tie-break passes
- Human review status: Completed
- Human review date: 2026-07-19
- Human review disposition: Revised
- Review source: `TICK-02`

## Revision of 26 December 2026

The human product and architecture owner approved this change on 2026-12-26. It is recorded under [Post-Archive Revisions](../../project-management/design-alignment/consequential-decision-inventory.md#post-archive-revisions-of-existing-decisions) and is not built yet. Where it differs from the text below, this section applies.

- Redis holds the region's lease and wake-up hints. The waiting queue, the pending tick, tick metadata and staging-specific entity locks are not kept in Redis for proposed regional execution. Their place is taken by the region's PostgreSQL row, its saved commands and its one open batch. This does not supersede the accepted [operation-specific actor-lock and durable barrier contract](../system-architecture-transactions.md#droppickup-targeting-and-actor-fence-critical-section); regional integration and key-family/reset proof remain prerequisites to cutover under pending [ADR 0191](./adr-0191-regional-command-execution.md).
- The two-part ownership protocol stays: acquire the lease, install the durable fence, check the lease again, and only then work. The lease is checked again before every dispatch to a domain owner, and its loss still stops the region at once.
- Steps 5 and 7 compare the region epoch with the durable region row, because no Redis tick metadata exists to compare it with. Lease renewal still compares the exact Redis token.
- A new owner settles and finishes the one open batch before it starts new work. There is no Redis pending state to reconcile or clear.
- For proposed regional execution, a reset advances the epoch and sets the tick baseline in PostgreSQL. The Redis staging baseline and its `-1` to `0` compare-and-set no longer exist. A lost lease key is simply acquired again.

The [regional command contract](../system-architecture-ticks.md#proposed-regional-command-contract) holds the exact transitions.

## Context

Redis is already required for region queues, locks, timers, pending state, and low-latency liveness, while PostgreSQL is required for durable batches, effects, commit watermarks, and recovery. A Redis lease alone cannot stop SQL work from a paused stale executor. A loosely sequenced Redis lease plus PostgreSQL fence also permits an acquire/loss race in which a claimant installs a durable fence after losing the lease.

Making PostgreSQL the sole expiring lease would remove that two-store handoff but introduce continuous deadline updates, WAL and connection pressure across independently ticking regions without allowing gameplay to continue when Redis is unavailable. FireMUD therefore retains the two-part model with an explicit install-and-revalidate protocol.

## Decision

The identities are distinct:

- `regionEpoch` is the durable semantic timeline generation and changes only for reset, topology replacement, or another intentional timeline severance.
- `executorFence` is a never-reused durable ownership generation installed once for each successful new lease ownership generation. Renewal does not change it.
- The Redis region lease token is an opaque ephemeral proof of current liveness possession.
- Entity lock tokens prove only their individual Redis locks and are not region ownership generations.

Canonical ownership protocol:

1. Acquire the region's Redis lease without an expected active lease token: atomically claim only an absent or expired key using a unique opaque ownership token and a caller-supplied `lease_ttl_ms` validated as a positive integer before inspecting or mutating lease state, returning bounded `ACQUIRED` or `BUSY`. Missing, malformed, zero, or negative values return non-mutating `INVALID_ARGS`. This proves Redis liveness possession only; it does not establish the semantic `regionEpoch`.
2. **Target-state:** install a new region-scoped PostgreSQL `RegionStatus.executorFence` with compare-and-set against the expected `regionEpoch` and prior ownership state; record the owner and a non-secret correlation of the Redis ownership token. Current-live writes continue to use the instance-scoped `RuntimeOwnershipStatus.executorFence` boundary described above.
3. Revalidate that the same Redis lease token is still current after fence installation. A claimant that lost the lease before revalidation remains inert even if its fence transaction committed.
4. Only then may the executor stage work.
5. Every post-acquisition region lease renewal and tick/lock Lua mutation compares the expected Redis token and region epoch. Renewal validates the same positive-integer `lease_ttl_ms` contract before inspecting or mutating lease state and never advances `executorFence`. No shared numeric minimum or maximum is selected here; that bound remains a pending settings-owner decision.
6. Every durable batch creation, ledger transition, commit watermark, recovery write, and region control mutation compares the current PostgreSQL region epoch and executor fence.
7. Immediately before dispatching authoritative domain effects, revalidate that Redis still holds the same expected lease token and that the expected `regionEpoch` still matches the current Redis metadata/durable owner state. Stable effect identity and domain guards protect the residual race after dispatch.
8. A new owner acquires Redis, installs a newer durable fence, and reconciles or abandons prior-fence unfinished batches only where the canonical evidence policy permits; inconclusive work remains reconciliation-required before staging a new tick. Terminal outcomes for older or historical reconciliation remain in the durable ledger/reconciliation records under their original epoch and root effect identity; they must not overwrite or regress `tick:{tenantRegionTag}:meta`, which is updated only by the current epoch's scheduler timeline.

Redis outage, partition, lease expiry, or lease uncertainty stops region execution immediately. PostgreSQL outage may allow bounded Redis renewal to avoid unnecessary ownership churn, but no new durable batch, effect dispatch, commit, or success result begins until the durable fence is revalidated.

A reset first advances `regionEpoch` and invalidates/advances durable ownership, then clears or rebuilds Redis. Reset recovery initializes `tick:{tenantRegionTag}:meta` while the scope remains fenced with `current_tick_id = -1` and `current_tick_state = APPLIED`; this Redis staging baseline is distinct from durable PostgreSQL `lastCommittedTickId = -1` and does not authorize hot-path recovery. After the owner-defined recovery release, the first fenced staging CAS must advance exactly `-1 → 0` (and `APPLIED → STAGED`); subsequent ticks follow the ordinary immediate-next-tick transition from a terminal prior state. Ordinary executor handoff changes only `executorFence`; it does not bump the epoch. PostgreSQL-only execution is never a fallback for Redis lease failure.

## Consequences

- Stale executors are rejected both in Redis coordination and durable control writes.
- Region lease renewal remains cheap and avoids continuous PostgreSQL expiry updates.
- Ownership acquisition is a deliberate two-store protocol with more states and recovery obligations than a single-store lease.
- Neither Redis-only nor PostgreSQL-only availability is sufficient for new tick progress.
- Durable fence comparisons add no separate database round trip where the tick-control mutation already writes PostgreSQL, but ownership installation and reconciliation add takeover latency.

## Alternatives Considered

### PostgreSQL-Only Expiring Region Lease

Rejected for the current architecture because high-frequency renewal would add database write churn while Redis remains a required tick dependency. It remains the strongest simplification alternative if measured region counts or Redis/SQL handoff incidents show the dual-store protocol is worse.

### Redis Lease Alone

Rejected because a paused executor may retain in-flight SQL authority after losing Redis ownership.

### Separate Consensus Service

Rejected because it adds another operational authority without removing the PostgreSQL durable-write fence or Redis tick dependency.

## Implementation and Proof Obligations

Prove that losing the lease before fence installation or between installation and revalidation leaves the claimant unable to work. Cover a paused stale executor, Redis partition, PostgreSQL outage and effect dispatch racing lease loss. Renewal must check the exact lease token without advancing the fence. No path may fall back to unfenced execution.

For region execution, prove that a successor settles and finishes any open batch in its original epoch before new work or an epoch change. Ordinary handoff preserves the epoch and committed progress.

For regional-command execution, prove that reset advances the epoch, invalidates the prior fence and sets the PostgreSQL tick watermark to `-1`. Reject writes with the old epoch or fence. After recovery release, verify that the first commit under the revalidated lease and current fence advances the watermark exactly once from `-1` to `0`. Exercise both a batch finish and a fenced empty tick. Neither path requires a Redis staging baseline.

For the legacy Redis staging executor, retain proof of reset ordering, including the separate fenced Redis `current_tick_id = -1` and `current_tick_state = APPLIED` baseline and the first exact `-1 → 0` (`APPLIED → STAGED`) fenced staging CAS after recovery release. The PostgreSQL watermark and Redis staging baseline remain distinct, as specified by the [canonical reset consequences](../system-architecture-redis-reset-and-recovery.md#canonical-reset-sequence-boundary).

## Reversibility and Revisit Triggers

The fence and token fields permit migration to PostgreSQL-only leasing without changing effect identity or region epochs. Revisit if measured renewal load is negligible and two-store handoff failures dominate, Redis is removed from the tick hot path, or a dedicated consensus substrate becomes justified.
