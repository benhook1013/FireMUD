# FireMUD System Architecture: Transaction Strategies

This document explains how FireMUD coordinates data consistency across its independent microservices. It distinguishes between **real-time gameplay commands** (executed within ticks using Redis), **short synchronous cross-service orchestration** (executed through the shared `common-saga` helper), and **long-running durable control-plane workflows** (executed through Temporal). It clarifies when each pattern is needed — and when it is not.

Script evaluation and pin transitions are not a new transaction substrate. The scripting contracts own exact-pin admission, stage-aware recovery, and DSL lifecycle; this document owns the transaction consequence that every script-emitted gameplay effect uses the ordinary tick `EffectId` plus the owner-local transaction, outbox, or durable-intent boundary selected for that effect. **Target state:** a rollback epoch fence rejects stale effects without converting ordinary gameplay into a routine global transaction pause. See [Scripting Contracts](./system-architecture-scripting-contracts.md) and [Runtime Execution](./system-architecture-scripting-runtime-execution.md).

## Implementation Status

The structured participant-guard request, shared `IdempotentEffectExecutor`, standardized tick-effect outcome metric, and replay-verification helper described below are target-state contracts. The current replay tables and helpers remain narrower and domain-local; complete propagation and validation of the persisted mutation `EffectId`, typed operation, target aggregate, owner-resolved S1/S2-versus-explicit-S3 guard partition, applicable `playableStateNamespaceId` and separately persisted `playableStateScope` evidence, separately validated active-instance fence, immutable request digest, complete participant set, and shared helper/metric behavior are not yet fully implemented or proven. Accepted deterministic command-plan ordering, `planOrdinal`, and command-root allocation are defined by [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete. Unknown or unclassified guard families must be rejected before any participant-guard allocation or admission; no implicit third partition exists. The current local instance-bound scripting handoff retains and enforces the exact `(scriptPatchVersion, scriptPinEpoch)` tuple with its owner request evidence, including same-version old-epoch rejection; these lower-level pin checks do not make the live receiving RPC available. At the authenticated Game Session receiver, `EnqueueAutomationCommandIfAbsent` currently fails closed with `FAILED_PRECONDITION` / `automation_admission_receiver_fence_unavailable` before command or queue mutation ([Game Session API implementation status](./microservices/game-session-service/api-contracts.md#implementation-status)). Automation commits each emitted child’s durable `HANDOFF_IN_FLIGHT` intent before invoking Game Session outside a local transaction, then persists a definitive response separately; ambiguous post-dispatch failures remain unresolved and do not authorize DSL re-entry. The durable evaluated-descriptor and reconciliation owner needed to recover every ambiguous handoff without re-entering the DSL are not implemented, and complete source/target remote tuple binding and full command identity also remain implementation gaps rather than weakened target invariants. The accepted effect contract remains authoritative: matching mutation identity and digest may replay safely, while an operation, target, namespace, scope, active-instance evidence, or digest mismatch fails closed.

Lifecycle and authoring workflows follow the same local-transaction boundary. World Management commits its lifecycle row/epoch with database compare-and-set; Temporal coordinates retries and waits but is not a transaction or authority. Current instance termination performs Entity cleanup outside the World database transaction and commits the World-owned row cleanup plus final `TERMINATED` state in one local transaction after that acknowledgement. This closes partial World-local cleanup on failure but does not implement the target frozen multi-owner cleanup snapshot, acknowledgement set, or complete recovery proof. Replacement cutover follows the canonical [PREPARING-to-ACTIVE proof sequence](./system-architecture-versioning-runtime.md#realm-routing-contract-for-player-addressable-realms) and [Game Session cutover boundary](./microservices/game-session-service/api-contracts.md#world-lifecycle-and-admission-boundary): World owns the lifecycle CAS and one-shot cutover hold, while the Game Session owner-local cutover transaction validates the hold id/fence, expected pointer version, and exact source and target `ACTIVE` proofs before its pointer CAS. World finalizes the hold only after authoritative Game Session readback proves the local pointer/audit/prepared-execution/source-cleanup/drain-fence transaction; no global transaction spans the services. A multi-owner Draft commit carries the complete [ADR 0129](./decisions/adr-0129-durable-fenced-multi-owner-draft-commits.md) binding, including target `tenantId`/`versionId`, request or proposal identity, exact `baseCommitId`, canonical revision order, proposed input/digest, and the complete affected `(owner, aggregateId, scopeId, epoch)` set. It performs compare-and-set in each owner database, records durable per-owner outcomes, and publishes through a synchronized read fence; it never uses a global epoch, silent merge, or distributed transaction. These are control-plane workflows and do not add a global ACID path to ordinary gameplay.

---

## Terminology Clarification

| Term | Meaning |
| --- | --- |
| **Command** | A gameplay action issued by a player or AI (e.g., attack, move, use item). Executed inside a tick as a **self-contained gameplay unit** that may touch multiple services but is coordinated via Redis and idempotent domain handlers. |
| **Transaction** | A unit of work that must either fully succeed or be rolled back **within a single service boundary** (for example, a PostgreSQL transaction in Entity Management). Gameplay commands are composed of one or more such local transactions plus idempotent retries; there is **no global, cross-service ACID transaction** for a command. |
| **Tick** | A scheduled gameplay loop slice. Each tick selects at most one root actor action per eligible entity while separately bounding passive/inbound effects and already-admitted effect retries. Redis coordinates staging/cleanup and fairness; ticks are not atomic across all work, and each action/effect is an independent composition of local transactions and retries. |
| **Saga** | A short-lived, synchronous cross-service orchestration composed of multiple local transactions plus optional compensation. Used only for **non-gameplay** workflows that can complete in one caller-owned execution path and do not need durable timers, restart-safe continuation, or operator-visible in-flight state independent of one JVM lifetime. |
| **Temporal workflow** | A long-running, durable control-plane workflow. Used when orchestration must survive restarts, wait durably for time or external events, or expose explicit operator-visible workflow state/history. |

---

## In-Game Command Transactions (No Sagas Needed)

### Command Atomicity and Outcome Aggregation

[ADR 0053](./decisions/adr-0053-command-atomicity-by-invariant-class.md) owns command classification and player-visible command-result semantics. Every command declares required and optional effects, permitted terminal combinations, whether `PARTIAL` is intentional, and any stronger-atomicity routing. `SUCCESS` requires every required effect to be durably `APPLIED` or confirmed by stored evidence as an idempotent replay/no-op, with the player-visible result committed; unresolved required work produces a nonterminal player-visible `PENDING` result; conceptual `FAILURE` proves no required mutation or a local rejection without commit and maps at the command/status boundary to serialized `gameplayResult=FAILED` under [ADR 0016](./decisions/adr-0016-canonical-gameplay-command-status-lifecycle.md); `PARTIAL` is permitted only as a declared game-rule result. Optional failure can coexist with success only when classified before execution. These conceptual outcomes remain distinct from the serialized status vocabulary and execution-convergence fields.

Commands whose temporary partial state could violate unique ownership, value conservation/non-negative balance, conditional exchange, irreversible consumption, premium entitlement, or external commitment do not use independent tick effects. They use one co-located authoritative transaction where possible, otherwise a durable reservation/escrow workflow with idempotent steps and transactional outbox delivery. Routine distributed two-phase commit is not a gameplay pattern.

[ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md) owns accepted deterministic command-plan ordering, `planOrdinal`, root allocation, and manifest binding. Game Session allocates command roots; each effect owner allocates its own generated-child, non-command-root, or regional fan-out identity. Each allocation persists an opaque UUIDv7 identity and immutable scope/operation/target/digest/lineage binding once; replay and reconciliation reuse that binding. Child admission atomically persists only admitted mappings and budget charges before enqueue/apply, while suppression records no child identity. Participants must not derive or replace an allocated ID. These requirements are target state; their implementation and focused proof remain incomplete. Under the accepted effect contract, each staged mutation uses its persisted `EffectId`, typed operation, exact target, and immutable request digest; any participant guard must validate that binding and fail closed on conflict. A conserved multi-participant operation still follows the applicable ADR 0053 co-location or reservation/escrow boundary; a shared effect identity does not create global transaction authority.

All real-time gameplay logic — movement, combat, item use, AI — is executed inside **ticks**. Each command is:

- Pulled from the command queue
- Executed using deterministic game logic
- Staged in Redis with Lua-based staging and cleanup/abandon semantics
- Applied via one or more **service-local transactions** guarded by effect identity
- Automatically retried on failure (for example, lock contention or transient errors)
- Reported through a durable command-status surface keyed by `(tenantId, gameInstanceId, commandId)` that persists both execution convergence (`executionOutcome`) and the player-visible command result (`gameplayResult`) independently of Redis coordination state

For the command classes covered by its declared ADR 0053 semantics, the player-visible command result reflects the command’s required and optional effects, permitted terminal combinations, and any intentional `PARTIAL` outcome. `PENDING` is nonterminal while required work remains unresolved. That result contract is not a blanket claim that every distributed gameplay command is globally or player-visibly atomic: independent effects may be temporarily partial while unresolved required work remains `PENDING`, and stronger-routing classes use the co-located transaction or reservation/escrow boundary above. The implementation relies on:

- **Per-service atomicity** – each participating service wraps its own changes in a local database transaction.
- **At-least-once delivery + idempotency** – a durable claim establishes recoverability, but at-least-once physical execution begins only once the work is staged or otherwise dispatchable; idempotent guards ensure repeated applications converge to the same logical outcome.
- **Lane-preserving retries** – actor-action retries retain the original action identity and compete only in the actor-action lane; passive/effect retries retain their effect identity and lane, without granting a new root actor action.
- **Fenced replay** – recovery validates the current region epoch and durable executor fence before replay or cleanup; lease loss routes work through the takeover/reconciliation contract owned by the tick architecture.
- **Eventual cross-service convergence** – if different services commit at slightly different times, domain invariants converge as retries and reconciliation complete; there is no single ACID boundary spanning them.

**Shared net HP (target state):** Under [ADR 0186](./decisions/adr-0186-volatile-combat-bookkeeping-and-per-tick-hp.md), Game Session owns the sealed durable batch and its contribution projections; Entity Management owns one non-command mutation allocation and receipt. Before mutation dispatch, Game Session must durably bind the Entity-allocated mutation `EffectId` to the same sealed scope, original logical tick, target, request digest and contribution set and thus to each command root and stable contribution slot. Neither owner may substitute an ID or dispatch on ambiguous allocation evidence. The handoff below must be proved before enabling combat dispatch. The one Entity receipt settles a root's required HP participation only when the receipt exactly matches that binding and the root's membership is proved; it does not settle the root's other required effects. A zero-net or fully clamped batch with admitted contributions still needs a guarded no-op receipt. Missing, extra or conflicting evidence leaves affected outcomes pending reconciliation. A successor reuses the original sealed binding under the current execution fence. This does not change the remote-leg or cross-region custody rules. Shared HP admission does not relax [ADR 0053](./decisions/adr-0053-command-atomicity-by-invariant-class.md): if HP depends on irreversible consumption, use one owning transaction where the whole invariant can be co-located, or admit the contribution only after the owner has durably reserved consumption and proved recovery can complete consumption if HP commits and safely release or resolve it if HP does not commit. Do not dispatch HP on an ambiguous reservation or release an outstanding reservation on timeout alone; if neither approved boundary can uphold the invariant, exclude that command from shared HP batching.

The regional HP proof binds the allocation in two transactions owned by different services. Game Session's seal retains the original tick, ordered targets and each contributing command root and slot. Entity compares the exact plan and allocates an opaque effect ID per target under its installed regional owner. If the allocation reply is lost, Game Session reads the outstanding seal and repeats that exact allocation. It records Entity's answer under the current region lock and reads the committed binding before asking Entity to apply. The allocation record alone cannot change HP.

Entity applies each target's net contribution once, observing that target's expected revision and configured bounds. The HP update, the per-target tick guard and the answer commit together for every target. A zero-net or clamped effect keeps its guard and answer. A different plan for the same tick conflicts. If the apply reply is lost or the owner is replaced, the same sealed plan and allocation read back the committed answer under the current fence. Game Session validates the entire answer set before allowing the original command batch to finish. The owner-level proof exercises this handoff. A live combat planner, authored HP provisioning and the scheduler's production dispatch of this participant belong to the combat integration.

Within those declared command semantics, this model provides:

- **Player-visible command-result aggregation, including nonterminal `PENDING` and intentional `PARTIAL` outcomes rather than universal global atomicity**
- **Tick-level fairness and isolation**
- **Crash-safe, replayable execution through idempotency**
- **No need for Saga orchestration inside the tick loop**

For cross-region gameplay commands, this also means:

- The origin tick commits once its own local effects and durable remote follow-up creation have reached terminal tick-batch outcomes.
- Any waiting for remote completion, timeout handling, or aggregation of multi-region results lives in a separate durable coordinator record and is resolved by later tick work, not by keeping the original origin tick open.
- Cross-region follow-up/result records are authoritative over Redis hints. Result admission and timeout arbitration occur in one origin coordinator transaction and lock domain: a result admitted before arbitration wins, a timeout terminal outcome is immutable, and any later result is recorded separately as late. Origin deadlines are `(originRegionEpoch, originTickId)` coordinates and suspend while the origin is `PAUSED` or `STALLED`; an operational maximum-real-wait policy records its reason without claiming gameplay time advanced. Target payloads carry exact identity plus ownership, location, and aggregate-version preconditions; a matching epoch alone is insufficient. See [ADR 0066](./decisions/adr-0066-durable-asynchronous-cross-region-result-arbitration.md).

> 🔗 See [Tick System and Runtime Design](./system-architecture-ticks.md) and [Redis Architecture](./system-architecture-redis.md) for detail on how ticks provide per-service transactional guarantees and cross-service convergence via idempotency.

### When Gameplay Commands Must *Not* Depend on Global Atomicity

Gameplay features must **not** assume that a command is a single, all-or-nothing ACID transaction across services. In particular:

- Cross-service invariants (for example, “both inventories updated or neither is”) must be enforced via:
  - Idempotent handlers and effect guards in each owning service.
  - Clearly defined reconciliation behavior if some services succeed and others fail.
- Designs must tolerate small windows where some, but not all, side effects of a command have committed, as long as retries and reconciliation converge to the intended state.

If a proposed gameplay feature truly requires stronger semantics than this model (for example, a hard guarantee that a multi-service trade never produces a momentary imbalance), it should either:

- Be redesigned to fit the idempotent, eventually consistent tick model, or
- Be treated as a **tick-adjacent workflow** whose short `common-saga`/outbox orchestration handles only post-tick business or external side effects; it never replaces tick gameplay effect guards/replay and accepts higher latency and operational complexity.

### Tick Effects Are At-Least-Once: Idempotency Is Mandatory

Tick execution is replayable: retries, failover, and Redis AOF replay can cause the same logical effect to be attempted more than once. For gameplay commands this is expected and safe only because tick-invoked domain mutations are required to be idempotent with respect to the stable persisted mutation `EffectId`—the root `EffectId` for a root mutation or the generated child's persisted `EffectId` for a child mutation—with any enclosing `rootEffectId` retained only as lineage and reconciliation context, as defined by the identifier glossary.

- **Target-state identity and guard contract:** Participant-guard durability follows the owning runtime-family classification: S1/S2 owner families use `(tenantId, playableStateNamespaceId)` plus the owning mutation identity (`EffectId`, typed operation, and target aggregate), while only an explicitly owner-classified S3 family uses `(tenantId, gameInstanceId)` as its durable partition. For S1/S2, the active `gameInstanceId` remains separately exact-validated authorization/fence evidence and does not create a second guard identity; unknown or unclassified families are rejected before any participant-guard allocation or admission and are never inferred to be S3. A generated child mutation uses its persisted child `EffectId` and retains the enclosing root as lineage and reconciliation context. The guard row binds the immutable request digest and stores mutable outcome/evidence state under CAS. Matching replay returns the stored result, while a tenant, namespace, owning effect, operation, target, scope, active-instance evidence, or digest mismatch fails closed. Work explicitly outside playable-state scope must use an accepted owner-specific idempotency/partition contract; it cannot omit namespace/scope and proceed under this gameplay participant-guard contract. Accepted command-root and generated-child allocation details are defined in [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete.
- **Post-abandon re-drive:** A fresh mutation identity is not an ordinary retry or replay. After conclusive `ABANDONED` evidence and source terminalization, any re-drive follows its source owner's admission and identity contract and remains linked to the prior effect lineage. Ordinary retries and replay preserve the original mutation identity. Command-root re-drive allocation follows accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete.
- **Command/effect boundary:** An `ACCEPTED_VOLATILE` command lost before durable staging may terminalize only at command scope as `executionOutcome = LOST_BEFORE_STAGING` and `gameplayResult = NOT_APPLIED` while its ingress status is `RECEIVED` or `ENQUEUED` and no `tickBatchId` survives, and authoritative evidence proves no committed batch, effect materialization, or application; ingress status or a missing batch ID alone is insufficient. Otherwise the command remains unresolved for evidence-qualified reconciliation. An `ACCEPTED_DURABLE` command follows its feature-specific durable replay/re-drive contract instead. No effect ledger row is invented for either command unless an effect was durably claimed or staged. A durable pre-staging source/effect claim establishes recoverability but does not itself make physical execution at least once; only a staged or otherwise dispatchable effect enters physical execution, after which its immutable identity/digest guard permits at most one logical mutation. Staged effects terminalize as `APPLIED` or `ABANDONED` only when authoritative evidence permits; inconclusive work remains `SCHEDULED`/reconciliation-required, explicitly including timeout, retry exhaustion, or missing coordination. `REPLAY_NOOP` is an `APPLIED` reason, never a third status. Command `SUCCESS`, `PARTIAL`, `FAILED`, `TIMEOUT`, and `NOT_APPLIED` remain derived player-result vocabulary under ADR 0053. See [ADR 0069](./decisions/adr-0069-at-least-once-effect-execution-with-one-logical-terminal-outcome.md).
- **Single propagation contract:** The coordinator sends the mutation's persisted `EffectId`, typed operation, target, immutable request digest, conditional owner-family partition, separately validated active-instance authorization/fence evidence, and required-participant context; generated children also carry their enclosing root/parent lineage binding. Participants validate the complete accepted effect binding and atomically commit their guard with effect-visible rows before acknowledging. They do not generate a fresh identity or bind a guard to mutable payload. Command-root `planOrdinal` propagation is required by accepted ADR 0183 and remains an implementation gap.
- **Current live implementation gap:** The live Game Session proto does not yet carry `commandOrdinal` or the complete applicable Command-Handoff Identity for this handoff. Plan-root manifest/allocation behavior is accepted target state under ADR 0183; implementation and proof remain incomplete. `TickStagingService` derives the live `effectKey` from `commandId`; it retains a deterministic command-text-plus-slot fallback helper for selection metadata, but durable tick batching rejects any queued entry without a `commandId` before staging or effect persistence. That fallback is therefore not a live staging, replay, or recovery identity.
- **Effect-key boundary:** `effectKey` remains a source-specific descriptor, ordering, or correlation field under its owning contract; it is not a substitute for persisted mutation identity. Existing source-specific validation or serialization may remain where already defined. Command-root allocation details, including the command row key and manifest binding, are defined by accepted ADR 0183; implementation and proof remain incomplete.
- Owning services implement durable idempotency guards (unique constraints, monotonic updates, transactional outbox) under the derived participant guard identity. Duplicate matching attempts become prior-result/no-op outcomes; a guard conflict fails closed. Each service persists its guard outcome and any outbox/reconciliation reference, while Game Session aggregates required participant outcomes under the enclosing root `EffectId`.
- **Generated effect chains:** Generated children carry immutable parent/root identity, `depth = parent.depth + 1`, a stable child ordinal allocated and persisted by the owning contract for replay-stable reuse, and deterministic root-chain count/cost/per-target accounting. When generated work is associated with command work, its enclosing-root association follows the owner contract; command-plan association follows accepted ADR 0183; implementation and proof remain incomplete. Otherwise, it retains its owner/source-specific identity. Only a child exceeding a bound is suppressed; committed parents and earlier children remain authoritative. Required/optional authored classification derives truthful `SUCCESS`, `PARTIAL`, or `FAILED` outcomes, and suppression evidence uses bounded metric dimensions with raw identities retained for audit. The owning contract's child-admission transaction must durably map its complete owner scope, enclosing root identity, immutable parent identity, and deterministic child ordinal to exactly one child `EffectId` using CAS, insert-if-absent, or an equivalent atomic boundary. The mapping is persisted before enqueue/apply; exact retries/replays read and reuse the persisted child identity, lineage, and accounting, while any scope, identity, lineage, ordinal, or immutable-request-digest conflict fails closed before enqueue/apply. This source-specific mapping does not replace participant-guard uniqueness (child `EffectId`, typed operation, exact target) or the separate Automation Command-Handoff/global-fanout identity contracts. See [ADR 0075](./decisions/adr-0075-depth-cost-and-count-bounds-for-generated-effect-chains.md). Exact scalar/allocation details are defined in accepted [ADR 0183](./decisions/adr-0183-deterministic-effect-id-allocation-and-replay-binding.md); implementation and proof remain incomplete.
- For gameplay-visible mutations, derived participant-guard rows backed by the mutation's stable persisted root-or-child `EffectId` are the default idempotency boundary. Simpler `last_tick_id` watermark patterns are allowed only for aggregates explicitly documented as receiving at most one logical mutation per tick.
- **Target-state shared idempotency helper contract (not yet fully implemented or proven):** To keep this contract consistent across services, tick-driven handlers use a shared idempotency helper from `common-data-runtime` (for example an `IdempotentEffectExecutor`) instead of ad-hoc “check or insert” patterns. The helper:
  - **Target-state request shape:** Accepts a structured `ParticipantGuardRequest` containing the owner-resolved runtime-family classification and conditional durable partition—S1/S2 uses `(tenantId, playableStateNamespaceId)` plus the owning identity/effect, while only an explicitly owner-classified S3 uses `(tenantId, gameInstanceId)`—and separately carries the active `gameInstanceId` authorization/fence evidence for S1/S2. The request also contains mutation guard `EffectId` (`effectId`), typed operation, target aggregate type, target aggregate ID, applicable `playableStateNamespaceId` evidence, separately persisted server-derived `playableStateScope` evidence, and immutable request digest (`requestDigest`), plus callbacks for “apply-if-first” and “handle-replay”. A generated child request also carries its enclosing `rootEffectId` and parent/child lineage binding; for S1/S2, namespace is the uniqueness partition while scope and active-instance evidence are exact-validated sealed-context fences, and lineage fields do not replace the conditional partition, `effectId`, operation, and exact target in guard uniqueness. Unknown or unclassified families, or a request with no accepted owner-specific partition, are rejected before any participant-guard allocation or admission; they are never inferred to be S3.
  - **Target-state full-field replay validation:** Treats an existing guard as a valid replay only when all of those request fields match the persisted guard identity, conditional allocation partition, namespace evidence, separately persisted scope evidence, separately validated active-instance authorization/fence evidence, and digest. A changed tenant, namespace, owning effect, operation, target aggregate, scope, active-instance evidence, or digest fails closed and must not invoke the replay callback; an S3 family additionally exact-compares its durable `gameInstanceId` partition. A work item explicitly outside playable-state scope must use an accepted owner-specific idempotency/partition contract; it cannot omit namespace/scope and proceed under this gameplay participant-guard contract. No family may omit its declared partition.
  - **Target-state guard behavior:** Encapsulates the canonical guard pattern (insert-if-absent, treat conflicts as replay) and throws well-defined exceptions on guard violations.
  - **Target-state standardized metric:** Emits a simple, standardized counter such as `tick_effect_outcome_total{service, effect_type, outcome}` so operators can distinguish first-apply vs replay behavior across services without per-tenant configuration.
- **Replay verification transaction (target state):** Replay evidence is not an audit-only side effect and is not proved by a root effect or one ledger row in isolation. The verifier reconstructs the complete expected concrete participant-projection set from the sealed required-participant and manifest context. It validates every expected participant guard and corresponding durable domain evidence against the declared S1/S2 or explicit S3 partition, namespace/owning identity, and separately validated active-instance fence, rejects missing, extra, partial, or conflicting projections, and CASes all required rows transactionally within their owning durable boundaries before the fenced Game Session reconciliation transaction records the result. A stale status, fence/context, missing evidence, incomplete set, set mismatch, or concurrent winner fails closed and rolls back/rejects or retries; external logs and audit streams are projections and cannot authorize a replay transition.

> 🔗 The canonical `EffectId` contract and per-side-effect patterns are defined in [Tick Effect Identity and Idempotency Contract](./system-architecture-ticks.md#tick-effect-identity-and-idempotency-contract).

### Spatial Effects: Location vs Containment (World ↔ Entity)

Movement, drops, pickups, and room presence are cross-service by design:

- **World Management Service** is authoritative for character/NPC location and occupancy, scoped to a `RoomInstanceRef` `(tenantId, gameInstanceId, roomInstanceId)`.
- **Entity Management Service** is authoritative for inventories, containment, and ground items, including synthetic room-ground containers keyed by the same `RoomInstanceRef`.

The durable spatial barrier and attested targeting sequence below are target-state contracts; the current DROP/PICKUP request and focused proof do not yet demonstrate the complete path.

To prevent cross-instance collisions and make retries safe, spatial tick effects must follow these invariants:

- Every spatial effect includes the `RoomInstanceRef` it targets (and, where applicable, `fromRoomInstanceRef` and `toRoomInstanceRef`), not a bare `roomId`.
- The same `EffectId` is propagated to both World Management and Entity Management mutations for the effect, and both services implement durable idempotency guards so partial success can be safely retried.
- A participant acknowledgement is emitted only after that service has durably committed the `EffectId` guard and the effect-visible rows required for its side of the contract. Redis-staged or in-memory state alone is never sufficient to acknowledge convergence.
- Game Session persists (or can deterministically reconstruct) the intended pre/post state for the effect so a reconciliation pass can re-drive the missing side if one service commits and another fails.
- Reconciliation behavior is documented per effect type. The default policy is “retry until convergence” using the original `EffectId`, not “best-effort compensate” with a new effect identity.

#### DROP/PICKUP targeting and actor-fence critical section

`DROP` and `PICKUP` keep the holder mutation in Entity Management, but their World fact read and Entity commit form one Game Session-controlled critical section. Game Session acquires an actor lock keyed by the complete gameplay scope, including `regionId`, and `actorEntityId`, captures the lock's opaque Redis token separately from the current `(regionId, regionEpoch, executorFence)` durable-authority tuple, and, before World validation, durably records one in-flight spatial critical-section barrier keyed by the existing scoped root identity `(tenantId, gameInstanceId, EffectId)` and bound to `actorEntityId`, `regionId`, the exact `playableStateNamespaceId`, the separately exact-bound `playableStateScope`, `RoomInstanceRef`, `regionEpoch`, `executorFence`, and the canonical immutable `requestDigest`. The namespace and scope are barrier evidence, not additional uniqueness dimensions; barrier uniqueness remains `(tenantId, gameInstanceId, EffectId)`. The barrier is coordination/evidence state, not a second effect identity. `regionId` comes from Game Session's durable region authority and is propagated unchanged through World validation and any Game Logic re-resolution under the same root `EffectId` and unchanged `requestDigest`. Game Session retains the actor-lock token/lease and durable fence through the Entity-local transaction while asking World to validate the `TargetingFactSnapshot` location/version evidence. World returns an attestation bound to that same root `EffectId`, actor, `regionId`, exact `playableStateNamespaceId`, exact `playableStateScope`, `RoomInstanceRef`, `regionEpoch`, `executorFence`, and exact unchanged `requestDigest`.

Game Session renews the actor-lock lease with that same opaque Redis lock token through Entity's commit acknowledgement and passes the attestation unchanged to Entity; the durable `executorFence` is validated separately at the barrier and Entity commit gates. Entity verifies the attestation's exact binding, including `regionId`, exact `playableStateNamespaceId`, and exact `playableStateScope`, against the request, participant guard, and canonical unchanged `requestDigest` for the same root `EffectId` in its local transaction before changing the holder. A missing, mismatched, or stale attestation (including a changed region, namespace, scope, epoch, or fence) commits no Entity mutation; the Game Session orchestrator invokes Game Logic to re-resolve the targeting facts under that same root `EffectId`, preserving the unchanged `requestDigest`, namespace, scope, and `regionId`. A changed request is rejected under the participant guard rather than reusing the root. Barrier creation, renewal, replay, terminalization, and reconciliation are durable, fence-checked transitions; each preserves and exact-compares the namespace and scope evidence, and Redis lock expiry cannot clear or terminalize the barrier. A lock-renewal failure or fence change fences the old orchestrator and leaves the durable barrier `RECONCILIATION_REQUIRED`. Handoff/recovery must drain or reconcile that barrier from durable guard/holder evidence, including the exact namespace and scope; a new owner may reconcile the exact root `EffectId`, but MOVE admission cannot authorize a conflicting actor move merely because the Redis lock expired, and must wait for terminal barrier evidence. Every `MOVE` for the actor must acquire the same actor lock and pass the barrier gate, so it cannot interleave between World validation and Entity commit. After Entity commits, the acknowledgement is recorded, and the barrier and lock are released, a later valid `MOVE` is permitted. This is serialization, durable barrier evidence, and fencing across local transactions, not a distributed World/Entity transaction.

Any handoff or recovery path that performs maintenance or reset mutation on this barrier must carry the unchanged [ADR 0085](./decisions/adr-0085-evidence-gated-coordination-replay-and-fenced-reset.md) external maintenance handoff: exact `operationId`, external maintenance fence/lock binding, classifier, immutable evidence digest, and complete affected scope. `OwnerRoutineReplayExemption` is available only for explicitly classified, non-conflicting ordinary owner-local routine replay or reconciliation outside maintenance and reset; it cannot authorize these mutations. The actor Redis lock and durable `executorFence` remain separate execution aids and never substitute for the handoff. A missing or mismatched handoff leaves the barrier `RECONCILIATION_REQUIRED` and fails closed. These controls do not alter the accepted `(tenantId, gameInstanceId, EffectId)` identity or its exact request/namespace/scope evidence.

Focused proof must exercise stale location/version evidence, root/actor/room/namespace/scope/epoch/fence or request-digest mismatches, Entity rejection before holder mutation, actor-lock lease expiry while the barrier is in flight, an owner crash after World validation and before Entity acknowledgement, lock-renewal failure, executor-fence change fencing the old orchestrator, handoff/recovery reconciliation of the exact root, an old Entity commit racing a new MOVE, and a valid `MOVE` after terminal barrier evidence. For `PICKUP`, a previously moved item is replay only when the stored participant guard matches the same root `EffectId`, immutable request digest, and exact destination container for that actor; another holder or a different destination is a conflict/stale/reconciliation outcome, never a generic replay. Select validation through the shared [Validation and Runtime Proof](../developer-workflows/validation-and-runtime-proof.md) workflow.

Ambient world mutations (doors, hazards, weather) are treated as spatial effects for replay and idempotency purposes:

- All durable ambient mutations must be issued as effect-shaped commands carrying `EffectId` plus the appropriate instance scope (`RoomInstanceRef` for room-scoped changes).
- World Management is authoritative for ambient state used by gameplay (including hazard activation/inactivation state). Game Logic reads this state through World Management snapshot APIs and must not maintain an independent hazard-authority store.
- Operator tooling and scripts must not bypass this contract by writing instance tables directly; they emit the same effect-shaped commands so retries and crash recovery remain safe.
- Under accepted ADR 0054 semantics, a World ambient mutation, its participant guard, and the World component-version advance commit in one World-local transaction. A matching replay returns the stored guard outcome without applying the mutation again or incrementing the component version again; an operation, target, or request-digest mismatch fails closed. This is a local transaction consequence and does not add a cross-service outcome or alter the DROP/PICKUP ownership boundary.
- The canonical Weather aggregate selector (region-scoped versus room-scoped) remains an explicit unresolved World-owner decision; this transaction contract does not choose it or infer it from current storage. The owner-selected target must still be carried explicitly in the effect-shaped request.

Concrete per-effect required writes and reconciliation rules live in `design/architecture/system-architecture-spatial-and-ambient-effects-catalog.md`. Any new effect must add an entry there before it is used by runtime gameplay.

### Reconciliation Owner of Record (Spatial/Ambient Effects)

Cross-service effect convergence has a single owner of record:

- **Game Session Service** owns reconciliation orchestration and backlog durability for spatial/ambient effects.
- World Management and Entity Management remain owners of their domain writes and idempotency guards, but they do not own cross-service retry scheduling.

**Current implementation status:** this reconciliation backlog, its typed `EffectReconciliationAuthority`, its durable backlog/authority schema, and the list/retry/acknowledgement control-plane interfaces below are target-only and unimplemented. Current Game Session persists `tick_batch` and `tick_effect` rows, but it has no implemented `effect_reconciliation_backlog` schema or API. Existing domain participant guards and remote-follow-up reconciliation do not establish this cross-service backlog surface. This paragraph records current status only; the owner and contract below remain normative target state.

Durable backlog contract:

- Game Session persists one row per logical effect in a durable backlog table (for example `effect_reconciliation_backlog`) keyed by `(tenantId, gameInstanceId, effectId)`.
- Minimum persisted fields:
  - `effectType` (the typed operation/effect identity, not only a display category)
  - `targetAggregateId` (the exact target aggregate identity)
  - `targetScope` (the complete target scope, including the applicable namespace, region/epoch, and other scope-fence evidence; `RoomInstanceRef` or region scope is not sufficient by itself)
  - `requestDigest` (the immutable digest of the normalized request and operation inputs)
  - `sealedManifestRef` and `sealedManifestDigest` for the immutable participant/operation manifest, or an equivalent immutable reference whose read is mandatory before action
  - `ownerFence`, `executorFence`, and applicable pin/version and namespace/scope evidence, when those guards apply to the effect
  - `expectedParticipants` (for example `WORLD`, `ENTITY`)
  - `participantAckState` (per participant applied/pending/final-failure)
  - `firstObservedAt`, `lastAttemptAt`, `attemptCount`, `nextAttemptAt`
  - `backlogRevision` (a monotonic compare-and-set revision for control-plane actions)
  - `status` (`PENDING`, `CONVERGED`, `DEAD_LETTER`)
  - `lastErrorCode` / `lastErrorMessage`
- Every immutable guard field is binding evidence written with the initial backlog row; it is not an additional backlog uniqueness or partition dimension, and retries and acknowledgements must not rewrite it. A compact reference to the sealed effect ledger is acceptable only when every retry and acknowledgement atomically resolves that reference and exact-compares the complete guard before action. A missing, unreadable, stale, or mismatched guard is an identity conflict/reconciliation-required outcome and fails closed; it is never treated as a fresh effect or a permissive wildcard.
- The reconciliation ledger's `status` is a closed enum of `PENDING`, `CONVERGED`, and `DEAD_LETTER`; it remains separate from the player-visible command result and is not expanded with `PARTIAL` or other command-result values.
- Inserts and status transitions must remain idempotent on `(tenantId, gameInstanceId, effectId)` so duplicate scheduling does not create duplicate backlog rows; guard fields such as namespace, scope, operation, target, and fence are exact-compared conflict/reconciliation evidence rather than new uniqueness dimensions. Every control-plane mutation also compares `backlogRevision` and the expected status and advances the revision atomically with its result.
- Backlog rows must be indexed at minimum by `(status, nextAttemptAt)` and `(tenantId, status, firstObservedAt)` for retry scans and operator triage.
- For participant ack semantics, `applied` means the owning service can serve the effect through its documented durable read surface for the corresponding fence token. It does not mean `accepted for later batch flush`.
- `EffectParticipantAcknowledgement/v1` is the typed target acknowledgement exchanged by each mutation owner and Game Session. It carries the participant key and owner, a stable acknowledgement identity, the complete immutable effect guard (or mandatory `sealedManifestRef` plus `sealedManifestDigest`), exact effect request digest, target aggregate, complete target scope, applicable owner/executor/pin/version fence, owner revision, durable `applied` or `no-op` result/read reference, acknowledgement status, and evidence digest. An exact identity/guard retry replays the stored acknowledgement; changed identity, guard, target, scope, digest, fence, or owner revision fails closed. Only exact durable `applied`/`no-op` acknowledgements for every member of the sealed participant manifest may advance the backlog to `CONVERGED`; pending, final-failure, stale, missing, or ambiguous evidence cannot do so. World and Entity expose this participant contract from their owner boundaries; Game Session remains the cross-service backlog authority.

Retry and dead-letter policy:

- Default retry strategy is bounded exponential backoff with jitter and no mutation of `EffectId`.
- A backlog row remains `PENDING` until either all required participants acknowledge applied/no-op for the same `EffectId`, allowing reconciliation to transition it to `CONVERGED`, or retry exhaustion or explicit audited operator action transitions the backlog row to `DEAD_LETTER` without terminalizing the underlying effect.
- `DEAD_LETTER` is a backlog retry-control status, not an effect-ledger outcome; no destructive compensation is issued from this path. The underlying effect ledger remains governed by the `APPLIED`/evidence-qualified `ABANDONED` contract and remains nonterminal when execution is inconclusive.
- Dead-letter backlog rows remain replayable via explicit operator/API actions; an authorized replay transitions the backlog row back to `PENDING` under the existing audit/recovery contract and preserves the original `EffectId`. Acknowledgement is separate attention/audit evidence: it leaves retry-control status `DEAD_LETTER`, never terminalizes or compensates the underlying effect, and records immutable acknowledgement time, actor, reason, action identity, and result. A later authorized retry CASes `DEAD_LETTER` to `PENDING` while preserving that acknowledgement history.

Retention and lifecycle policy:

- The owning Game Session family must declare its ADR 0163 retention class, terminal/reference/blocker predicate, minimum configured horizon, safe watermark, hold behavior, and bounded GC cadence/batch. Cleanup is eligible only after that predicate and watermark prove that no producer retry, replay, restore, or downstream compatibility path can reference or resurrect the logical effect; nonterminal, inconclusive, and held rows remain blockers.
- Exact retention values are configuration-backed operational policy owned by the [Scaling Runbook](./system-architecture-scaling-runbook.md#data-retention-and-high-churn-tables), not universal durations in this transaction contract. GC remains owner-local, idempotent, and rate-limited per tenant to avoid write spikes.

Required control-plane interfaces:

- `ListEffectReconciliationBacklog(tenantId, status, olderThan, page)` for diagnostics.
- `RetryEffectReconciliation(tenantId, gameInstanceId, effectId, actionRequestId, actionDigest, expectedBacklogRevision, expectedStatus, authority: EffectReconciliationAuthority)` for explicit replay from `DEAD_LETTER` or stuck `PENDING`.
- `AcknowledgeEffectDeadLetter(tenantId, gameInstanceId, effectId, reason, actionRequestId, actionDigest, expectedBacklogRevision, expectedStatus, authority: EffectReconciliationAuthority)` for audited operator decisions. It records the immutable acknowledgement evidence while leaving the row in `DEAD_LETTER` and the underlying effect outcome unchanged.
- Logging & Admin dashboards should consume these APIs; operators should not mutate backlog tables directly.
- `actionRequestId` is stable for one requested control-plane action. The unique, digest-bound action-intent row is keyed by the exact stable action-family request identity `(tenantId, gameInstanceId, effectId, actionRequestId)`; `actionType` is an immutable tuple member, not a deduplication partition, and the existing identity must be loaded and compared before selecting the retry or acknowledgement branch. For an owner-local backlog mutation, the intent row, backlog status/revision CAS, and final action result/outcome commit atomically in one owner-local transaction. For an external/authority or cross-service consequence, the owner must durably persist the intent with status `IN_PROGRESS` before the call. No action may execute without its intent. Reuse of the same request identity with a different action type or any other complete-tuple/digest difference fails closed as an identity conflict; it must not create a second intent row. `actionDigest` remains the API field name where useful and is the `mutationDigest/v1` value for the `effect-reconciliation-action/v1` action-family schema pair; it is not a competing `actionDigest/v1` digest owner. This family uses ADR 0047's exact seven top-level fields only: `scope` is the exact affected tenant/game/runtime scope; `target` is the effect identity plus exact target aggregate; `expectedVersion` is the expected backlog status and revision; `mutation` is the closed retry-or-ack action and its typed action inputs; and `auditReason` is the typed reason with explicit presence/value. `actionRequestId`, the opaque Account authorization reference, `EffectReconciliationAuthority` branch/reference/evidence, handoff/member evidence, actor/workload evidence, and reservation/fence fields remain excluded from the digest exactly as ADR 0047 requires and are separately exact-compared in the complete post-authorization/execution tuple. Absent and explicit `null` are distinct canonical values. The action-family mapping requires shared cross-language golden vectors, including absent/null cases, and explicit schema-version migration rules before any version change.
- Every `IN_PROGRESS` intent also records the current recovery owner/claim identity, a monotonic attempt fence, lease/deadline evidence, and the durable action identity used downstream. A successor may take over only through an owner-local CAS after lease expiry; stale owners and stale attempt fences are rejected before any backlog mutation or external call. The downstream owner or external operation must receive the stable action identity plus the current attempt fence, or an equivalent durable idempotency binding. Each intent has at most one terminal action result; a response is only a readback of that durable result. For an external/authority or cross-service consequence, the durable action remains `IN_PROGRESS` until readback reconciliation against the exact effect guard, handoff and sealed member-manifest evidence, current backlog status/revision, and current attempt fence determines whether the consequence is applied, already applied, or still inconclusive. An ambiguous action must not be blindly reissued or assigned a new identity; the same `actionRequestId`/digest resumes reconciliation, while a changed digest fails closed as an identity conflict. Concurrent retry and acknowledgement actions serialize through the backlog CAS, rather than last-writer-wins behavior.
- The durable action ledger/result stores the digest, actor/time, expected state, CAS result, recovery claim/attempt fence, and returned outcome. Owner-local proof covers crash before the intent or before the atomic transaction commits, plus response loss after the committed result (which replays that result). Separately, external or cross-service proof covers a successful downstream CAS/consequence before local result persistence or a lost external response; recovery must reconcile the still-`IN_PROGRESS` intent from exact evidence. Lease expiry, takeover, stale-owner rejection, and all ambiguous cases must preserve the same action identity and either replay the committed result, reconcile the consequence, or remain safely inconclusive without a second action identity.

`EffectReconciliationAuthority` is a typed union/reference carried by both mutating requests:

- `ExternalMaintenanceHandoff` is the unchanged ADR-0085 handoff: exact `operationId`, external maintenance fence/lock binding, classifier, immutable evidence digest, and complete affected scope. The handoff also contains either a sealed exact-effect manifest or an immutable selection predicate plus a frozen owner-resolved member manifest and digest. For each action, the owner atomically resolves the handoff and compares its operation/fence/classifier/evidence digest/affected scope and member membership with the selected effect's immutable guard and current backlog revision/status. A handoff authorizes only its bounded sealed member set; it is not globally single-use, and each member action is independently idempotent through `actionRequestId`/`actionDigest`. Scope widening, stale revision or fence, absent membership, or any mismatch fails closed. The handoff evidence digest does not replace the effect's request digest.
- `OwnerRoutineReplayExemption` is an owner-issued, durably recorded non-conflicting exemption. It carries the stable owner-recorded `exemptionId` (and the existing owner authorization/audit record link where applicable), the exact effect identity, exact target, complete affected scope, classification, and immutable evidence digest. The owner persists this record before the request and atomically reads it back and exact-compares those fields with `(tenantId, gameInstanceId, effectId)`, the target, and the requested scope before allowing replay or reconciliation. A caller cannot self-label a request as routine or supply an unverified exemption.

For spatial or ambient maintenance or reset mutations invoked through either API, the unchanged ADR 0085 `ExternalMaintenanceHandoff` is always required and must resolve and match before mutation, including in recovery paths that perform maintenance or reset mutations; `OwnerRoutineReplayExemption` cannot authorize maintenance or reset. The handoff must also pass the common atomic effect-guard and backlog revision/status comparison; an authority valid for another effect, target, scope, or revision cannot authorize this action. Ordinary owner-local routine replay or reconciliation outside maintenance and reset may preserve the original `EffectId` only when the owner has explicitly classified it as non-conflicting and the recorded exemption matches. Missing, ambiguous, or contradictory handoff or exemption evidence fails closed. Existing operator authorization issuance and redemption policy remains owned by its canonical Account/Logging & Admin contract; this carrier links to that owner evidence rather than redefining it here.

Operational SLOs and alerts:

- Alert when `PENDING` age exceeds 60 seconds for player-visible effect types (`MOVE`, `DROP`, `PICKUP`, `AMBIENT_PATCH`).
- Alert when backlog depth per tenant exceeds configured threshold (for example 1,000 pending rows) or dead-letter count is non-zero.
- Expose metrics at minimum:
  - `effect_reconciliation_pending_total{effect_type}`
  - `effect_reconciliation_age_seconds{effect_type}`
  - `effect_reconciliation_retries_total{effect_type}`
  - `effect_reconciliation_dead_letter_total{effect_type}`

### Tick-Adjacent Workflows (Outbox Boundary)

Some player actions conceptually trigger both in-world effects and “business” side effects such as billing, email, or external webhooks. These **tick-adjacent workflows** must still respect the tick replay model:

- Tick handlers are allowed to:
  - Apply deterministic, idempotent domain mutations guarded by `EffectId` (for example HP changes, inventory moves).
  - Enqueue durable outbox records keyed by `EffectId` into the owning service’s database.
- Tick handlers must not:
  - Call external systems with irreversible side effects (payment processors, email providers, third-party APIs) directly from tick-driven endpoints.
  - Depend on external acknowledgements to decide whether a tick effect was “applied”.

Instead, the recommended pattern is:

- **Inside the tick** – Game Session invokes a domain handler that:
  - Uses the standard idempotency guards (`last_tick_id` or `tick_effect_guard`) for in-world state.
  - Writes a single outbox/event row keyed by `EffectId` when an external workflow should be started.
- **Outside the tick** – A background worker or saga step consumes the outbox row and:
  - Performs the external call(s), with its own idempotency and retry strategy.
  - Updates saga and/or outbox state independently of tick replay.

This keeps tick execution fast, bounded, and safely replayable. A simple owner-local asynchronous continuation uses the owning service's outbox worker; a bounded caller- or worker-owned multi-service continuation may use `common-saga`; restart-independent continuation, durable waits/timers/signals, or operator-managed in-flight state uses Temporal. New designs that mix tick-driven state changes with external side effects must explicitly document this boundary and reference both this section and the tick idempotency rules in `system-architecture-tick-failures-and-operations.md`.

---

## When Short Synchronous Sagas *Are* Used

Short synchronous sagas are used for **non-tick, multi-service workflows** involving persistent state changes that cannot be coordinated via Redis when the orchestration does not need durable workflow execution. These include:

| Use Case | Description |
| --- | --- |
| **Realm entry and actor provisioning** | After explicit realm entry, bind one immutable discovered-entry object and digest to the exact catalog revision, admission pointer, namespace/scope, descriptor or template identity/version, and policy outcome before selecting the Entity-owned policy branch. Retries reuse that unchanged bound resolution and never re-resolve the latest policy; descriptor/template consumption and actor allocation/persistence are technically owned by the [Entity API Contracts](./microservices/entity-management-service/api-contracts.md) and [Entity Runtime and Data](./microservices/entity-management-service/runtime-and-data.md#persisted-actor-and-realm-entry-identity), while Game Session owns realm resolution, selection, and orchestration. [ADR 0140](./decisions/adr-0140-realm-authored-controllable-actor-entry.md) remains the decision rationale. |
| **Short admin remediation** | Limited control-plane actions that touch more than one service but still complete in a single caller-driven request/worker pass |
| **Tick-adjacent outbox follow-through** | Background orchestration around an outbox event when the work is still synchronous and restart-safe continuation is not required |

These workflows:

- Happen **outside the tick loop**
- Modify **persistent storage (PostgreSQL)** across multiple services
- Require compensation and persisted step status, but not durable workflow execution

For `explicitRealmEntry`, the accepted policy outcomes are exactly `PLAYER_CREATED`, `AUTO_PROVISIONED`, and `PRESEEDED_ONLY`; the immutable discovered-entry request may carry an optional `selectedCharacterId`, and its digest covers that selection without duplicating policy semantics. For any branch that reads a roster, the durable saga step binds the selected policy branch, Entity-returned roster snapshot identity/digest, and resolved selected character when one exists; retries reuse those applicable values rather than silently following a changed roster. The saga branches on that unchanged bound outcome: `PLAYER_CREATED` first uses its later-owned policy-aware Entity roster contract against the unchanged bound target, then evaluates any supplied creation input against that roster. An exactly-one roster auto-selects its actor; if the request supplies `selectedCharacterId`, it must equal that one actor. A multiple-actor roster requires an explicit `selectedCharacterId` that belongs to the unchanged roster/snapshot; missing or invalid selection fails before binding. Any supplied creation input is valid only for a zero-roster `PLAYER_CREATED` branch; after the roster lookup, a nonempty `PLAYER_CREATED` roster rejects its presence before selection, binding, or mutation, while `AUTO_PROVISIONED` and `PRESEEDED_ONLY` reject it before their branch-specific lookup or mutation. A zero roster with no creation input offers/requires creation without mutation, and zero-roster creation never accepts a caller-selected character ID. A submitted creation input with absent required fields, malformed data, or failure to validate against the exact realm-published descriptor and version bound in the discovered-entry object fails closed; and only valid submitted input calls `CreateCharacter` with the unchanged discovered-entry object/digest plus that input. The preliminary roster read is discovery and selection evidence, not concurrency authority; the Entity-owned `CreateCharacter` contract serializes and rereads the zero-roster boundary before allocation. If a durable saga step has already entered `CreateCharacter`, a retry calls Entity with the stored request identity, digest, and canonical input before any fresh roster rejection so a committed operation with a lost response replays its original result. Each mutating branch carries a caller-stable operation request identity derived from its durable forward saga-step identity (`createCharacterRequestId` for `PLAYER_CREATED`, `autoProvisionRequestId` for `AUTO_PROVISIONED`) and a `mutationDigest` over the trusted target, exact descriptor or template identity/version, and canonical `creationInput`; the auto-provision branch uses the explicit absent-input marker defined by [ADR 0140](./decisions/adr-0140-realm-authored-controllable-actor-entry.md). Entity recomputes and binds the digest and operation identity, while `discoveredEntryDigest` remains admission/discovery evidence rather than actor-write identity. A retry reuses the same operation identity, digest, and canonical input and replays the original result; changed target, descriptor/template/version, or input fails closed as an idempotency conflict. The separate `CanonicalGameplayRosterService.ListPreseededRoster` wire specifies only the pre-admission `PRESEEDED_ONLY` lookup; `PLAYER_CREATED` remains a later-owned target branch, and neither it nor `AUTO_PROVISIONED` may fall back to the legacy numeric `ListCharactersByAccount` RPC for canonical gameplay.

`AUTO_PROVISIONED` requires `selectedCharacterId` to be absent; any supplied selection fails closed before the provisioning call. It calls `AutoProvisionCharacter` with the same immutable discovered-entry inputs plus its stable `autoProvisionRequestId`, `mutationDigest`, and canonical absent-input marker after explicit entry, allowing its owner-defined idempotent existing-actor result. `PRESEEDED_ONLY` calls `CanonicalGameplayRosterService.ListPreseededRoster` as a lookup: zero actors returns the pre-seeded-only denial, while a nonzero roster applies the same exact-one-versus-many selection rule without actor mutation. Its durable selection step binds the returned roster snapshot identity/digest and selected character; `ReadSelectedPreseededAssignment` requires that exact snapshot and selection and fails closed if the roster changed rather than silently selecting another actor. The response echoes request/account/selected-character/target/snapshot bindings and returns Entity's original assignment operation UUID and immutable intent digest from the unique matching committed receipt. The saga binds and retries with that unchanged reference so the later placement owner can revalidate the original assignment; the reference is neither minted by this read nor evidence of admission or current Account eligibility. The separate wire accepts only `PRESEEDED_ONLY`; other policy values fail with `FAILED_PRECONDITION`. `PLAYER_CREATED` remains a later-owned policy-aware roster branch, and `AUTO_PROVISIONED` remains its owner-defined idempotent existing-actor operation; neither branch may use the legacy numeric `ListCharactersByAccount` RPC as canonical gameplay authority. No branch re-resolves policy or substitutes a different descriptor/template, namespace, scope, roster, or digest. Catalog and admission-pointer identity/semantics remain in [Multi-Tenancy](./system-architecture-multi-tenancy.md), while Game Session owns realm/pointer resolution, selection, and serving orchestration and Entity Management owns descriptor/template consumption and actor allocation/persistence. [ADR 0140](./decisions/adr-0140-realm-authored-controllable-actor-entry.md) remains decision rationale for this boundary; its canonical presence encoding is retained by the auto-provision request above. The Entity API contract names these target surfaces, but the current proto, implementation, and focused proof do not establish this saga.

If a workflow needs restart-safe continuation, durable waits/timers, or operator-visible in-flight state that survives one service lifetime, it should use the shared Temporal substrate described in [Temporal Control-Plane Workflows](./system-architecture-temporal-workflows.md) instead of extending `SagaRunner` toward durable workflow behavior.

### Mandatory Workflow Adopter Classification

Before implementation, every new workflow or tick-adjacent continuation must record its classification and owner in the adopting service's canonical architecture document or an accepted ADR. That owner record must state the selected substrate, the local idempotency/reconciliation boundary, the negative cases that keep the work out of the other substrates, and focused proof obligations for the relevant failure and retry behavior; implementation trackers may record status and proof only:

| Work shape | Canonical placement | Minimum adopter proof |
| --- | --- | --- |
| Gameplay ticks and tick-owned effects | Deterministic effect identity, idempotency guards, and reconciliation | Replay/duplicate, lease or restart, and reconciliation evidence for the owner boundary |
| Simple owner-local asynchronous work | Owning-service transactional outbox and background worker | Atomic enqueue, duplicate delivery, worker restart, and terminal/retry evidence |
| Bounded short caller/worker-owned orchestration | `common-saga` | Compensation or convergence, retry identity, and failure-path evidence within one caller/worker-owned execution path |
| Restart-independent continuation, durable waits/timers/signals, or operator-managed in-flight lifecycle | `common-temporal` / Temporal | Workflow identity, restart, wait/signal or timer, duplicate activity, and operator-read evidence |

This classification reinforces the existing boundary; it does not create a new workflow family or require an ADR. Gameplay execution remains outside both workflow substrates, and a service must not use a saga or outbox worker as a substitute for the durable Temporal guarantees listed in the final row.

### Rollback Boundaries by Operation Class

Cross-service workflows must explicitly choose one of the following rollback classes before implementation:

- **Class A (Pre-Activation Compensating Workflow):**
  - Scope: publish-time and pre-runtime workflows where outputs are not yet active for gameplay (for example `PublishVersion` before a version is activated, or world-creation before admission opens).
  - Contract: compensating actions are allowed; workflow failure may roll back durable writes or mark the target version/workflow as `FAILED` with deterministic retry/repair. The implementation may use short synchronous Saga orchestration or an owning Temporal workflow according to the durable-wait and recovery requirements above.
- **Class B (Post-Activation Runtime Convergence):**
  - Scope: tick-driven gameplay and any mutation visible to live players (movement, containment, ambient mutations, live script-trigger side effects).
  - Contract: no destructive cross-service rollback. Effects are retried with the same `EffectId` until convergence; partial success is resolved by reconciliation, not compensation deletes.

Designs that cross this boundary (for example, activation and live mutations in one flow) must split into two phases with an explicit hand-off point from Class A to Class B.

For world creation and similar activation flows, this hand-off point must be a persisted, monotonic status transition (for example `world_instance_status: PREPARING -> ACTIVE`, with `FAILED_PRE_ACTIVATION` as the non-admitted failure terminal state). Compensation is valid only before the transition commits.

### State Ownership and Mutation Boundaries

To keep responsibilities clear across design-time, domain, and runtime services:

- Game Design Service owns version metadata, branches, commits, and revision history but does not own canonical schemas or template rows for worlds, entities, or assets.
- Domain services such as World Management, Entity Management, and Game Design’s asset storage tables own their respective schemas and all versioned/template rows keyed by `(tenantId, versionId)`. They must be able to load every non-Retired version they own even if Game Design Service is unavailable.
- Runtime services such as Game Session and Automation & Scripting own transient tick state (primarily in Redis) and any persistent instance data they create via domain-service APIs (for example world instance rows keyed by `(tenantId, gameInstanceId)`), but they must never write template rows directly.
- All cross-service workflows that change persistent state across more than one service database must either:
  - execute inside a short synchronous `common-saga` flow when caller-owned retry/compensation is sufficient,
  - execute as a durable Temporal workflow when restart-safe continuation, durable waits, or operator-visible in-flight state matter, or
  - be modeled as tick-adjacent outbox-driven flows when initiated from gameplay commands.

In particular:

- Design-time writes to template tables are only allowed via domain services’ Draft APIs invoked from Game Design Service workflows.
- Published templates for a given `(tenantId, versionId)` are immutable; changing behavior for a live game means creating a new version and new game instances (or, for script-only fixes, changing the **script patch selection** according to the hot-reload and pinning rules described below rather than editing templates in place).

### Live Script Patch Boundary

The target deterministic replay contract governs the `(versionId, scriptPatchVersion, scriptPinEpoch)` tuple that was in effect when a given effect was applied; current implementation and proof boundaries are recorded in [Implementation Status](#implementation-status). The rules below define the target durable tuple, replay, and fence behavior.

- The canonical Game Session replay binding is scoped by `(tenantId, gameInstanceId, EffectId)`. Game Session records the `versionId`, exact `scriptPatchVersion`, and `scriptPinEpoch` and seals that execution tuple with the typed operation, exact target aggregate, immutable request digest, complete expected participant set and context, and sealed manifest into durable tick-batch/effect-manifest state alongside `EffectId`, before participant verification. The Game Session-owned effect ledger is terminal/reconciliation state under that binding, not a standalone identity or replay proof: durable replay still uses the sealed context, complete expected participant projections, and owner guards. Logs and optional audit records may project that context but are not its replay authority.
- Tick handlers and script runners must treat the sealed `(versionId, scriptPatchVersion, scriptPinEpoch)` tuple, target aggregate, and complete expected participant set as immutable effect execution context: retries and replays may load the same durable binding for idempotent reconciliation of the same logical effect, even if the instance later moves to a different patch or advances the epoch. Replay verification must match the target aggregate and full expected participant set exactly, rejecting a different target or missing, extra, partial, or conflicting projection; see the [tick coordination exposure contract](./system-architecture-tick-concepts-and-invariants.md#tick-coordination-exposure-contract). A new apply attempt must pass the current authoritative `scriptPinEpoch` fence; if it was admitted under an older epoch, it must be rejected, canceled, or reconciled without applying a stale effect. Missing or mismatched durable execution context fails closed rather than falling back to the instance's current tuple.
- Operational tooling is allowed to change the pinned exact `(scriptPatchVersion, scriptPinEpoch)` tuple for a running instance at well-defined boundaries (for example between ticks or during maintenance), but every committed script pin mutation atomically advances `scriptPinEpoch` before new script admissions proceed, including patch changes, rollback, and same-version epoch-only repin. That change only affects **future** effects. Previously applied effects remain tied to the sealed `(versionId, scriptPatchVersion, scriptPinEpoch)` tuple in durable tick-batch/effect-ledger state alongside their `EffectId`; logs and audit tables may mirror that tuple but never determine replay execution context.
- For plugin-only rollback or update, durable effect staging and replay must also preserve the exact `(pluginId, pluginVersionId, bindingId)` and captured Automation-owned `(pluginActivationEpoch, lifecycleRevision)` runtime-state fence pair through final effect/replay, rejecting displaced work. The activation epoch is monotonic: each committed invalidating plugin transition advances it exactly once, while `DRAINING` does not; the captured pair is revalidated at evaluation, persistence, handoff, staged/final effect, retry, replay, and recovery boundaries under the [plugin version-fencing contract](./system-architecture-scripting-contracts.md#8-plugin-version-fencing-and-control-plane-scope). Neither lifecycle field is part of durable effect or command identity. For plugin-owned timer candidates and firings, however, the captured `pluginActivationEpoch` remains a tagged input to the schedule-candidate/firing-claim identity and therefore to `scheduleCandidateId` and its derived `scriptEventId`; `lifecycleRevision` remains non-identity fence evidence. A plugin-only change does not advance `scriptPinEpoch` unless the script pin changes in the same operation.

---

## FireMUD Short Synchronous Saga Architecture

FireMUD uses a **shared short synchronous saga orchestration library**, not a separate microservice.

### Characteristics

- **Orchestration**:
  - Centralized in the **common-saga** library located under
    `services/common-saga`
  - The engine and its shared Flyway migrations live in `services/common-saga/src/main/resources/db/migration/saga`
  - A service may expose the shared migration location only after the canonical adopter record required by [Mandatory Workflow Adopter Classification](#mandatory-workflow-adopter-classification) identifies a concrete workflow as a short-Saga adopter. Select and report that proof through the shared [Validation and Runtime Proof workflow](../developer-workflows/validation-and-runtime-proof.md); execution results belong in PR/CI evidence or the owning implementation tracker, not this normative contract. No finite repository-wide adopter registry is currently established from accepted workflow ownership and canonical service documents; broad current service-convention wiring is implementation drift, not an adopter allowlist. Service-local ownership remains governed by [ADR 0080](./decisions/adr-0080-service-owned-schemas-with-adopter-local-shared-migrations.md).
  - Hosts define short, synchronous compensation-aware flows declaratively using the fluent API
  - Saga execution is initiated by services that can own synchronous retry/failure handling, but **coordination logic lives in the library**
  
- **State Management**:
  - All saga state is persisted in the `saga_instance` and `saga_step` tables provided by the common library.
  - These tables reside inside the owning service schema (for example `${serviceSchema}.saga_instance` and `${serviceSchema}.saga_step`) inside **each adopting service’s own database**. Flyway migrations from `common-saga` are applied per adopting service database so saga state stays local to the service that owns the workflow.
  - Tracks in-progress, completed, and failed synchronous orchestration attempts.
  - Supports compensation.
  - Explicitly classified adopters apply the bundled migrations as part of their own startup; non-adopter startup must not create Saga tables.
  - `SagaRunner` emits a `sagas.active` metric and attaches a `correlationId` to logs for each orchestration using MDC.
  - The current Saga Dashboard (`/sagas` and `/sagas/{id}/steps`) provided by the [Logging & Admin Service](./microservices/logging-admin-service/README.md) reads only Logging & Admin's own local Saga rows. It does not aggregate adopter-local Saga state; target cross-owner visibility requires read-only owner status APIs plus a bounded aggregation/read model or fan-out, must distinguish an unknown/unavailable adopter from an empty result, and must not read foreign databases or acquire execution authority.

This library is intentionally not FireMUD's durable workflow engine. World lifecycle, publish, and script-patch readiness now use Temporal because they need restart-safe continuation, stable workflow identity, and operator-visible runtime state independent of one service process.
  
- **Execution Model**:
  - Steps are gRPC calls to owning services
  - Helper `GrpcSagaSteps.callWithRetry` wraps gRPC calls with basic retry logic
  - The retry helper does not make every step **idempotent**; idempotency remains an owner-local implementation and proof obligation.
  - **Target-state workflow and step guards:** Every retryable workflow has one durable workflow/request identity derived from stable business identity and workflow scope. Every logical step has a durable guard identity `(workflow/request identity, stable step name, deterministic occurrence key, execution role)` bound to an immutable request digest. Same identity plus same digest deduplicates/replays its recorded outcome; same identity plus a different digest fails closed. Run, process, retry-attempt, and message/delivery IDs are trace metadata only, never authoritative deduplication keys. See [ADR 0078](./decisions/adr-0078-digest-bound-workflow-and-step-retry-identities.md) and its [current Automation adopter mapping](./decisions/adr-0078-digest-bound-workflow-and-step-retry-identities.md#current-automation-adopter-mapping).
  - **Current implementation status:** Durable guard storage, conflict enforcement, adopter migration, and focused retry/replay proof remain incomplete; the current `common-saga` persistence and Temporal helper do not establish this target contract universally. See [ADR 0078 implementation status](./decisions/adr-0078-digest-bound-workflow-and-step-retry-identities.md#implementation-status).
  - Each step runs inside a local `@Transactional` method for atomicity
  - Compensation logic is registered via hooks
  - Retried automatically or flagged for manual review

### Fluent API Example

```text
explicitRealmEntry(discoveredEntry, discoveredEntryDigest):
  authorizeRealmEntry(discoveredEntry, discoveredEntryDigest)
  switch discoveredEntry.policyOutcome:
    PLAYER_CREATED:
      if create-character step is already entered:
        Entity.CreateCharacter(boundDiscoveredEntry, boundDiscoveredEntryDigest,
          boundCreateCharacterRequestId, boundMutationDigest,
          boundCanonicalCreationInput)  # replay before fresh-roster rejection
        return stored-or-replayed result
      rosterSnapshot = Entity.ListCharactersByAccount(discoveredEntry, discoveredEntryDigest)  # later-owned target contract; legacy numeric RPC is not canonical authority
      if retrying roster-selection step:
        require rosterSnapshot.identity == boundRosterSnapshot.identity
        require rosterSnapshot.digest == boundRosterSnapshot.digest
      else:
        bind rosterSnapshot.identity, rosterSnapshot.digest, and branch to sagaStep
      roster = rosterSnapshot.roster
      if roster is nonempty and creation input is present:
        fail closed  # only zero-roster PLAYER_CREATED may accept creation input
      else if roster has exactly one actor:
        require no selectedCharacterId or selectedCharacterId == roster[0].characterId
        bind roster[0].characterId as selectedCharacterId to sagaStep
        select roster[0]  # lookup/selection only; no actor mutation
      else if roster has multiple actors:
        resolvedSelectedCharacter = require actor matching selectedCharacterId in unchanged roster/snapshot
        bind resolvedSelectedCharacter.characterId to sagaStep
        select resolvedSelectedCharacter  # lookup/selection only; no actor mutation
      else if selectedCharacterId is present:
        fail closed  # an empty roster cannot validate a caller-selected actor
      else if creation input is absent:
        offer/require creation  # no actor mutation
      else if creation input is malformed or fails exact bound descriptor/version validation:
        fail closed
      else:
        createCharacterRequestId = stableRequestId(sagaStepIdentity, "create-character")
        canonicalCreationInput = canonicalize(creationInput)
        mutationDigest = digest(trustedTarget, descriptorIdentityVersion, canonicalCreationInput)
        Entity.CreateCharacter(discoveredEntry, discoveredEntryDigest, createCharacterRequestId, mutationDigest, canonicalCreationInput)
    AUTO_PROVISIONED:
      require selectedCharacterId is absent
      require creation input is absent
      autoProvisionRequestId = stableRequestId(sagaStepIdentity, "auto-provision-character")
      canonicalCreationInput = ABSENT
      mutationDigest = digest(trustedTarget, templateIdentityVersion, canonicalCreationInput)
      Entity.AutoProvisionCharacter(discoveredEntry, discoveredEntryDigest, autoProvisionRequestId, mutationDigest, canonicalCreationInput)
    PRESEEDED_ONLY:
      require creation input is absent
      if retrying after assignment reference was bound:
        selectionReadback = Entity.CanonicalGameplayRosterService.ReadSelectedPreseededAssignment(discoveredEntry, boundRosterSnapshot.reference, selectedCharacterId)
        require selectionReadback.request_uuid == boundRequest.request_uuid
        require selectionReadback.canonical_account_uuid == boundRequest.canonical_account_uuid
        require selectionReadback.selected_character_uuid == selectedCharacterId
        require selectionReadback.target == boundRequest.expected_target
        require selectionReadback.snapshot == boundRosterSnapshot.reference
        require selectionReadback.assignment_uuid == boundAssignmentUuid
        require selectionReadback.intent_digest == boundIntentDigest
        # original persisted reference only; placement owner must revalidate it
        rosterSnapshot = boundRosterSnapshot
      else:
        rosterSnapshot = Entity.CanonicalGameplayRosterService.ListPreseededRoster(discoveredEntry, discoveredEntryDigest)
        if retrying selection step:
          require rosterSnapshot.identity == boundRosterSnapshot.identity
          require rosterSnapshot.digest == boundRosterSnapshot.digest
          rosterSnapshot = boundRosterSnapshot  # preserve the original selection evidence
        else:
          bind rosterSnapshot.identity and rosterSnapshot.digest to sagaStep
      roster = rosterSnapshot.roster
      if roster is zero:
        return pre-seeded-only denial
      else if roster has exactly one actor:
        require no selectedCharacterId or selectedCharacterId == roster[0].characterId
        bind roster[0].characterId as selectedCharacterId to sagaStep
        select roster[0]  # lookup/selection only; no actor mutation
      else:
        resolvedSelectedCharacter = require actor matching selectedCharacterId in unchanged roster/snapshot
        bind resolvedSelectedCharacter.characterId to sagaStep
        select resolvedSelectedCharacter  # lookup/selection only; no actor mutation
      if assignment reference is not yet bound:
        selectionReadback = Entity.CanonicalGameplayRosterService.ReadSelectedPreseededAssignment(discoveredEntry, rosterSnapshot.reference, selectedCharacterId)
        require selectionReadback.request_uuid == boundRequest.request_uuid
        require selectionReadback.canonical_account_uuid == boundRequest.canonical_account_uuid
        require selectionReadback.selected_character_uuid == selectedCharacterId
        require selectionReadback.target == boundRequest.expected_target
        require selectionReadback.snapshot == rosterSnapshot.reference
        bind selectionReadback.assignment_uuid and selectionReadback.intent_digest to sagaStep
  retries reuse the same discoveredEntry, discoveredEntryDigest, branch, applicable roster snapshot identity/digest, and resolved selectedCharacterId; a PRESEEDED_ONLY retry before assignment-reference binding rereads and validates the original roster snapshot, then resumes the original selected-assignment read without requiring an absent assignment UUID or intent digest, while an assignment-bound retry retains the exact original tuple assertions. An entered PLAYER_CREATED create step replays Entity before any fresh roster rejection, and each actor mutation reuses its operation request identity, mutationDigest, and canonicalCreationInput, while a changed input or roster snapshot fails closed
```

This is a target-state branch illustration, not current implementation or proof. Compensation applies only to the selected mutating branch; the `PRESEEDED_ONLY` lookup has no actor mutation to compensate.

This design centralizes logic, improves visibility, and avoids coupling orchestration directly into gameplay services.
The `common-saga` module provides a `SagaBuilder` class implementing this pattern. See [Shared Libraries Overview](./system-architecture-shared-libraries.md) for additional details.
A concrete adopter must satisfy [Mandatory Workflow Adopter Classification](#mandatory-workflow-adopter-classification) in its canonical owning-service architecture document or an accepted ADR before it exposes the library's accompanying Flyway migrations at `classpath:db/migration/saga`; module or convention inclusion alone does not establish Saga adoption. See [ADR 0080](./decisions/adr-0080-service-owned-schemas-with-adopter-local-shared-migrations.md). The migrations persist `saga_instance` and `saga_step` in each adopter's own schema. Short-saga examples and consequences are documented in the [Game Session Service runtime and data](./microservices/game-session-service/runtime-and-data.md) and the Logging & Admin Service README; the [World Creation Workflow](./microservices/world-management-service/world-creation-workflow.md) is the Temporal `world-lifecycle` adopter, not a Saga.

### Saga vs Temporal Boundary

FireMUD now has an explicit shared boundary:

- `common-saga` is for short synchronous orchestration that can run inline and does not require durable waiting or restart-safe continuation.
- `common-temporal` is for long-running durable control-plane workflows that must survive process restarts, support durable timers/signals/queries/updates, and expose operator-visible workflow lifecycle.
- Gameplay ticks and Redis-backed runtime coordination remain outside both of these workflow substrates and continue to use the tick/idempotency/reconciliation model.

---

## When Not to Use Sagas

Do **not** use sagas for:

- Gameplay commands (combat, move, cast spell, AI)
- Anything inside a tick
- Transient state managed via Redis
- Tasks that are already retryable via tick rescheduling

Use Redis staging/cleanup + tick retries for fast, fair, and consistent gameplay handling.

---

## Related Documentation

- [System Architecture Overview](./system-architecture-overview.md)
- [Tick System and Runtime Design](./system-architecture-ticks.md)
- [Redis Architecture](./system-architecture-redis.md)
- [Game Session Service](./microservices/game-session-service/README.md)
- [Logging & Admin Service](./microservices/logging-admin-service/README.md)
- [Shared Libraries Overview](./system-architecture-shared-libraries.md)
- [World Creation Workflow](./microservices/world-management-service/world-creation-workflow.md)
