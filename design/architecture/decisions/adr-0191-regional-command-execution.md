# ADR 0191: Regional command execution

## Status

Proposed - Pending Human Review

## Implementation Status

World stores regional move answers. Game Session's regional scheduler and player path are implemented behind the private `playable-dev` [first-walk settings](../microservices/game-session-service/api-contracts.md), which are off by default. While they are off, players keep the existing executor. The [regional cutover](../system-architecture-ticks.md#proposed-regional-command-contract) remains proposed: switching these settings on requires separate human review and proof first. Current implementation and proof status are tracked in [Game Session Runtime and Tick Coordination](../../project-management/implementation-tracking/game-session-runtime-and-tick-coordination.md#current-status) and [World Runtime and Movement](../../project-management/implementation-tracking/world-runtime-and-movement.md#current-status).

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

The inventory records the 26 December decisions in amendments to the named existing records. Those amendments are accepted; the detailed regional execution contract collected here remains proposed and pending human review. The original records and their review history stand. This proposal changes no other executor, session binding or authentication rule and grants no activation authority.

The proposed regional-only intake acknowledgement means the command has been durably saved; it is distinct from the later allocation of a work-bearing root `EffectId` at seal in the proposed flow. This differs from the existing accepted [work-bearing target contract](../system-architecture-tick-execution-flows.md), which requires root allocation before acknowledgement. The distinction is pending explicit human review under this ADR, not an accepted exception or amendment to that rule. Existing accepted rules and activation gates remain unchanged.

Regional commands follow [ADR 0133](./adr-0133-fresh-edge-reconnect-without-client-input-replay.md#already-admitted-work-and-reconstruction). A saved move keeps its identity and follows the usual execution and reconciliation rules after a disconnect. The [session rules](../system-architecture-ticks.md#sessions-and-path-numbers) distinguish connection loss from a separate lifecycle event that permits cancellation.

## Proposed amendment

- Under [ADR 0009](./adr-0009-coordination-redis-ownership-boundary.md) and [ADR 0058](./adr-0058-class-specific-redis-loss-outcomes.md), Game Session saves each waiting command once in PostgreSQL. Redis holds the region lease and optional wake-up hints. Losing a hint cannot lose a command.
- Under [ADR 0052](./adr-0052-redis-liveness-lease-with-durable-executor-fence.md), install the durable fence and revalidate the lease before working. Check the lease before each domain dispatch. Losing it stops the executor.
- Under [ADR 0065](./adr-0065-deterministic-fair-entity-tick-scheduling.md) and [ADR 0071](./adr-0071-durable-tick-commit-before-fenced-coordination-cleanup.md), seal one batch, preserve its order through recovery and commit its results and watermark together. A truly idle tick needs only a fenced watermark commit. Neither path creates Redis staging state to clear.
- Under [ADR 0056](./adr-0056-one-hot-path-fan-out-owner.md), Game Session owns the MOVE deadline, retries and dispatch to World. Game Logic decides the moves using one World read for the batch. This is the sole nested call. Both services count toward the two-participant limit.

## Alternatives and consequences

Keeping a second command queue in Redis would require comparing and recovering two copies after a failure. Having Game Logic also apply movement would split control over the sealed batch and its retries. The regional design instead puts queue traffic on PostgreSQL and makes an unresolved batch block further ticks in that region.

### Security obligations

The proposal does not change Account's authority or Game Session's admitted-session and continuity requirements. Persisted admission and status reads must stay bound to the authenticated player, tenant, instance, namespace, region, actor and applicable session generations; a command ID, missing row or stale holder does not authorize a read, new mutation or terminal outcome. Each private RPC must authenticate its service caller and enforce the exact method allowlist. Validate the sealed operation, membership, digest and current owner fence before new work, and keep a matching retained reply distinct from permission to apply new work. Record no raw lease token or credentials in the durable queue, manifest, logs or status response. Prove cross-scope and wrong-caller denial, stale-owner refusal, conflicting replay rejection and suppression of output for superseded sessions.

Any proposed manual resend authority remains subject to the existing operator authorization and audit boundary. The proposed database role must be separately provisioned, unavailable to Game Session and limited to the exact held batch; this proposal authorizes neither role provisioning nor a resend.

### Operations, cost and proof obligations

Before cutover, prove bounded selection under load, refusal after lease loss, identical results after a lost World reply and takeover with a sealed batch. Measure PostgreSQL lock contention, retained history and cleanup cost, command latency and sustained tick cadence; monitor unsettled batches, capacity and retention lag. Prove recovery without inferring success or safe non-application from Redis loss, age or timeouts. Revisit the design if database contention prevents the target cadence. Changing executors requires draining sealed work and fencing the old owner first. That applies in both directions. Returning to the Redis-staging executor after cutover would also need its code to still exist and every saved command to be finished or cancelled first, because the two queues are not converted into each other. The lock-in is to PostgreSQL as the command queue and to its retained history; the player protocol does not depend on it. Keep the existing player path and private-listener boundary until review, implementation and cutover evidence are complete; no production or public activation follows from this proposal.
