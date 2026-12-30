# ADR 0071: Durable Tick Commit Before Fenced Coordination Cleanup

## Status

Accepted

## Implementation Status

The durable commit protocol remains a target. Proof of batch and source-claim ordering, fenced empty ticks, heartbeat publication and crash recovery remains incomplete. Redis cleanup fencing applies only to paths that stage work in Redis.

## Canonical Design

- [Tick System and Runtime Design](../system-architecture-ticks.md)
- [Tick Failure and Operations](../system-architecture-tick-failures-and-operations.md)
- [Redis Lua Patterns](../system-architecture-redis-lua-patterns.md)

## Decision Record

- Decision date: 2026-07-19
- Decision key: `TICK-19`
- Primary capability: `GR-1.4` runtime recovery, replay, and reconciliation
- Affected capabilities: `SF-2.3`, `GR-1.3`, `PO-4.2`
- Decision owner: FireMUD human product and architecture owner
- Consultation: human-led adversarial review with independent validation of atomic ordering, crash windows, cleanup fencing, heartbeat publication, and collapsed-boundary alternatives
- Human review status: Completed
- Human review date: 2026-07-19
- Human review disposition: Revised
- Review source: `TICK-19`

## Revision of 26 December 2026

The human product and architecture owner approved this change on 2026-12-26. It is recorded under [Post-Archive Revisions](../../project-management/design-alignment/consequential-decision-inventory.md#post-archive-revisions-of-existing-decisions) and is not built yet. Where it differs from the text below, this section applies.

- Region execution stages nothing in Redis, so there is no Redis pending state or staging entity lock to clear after a commit. Operation-specific actor locks keep their own [acquire and release rules](../system-architecture-transactions.md#droppickup-targeting-and-actor-fence-critical-section) and are not part of tick cleanup. `coordination_cleared` and its compare-and-delete no longer apply to it.
- For proposed regional execution, the only completion gate for tick `N+1` is `durable_committed` for tick `N`. For a tick with work, the batch, its results and the region's watermark commit together in PostgreSQL under the current fence.
- At a truly empty boundary, [ADR 0077's fenced watermark transaction](./adr-0077-durable-global-effect-fanout-and-lightweight-idle-ticks.md#idle-cadence) establishes `durable_committed` without a batch. Heartbeat publication follows the commit on both paths.
- Recovery reads the committed watermark and any open batch in PostgreSQL. It does not compare them with Redis.
- Durable-first order, effect identity, owner guards and the heartbeat rules are unchanged. Losing or clearing Redis still proves nothing about a commit.

The [regional command contract](../system-architecture-ticks.md#proposed-regional-command-contract) holds the transitions.

## Context

Durable gameplay commit and removal of Redis coordination state are different boundaries. Treating Redis cleanup as evidence of domain commit can silently lose work, while retaining old pending state after a durable commit can block or interfere with the next tick. A crash can occur between every PostgreSQL, heartbeat, and Redis step, so recovery cannot depend on a cross-store atomic transaction.

The lifecycle needs one durable authority, an exact cleanup identity, and an explicit rule for heartbeat publication before cleanup without admitting the next tick early.

## Decision

Game Session owns the tick lifecycle. Redis contains disposable coordination state and does not share lifecycle authority.

For a work-bearing tick, before Redis staging, Game Session durably creates the unique tick batch, selected-work manifest, and `SCHEDULED` effect ledger rows. Selected source work remains discoverable until that durable association exists. Domain effects execute under immutable effect identities and request digests, with authoritative owner guards preventing duplicate logical mutation. A truly empty cadence boundary follows [ADR 0077](./adr-0077-durable-global-effect-fanout-and-lightweight-idle-ticks.md)'s fenced empty-tick watermark/heartbeat path instead of creating a batch.

For a work-bearing tick, `durable_committed` is one durable visibility boundary in which:

- every effect ledger row belonging to the batch is terminal as `APPLIED` or `ABANDONED`;
- the tick batch is `COMMITTED`; and
- `RegionStatus.lastCommittedTickId` advances for the same tenant, region, epoch, and tick under the same current `executorFence`.

Redis absence or cleanup never proves that a domain effect committed or that `durable_committed` was reached.

Heartbeat publication follows `durable_committed` and may precede coordination cleanup. Recovery provides the heartbeat through either a transactional heartbeat outbox written with the durable commit or deterministic successor synthesis from authoritative `RegionStatus`. Consumers deduplicate heartbeat delivery by tenant, region, epoch, and tick.

`coordination_cleared` is a separate live boundary. Cleanup uses an atomic exact compare-and-delete of Redis pending and lock state matching the expected epoch, tick, `tick_batch_id`, digest or expected effect count, ownership tokens, and required fence relationship. A stale owner cannot delete successor coordination. A successor uses a dedicated fenced recovery-cleanup path for old-owner state; it does not impersonate the prior owner or advance commit state through cleanup.

For a work-bearing tick, tick `N+1` remains gated while tick `N` has an unresolved durable batch or matching coordination state that has not reached `coordination_cleared`. Admission checks both durable batch state and Redis coordination; the absence of one cannot override unresolved evidence in the other. A truly empty tick instead uses ADR 0077's fenced watermark commit as its durable progress and admission boundary and does not wait for a nonexistent batch.

A durable cleanup audit marker may be recorded for historical diagnostics, but it is optional and is not a correctness authority. Current clearance is established by the exact fenced cleanup and admission checks.

There is no PostgreSQL-plus-Redis transaction. Safety comes from durable-first ordering, immutable correlation identity, owner guards, executor fencing, idempotent publication and cleanup, and recovery at every intermediate boundary.

## Consequences

- Durable gameplay truth cannot be inferred from disposable Redis state.
- Heartbeats can advertise committed progress without placing Redis cleanup on the durable commit critical path.
- Duplicate or reconstructed heartbeats are harmless to deduplicating consumers.
- Exact cleanup prevents an old executor from deleting a successor's pending state or locks.
- The next tick cannot bypass either an unresolved durable batch or uncleared coordination.
- Additional outbox or deterministic synthesis, cleanup correlation fields, fenced recovery logic, and crash-window proof increase implementation and operational complexity.

## Alternatives Considered

### Publish Heartbeat Only After Coordination Cleanup

Rejected because it makes a disposable Redis cleanup delay or outage suppress an already durable progress watermark. Scheduler admission remains cleanup-gated separately, so heartbeat publication does not need to carry clearance semantics.

### Clear Coordination Before Durable Commit

Rejected because a crash could erase the only runnable projection before authoritative effects and the commit watermark are durable, creating silent loss or ambiguous recovery.

### Collapse Commit and Cleanup into One State

Rejected because PostgreSQL commit and Redis cleanup cannot be one atomic boundary. A combined acknowledgement would either treat cleanup as false proof of commit or hide the post-commit cleanup window required for safe recovery.

## Implementation and Proof Obligations

For region execution, prove that `durable_committed` is the only completion gate between ticks `N` and `N+1`. Both batch and empty-tick commits proceed without Redis acknowledgement or cleanup. Verify that Redis loss cannot prevent recovery from recognizing a PostgreSQL commit and that Redis state alone cannot prove a commit. Lease loss or uncertainty still stops execution under [ADR 0052](./adr-0052-redis-liveness-lease-with-durable-executor-fence.md#revision-of-26-december-2026).

- For work-bearing ticks, prove that source work stays discoverable until durably associated with its batch. Duplicate attempts must retain effect identity and produce only one logical mutation under the domain owner's guards. Verify atomic visibility of terminal ledger entries, batch completion and watermark advancement under the current epoch and fence. Reject stale writers.
- For truly empty ticks, prove that the owner checks eligibility and advances the watermark by exactly one tick in a single fenced transaction without a batch. Race admission against that decision as specified in [ADR 0077](./adr-0077-durable-global-effect-fanout-and-lightweight-idle-ticks.md#idle-cadence).
- On both paths, exercise crashes before and after each durable commit step, including a crash after commit but before heartbeat publication. Verify recovery from the durable watermark and any open batch, including after Redis loss. Prove that a transactional outbox or deterministic successor synthesis publishes only committed progress and that consumers deduplicate heartbeats.

Only paths that stage work in Redis require the following additional proof. Verify that durable batch creation precedes staging and that a heartbeat can be published after commit while cleanup is outstanding. Check exact compare-and-delete across epoch, tick, batch, digest or count, ownership tokens and fence relationship. Exercise stale-owner rejection, fenced successor cleanup, pending state without a batch, a batch without pending state and conflicting digests or counts. On those paths, prove that tick `N+1` waits for both durable commit and matching cleanup.

The current implementation and runtime proof are not claimed to satisfy this decision.

## Reversibility and Revisit Triggers

Heartbeat transport and optional cleanup-audit retention may change without altering the two-boundary model. Revisit heartbeat-after-commit publication only if all consumers intentionally adopt clearance rather than commit semantics. Revisit the absence of a cross-store transaction only if Redis coordination is replaced by a substrate that participates in the same durable transaction without weakening availability or recovery.
