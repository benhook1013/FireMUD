# FireMUD Tick System: Execution Flows

This document focuses on **how tick-driven commands execute end-to-end**, including per-command phases, staging/commit, and cross-region flows.

It is intended for developers implementing or reviewing tick-driven commands, Lua scripts, and integration points with other services.

For the canonical, detailed design, see `design/architecture/system-architecture-ticks.md`.

## Implementation Notes

The proposed [regional command contract](./system-architecture-ticks.md#proposed-regional-command-contract) uses PostgreSQL selection, seal and finish; its detailed rules remain pending [ADR 0191](./decisions/adr-0191-regional-command-execution.md) and do not establish current activation. The Redis queue ingress, volatile acceptance and loss-reconciliation rules, staging and cleanup phases on this page concern only the Redis staging executor. For regional ingress, the pending [saving a group contract](./system-architecture-ticks.md#saving-a-group) owns the durable PostgreSQL command queue; these Redis-specific rules do not establish a second queue or an activation requirement.

This document describes the target execution model. The current live runtime is narrower:

- the durable owner/status surface is currently `{tenantId, gameInstanceId}`-scoped rather than true region-scoped;
- `GetGameplayCommandStatus` is the canonical command-status API, but its live fields and state vocabulary are narrower than the accepted lifecycle described below;
- the live batch/effect substrate exists with the current gameplay-command selected-work manifest on `tick_batch`, but timer/retry/remote-follow-up source-claim manifests, the target-state empty-cadence watermark path, cross-region result-return plumbing, and some richer command-status fields are still target-state follow-through. The current-live `ScheduleRequest`, `RemoteCommandCoordinator`, `RemoteFollowup`, and `RemoteFollowupResult` models/migrations omit `targetPlayableStateNamespaceId`, so the complete target-scope and request-digest equality contract below is not live or proven. The current-live runtime has no dedicated target-state empty-cadence status transition or `StreamTickHeartbeats` path.
- `createBatchForTick` calls `requireDurableCommandIdentifiers` before selection, and `commandSelections` repeats that guard before `effectKey` is called. The retained command-text-plus-slot `effectKey` branch is therefore an unreachable helper/legacy path, not a live gameplay-staging fallback. For work-bearing commands from non-empty plans, the target path is fail-closed: Game Session assigns the stable root `EffectId` before acknowledgement and rejects before acknowledgement when assignment fails. The work-bearing tick path also rejects any missing or blank root `EffectId` before staging, ledger, or domain writes; a no-ID bypass is permitted only for an explicitly non-tick/control-plane path. Status-only no-effect `SUCCESS` follows the Enqueue rule below and is outside root allocation and tick recovery. Separately, [ADR 0016](./decisions/adr-0016-canonical-gameplay-command-status-lifecycle.md) and the [transactions command/effect boundary](./system-architecture-transactions.md) permit command-scope `LOST_BEFORE_STAGING`/`NOT_APPLIED` only when an unbound `ACCEPTED_VOLATILE` command (ingress status `RECEIVED` or `ENQUEUED`, with no surviving `tickBatchId`) is proven lost before durable staging. This loss is not an EffectId-assignment failure: assignment failure is rejected before acknowledgement, and any root `EffectId` assigned before acknowledgement remains the same stable identity. Batch-bound or inconclusive work remains non-terminal/reconciliation-required and cannot become evidence-free `ABANDONED`. The current helper branch does not imply that the target root-identity contract is live.

The separate [proposed regional command contract](./system-architecture-ticks.md#proposed-regional-command-contract) distinguishes acknowledgement of the stored command from later allocation of a work-bearing root `EffectId` at seal. That regional-only distinction remains pending explicit human review under [ADR 0191](./decisions/adr-0191-regional-command-execution.md), not an accepted exception to the allocation-before-acknowledgement rule above. It grants no activation authority.

Naming convention: API, workflow, and EffectId prose uses `regionEpoch`. Snake-case forms such as `region_epoch`, `target_region_epoch`, and `due_tick_id` are reserved for explicitly identified SQL/storage fields, Redis payloads/keys, or schema examples.

## What This Covers

- Per-command execution phases.
- Tick staging and commit flows.
- Redis integration and Lua patterns.
- Cross-region command execution and result relay.

## Key Sections in the Main Tick Doc

The following sections in `system-architecture-ticks.md` describe execution behavior:

- **Per-Command Execution Phases** – phases a tick-driven command passes through, including an example (Cross-Region Lifesteal).
- **Tick Execution Flow** – how the executor pulls commands and coordinates work for each tick.
- **Tick Staging and Commit Flow** – how state transitions are staged, validated, and committed atomically.
- **Tick Execution and Redis Integration** – how Redis keys and Lua scripts are used to implement the commit pattern.
- **Cross-Region Command Execution and Result Relay** – patterns for sending commands across regions without shared locks.
- **Tick Chaining and Reentrant Effect Control** – how chained effects are controlled to avoid unbounded recursion or reentrancy.

When changing execution behavior, update these sections in the main tick document first, then reconcile any differences here.

## Per-Command Execution Phases (Detail)

Within a region’s tick, root actor commands and their effects proceed through the canonical three-phase order: due start-of-tick passive effects, one selected actor action per eligible entity, then effects generated by those actor actions. The command/effect persistence and retry phases below are local consequences of that owner contract:

1. **Enqueue**
   - Game Session accepts commands from Telnet and WebSocket clients, AI, or automation.
   - For the Redis staging executor, work-bearing commands are enqueued into per-entity (or occasionally per-region) Redis queues such as `tick:{tenantRegionTag}:queue:<entityId>`.
   - If admission resolves to no gameplay effects, the same durable command-status transaction records the canonical terminal outcome (`ingressStatus=TERMINAL`, `executionOutcome=APPLIED`, and `gameplayResult=SUCCESS` under [ADR 0053](./decisions/adr-0053-command-atomicity-by-invariant-class.md) and [ADR 0016](./decisions/adr-0016-canonical-gameplay-command-status-lifecycle.md)). This status-only write allocates no root `EffectId`, creates no effect ledger row or `tick_batch`, advances no tick-domain state, and does not enqueue the command; an accepted no-effect command therefore cannot remain `ENQUEUED`, and retries return its stored terminal outcome. Command-plan ordinal and ID-generation/allocation mechanics are defined by accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete.
2. **Target Resolution (read-only)**
   - During the tick, the executor resolves targets from the pinned snapshot for that `<tenantId, gameInstanceId, regionId>`:
     - Single-target actions select a specific entity or room.
     - Multi-target actions derive a bounded set of entity IDs from local region state (room occupants, threat lists, groups).
   - This phase is read-only with respect to durable state; it decides *what* to touch without mutating Redis or PostgreSQL.
3. **Region-Local Mutations**
   - Before target tick staging or any tick-domain ledger or domain write, Game Session materializes and persists the command plan and root allocation under the canonical [Transaction Strategies](./system-architecture-transactions.md#command-atomicity-and-outcome-aggregation) contract. The execution flow consumes that frozen plan in its supplied semantic order and reuses the stored binding across retry, replay, and reconciliation; it does not infer or reallocate roots from tick selection.
   - A conserved multi-participant operation normally shares one root with participant guards beneath it, but the command still uses ADR 0053's required/optional classification and co-location or reservation/escrow semantics. A root is not a global transaction or participant-set identity. For each root in a non-empty materialized plan, Game Session requires a present, nonblank root `EffectId` before target tick staging or any tick-domain ledger or domain write; a missing or blank identity is a non-mutating rejection. A zero-effect plan allocates no root, is not rejected for lacking one, and stages or writes no tick-domain state. No-ID bypasses are limited to explicitly non-tick/control-plane paths. The current live command/text fallback remains an implementation gap and is not target behavior.
   - For purely local effects, each Lua invocation acquires at most one entity lock under `tick:{tenantRegionTag}:lock:<entityId>`; piecemeal multi-lock acquisition is prohibited. Multi-entity invariants use the owning transaction, durable effect workflow, or reservation/saga boundary described by [ADR 0074](./decisions/adr-0074-one-entity-lock-per-redis-script.md).
   - Domain services apply changes under local transactions and the persisted-mutation-`EffectId` participant-guard contract owned by Transaction Strategies: a root mutation uses its root `EffectId`, while a generated child uses its persisted child `EffectId`; any enclosing `rootEffectId` is retained separately as lineage and reconciliation context.
4. **Cross-Region Effects (if any)**
   - For cross-region commands, the origin region:
     - Applies local-only effects first (for example, text feedback, animations).
     - Records durable follow-up work in PostgreSQL for the target entities (tick effect ledger / follow-up tables), with a stable effect identity and explicit target timeline eligibility (`target_region_epoch`, `due_tick_id`).
       - `due_tick_id` is derived from the target region’s durable status surface (target-state `GetRegionTickStatus` / `RegionStatus.lastCommittedTickId`; current-live uses the selected region’s committed tick fields from `GetRuntimeOwnershipStatus`, with `ObserveRuntimeTickProgress` as the progress feed) as `due_tick_id = target_last_committed_tick_id + delta_ticks` (immediate eligibility uses `delta_ticks = 1`).
       - Writers must persist `target_region_epoch` and `due_tick_id` from the same status read so retries and failover cannot shift eligibility non-deterministically.
     - Optionally writes a best-effort Redis hint marker such as `remote:{tenantInstanceTag}:<entityId>` (for the target entity, with the tag derived from the target `<tenantId, gameInstanceId>`) to reduce latency when the target region drains follow-ups.
     - If the command needs to wait for remote completion, the origin region creates or updates a separate durable cross-region coordinator record. This waiting state is **not** kept as a non-terminal row inside the origin tick batch.
       - The target `ScheduleRequest`, coordinator, follow-up, and origin-addressed result projections share the complete target scope `(targetGameInstanceId, targetPlayableStateNamespaceId, targetPlayableStateScope, targetRegionId, targetRegionEpoch, dueTickId)` and the immutable request digest covering that scope, exact target identity, operation, and sealed manifest binding. The coordinator and origin-addressed result also retain the complete original source scope `(tenantId, originGameInstanceId, originPlayableStateNamespaceId, originPlayableStateScope, originRegionId, originRegionEpoch, originTickId)`. `playableStateNamespaceId` is stable playable-state identity; `playableStateScope` is separately exact-validated evidence, as defined by [Multi-Tenancy](./system-architecture-multi-tenancy.md). Each projection preserves the applicable source and target fields for exact replay/result equality checks; missing, conflicting, or mismatched namespace, scope, target, or digest evidence fails closed.
       - Minimum coordinator fields include durable `coordinatorId`, `tenantId`, `originCommandId`, `originGameInstanceId`, `originPlayableStateNamespaceId`, `originPlayableStateScope`, `originRegionId`, `originRegionEpoch`, `originTickId`, target scope (`targetGameInstanceId`, `targetPlayableStateNamespaceId`, `targetPlayableStateScope`, `targetRegionId`, `targetRegionEpoch`, `dueTickId`), exact target aggregate (`targetAggregateType`, `targetAggregateId`), the originating `originEffectId` and distinct target-leg `targetEffectId`, target-leg `typedOperation`, immutable `requestDigest`, and the sealed required-participant manifest (or immutable manifest reference plus digest). These identity/binding fields are compared on replay and a missing or conflicting value fails closed. The lifecycle is (`PENDING_REMOTE`, `REMOTE_APPLIED`, `REMOTE_ABANDONED`, `REMOTE_TIMEOUT_ABANDONED`, `LATE_RESULT_IGNORED`, `LATE_RESULT_RECONCILED`), with origin-timeline deadline (`originDeadlineRegionEpoch`, `originDeadlineTickId`; storage may use names such as `remote_deadline_region_epoch` / `remote_deadline_tick_id`), final player-facing/result-facing projection fields when applicable (`executionOutcome`, `gameplayResult`), and `updatedAt`.
       - Target completion is returned through one durable origin-owned result path, not an unspecified transient message. The current live coordinator and result projection schemas do not yet carry the complete source and target tuples described here; this remains target-state contract, not a claim of schema implementation:
         - the target leg writes an origin-addressed result or inbox row keyed to `coordinatorId` and repeats `originCommandId`, `tenantId`, `originGameInstanceId`, `originPlayableStateNamespaceId`, `originPlayableStateScope`, origin region/epoch/tick, target game instance, `targetPlayableStateNamespaceId`, `targetPlayableStateScope`, target region/epoch and `dueTickId`, the distinct target `targetEffectId`, typed operation, exact target aggregate, and one immutable follow-up binding/digest reference that binds the request digest and sealed-manifest context,
         - the row records the target terminal outcome and any command-specific result payload needed by origin reconciliation; it is not correlated only by the target `gameInstanceId` or a transient message ID,
         - origin-side processing claims and applies that result idempotently when advancing the coordinator lifecycle. Acceptance of a result that has a dependent child effect is crash-safe: the durable acceptance transition cannot commit without a deterministic child-effect intent. The result acceptance and child intent commit in one durable transaction where they share an owner, or a resumable durable acceptance intent records both before either is treated as accepted. Replays reuse the child identity and the exact accepted-result digest; missing, extra, partial, or conflicting intent/projection evidence fails closed. This is an acceptance/intent durability invariant, not another coordinator outcome. Exact opaque allocation is defined by accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete.
   - The target region later drains these follow-ups into its own tick pipeline and applies them under its lease and locks.
5. **Completion / Finalization (optional)**
   - Many commands do not need global awareness of “all regions finished”; origin and target regions can operate independently with eventual consistency.
   - For flows that truly require end-to-end completion (for example, complex cross-region trades), the origin region tracks participating-region outcomes in that separate coordinator record and later applies a final status in a subsequent origin-region tick only under the command family’s ADR 0053 declaration. `PARTIAL` is a permitted terminal subset only when declared before execution; unresolved required work, inconclusive evidence, or a timeout that does not prove a permitted terminal combination remains `PENDING`/reconciliation-required.

Every phase must use its phase-specific durable identity so replays after failure do not double-apply logical work. Command ingress uses `(tenantId, gameInstanceId, commandId)`; source claims use their durable owner identity and bound target/timeline; staged effects use their persisted mutation identity and participant guards; inbound/remote, timer, retry, and generated work retain their owner/source identities; and cross-region completion uses the coordinator plus target ledger/result identity. Command-root allocation is defined by accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete. Ordinary retry/replay preserves persisted effect identity. Retry metadata never rewrites the original timeline or root/operation/target projection. A post-abandon re-drive follows its source owner's admission and identity contract while retaining lineage. A command or source item may cross tick boundaries without changing its ingress or source identity.

### Command Ingress Acknowledgement Contract (Required)

Because the Redis staging executor uses reset-tolerant Redis coordination queues, command acceptance must distinguish between **ingress receipt** and **durable gameplay outcome**:

- Every accepted command has a stable `commandId` before the first backend retry boundary and returns it to the caller. A capable client may generate it; for line-oriented or Telnet sessions, the first trusted Game Session/session-front-end ingress assigns and retains it before forwarding or retrying. Human players do not type or manage this identity.
- For any path that must assign a stable root `EffectId` at admission, the normal target contract assigns it before acknowledgement; assignment failure before acknowledgement is rejected. The `ACCEPTED_VOLATILE` rule that follows is exceptional recovery for an acknowledgement that was already issued and never authorizes late `EffectId` assignment: such a command may use `LOST_BEFORE_STAGING` only while it remains `RECEIVED`/`ENQUEUED` with no surviving `tickBatchId`; batch-bound or inconclusive work remains non-terminal/reconciliation-required.
- Ingress acknowledgements use explicit levels:
  - `ACCEPTED_VOLATILE` (default for gameplay commands): command is accepted into coordination flow but may still be lost within measured coordination exposure/reset boundaries before staging.
  - `ACCEPTED_DURABLE` (exceptional, feature-specific): command intent is durably recorded outside Redis before acknowledgement and can be re-driven after coordination loss.
- For `ACCEPTED_VOLATILE`, clients and upstream services must treat acknowledgement as “accepted for processing, not guaranteed to execute” and reconcile via command outcome events/status APIs.
- Re-submission rules:
  - Re-sends with the same `commandId` must deduplicate at ingress and not create duplicate logical actions.
  - Re-sends with a new `commandId` are treated as new commands.
- Features that require “accepted means never silently lost” semantics must explicitly adopt `ACCEPTED_DURABLE` with a durable intake record and replay story documented in their design.

#### Command Outcome Convergence (Required)

For the Redis staging executor, ingress deduplication is not sufficient on its own: every accepted command must also converge to a terminal command outcome, even when the underlying Redis queue entry is lost before staging. The proposed regional executor instead retains saved work under the pending regional contract; loss of an optional Redis wake-up hint is not loss of a command.

- Minimum command lifecycle:
  - `RECEIVED` – durable dedupe record exists.
  - `ENQUEUED` – command has been accepted into volatile coordination flow.
  - `BOUND_TO_BATCH` – command has been durably tied to a specific `tick_batch_id` and `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)`.
  - `TERMINAL` – command has reached a final command outcome.
- Minimum terminal command outcomes:
  - `APPLIED`
  - `ABANDONED`
  - `LOST_BEFORE_STAGING` – an `ACCEPTED_VOLATILE` command whose `ingressStatus` is `RECEIVED` or `ENQUEUED`, has no surviving `tickBatchId`, and is terminalized by reset/coordination-loss reconciliation; `ACCEPTED_DURABLE` follows its feature-specific replay/re-drive contract instead.
- Legacy live command states map to the canonical lifecycle as follows:
  - `STAGED` means `ENQUEUED` when it has only been written to the Redis source queue. It maps to `BOUND_TO_BATCH` only when a durable batch/effect record explicitly links the command to a `tick_batch_id`; the legacy value alone is not proof of binding.
  - `DRAINED` means `BOUND_TO_BATCH`; Redis `pending` was consumed into a durable tick batch and the command remains pending execution or terminal reconciliation.
  - `RETRY_QUEUED` means the command has already reached `BOUND_TO_BATCH` and its current retry source is enqueued. The prior batch binding remains part of the command lifecycle; retry source state does not make it a new ingress command.
- These legacy values are non-terminal. They must not be exposed as new canonical terminal outcomes, and purge/recovery must classify the current attempt by the durable batch binding rather than by the legacy label alone.
- Required recovery behavior:
  - Region/tenant/cluster resets and coordination-loss reconciliation may assign `LOST_BEFORE_STAGING` only to an `ACCEPTED_VOLATILE` record whose `ingressStatus` is `RECEIVED` or `ENQUEUED` and which has no surviving `tickBatchId`. `BOUND_TO_BATCH` and `TERMINAL` records are never eligible for this ingress-only loss outcome. The decision must use one owner-defined CAS/version-fenced transition so a concurrent bind wins; this rule does not authorize terminalizing batch-bound effects whose old-epoch evidence is inconclusive, which remain non-terminal reconciliation work under their original persisted mutation `EffectId`, with any enclosing `rootEffectId` retained separately as lineage and reconciliation context.
  - For eligible `ACCEPTED_VOLATILE` records, `LOST_BEFORE_STAGING` is an expected terminal outcome and must be returned by command-status APIs/events rather than leaving the command indefinitely deduplicated with no execution result. `ACCEPTED_DURABLE` records, including those still before batch binding, follow their feature-specific durable intake replay/re-drive contract and are never classified as `LOST_BEFORE_STAGING` by this reset rule.
  - Re-sends with the same `(tenantId, gameInstanceId, commandId)` after a terminal outcome return that prior terminal outcome and must not enqueue a new logical command.
  - Re-sends with a new `commandId` remain new commands.
- `ACCEPTED_DURABLE` designs must use their feature-specific durable replay/re-drive contract instead of `LOST_BEFORE_STAGING`; that contract must be documented explicitly in the feature design.

#### Command Outcome Status Surface (Required)

Command outcome convergence must be externally observable through one canonical authoritative lookup API. Optional event delivery is a projection of the same lifecycle and does not replace lookup authority. The contract is:

- Canonical control-plane surfaces:
  - `GetGameplayCommandStatus(tenantId, gameInstanceId, commandId)` for authoritative lookup.
  - Optional `StreamCommandOutcomes` (or equivalent) for lower-latency observation of the same lifecycle.
- Lookup key:
  - `(tenantId, gameInstanceId, commandId)`
- Minimum returned fields:
  - `commandId`
  - `ackLevel`
  - `ingressStatus`
  - `executionOutcome` (nullable until terminal)
  - `gameplayResult` (nullable until terminal command result is known)
  - `failureCode` and `failureMessage` when a terminal reason is required; for purge terminalization these two existing fields are the canonical structured `{code, message}` reason
  - `tickBatchId` (nullable until `BOUND_TO_BATCH`)
  - `gameInstanceId`, `regionId`, `regionEpoch`, `tickId` (nullable until bound)
  - `updatedAt`
- Existing values such as `STAGED`, `DRAINED`, and `RETRY_QUEUED` are lifecycle progress and must map into the canonical ingress model. Values such as `PURGED` become a terminal outcome plus a structured reason rather than a competing terminal vocabulary. The canonical existing reason representation is the required pair `{failureCode, failureMessage}` returned by `GetGameplayCommandStatus` and persisted in the authoritative durable projection.
- Rich routing, automation, script, plugin, remote-leg, and diagnostic metadata may extend this response without replacing or conflating the canonical lifecycle fields.
- Command-level aggregation remains owned by [ADR 0053](./decisions/adr-0053-command-atomicity-by-invariant-class.md) and [Transaction Strategies](./system-architecture-transactions.md#command-atomicity-and-outcome-aggregation). This status surface adds no outcome for an `APPLIED`/`ABANDONED` evidence conflict: unresolved or inconclusive work remains `PENDING`/reconciliation-required only where those authorities support it.
- Terminal outcome semantics:
  - `executionOutcome = APPLIED` – only after every required authoritative effect is durably `APPLIED` or confirmed as an idempotent replay/no-op under ADR 0053 and the command is no longer replay-pending. Unresolved or inconclusive required work remains `PENDING`/reconciliation-required under the original root `EffectId`.
  - `executionOutcome = ABANDONED` – only after the existing evidence policy proves that no required mutation succeeded (or the command’s authoritative transaction rejected without commit) and the command is eligible for that terminal outcome. Inconclusive old-epoch work is not `ABANDONED`.
  - `executionOutcome = LOST_BEFORE_STAGING` – only an `ACCEPTED_VOLATILE` command still in `RECEIVED` or `ENQUEUED` with no surviving `tickBatchId` can receive this reconcile/reset outcome; `ACCEPTED_DURABLE` uses its feature-specific replay/re-drive contract.
  - `gameplayResult` is a separate player-facing/result-facing projection derived from the command type’s documented semantics:
    - Minimum shared vocabulary: `SUCCESS`, `PARTIAL`, `FAILED`, `TIMEOUT`, `NOT_APPLIED`. `SUCCESS` requires all required work to be resolved and durably `APPLIED` or confirmed by stored evidence as an idempotent replay/no-op under ADR 0053, with the player-visible result committed; merely replayable or unresolved required work remains `PENDING`/reconciliation-required. `PARTIAL` is valid only for a command family whose permitted terminal subset was declared before execution under ADR 0053; a timeout or multi-leg failure does not silently become an undeclared `PARTIAL`.
    - `gameplayResult` may remain `null` until the command reaches terminal state.
    - `gameplayResult` must not be inferred solely from `executionOutcome`; a cross-region or multi-leg command may end as `executionOutcome = APPLIED` with `gameplayResult = PARTIAL` only when its permitted terminal subset was declared before execution under ADR 0053 and all required work is resolved.

#### Canonical Command Terminal Mapping Table

This table is the canonical shared reference for command terminal mappings used by
status APIs, replay/reset handling, and operator runbooks. Other architecture and
operations docs should link here instead of restating partial mappings in prose.

| Scenario | executionOutcome | gameplayResult | terminalReason |
| --- | --- | --- | --- |
| Pure local success with all required effects durably applied or replay-confirmed | `APPLIED` | `SUCCESS` | none |
| Batch-bound local or same-region failure proven to have no required mutation | `ABANDONED` | `FAILED` | failure code/message when applicable |
| Cross-region command family with a predeclared permitted partial terminal subset, and all required work resolved | `APPLIED` | `PARTIAL` | failure code/message for the permitted failed leg when applicable |
| `ACCEPTED_VOLATILE` `RECEIVED`/`ENQUEUED` command lost before staging during reset/coordination-loss reconcile, with no surviving batch | `LOST_BEFORE_STAGING` | `NOT_APPLIED` | failure code/message for the reconcile cause |
| `ACCEPTED_VOLATILE` `RECEIVED`/`ENQUEUED` command purged before `BOUND_TO_BATCH`, with no surviving batch | `LOST_BEFORE_STAGING` | `NOT_APPLIED` | `failureCode=ROLLBACK_PURGED`, required `failureMessage` from ingress `reason` |
| Operator rollback purge after `BOUND_TO_BATCH`, only where purge is permitted and evidence proves no required mutation | `ABANDONED` | `NOT_APPLIED` | `failureCode=ROLLBACK_PURGED`, required `failureMessage` from ingress `reason` |

Serialized coordinator `REMOTE_TIMEOUT_ABANDONED` is terminal only for the coordinator lifecycle/arbitration. If target application remains uncertain, the command remains `executionOutcome = PENDING`/reconciliation-required, `gameplayResult` remains null, and required effects and source claims remain nonterminal until authoritative evidence resolves them. `TIMEOUT` or `ABANDONED` may be a command terminal only where evidence proves that no required mutation succeeded and the command family permits that terminal combination under ADR 0053/0066.

For operator rollback purge, the ingress request `reason` is required and non-blank. The durable command projection and `GetGameplayCommandStatus` response must retain and return the same structured terminal reason as `failureCode=ROLLBACK_PURGED` and `failureMessage=<the required ingress reason>`. `PURGED` is the operator action/legacy label, not a competing `executionOutcome` value. The pre-bind `LOST_BEFORE_STAGING` mapping applies only to an `ACCEPTED_VOLATILE` `RECEIVED`/`ENQUEUED` command with no surviving batch; an `ACCEPTED_DURABLE` command follows its feature-specific replay/re-drive contract. Purge may terminalize source-queued work and an explicitly purgeable batch-bound retry only when the existing evidence policy permits it; it must not rewrite work that a concurrent drain has claimed, work whose application is inconclusive, or work that has reached an applied terminal state.

#### Ingress Deduplication Store (Required)

To make the re-submission contract enforceable across failover and scoped coordination resets, ingress deduplication must use a durable record outside Redis coordination queues:

- Game Session persists a dedupe record keyed by `(tenantId, gameInstanceId, commandId)` in PostgreSQL.
- Minimum fields:
  - immutable authenticated subject identity and gameplay actor/character identity when applicable, or the equivalent authorized internal automation/operator identity
  - canonical normalized-request fingerprint version and digest covering the command type and semantic payload
  - `ack_level` (`ACCEPTED_VOLATILE` or `ACCEPTED_DURABLE`)
  - `ingress_status` (`RECEIVED`, `ENQUEUED`, `BOUND_TO_BATCH`, `TERMINAL`)
  - `first_seen_at`, `last_seen_at`
  - `tick_batch_id` (nullable until bound)
  - canonical durable status fields for the command outcome surface:
    - `execution_outcome` (nullable until terminal execution outcome)
    - `gameplay_result` (nullable until terminal gameplay result)
    - `failure_code` and `failure_message` (required together for a terminal reason, including `ROLLBACK_PURGED`)
- Required behavior:
  - Re-send with the same `(tenantId, gameInstanceId, commandId)` returns the prior acknowledgement and must not enqueue a second logical command only when immutable subject/actor identity and normalized-request fingerprint match.
  - A same-ID mismatch in subject, actor/character, command type, or semantic payload fails closed without returning the existing acknowledgement or status.
  - `GetGameplayCommandStatus` authorizes the read against the immutable ingress identity or an explicitly authorized internal/operator route; knowledge of `commandId` is insufficient.
  - Region/tenant/cluster coordination resets do not delete this dedupe record; they only affect volatile queue state.
  - Retention follows the shared service-owned retention-class contract rather than a client-only SQL TTL. The compact deduplication/status receipt must outlive every supported client and internal retry, reconnect, replay, restore, and reconciliation horizon for the logical command. Age alone never makes the receipt eligible for deletion: Game Session cleanup also requires the owning terminality predicate, absence of blocking references, and the applicable safe watermark. See [Scaling Runbook](./system-architecture-scaling-runbook.md#data-retention-and-high-churn-tables) and [ADR 0163](./decisions/adr-0163-service-owned-retention-classes-with-cross-service-safety.md) for the canonical retention and compatibility rules.
- `ACCEPTED_VOLATILE` remains volatile for execution semantics: the dedupe record guarantees no duplicate logical enqueue for the same `commandId`, not guaranteed eventual execution, but it does guarantee eventual convergence to a terminal command outcome.

Storage rule:

- The durable command-status surface may be implemented as:
  - a single command-ingress table carrying the minimum fields above, or
  - a command-ingress table plus a derived command-outcome projection/table.
- Canonical persisted shape:
  - Exactly one durable status record keyed by `(tenantId, gameInstanceId, commandId)` must be readable as the authoritative command outcome surface, whether it is physically stored as one row or as a joined ingress/outcome projection.
  - That durable surface must expose at least: `ackLevel`, `ingressStatus`, `tickBatchId`, bound tick coordinates when present (`gameInstanceId`, `regionId`, `regionEpoch`, `tickId`), `executionOutcome`, `gameplayResult`, `updatedAt`, and the structured terminal-reason pair `failureCode`/`failureMessage` when terminal reason applies.
  - Physical storage may use snake_case column names such as `execution_outcome`, `gameplay_result`, `failure_code`, and `failure_message`, but the logical contract above is canonical and must be documented that way in service APIs and schema docs.
  - If ingress metadata and outcome fields are split physically, the projection still behaves as one canonical record for `GetGameplayCommandStatus`; callers must not reconstruct status from Redis or by replaying effect history ad hoc.
- Atomic/versioned consistency for split storage is mandatory:
  - The ingress row and outcome projection share a monotonic `statusVersion` (a physical `row_version` is acceptable) and the same `updatedAt` for each logical transition.
  - Every lifecycle transition updates both physical records in one PostgreSQL transaction using compare-and-set on the previously observed `statusVersion`; the successful writer advances the version exactly once. A transition that loses the compare-and-set race is retried from a fresh read and must not merge fields from different versions.
  - `GetGameplayCommandStatus` reads both records in one database snapshot and only returns a joined record when their key and `statusVersion` agree. A missing or mismatched projection is an unavailable/inconsistent read that fails closed or retries; it is never reconstructed from Redis or partially joined.
  - A terminal transition writes a terminal `ingressStatus` and its matching `executionOutcome`/`gameplayResult` in the same versioned transaction. Repeating the identical terminal write is idempotent; a conflicting terminal write is rejected for reconciliation.
- Worked schema examples:
  - Single-row ingress table shape:
    - `command_ingress(tenant_id, game_instance_id, command_id, subject_id, actor_id, request_fingerprint_version, request_fingerprint, ack_level, ingress_status, tick_batch_id, region_id, region_epoch, tick_id, execution_outcome, gameplay_result, failure_code, failure_message, status_version, updated_at, ...)`
  - Split ingress plus outcome projection:
    - `command_ingress(tenant_id, game_instance_id, command_id, subject_id, actor_id, request_fingerprint_version, request_fingerprint, ack_level, ingress_status, tick_batch_id, region_id, region_epoch, tick_id, status_version, updated_at, ...)`
    - `command_outcome_projection(tenant_id, game_instance_id, command_id, execution_outcome, gameplay_result, failure_code, failure_message, status_version, updated_at, ... )`
  - In both shapes, `GetGameplayCommandStatus` reads one authoritative durable record keyed by `(tenantId, gameInstanceId, commandId)`; Redis is not part of the lookup path.
- Regardless of physical schema, `GetGameplayCommandStatus` must be able to return `executionOutcome` and `gameplayResult` from durable storage without re-walking Redis coordination state.

## Tick Execution Flow

At each tick for a `<tenantId, gameInstanceId, regionId>`, the executor:

1. Collects candidates:
   - Collects queued commands, due timers, retries, and remote follow-ups with an explicit `lane` (`actor_action` or `passive_effect`) and bounded `cost_class`; a command remains `actor_action` even when it arrived through automation or a timer.
   - Pulls bounded candidates for both lanes using their lane-specific entity and region budgets. Passive pulses, environmental work, inbound/remote effects, and retries of admitted effects do not enter the actor-action selection slot.
   - Includes a bounded “remote follow-up drain” step (see below); due remote follow-up rows are selected and locked with database-side concurrency control, then retained as passive/inbound delivery envelopes at the target region. If an envelope payload enqueues a gameplay/automation command, that resulting command remains `actor_action` and cannot grant the target entity a same-tick extra root action. The selection transaction must not mark them claimed, remove them from the due set, or treat them as runnable before the durable tick-batch transaction commits. Redis queue entries or `remote:*` markers may wake the region, but they are not the source of truth for remote follow-up ownership.
   - Selection and candidate locks alone do **not** make work durably exclusive. Until the tick batch and its source claims exist, selected work remains recoverable from its source queues/indexes.
2. Selects and orders the lanes fairly:
   - Phase 1 selects due passive/inbound effects under the passive lane’s per-entity, cost, and region budgets; only effects completed before phase-2 eligibility evaluation may affect same-tick eligibility.
   - Phase 2 selects at most one root intentional actor action per eligible entity under the actor-action lane’s ordering and budget; a completed start-of-tick passive effect may make an entity ineligible, but selected-yet-uncompleted or deferred passive work does not, and passive work never consumes its actor-action slot.
   - Phase 3 admits only effects generated by the phase-2 selected actor actions under the passive/effect budget. Generated effects cannot recursively grant another root actor action in the same tick.
   - Passive or inbound work becoming due after start selection, or deferred because of lane, per-entity, cost, or region budget overflow, affects a later tick without changing its persisted ordering inputs or stable identity.
   - Within one entity's eligible queue, orders work by the persisted tuple `(priority, due_tick_id, entity_enqueue_seq, source_kind, commandId_or_effectKey)`. `entity_enqueue_seq` is monotonic within the entity's current `(tenantId, gameInstanceId, playableStateNamespaceId, regionId, regionEpoch)` scope and assigned by the owning Game Session admission/scheduling path. Same-tick derived children use the persisted parent order plus deterministic child ordinals rather than completion timing.
   - Across eligible entities, persisted rotating/deficit scheduling accounts for declared work cost and advances only with the durable selected batch. Permanently eligible non-best-effort work receives capacity within a healthy epoch; bounded aging or `maxDeferralTicks` applies where declared. Source quotas may bound intake inside a lane but cannot bypass lane fairness or create a competing scheduler.
   - Each work item type (queued command, timer, retry, remote follow-up) must expose its declared phase, lane, cost class, and stable persisted ordering inputs so selection can be reproduced across retries and failover. New work sources must not introduce undocumented scheduler precedence.
   - After ordering, the executor locks or reserves the selected source entries with their source-specific ownership checks while they remain discoverable. These locks prevent competing executors from selecting the same candidates but are not a substitute for durable source claims.
2a. Handles a truly empty cadence boundary (target state only):
   - Under the current lease and durable `executorFence`, the executor reads the authoritative target `RegionStatus` and durable source structures/claims. It may take the empty path only when the read proves that no command, timer, retry, remote follow-up, unresolved batch, or source claim is due for this boundary; missing or unavailable due-work/source-claim evidence fails closed into the normal recovery path.
   - A fenced owner transaction compare-and-sets the expected `regionEpoch`, `executorFence`, and current `lastCommittedTickId`, then advances exactly one canonical `lastCommittedTickId` without creating a `tick_batch`, selected-work manifest, effect ledger row, Redis `pending` entry, entity lock, or domain RPC. A newly due source racing this check is serialized by the same owner transaction: either it is included in a normal batch or the empty CAS loses and the source remains due for the next attempt.
   - After the durable status transition commits, Game Session emits the target-state `StreamTickHeartbeats` heartbeat for that `(regionEpoch, tickId)`; heartbeat emission is post-commit and never the authority. Canonical `PAUSED` and `STALLED` states freeze the empty path and do not advance the timeline. This target-state branch is not implemented in the current-live instance-scoped owner/progress adapter.
3. Atomically binds selected work:
   - While the candidate locks are held, Game Session atomically creates the durable PostgreSQL `tick_batch`, its selected-work manifest, `SCHEDULED` ledger rows, and source claims in one transaction for the complete `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` runtime coordinate. The selected-work manifest exact-binds the active `playableStateNamespaceId` and separately persisted `playableStateScope` as immutable execution evidence; missing, stale, mixed, or mismatched namespace/scope evidence fails before batch admission rather than creating a second scheduler partition. Neither namespace nor scope changes tick-batch uniqueness or scheduler partitioning. Any selected command also moves to `BOUND_TO_BATCH` in that transaction.
   - For remote follow-ups, only that transaction may set the batch claim or remove the row from the due set. A rollback releases the candidate lock and leaves the follow-up discoverable for a later selection.
4. Stages effects:
   - This step is allowed only after the durable PostgreSQL `tick_batch`, ledger rows, and source claims have committed. Redis `pending` is staging/acceleration coordination only; it is never the authoritative record or a prerequisite that can precede durable batch creation.
   - Under the region lease, each Lua invocation acquires at most one entity lock and writes intended effects into `tick:{tenantRegionTag}:pending`; multi-entity invariants follow [ADR 0074](./decisions/adr-0074-one-entity-lock-per-redis-script.md).
5. Applies and commits:
   - Invokes domain services to apply effects under idempotent rules.
   - Runs a final Lua commit/cleanup script to reconcile Redis state, clear `pending`, and release locks.

### Work Ordering Inputs (ADR 0065)

Every selected work item persists its declared phase, lane, bounded cost class, and stable ordering inputs. ADR 0065 now owns the exact within-entity ordering tuple and cross-entity fair-scheduling rule; no source may introduce a private FIFO or tie-breaker.

The lane is explicit metadata, not an inferred property of the source kind: actor actions and actor-action retries use `actor_action`; passive pulses, environmental work, inbound/remote effects, generated consequences, and effect retries use `passive_effect`. Each item also declares a bounded cost class consumed by its lane budget. These local consequences follow the canonical lane and fence contract in [Tick System and Runtime Design](./system-architecture-ticks.md) and the exact ordering contract in ADR 0065.

- `lane`:
  - Fixed enum (`actor_action` or `passive_effect`) declared by the work source. Commands are never reclassified as passive merely because they were timer- or automation-originated.
- `priority`:
  - A policy-defined value and the first component of the within-entity ordering tuple.
- `due_point_normalized`:
  - Every scheduler/timer source carries exactly one tagged, persisted source due point: `dueTickId` for tick-based scheduling or immutable `dueAt` for wall-clock scheduling; it carries neither both nor neither as its source due point.
  - Tick-based queued commands, retries, remote follow-ups, and tick timers use their persisted `dueTickId` directly.
  - A wall-clock timer remains eligible from its immutable `dueAt` (`now >= dueAt`). Once eligible, one durable firing-claim/admission transaction reads the authoritative target timeline and assigns/persists exactly one target `regionEpoch` and `due_tick_id` ordering coordinate (normally the next committable tick), together with the source claim. Retries and replays reuse those persisted values and never recompute them from cadence or wall time. An epoch change follows old-epoch reconciliation and new admission; it never rebinds the old firing.
  - The within-entity tuple uses the persisted admission `due_tick_id` for wall-clock timers and the persisted `dueTickId` for tick timers. Wall-clock timestamps and tick IDs are different domains and must not be compared numerically.
- `entity_enqueue_seq`:
  - Strictly increasing across all candidate work sources for one entity within its current `<tenantId, gameInstanceId, playableStateNamespaceId, regionId, regionEpoch>` scope. The owning Game Session admission/scheduling path assigns and persists it; it is not a region-global, tenant-only, game-instance-only, or cross-region counter.
  - A reset bumps `regionEpoch` and restarts `tickId` at `0`, creating a new entity-local sequence domain for new-epoch work. Old-epoch ordering identities remain immutable and are not rebound even if a sequence value is reused in the new epoch.
- `source_kind`:
  - Fixed, low-cardinality source classification (`command`, `retry`, `timer`, `remote_followup`, `generated_effect`) and the fourth tuple component.
- `source_item_id`:
  - Stable source item id before effect generation, or the recorded deterministic child `EffectId` for `generated_effect`; it is preserved by replay and failover. For the final tuple, the owner-provided `commandId_or_effectKey` is the final tie-break component.
- `entityId`:
  - Stable entity identity used to select the per-entity queue and fair cross-entity scheduler; it is not a private within-entity tie-breaker.
- `commandId` / `effectKey`:
  - Existing ingress/effect identifiers remain available where their owning contracts require them and provide the final within-entity tie-break component.

If a new work source cannot declare a lane, phase, cost class, and stable persisted inputs, it cannot enter the scheduler. `created_at`, `updated_at`, Redis insertion order, completion timing, and wall-clock arrival order are not ordering inputs. The selected ordered manifest and scheduler-state advance commit atomically before source work becomes exclusive; replay executes that recorded order.

### Commit Point and Replay Semantics (Conceptual)

The proposed [regional scheduler](./system-architecture-ticks.md#in-flight-clearance-boundary-scheduler-behavior), pending ADR 0191, advances after durable finish or a fenced idle commit. It never waits for Redis cleanup. A replacement owner must settle an open batch first.

The durable commit boundary is shared by the existing staging executor and proposed regional path; `coordination_cleared` and the Redis-specific phases and crash windows below apply only to the Redis staging executor.

- `durable_committed` – the target-state `RegionStatus.lastCommittedTickId` commit-authority boundary exposed by `GetRegionTickStatus`; a truly empty cadence boundary reaches it through the fenced one-tick status transition described above, while a non-empty boundary reaches it after its batch ledger is terminal. In the current-live deployment, the equivalent authority is the committed tick state on the `RuntimeOwnershipStatus` row read through `GetRuntimeOwnershipStatus`, while `ObserveRuntimeTickProgress` is a progress observation rather than a separate commit authority.
- `coordination_cleared` – the “no longer in flight” Redis cleanup boundary.

Conceptually, tick commit proceeds through these phases:

1. **Durable batch creation**
   - After candidate selection and source locking, and before Redis `pending` is treated as authoritative for a tick, Game Session creates the durable tick-batch record, selected-work manifest, `SCHEDULED` ledger rows, and source claims in one PostgreSQL transaction for `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)`.
   - Target-state requires exactly one durable tick batch for a given `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)`:
     - The current live schema enforces uniqueness only on the durable `tick_batch_id` key (`tick_batch_tick_batch_id_key` / `idx_tick_batch_tick_batch_id`); it does not yet enforce uniqueness on the coordinate tuple.
     - A required schema migration must audit existing duplicate coordinate tuples, remediate or terminalize any duplicates through the recovery path, and add a PostgreSQL unique constraint/index on `(tenant_id, game_instance_id, region_id, region_epoch, tick_id)`. The migration and its duplicate-audit proof are part of completing this target-state invariant.
     - Until that migration is deployed, lease/fence checks and application-level duplicate detection are required safeguards but are not a database uniqueness guarantee.
     - Target-state batch allocation is an atomic CAS-fenced durable operation. The creating transaction reads the authoritative current epoch and current opaque `executorFence`, conditionally inserts or adopts the coordinate row only while the expected epoch and fence remain current, writes the manifest, ledger allocation, and source claims, and commits before Redis staging. Fence bytes are never parsed or ordered. A `RegionStatus.executorFence` value is target-state only unless the live ownership surface explicitly projects it.
     - In that target state, if the expected epoch or fence is not current, or a competing owner wins, the transaction must allocate no new batch and fail closed. Redis `pending` cannot be used to repair an allocation that failed this durable CAS.
     - The current-live schema and `GetRuntimeOwnershipStatus` surface carry `regionEpoch` plus an opaque `executorFence` and compare that fence only for exact equality. They cannot order owners or transfer a batch by inferred recency; an epoch/fence mismatch fails closed and requires reconciliation. The complete target acquire/install/revalidate protocol and takeover reconciliation remain target-state.
     - Target-state winner rule:
       - The target-state winner is the transaction that successfully creates the tuple-unique `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` row while holding a revalidated Redis lease and the authoritative current `regionEpoch`/`executorFence` pair.
       - If a competing executor finds that the existing row carries the authoritative current epoch and an `executorFence` exactly equal to the current status, it must reuse that row as authoritative state for replay/continuation. If the batch carries a different fence, it is prior-fence work; the current owner must pause and reconcile or abandon it before staging a new tick. Unequal opaque fence bytes establish no ordering and are not evidence that either fence is newer.
       - If the current owner encounters prior-fence work, it must not continue that batch on the hot path or transfer it based on inferred fence recency. It pauses the affected region and uses the fence-guarded recovery path while preserving the unique tick coordinate, manifest, effect identities, and command bindings where proof permits; inconclusive old-epoch work remains non-terminal reconciliation work under its original persisted mutation `EffectId`, with any enclosing `rootEffectId` retained separately as lineage and reconciliation context.
       - If recovery or transfer preconditions fail or any effect might have started, reconciliation must not bulk-abandon the batch. It determines each effect from durable domain state and authoritative effect guards: an effect becomes `APPLIED` only when that evidence proves it is reflected, becomes `ABANDONED` only when that evidence proves it was not applied, and otherwise remains `SCHEDULED`. `reconciliation_required`, its reason, the observed epochs/fences, and the last proof attempt are recovery metadata outside the closed effect status enum; they are not another effect state.
       - After obtaining the domain evidence, one fence-guarded Game Session PostgreSQL transaction must atomically persist all conclusive effect outcomes together with the corresponding command statuses and source-claim disposition. If any effect is inconclusive, the transaction records reconciliation-required metadata, leaves its effect and dependent command/source claim non-terminal, and keeps the region paused. Unresolved work is ineligible for ordinary effect retry, Redis retry insertion, source requeue, source-claim release, batch transfer, or commit-watermark advancement.
       - Independently retryable work becomes eligible for a **post-abandon re-drive** only after the original effect is conclusively `ABANDONED` and its command/source claim is terminalized in that same transaction. The recovery controller must then eventually assign that work a later `(regionEpoch, tickId)` coordinate and new `tick_batch_id`, a fresh identity under the applicable owner contract with its ledger/participant-guard projections, and a new retry/source-claim identity before the region resumes. If it is re-admitted as a command, the accepted source/command owner contract and ADR 0183 govern its fresh root allocation and lineage. It records lineage to the original identities and never reuses or requeues into the old coordinate. Ordinary retry/replay keeps the original mutation `EffectId`. Until fresh identity admission succeeds, the work remains durable recovery work and cannot return to an ordinary queue.
       - If the caller's expected epoch or fence is not current in authoritative status, the caller is stale. It must stop without modifying the batch, replaying effects, or requeueing source work. It must never infer recency from `executorFence`, create a second batch for the same unique coordinate, or requeue work into that same coordinate.
     - The target-state tick-batch record stores at minimum:
     - `tick_batch_id`
     - `executor_fence`
     - exactly one immutable sealed execution-context binding: `sealed_execution_context_digest`, or a durable `sealed_execution_context_ref` whose referenced record contains that digest. If a reference is used, Game Session resolves the immutable referenced context in the same durable transaction before replay; both/missing bindings, an absent/ambiguous reference, or a digest mismatch fails closed. Replay compares the supplied context digest with this resolved sealed binding; a mutable or reconstructed context is not sufficient.
     - `lease_token_correlation` (optional non-secret trace/audit correlation; never the raw Redis lease token)
     - `expected_effect_count` (a consistency/diagnostic hint only; it cannot authorize commit or recovery without exact pending-envelope set equality)
     - `status` (`CREATED`, `REDIS_STAGED`, `COMMITTED`, `ABANDONED`)
     - `tick_batch.status` is batch lifecycle state, not tick-effect-ledger state; effect-ledger `status` remains closed to `SCHEDULED`, `APPLIED`, and `ABANDONED`. Reconciliation-required flags, reasons, ownership observations, and proof attempts are recovery metadata and never extend that enum.
     - the selected-work manifest for this batch
     - an immutable collision-safe pending envelope for each staged member carrying the exact `tick_batch_id` plus the complete mutation `effect_id`/participant projection (with `root_effect_id` retained for lineage), or an equivalent exact ledger-row identity; `effect_key` remains descriptor metadata only and is not sufficient correlation or replay identity by itself
   - The selected-work manifest is the authoritative record of which source items were chosen for the tick before Redis staging. At minimum, each selected item records:
     - the batch runtime scope `(tenantId, gameInstanceId, regionId, regionEpoch)` plus exact bound `playableStateNamespaceId` and separately persisted `playableStateScope` execution evidence; both values are immutable and exact-compared on replay/readback. Missing, stale, mixed, or mismatched namespace/scope evidence fails closed. `entity_enqueue_seq` values are allocated monotonically per entity within that complete runtime-and-namespace context. Namespace and scope evidence do not extend tick-batch uniqueness or the scheduler timeline. A `regionEpoch` reset starts a new entity-local sequence domain; old-epoch ordering identities remain immutable and are never rebound.
     - `lane` (`actor_action` or `passive_effect`) declared by the work source
     - explicit semantic `phase`; ordering and comparisons are phase-local or phase-aware
     - bounded `cost_class` declared by the work source and consumed by the applicable lane budget
     - `source_kind` (`command`, `timer`, `retry`, `remote_followup`, `generated_effect`)
     - `source_item_id` (or the recorded deterministic child `EffectId` for `generated_effect`)
     - `entityId`
     - explicitly named persisted ordering inputs for the selected item: phase, lane, bounded cost class, policy-defined `priority`, normalized `due_tick_id`, entity-local `entity_enqueue_seq`, `source_kind`, stable source identity, and owning-contract `commandId`/`effectKey` where required. Within an entity, the canonical tuple is `(priority, due_tick_id, entity_enqueue_seq, source_kind, commandId_or_effectKey)`; across entities, persisted rotating/deficit scheduler state and cost accounting are part of the manifest-bound selection. The historical final tuple label `commandId_or_effectKey` is one normalized, persisted, source-specific stable identity slot: `command` uses `commandId`, `timer` uses the timer member ID, `retry` uses the persisted retry member/effect identity required by its owning contract, `remote_followup` uses the durable follow-up row ID, and `generated_effect` uses its recorded deterministic child `EffectId` under the immutable parent/root identity and child ordinal contract; the selected manifest retains this exact mapping.
     - source-claim/removal state indicating whether the source entry still resides in Redis/PostgreSQL source structures or has been durably claimed elsewhere
   - Source-specific minimum manifest fields:
     - `command`:
       - `commandId`
       - queue key / logical queue family
       - enqueue sequence retained as a stable persisted ordering input
     - `timer`:
       - timer member ID
       - exactly one source due point, `dueAt` or `dueTickId`
       - for a wall-clock timer, the durable firing claim's `targetRegionEpoch` and assigned `due_tick_id`; for a tick timer, its persisted `dueTickId` is the ordering coordinate
       - the persisted ordering coordinate retained in the selected manifest
     - `retry`:
       - retry member ID or effect identity
       - `retryCount`
       - `nextEligibleTickId`
     - `remote_followup`:
       - durable follow-up row ID
       - `targetRegionEpoch`
       - `dueTickId`
   - Implementations may persist additional fields for convenience, but replay and source cleanup must not depend on undocumented per-source payloads beyond this contract.
   - Tick effect ledger rows for the selected effects are inserted in the same PostgreSQL transaction as the tick-batch record with `status = SCHEDULED`.
   - Any selected command tied to the batch moves its durable command record to `BOUND_TO_BATCH` in the same transaction.
   - Source-claim rule (required):
     - Candidate source entries are selected and locked before the batch transaction, but remain discoverable until that transaction commits.
     - The transaction that creates the durable `tick_batch` and `SCHEDULED` ledger rows must also create or update the source claim tied to that `tick_batch_id`; no command, timer, retry, or remote follow-up may be marked claimed in an earlier transaction.
     - In particular, `FOR UPDATE SKIP LOCKED` on a remote follow-up only locks a candidate. Its `claimed_tick_batch_id` update or removal from the due set occurs in the same transaction as durable batch creation, never before it.
     - After that transaction commits, implementations may remove source entries immediately or leave them in place until `tick_batch.status = REDIS_STAGED`; replay uses the durable manifest and claim rather than re-selecting different work.
   - Duplicate-allocation recovery rule (required):
     - If recovery finds more than one durable row purporting to represent the same `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)`, the region is inconsistent by definition.
     - Normal replay must not continue. The region is paused and explicit reconcile tooling chooses one survivor batch and converges the others to an audited terminal state before ticks resume.
   - Target-state worked allocation-race example:
     - Executor `E1` and executor `E2` both attempt `(tenantId=7b3b074e-d597-4e9b-b96f-4f5946d26120, gameInstanceId=9a2bb6d1-74c7-4f81-a9e8-418e65f6ad78, regionId=R7, regionEpoch=13, tickId=42)`.
     - `E1` inserts a batch row after revalidating its Redis lease token, with current `regionEpoch=13` and opaque `executorFence=fence-a9c`. This example assumes the required tuple-uniqueness migration; the current-live schema cannot make that claim.
     - `E2` then reads the existing row.
       - If authoritative status still names `regionEpoch=13` and its current `executorFence` exactly equals `fence-a9c`, `E2` may adopt only after verifying the exact coordinate, current epoch/fence, sealed manifest digest, and every source claim; it replays the existing set without replacement writes or reselection.
       - If `E2` has a current authoritative `executorFence=fence-q2m`, the existing `fence-a9c` row is prior-fence work; no comparison between the opaque fence strings is valid. `E2` pauses the region and runs the proof-based recovery path before staging a new tick. Reconciliation preserves tick `42`'s row, manifest, ledger identities, and bound command state when evidence permits; otherwise it converges proven outcomes, retains unresolved work outside ordinary retry/requeue, and assigns conclusively independent retry work a later coordinate and new identities.
       - If `E2` expects `fence-a9c` while authoritative status carries `fence-q2m` for the same epoch, `E2` is stale. It must stop without modifying the batch, replaying effects, or requeueing source work, regardless of the opaque fence strings.
     - `E2` must not overwrite the manifest, create a second batch row, or select different work for tick `42`.
     - If storage ever reveals two durable rows for `(7b3b074e-d597-4e9b-b96f-4f5946d26120, 9a2bb6d1-74c7-4f81-a9e8-418e65f6ad78, R7, 13, 42)`, the region pauses immediately and reconcile tooling chooses the survivor before any later tick runs.
   - Target-state canonical fence/write sequence (normative):
     1. Executor acquires the Redis lease for `<tenantId, gameInstanceId, regionId>` with a unique opaque token and bounded TTL.
     2. Game Session installs a fresh durable `executorFence` by compare-and-set against the expected `regionEpoch` and prior ownership state, recording only a non-secret lease-token correlation; `RegionStatus` is only the target-state durable projection when the live ownership surface is not available.
     3. Executor revalidates that the same Redis lease token and expected epoch remain current. If revalidation fails, it remains inert even if fence installation committed.
     4. Under the current `regionEpoch` and exact `executorFence`, the executor creates the `tick_batch` and `SCHEDULED` ledger rows, then stages the sealed manifest. Every durable write compares the current epoch and fence.
     5. Immediately before authoritative effect dispatch, executor revalidates the same Redis lease token and expected epoch; commit watermark advancement succeeds only under the current exact `executorFence`. Prior-fence work is reconciled or abandoned and does not advance commit state.
2. **Redis staging complete**
   - After the durable batch exists, the executor stages the selected effects into `tick:{tenantRegionTag}:pending`, carrying an immutable collision-safe envelope for each staged member: the exact `tick_batch_id` plus the complete persisted mutation `EffectId`/participant projection (root ID for a root mutation, child ID for a generated child, with `rootEffectId` retained separately as lineage) or an equivalent exact ledger-row identity. `effect_key` remains descriptor metadata, not the correlation identity. Stage, commit, rollback, and cleanup preserve the envelope unchanged; recovery accepts or clears pending state only after exact set equality with the durable batch/ledger expected set, so a count or digest alone is insufficient.
   - `tick:{tenantRegionTag}:pending` is an acceleration/coordination structure. The durable tick-batch plus ledger rows are the authoritative record of what the tick intended to stage.
3. **Domain application**
   - Domain services process staged effects under participant guards keyed by the persisted mutation `EffectId` (root ID for a root mutation, child ID for a generated child), with `rootEffectId` retained separately as lineage, and update authoritative PostgreSQL state in their own databases.
   - Game Session records the outcome of each effect in its tick effect ledger (`SCHEDULED` → `APPLIED` or `ABANDONED`) only when the durable domain evidence and existing recovery policy permit that transition; inconclusive old-epoch work remains non-terminal reconciliation work under its original mutation `EffectId`, with enclosing `rootEffectId` retained as lineage and reconciliation context. Domain services do not write to the Game Session ledger directly.
4. **Commit visibility**
   - For a non-empty batch, the current-epoch commit predicate: terminal (`APPLIED` or `ABANDONED`) evidence under the existing evidence policy is required for every eligible ledger row in that tick's complete expected current-epoch participant set. Once that predicate holds, one fenced durable commit boundary transitions `tick_batch.status` to `COMMITTED` and advances the commit authority `RegionStatus.lastCommittedTickId` for the complete current scope under the same `executorFence`; only then may the target-state tick heartbeat be emitted. Inconclusive old-epoch rows remain non-terminal reconciliation work outside this current-epoch commit predicate; they may still block unsafe next-tick progression, reset-scope convergence, or reopening. A truly empty boundary uses the separate fenced one-tick status transition and post-commit heartbeat branch above, with no batch ledger. The current-live deployment instead advances the committed tick fields on `RuntimeOwnershipStatus` under the current-live opaque fence; `ObserveRuntimeTickProgress` reports that progress, and neither `RegionStatus` nor `StreamTickHeartbeats` is implied to be live.
   - Cross-region coordinator rows such as `PENDING_REMOTE` are not part of this terminal set; they are durable workflow state outside the committing tick batch.
5. **Coordination cleanup**
   - A final commit/cleanup script clears the `pending` entry for the tick and releases any entity locks for that region only after exact equality between the pending envelope set and the durable batch/ledger expected set has been established. `expected_effect_count` and any digest are diagnostic hints and cannot authorize cleanup on their own.
   - Cleanup is a required part of “tick is no longer in flight”; if an executor crashes after commit visibility but before cleanup, crash recovery must clear/abandon the `pending` entry before any subsequent tick stages new work.

From the perspective of the `(regionEpoch, tickId)` timeline:

- A tick is `durable_committed` once:
  - For a non-empty tick, the current-epoch commit predicate: terminal (`APPLIED` or `ABANDONED`) evidence is required, where the evidence policy permits terminalization, for every eligible ledger row in that tick's complete expected current-epoch participant set. Inconclusive old-epoch rows remain non-terminal reconciliation work outside this current-epoch commit predicate; they may still block unsafe next-tick progression, reset-scope convergence, or reopening. A truly empty tick instead proves the authoritative no-due-work/source-claim condition and commits the fenced one-tick status transition, and
  - The target-state commit authority `RegionStatus.lastCommittedTickId`, or the current-live committed tick fields on `RuntimeOwnershipStatus`, has advanced to that `(regionEpoch, tickId)` under the applicable fence. `ObserveRuntimeTickProgress` may confirm current-live progress but does not replace the durable authority.
- A tick is `coordination_cleared` once:
  - There is no remaining `pending` entry for that tick in Redis and lock cleanup for that tick has completed.
- Any state before `durable_committed` is **replayable**:
  - Executors may crash after staging but before all effects are applied; the next executor replays remaining SCHEDULED entries using ledger and idempotency rules.
  - AOF replay or measured coordination loss may cause staging scripts to be re-run; domain idempotency guards and the ledger ensure that replays converge to the same terminal outcome.
- Recovery treats PostgreSQL as the source of truth for staging intent:
  - `tick_batch` exists, Redis `pending` missing:
    - Recovery replays directly from the durable batch manifest and `SCHEDULED` ledger rows to drive effects to terminal `APPLIED` or `ABANDONED` outcomes only when durable evidence permits; inconclusive old-epoch work remains non-terminal reconciliation work under its original mutation `EffectId`, with enclosing `rootEffectId` retained as lineage and reconciliation context. Missing Redis state is not treated as “no work existed”.
    - Before changing any `SCHEDULED` row, one Game Session durable transaction uses the applicable recovery CAS: target-state reads and locks `RegionStatus` for the complete region scope, requires exact current `regionEpoch`/`executorFence` equality and a matching `contextDigest` against the batch’s sealed execution-context digest or referenced sealed context; current-live instead reads and locks the current instance-scoped `RuntimeOwnershipStatus`, requires exact `regionEpoch`/opaque `executorFence` equality, and verifies the complete selected-work manifest plus `manifest_digest` against durable source, ledger, and participant evidence without requiring sealed execution context. The batch’s captured fence alone is not authority; a mismatch or incomplete set affects zero rows and fails closed. Domain-service evidence and guards remain in their own service-local transactions, so this CAS does not imply a cross-service database transaction.
    - First implementation does **not** re-stage old ticks through the normal hot-path `pending` scripts once Redis state is missing. The durable batch manifest is authoritative for what was selected, and replay proceeds without requiring the old tick to be materialized back into Redis.
    - If source entries were intentionally left in place until `REDIS_STAGED`, recovery may reconcile those source structures against the durable batch manifest to clean up or reclassify them, but it must not re-select different work for the same `tick_batch_id`.
  - Redis `pending` exists, `tick_batch` missing:
    - Recovery treats the Redis entry as orphaned coordination state, clears it via the cleanup path, and alerts; no executor is allowed to commit work from `pending` that lacks a durable batch.
  - Both exist but pending-envelope validation does not produce exact set equality with the durable batch/ledger expected set (including missing, extra, duplicate, malformed, or conflicting members; count/digest disagreement is only a diagnostic signal):
    - Recovery pauses the region, marks the batch inconsistent, and requires reconcile tooling before ticks resume. Silent “best effort” continuation is not allowed.
- If a crash occurs after `durable_committed` but before `coordination_cleared`, recovery must finish cleanup before the next tick stages new work; this window does not regress the durable commit watermark.

For the Redis staging executor, **TickScheduler** in Game Session enforces a **single in-flight tick per runtime region** invariant and derives tick positions from durable state:

- A region is considered busy while prior durable or coordination state has not reached `coordination_cleared`: this includes an existing non-terminal `tick_batch`, any `SCHEDULED` ledger rows, or `tick:{tenantRegionTag}:pending` for an in-flight `tickId`. Missing Redis `pending` does not make unfinished durable work idle.
- The scheduler does not start a new tick for that `<tenantId, gameInstanceId, regionId>` until the previous tick is `coordination_cleared` as part of normal cleanup or explicitly handled during crash recovery. Every admitted work item must exact-match that active instance's bound `playableStateNamespaceId`; namespace is sealed execution evidence, not a second tick timeline or scheduler partition.
- The target-state scheduler obtains the current `(regionEpoch, tickId)` baseline and commit authority from `RegionStatus` through `GetRegionTickStatus`. The current-live scheduler obtains owner, fence, and committed tick fields from `RuntimeOwnershipStatus` through `GetRuntimeOwnershipStatus`, and uses `ObserveRuntimeTickProgress` as the live region progress feed; neither deployment treats `tick:{tenantRegionTag}:meta.current_tick_id` as the authority.
- Target-state scheduler and recovery tooling determine recency only from authoritative status/CAS of the current `regionEpoch`/`executorFence` pair. A caller whose expected pair is not current is stale; a batch carrying a different fence is prior-fence work that must be reconciled or abandoned before a new tick is staged. Opaque fence bytes are never ordered.
- Current-live tooling compares the current `regionEpoch` and opaque `executorFence` for exact equality only; a mismatch fails closed and never supports an older/newer ordering claim. The complete target install/revalidate and takeover proof remains unshipped.
- Additional work enqueued for the same region while a tick is in flight is modeled as retries or follow-up work for a later `tickId`, not as a second concurrent tick.
- On a non-reset cold start where Coordination Redis is empty:
  - In the current-live deployment, the next winning executor bootstraps owner, selected region, opaque `executorFence`, and the committed tick baseline from the runtime ownership record surfaced through `GetRuntimeOwnershipStatus`, then observes `ObserveRuntimeTickProgress` to confirm the active `(tenantId, gameInstanceId, regionId, regionEpoch, tickId)` progress before deriving `requestedTickId` as the first eligible durable tick (the committed tick plus one). Exact epoch/fence mismatch pauses or rejects the operation rather than establishing recency.
  - In the target-state deployment, the equivalent baseline comes from `GetRegionTickStatus` backed by `RegionStatus.lastCommittedTickId` and derives the same first eligible tick (`lastCommittedTickId + 1`); this target-state surface must not be treated as live before it is shipped.
  - The first successful hot-path staging script for the derived tick initializes `tick:{tenantRegionTag}:meta.current_tick_id` to that requested tick as a Redis-side guard only, after the epoch/fence and unfinished durable batch, ledger, or source-claim guards confirm that it is the first eligible tick. It must not override the active deployment's ownership/progress adapter or become the source of truth for the baseline.
  - Schedulers and operators continue to treat the active deployment's status/progress surface as authoritative for cold-start baseline selection.

If FireMUD later introduces limited intra-region parallelism (for example by sharding a single region into buckets of entities), this model will evolve to use **per-bucket pending keys** such as `tick:{tenantRegionTag}:bucket:<bucketId>:pending` plus matching idempotency and locking rules. Until such a change is explicitly designed, the invariant remains one `pending` entry and one in-flight tick per `<tenantId, gameInstanceId, regionId>`.

Commands or effects that cannot complete inside their lane’s configured budget are deferred via retry queues rather than blocking the current tick.

Retry queues store, for each action, a retry counter and `next_eligible_tick_id` so that:

- Lock-contention retries are scheduled for future ticks using capped exponential backoff (for example, `nextTick = currentTick + min(2^retryCount, MAX_BACKOFF_TICKS)`). Other failure classes use the distinct shedding, reconciliation, re-resolution, or escalation/quarantine policy in [ADR 0076](./decisions/adr-0076-failure-class-specific-durable-tick-retries.md); they do not inherit the contention formula.
- Retries retain their ordering fields and re-enter the same fair scheduler; they do not use a retry-private FIFO or gain priority by failing. Within an entity, ordering remains `(priority, due_tick_id, entity_enqueue_seq, source_kind, commandId_or_effectKey)`.
- Actor-action retries preserve the original root action identity and return to the actor-action lane; passive/effect retries preserve the original effect identity and remain in the passive lane. Neither retry creates a new root actor action in the same tick. Retry eligibility/attempt metadata (including retry count, `next_eligible_tick_id`, and source-claim state) is separate from the original participant ledger projection and collision-safe guard identity; ordinary retries do not mutate `regionEpoch`, `tickId`, `effectKey`, or the root/typed-operation/target projection. A future linked-attempt or supersession model requires an explicit contract. A fresh effect root is created only by the separately named post-abandon re-drive after conclusive `ABANDONED`/source-claim terminalization, a later coordinate, and durable lineage.
- After a bounded number of attempts (for example `MAX_RETRIES`), the action is surfaced as retry-budget exhausted via metrics/player-visible diagnostics and escalated rather than retried indefinitely; retry exhaustion alone never authorizes `ABANDONED` or another permanent terminal failure. Terminalization still requires the applicable durable evidence, while inconclusive work remains reconciliation-required until that evidence exists.

## Remote Follow-Up Drain (Cross-Region Budgets)

Remote follow-up delivery envelopes (work created in one region but delivered to entities in another) are passive/inbound effects in the target region. They are first-class durable work, but never consume the target entity’s root actor-action slot. If an envelope payload enqueues a gameplay/automation command, that resulting command remains `actor_action` and cannot receive a same-tick extra root action:

- Each tick includes a bounded “remote drain” step:
  - The executor pulls at most `MAX_REMOTE_FOLLOWUPS_PER_TICK` due follow-up rows from PostgreSQL for entities in the region.
  - A per-entity cap such as `MAX_REMOTE_FOLLOWUPS_PER_ENTITY_PER_TICK` prevents one hot entity from consuming the passive-effect budget.
- Selection uses the persisted follow-up ordering inputs and ADR 0065's within-entity tuple plus rotating/deficit cross-entity scheduler while avoiding starvation:
  - Candidate selection and locking use database-side concurrency control (for example, `FOR UPDATE SKIP LOCKED` or equivalent) so multiple executors do not select the same follow-up.
  - The remote source claim is created only in the same durable PostgreSQL transaction that creates the target tick batch, selected-work manifest, and ledger rows. Only after that transaction commits may the follow-up be removed from the due set or treated as runnable. Redis `remote:*` hints and any per-entity queue projections are latency hints only; a crash before commit leaves the follow-up due in PostgreSQL, and a crash after the claim replays from the batch manifest rather than from Redis.
  - Intake per entity per tick is limited so other entities with due passive work still make progress; the target entity remains eligible for its separate actor-action selection unless start-of-tick passive effects make it ineligible.
- When remote follow-up queues grow:
  - If due follow-ups exceed a threshold, the region is marked `DEGRADED` and emits metrics such as:
    - `remote_followups_due_total`
    - `remote_followups_drain_lag_ms`
    - `remote_followups_backlog_over_budget_total`
  - Those Prometheus metrics are aggregate process signals only and may use only bounded labels such as `source_kind`, `status`, or `scope_class`. Region-specific diagnosis comes from the durable runtime ownership/control-plane reads and follow-up records, not raw `tenantId` / `gameInstanceId` / `regionId` metric labels.
  - The executor may temporarily bias part of the per-tick budget toward draining remote follow-ups (within the configured caps) to reduce cross-region lag.
  - Admission control applies at the origin: when the target region is degraded or backlog is high, new cross-region actions may be delayed, rate-limited, or rejected with a clear error so the system sheds load instead of accumulating an unbounded remote backlog.
    - The current-live signal for “target region degraded / unhealthy” combines `GetRuntimeOwnershipStatus` with `ObserveRuntimeTickProgress`; the target-state equivalent is `GetRegionTickStatus` backed by `RegionStatus`. Neither deployment may use best-effort Redis hint keys such as `remote:*` as admission authority.

Best-effort hint markers (`remote:{tenantInstanceTag}:<entityId>`) are only allowed to influence latency. Correctness is derived solely from the durable follow-up records in PostgreSQL and the idempotent handling of those records in the target region’s tick pipeline.

## Cross-Region Commands Under Resets

Cross-region flows participate in the same coordination timeline and reset rules as purely local ticks:

- Each cross-region mutation leg has its own persisted mutation `EffectId`: `originEffectId` for the origin leg and `targetEffectId` for the target leg; an enclosing command/root `EffectId`, when present, remains lineage and reconciliation context rather than collapsing the legs into one participant identity. The origin/target ledger and follow-up storage projections retain the specific scope/timeline on that region plus the applicable leg identity, typed operation, immutable request digest, sealed manifest binding, exact target `playableStateNamespaceId`, separately persisted and exact-validated target `playableStateScope` fence evidence, and exact target aggregate. The target leg is inbound/remote follow-up work: its deterministic `targetEffectId` is bound to the durable coordinator/follow-up identity under the remote-flow owner contract and is not a command-plan `planOrdinal` allocation unless the target explicitly materializes a new admitted command. `effectKey` remains descriptor/correlation metadata only, never uniqueness or guard authority. The payload also carries exact target identity plus required ownership, location, and aggregate-version preconditions; a matching target epoch alone is insufficient, and any identity, scope, operation, digest, manifest, or target conflict fails closed. Accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md) defines the allocator and manifest binding; implementation and proof remain incomplete.
- Any origin-side waiting or aggregation state for those legs lives in a separate durable coordinator record. It must not keep the origin tick batch open or prevent `lastCommittedTickId` from advancing.
- When a region/tenant/cluster reset bumps `regionEpoch` for a region, any surviving `SCHEDULED` ledger rows or follow-ups from the old epoch are reconciled under the existing evidence policy: only conclusively unapplied work may converge to `ABANDONED`, while inconclusive work remains non-terminal under its original mutation `EffectId`, with any enclosing root retained as lineage; none is silently retried on the new epoch.
- Origin regions must treat:
  - Explicit, evidence-backed `ABANDONED` outcomes from target-region effects as a failed remote leg and, where relevant, surface that status to players (for example, “the remote portion of your action failed”).
  - Timeouts waiting for remote results as a failed remote leg only when the existing policy proves no required mutation succeeded and the command family permits that terminal combination; a timeout or multi-leg failure alone does not authorize `PARTIAL`, and unresolved or inconclusive required work remains `PENDING`/reconciliation-required.
- By default, cross-region commands are **best-effort and eventually consistent**, not globally atomic across regions:
  - Each leg still satisfies the “no double-apply” and evidence-qualified APPLIED/ABANDONED convergence invariants.
  - Features that require stronger “all-or-nothing across regions” behavior must document that requirement explicitly and provide their own higher-level coordination on top of these primitives.

### Cross-Region Leg Lifecycle and Late-Result Policy (Required)

To avoid ambiguity around timeouts and late replies, every cross-region command with origin/target legs uses a shared lifecycle:

1. `PENDING_REMOTE` – origin leg has created durable follow-up(s) and is waiting for target outcome until a defined deadline.
2. `REMOTE_APPLIED` – target reported terminal success for the leg.
3. `REMOTE_ABANDONED` – target reported terminal failure (`ABANDONED`) for the leg.
4. `REMOTE_TIMEOUT_ABANDONED` – the origin coordinator's serialized arbitration chose timeout as the terminal origin outcome. This is terminal only for coordinator lifecycle/arbitration; if target application remains uncertain, the command remains `executionOutcome = PENDING`/reconciliation-required, `gameplayResult` remains null, and required effects and source claims remain nonterminal until authoritative evidence resolves them. The coordinator records the operational reason and any unresolved remote uncertainty; timeout does not claim that the target never mutated.
5. `LATE_RESULT_IGNORED` or `LATE_RESULT_RECONCILED` – a separately recorded late-result classification when a remote success/failure arrives after immutable origin terminalization; it never reopens or rewrites that outcome.

Required policy defaults:

- Deadlines are tick-based on the origin region timeline and recorded durably with the origin coordinating effect (`originDeadlineRegionEpoch`, `originDeadlineTickId`; storage may use names such as `remote_deadline_region_epoch` / `remote_deadline_tick_id`), not inferred from wall-clock timers.
- The origin region is the only clock that evaluates remote completion timeouts. Target-region `dueTickId` controls when the remote leg first becomes eligible to run; it does not define when the origin gives up waiting for the result.
- If the origin scope is canonical `PAUSED` or `STALLED`, normal tick-clock timeout progression is suspended. A separate operational maximum-real-wait policy may terminalize stranded coordination while recording its operational reason; it must not claim that gameplay tick time advanced.
- The coordinator lifecycle above is outside the committing origin tick batch:
  - The origin tick that creates the remote follow-up still commits normally once its own batch rows are terminal.
  - Later remote results or timeouts enqueue subsequent origin-region work or update the separate coordinator record; they do not retroactively keep the original tick non-terminal.
- Remote result return-path contract:
  - target regions do not mutate origin coordinator rows directly through ad hoc RPCs or transient bus messages;
  - they write one durable origin-addressed result row keyed by coordinator identity;
  - origin-side reconciliation is the only component that advances the coordinator. Result admission and timeout arbitration occur in one origin coordinator transaction and lock domain: a result durably admitted before arbitration wins and is evaluated before timeout; an admitted remote failure wins as `REMOTE_ABANDONED` and is not a timeout; `TIMEOUT` is selected only when arbitration occurs before any durably admitted remote terminal result, success or failure. If timeout wins, the origin terminal outcome is immutable; any later result is recorded separately as late.
- If origin has already reached `REMOTE_TIMEOUT_ABANDONED`, any later remote result must not silently mutate prior terminal state:
  - Default: record a separate `LATE_RESULT_IGNORED` classification for observability and keep origin terminal state unchanged.
  - Feature-specific override: `LATE_RESULT_RECONCILED` is allowed only if the feature documents an explicit reconciliation/compensation flow.
- Every cross-region command type must explicitly declare one of two late-result classes in its design:
  - `late_result_safe_to_ignore`
  - `late_result_requires_reconciliation`
- Flows with paired player-visible consequences (for example remote damage plus local heal/refund/reward/economic settlement) must not use the default ignore policy unless the design proves that ignoring the late result cannot strand origin-side state.
- For `LATE_RESULT_RECONCILED`, compensation and external side effects must use outbox/saga mechanisms outside the tick loop.

Worked reset example:

1. Region A creates a coordinator row for `commandId=C123` in state `PENDING_REMOTE` and enqueues a follow-up for region B.
2. Before region B reports a terminal result, region A undergoes a scoped reset that bumps `originRegionEpoch`.
3. The old-epoch coordinator row does not keep the old tick open and is reconciled under the existing reset and command-type evidence/deadline rules. If required effect evidence remains inconclusive, the work stays `PENDING`/reconciliation-required under its original root `EffectId`.
4. Any later remote result from the old epoch is treated under the late-result policy for that command and must not silently reopen or mutate the old epoch’s committed tick state.

## Tick Chaining and Reentrant Effect Control

Some effects (for example, explosions, chained spells, scripted traps) spawn follow-up actions. Each root chain is bounded by the shared bootstrap depth ceiling (`8`), deterministic total count and cost budgets, and a deterministic per-target cap. A generated child records immutable parent/root identity, `depth = parent.depth + 1`, and an owner-defined deterministic child ordinal allocated and persisted by the owning contract for replay-stable reuse. Script-generated command children additionally retain the applicable `automationDispatchId` and `commandOrdinal`; the generic generated-child ordinal replaces neither script-handoff field, and exact retries reuse the same complete binding. When the chain is under an admitted command, it remains beneath that command's root; otherwise it retains its owner/source-specific root identity and does not synthesize a command plan. Admission suppresses only the child that would exceed a limit; committed parents and earlier children remain authoritative. Required/optional authored classification derives truthful `SUCCESS`, `PARTIAL`, or `FAILED` outcomes, and every suppression records durable evidence with bounded metric labels. Generated effects remain passive/effect work and cannot grant another root actor action in the same tick. See [ADR 0075](./decisions/adr-0075-depth-cost-and-count-bounds-for-generated-effect-chains.md). Accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md) defines the additional allocation and manifest binding; implementation and proof remain incomplete.

## Worked Example: Cross-Region Lifesteal Command

To illustrate how cross-region flows compose from the phases above, consider a **lifesteal spell** where a caster in region A damages a target in region B and heals based on the actual damage dealt:

1. **Enqueue (origin region)**
   - The caster issues a `LIFESTEAL <target>` command from a room in `<tenantId, gameInstanceId, regionA>`.
   - Game Session enqueues the command under the caster’s per-entity queue key in Redis.
2. **Target Resolution (origin region, read-only)**
   - During the next tick for `<tenantId, gameInstanceId, regionA>`, the executor:
     - Resolves which remote entity in `<tenantId, gameInstanceId, regionB>` is the intended target.
     - Validates that a cross-region action is allowed (line of sight, range, permissions) using the pinned snapshot and metadata.
   - No HP or inventory state is changed yet; this phase only determines the target and target region.
3. **Damage Leg (target region)**
   - The origin region records durable follow-up work for the target entity in PostgreSQL (tick effect ledger / follow-up tables), attributed to `<tenantId, gameInstanceId, regionB>` and keyed by a stable effect identity.
   - It may also write a best-effort hint marker such as `remote:{tenantInstanceTag}:<entityId>` (for the target entity under the target `<tenantId, gameInstanceId>`) to reduce latency, but correctness does not depend on that marker.
   - In the next tick for `<tenantId, gameInstanceId, regionB>`, the target region’s executor:
     - Computes the damage amount as a percentage of the target’s authoritative current HP.
     - Acquires the target’s lock (`tick:{tenantRegionTag}:lock:<entityId>`) and applies damage via Entity Management under the target leg’s persisted mutation `EffectId` and its operation/target guard; any enclosing root remains lineage and reconciliation context.
   - Writes a durable origin-addressed result row for region A containing `coordinatorId`, `originGameInstanceId`, `originRegionId`, `originRegionEpoch`, the target leg identity, `casterEntityId`, the actual `damageApplied`, the exact accepted-result digest, and the target terminal outcome. Origin reconciliation verifies those fields against its durable coordinator row before accepting the result. Acceptance cannot become durable without a persisted child-heal intent: the accepted result and child intent commit together when co-located, or a resumable durable acceptance intent records both before acceptance is acknowledged.
4. **Heal Leg (origin region)**
   - Only after existing coordinator reconciliation accepts the target result does region A record the actor-generated “apply lifesteal heal” effect for the caster. A rejected or abandoned result creates no heal effect; an accepted heal uses its persisted child `EffectId` under the applicable accepted effect-identity contract and is not a new root actor command. This example does not require deriving child identity from the accepted result. Acceptance replay reuses that persisted child identity and the exact accepted-result digest; it cannot create a second heal intent or silently accept a conflicting result. Child identity allocation follows accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); this example continues to reuse the persisted child identity and accepted-result digest.
   - In a subsequent tick for `<tenantId, gameInstanceId, regionA>`, the executor:
     - Acquires the caster’s lock.
     - Applies a heal up to `damageApplied` (subject to HP rules) using Entity Management and tick idempotency.
5. **Player Feedback and Optional Coordination**
   - The origin region may:
     - Immediately show “You cast Lifesteal…” once the initial command is accepted.
     - Show damage and heal messages as the remote and local legs complete.
   - If stricter “all-or-nothing” semantics are required, the origin region can track whether both damage and heal legs have reported success and apply a final status only when the command family’s ADR 0053 terminal combinations were declared before execution; unresolved required work remains `PENDING`, and most combat flows rely on the default eventual consistency.

Throughout this sequence:

- Each leg is idempotent through its persisted mutation `EffectId` and operation/target guard in the domain service; the enclosing root remains lineage and reconciliation context. The heal child is idempotent through the accepted-result digest and child identity; its acceptance/replay rule is a local durability consequence, not a new outcome state.
- Region executors never hold cross-region locks; they coordinate via queued commands, durable follow-up records, and durable origin-addressed result rows.
- Retries due to lock contention or transient failures are handled by the standard retry queues and idempotent handlers in each region without breaking the overall experience.
