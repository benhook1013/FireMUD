# FireMUD Redis Usage & Profiles

This document describes **how** FireMUD uses Redis in different roles and environments. It complements the conceptual hub (`system-architecture-redis.md`) by defining concrete usage patterns, profiles, and configuration wiring.

## Implementation Status

The live automation handoff still carries optional `dueTickId` for scheduler/timer work and omits a due point for immediate event-driven handoffs. The target tagged, mutually exclusive `duePoint` contract is not yet the live wire boundary; callers must not represent a wall-clock due point as a tick value.

The target automation handoff also requires the complete Trigger Identity, including `scriptPinEpoch`, plus `automationDispatchId` and `commandOrdinal`. The current instance-bound trigger request carries and validates the complete owner tuple `(scriptPatchVersion, scriptPinEpoch, scriptPinControlPlaneRequestId)`, including its paired nonblank owner request identity, but remains narrower than the complete Trigger Identity contract; `commandOrdinal`, complete identity, and uniqueness/final-fence proof below are not implementation proof.

Separate Coordination and Cache/Rate-Limit Redis processes exist in current manifests, and services use role-specific application clients. ACLs, key/script registration, and ownership proof under [ADR 0171](./decisions/adr-0171-separated-redis-role-processes-and-owned-keyspaces.md) remain incomplete.

Account-owned auth, authority-generation, and connect-token projections remain reset-sensitive rather than fully reset-tolerant. The current live `session:auth:account:*` and `session:auth:tenant:*` projections, and target-only `session:auth:token:*` and `session:auth:generation:*` projections, are preserved by region/tenant resets; cluster or cold-start loss requires Account-owned repair and exact readback. The unversioned legacy connect-token map remains preserve/readback-only through its TTL/retry horizon, while target versioned exact-result projections require their owner repair contract. Their region/tenant-preserve versus cluster/cold-start repair consequences are canonical in the [Redis Reset & Recovery reset matrix](./system-architecture-redis-reset-and-recovery.md#global-index-family-recovery-consequence); this usage document records ownership and profile wiring only and does not redefine that matrix. Current reset/reopen remains blocked until Account-owned repair, exact projection readback, and the matrix's applicable evidence gates are implemented and proved.
Services take their Redis connections from the [role clients](#redis-role-clients): Game Session and Entity Management use both roles, Account uses Coordination, and Automation & Scripting, World Management, and Social & Groups use Cache/Rate-Limit. Spring Cloud Gateway has separate clients: its native Cache-bound `spring.data.redis` client serves rate limiting only, and the default-off first-walk browser composition implements replay, deny and readiness/fence state through `ConnectTokenReplayOwner` and its dedicated `GatewayCoordinationConnections` client. With browser admission absent, the browser handshake fails closed; it does not write a marker to Cache. Deployment role isolation, ACL and full owner/reset proof remain separate requirements.

The shared `ConflictTracker` uses the Coordination client: current Entity and Game Session callers emit `conflict:entity:<tenantId>:<entityId>` and `conflict:session:<tenantId>:<gameInstanceId>` through `RedisConflictTracker`, which performs separate `INCR` and `EXPIRE` calls, warns when `EXPIRE` does not return true, and does not catch command exceptions. If increment succeeds but expiry fails, the counter may remain without a TTL. These counters are reset-tolerant diagnostics, never authority, but their mutation sequence remains implementation drift. The target role, owner, finite cardinality, TTL, ACL, and atomic-helper convergence are defined in [Redis Architecture](./system-architecture-redis.md#key-naming-and-shard-discipline) and its [reset-policy entry](./system-architecture-redis-reset-and-recovery.md#reset-policy-matrix-prefix-summary); no current runtime proof is implied.

The hosted Helm Cache/Rate-Limit Redis process has a separate configuration drift: the enabled hosted overlay provisions a persistent cache volume, while the in-chart `redis-cache` Deployment starts Redis with AOF enabled and does not set `maxmemory` or an eviction policy. This does not provide the bounded, eviction-driven Cache/Rate-Limit profile and can retain disposable cache/rate-limit state across restart; the hosted cache process must load the cache profile or declare equivalent bounded settings before this environment can claim the target cache posture.

The checked Coordination configurations (`config/redis/redis.conf`, the in-chart `redis-coord`, and production Coordination values) do not set an internal Redis `maxmemory` bound. Container and pod resource limits are external process constraints, not Redis `maxmemory`; while Redis defaults to `noeviction` when no policy is configured, the absent internal bound does not establish the required bounded Coordination profile. Concrete per-environment sizing and configuration remain with Platform Operations/6D.

---

Account's local tenant-creation receipt and source-order preparation remain unregistered, and no production qualification provider is available; see [Player Access and Session](../project-management/implementation-tracking/player-access-and-session.md#account-tenant-creation-admission-preparation).

## Table of Contents

- [Implementation Status](#implementation-status)
- [Redis Roles and Usage Patterns](#redis-roles-and-usage-patterns)
- [Environment Profiles and Mappings](#environment-profiles-and-mappings)
- [Maxmemory, Eviction, and Sizing](#maxmemory-eviction-and-sizing)
- [Configuration Wiring and Misconfiguration Guards](#configuration-wiring-and-misconfiguration-guards)
- [Related Documentation](#related-documentation)

---

## Redis Roles and Usage Patterns

FireMUD runs two logical Redis roles in all non-ephemeral environments:

Scope-key convention: `{tenantRegionTag}` is the canonical opaque tag for the complete `<tenantId, gameInstanceId, regionId>` scope, while `{tenantInstanceTag}` is the canonical opaque tag for `<tenantId, gameInstanceId>`. Region-scoped coordination metadata keys therefore carry `gameInstanceId` through `{tenantRegionTag}`; callers must not substitute a tenant-only or region-only tag.

- **Coordination Redis**
  - Responsibilities:
    - Timers and executor leases. The accepted December regional direction removes tick queues and staging-specific entity locks from Redis for the proposed regional executor; only the Redis staging executor uses those staging families. The accepted operation-specific [DROP/PICKUP actor lock and MOVE barrier contract](./system-architecture-transactions.md#droppickup-targeting-and-actor-fence-critical-section) remains required independently of staging; its regional key-family mapping, ownership and reset proof must be reconciled before cutover. See [regional command storage](./system-architecture-redis.md#regional-command-storage). Detailed regional execution remains pending [ADR 0191](./decisions/adr-0191-regional-command-execution.md).
    - Gameplay session liveness, binding, and rebind coordination. Durable semantic reconnect context remains Game Session-owned persistence under [ADR 0134](./decisions/adr-0134-bounded-durable-semantic-reconnect-context.md) and [Input, Output, and Presentation](./system-architecture-input-output-and-presentation.md#canonical-resume-context-model); Redis gameplay session state is not that context.
    - Retry metadata and conflict tracking.
    - Automation coordination structures that participate in tick timelines under Automation & Scripting ownership and Game Session enqueue contracts.
  - Characteristics:
    - Treated as a long-running **coordination buffer with bounded tail-loss** in persistent environments; durable history for tick effects and gameplay outcomes lives in PostgreSQL tick effect ledgers and domain stores.
    - Game Session owns its tick/session coordination prefixes and registered scripts, as well as the live and recent presence projection responsibility: gameplay coordination families such as `tick:*`, `timer:*`, `retry:*`, `tick-executor-lease:*`, and the target-only, once-implemented `tick-events:*` stream, plus the canonical `session:game:{tenantGameplayTag}:<gameInstanceId>:<sessionId>` records and their derived `session:game:index:*` projections. This projection responsibility does not assign the current physical `gameplaypresence:session:<sessionId>` or `accountrecentpresence:<tenantId>:<accountId>` prefixes to the Coordination Redis role; their storage-role classification and target key contract remain unproven. See the [Game Session runtime and data status](./microservices/game-session-service/runtime-and-data.md#implementation-status) and the [Redis owner and reset catalog](./system-architecture-redis-reset-and-recovery.md#reset-policy-matrix-prefix-summary). The separately approved `session:game:auth:issuer-generation:v1:*` consumer projection is a distinct family with its own ownership and recovery rules. Automation & Scripting is the target registered consumer owner for the corresponding `tick-events-offset:*` and `tick-events-lease:*` records; live integration uses `ObserveRuntimeTickProgress`. See the [tick event contract](./system-architecture-ticks.md#tick-events--heartbeat-stream). Account Service retains ownership of the current legacy `session:auth:account:*` and `session:auth:tenant:*` projections, the explicit `session:auth:token:*` and `session:auth:generation:*` families, legacy unversioned `session:connect-token:tenant:*`, and target `session:connect-token:v1:tenant:*` prefixes, and Automation & Scripting Service retains ownership of its other automation-specific prefixes and scripts as documented below; Game Session invokes those contracts but does not write them.
    - AOF enabled in `dev_local`, `hobby_self_hosted`, and `production_clustered`–like profiles.
    - Subject to tail‑loss SLOs and replay guarantees described in the Redis hub doc.
  - Example prefixes:
    - `tick:{tenantRegionTag}:*`
    - `timer:{tenantRegionTag}`
    - `retry:{tenantRegionTag}`
    - `tick-executor-lease:{tenantRegionTag}`
    - `session:game:{tenantGameplayTag}:<gameInstanceId>:<sessionId>`
    - `session:game:index:*` derived gameplay lookup projections
    - `session:game:auth:issuer-generation:v1:*` separately approved consumer projection
    - `sessionctx:*` bootstrap/session-context keys used by the current Game Session implementation.
    - Automation-owned coordination prefixes are documented separately and are not Game Session-owned.

- **Cache/Rate‑Limit Redis**
  - Responsibilities:
    - Read‑side caches for expensive aggregates (room views, inventories, topology slices).
    - Rate‑limit buckets (`ratelimit:*`) and small operational counters.
    - Best‑effort automation queues and quotas that can be rebuilt from domain state.
  - Characteristics:
    - Treated as **non‑authoritative** and fully reset‑tolerant.
    - Eviction and TTL are part of normal behavior; designs must tolerate cold caches.
    - Shared infrastructure libraries enforce the default cache schema and TTL policies (including serialization/TTL validation and global size/pressure envelopes), but they do not own each cache's semantic contract. The owning service and the canonical cache catalog retain per-prefix choices, including the `view:room-look:*` TTL, size, invalidation, metrics, and reset contract owned by Game Session.
  - Example prefixes:
    - `inventory:<tenantId>:<playableStateNamespaceId>:<containerId>`
    - `view:room-look:<tenantId>:<gameInstanceId>:<roomInstanceId>:<sessionId>:<viewerContextHash>:<policyContextHash>:<readFenceHash>` (target-only Game Session disposable presentation/redraw helper; exact room, viewer/session, policy context, and applicable read-fence context bound. Current `ResolveLook` behavior is uncached; cache misses, unavailable or untrusted cache/fence evidence, and write refusal fall back to the authoritative uncached `ResolveLook` result. See the [canonical Class-B contract](./system-architecture-redis-cache.md#canonical-viewroom-look-class-b-contract); never semantic reconnect context, frame/output replay, archive, or delivery ledger.)
    - `world-dynamic:<tenantId>:room-dynamic:<gameInstanceId>:<roomInstanceId>`
    - `ratelimit:<tenantId>:<subjectHash>:<timeWindow>` (one opaque stable subject hash per individual subject)
    - Current Game Session `ratelimit:<sessionId>` is a separately registered legacy heuristic written through the Cache/Rate-Limit client; it is not target subject authority and remains inadmissible for target shared helpers until explicit Cache admission and maximum-TTL drain/versioned migration.
    - `automation:queue:{tenantInstanceTag}:<entityId>` and automation quota counters.

Coordination Redis and Cache/Rate‑Limit Redis must use **separate processes and endpoints** in every non-ephemeral or player-facing environment, including `local-dev` and hosted `pr-preview`, so cache eviction/pressure cannot silently impact coordination SLOs. They may be two containers or processes on the same hobby host or cluster node; separate hardware is not required. The only supported exception is an explicitly labelled one-shot ephemeral test/CI stack other than hosted `pr-preview`; it may collapse roles temporarily only when reset-tolerant, must visibly surface the shared endpoint, and provides no role-isolation, replay, tail-loss, or SLO evidence. Such a stack may still run reset-tolerant coordination tests, but it must not be used to establish role-isolation, replay, tail-loss, or SLO proof. See [ADR 0171](./decisions/adr-0171-separated-redis-role-processes-and-owned-keyspaces.md) and [Environment Profiles and Mappings](#environment-profiles-and-mappings).

The current `gameplaypresence:*` and `accountrecentpresence:*` physical shapes are unregistered legacy implementation drift, not Coordination or Cache/Rate-Limit role-assigned prefixes and not target authority. Their role, exact scope, atomicity, and owner readback remain unproved. The reset matrix classifies them as reset-sensitive and private-by-failure: Game Session must fence/suppress affected presence, rebuild the exact target owner projection, and complete exact readback before exposing presence again.

New prefixes must declare:

- Which role they live on (Coordination vs Cache/Rate‑Limit),
- Whether they are reset‑tolerant, reset‑sensitive, or reset‑forbidden, and
- How they behave under tail‑loss and eviction.

Rate-limit cardinality must be bounded by TTL, active-subject admission, and deployment/per-tenant memory envelopes rather than modulo collision pools. Deliberately shared coarse buckets are separately named heuristics and cannot alone impose individual security consequences. Each limiter also declares its store-unavailable behavior and whether it is a heuristic or hard gate; evictable Cache/Rate-Limit Redis is never the sole authority for a hard invariant.

The **Redis Cheat Sheet** keeps a representative mapping from prefixes to roles and owning services.

Keep the cheat sheet and the owning service Redis sections aligned with the canonical names in this document, especially:

- `tick:{tenantRegionTag}:session-binding:<entityId>`
- `binding_generation`
- The target full automation Trigger Identity and per-command `automationDispatchId` plus `commandOrdinal` child identity.

### Automation & Scheduler Coordination Prefixes

A small set of automation/scheduler-specific prefixes is target-only and will be **reset-tolerant once implemented**; no current reset operation is defined for these unimplemented target projections:

The schedule-candidate and firing-claim identities below consume the [canonical scripting identity contract](./system-architecture-scripting-normative-contract-tables.md#table-1-trigger-identity-required-fields): `playableStateNamespaceId` is the durable identity component, while `playableStateScope` is separately persisted and exact-validated fence evidence, not a uniqueness dimension.

- `script-scheduler:{tenantRegionTag}:lastTickId` (target-only, once implemented)
  - Role: Coordination Redis.
  - Owner: Automation & Scripting Service.
  - Purpose: per-region derived discovery hint for “every N ticks” schedulers tied to the canonical `(regionEpoch, tickId)` timeline. Its value is `{regionEpoch, latestTickId}`; consumers reject and rebuild it when the stored epoch differs from the authoritative epoch. It does not store `streamOffset`; `tick-events-offset:{tenantRegionTag}:<consumerId>` is the sole event-stream offset record for each consumer.
  - Reset behavior: target-only reset-tolerant projection once implemented; region/tenant/cluster resets may drop this key. Until that target projection exists, no current reset operation is defined for it; current scheduling rebuilds due work from PostgreSQL schedules and the Game Session `ObserveRuntimeTickProgress` feed as described in the tick and scripting docs. Duplicate trigger prevention comes from a durable PostgreSQL trigger-instance or outbox row with a uniqueness projection over the applicable identity branch. For schedule-derived triggers, the pre-claim branch includes `(tenantId, gameInstanceId, playableStateNamespaceId, stableOwnerKind, stableOwnerId, regionId, regionEpoch, entityId only when targetScopeType is entity-scoped, scriptId, eventType, eventSchemaVersion, scriptPatchVersion, scriptPinEpoch, isDryRun, scheduleDefinitionId, targetScopeType, targetScopeId, duePoint, triggerMode)`, plus `resumeWindowId` only when `triggerMode=CATCH_UP` and plugin identity `(pluginId, pluginVersionId, bindingId)` when applicable; `resumeWindowId` is absent otherwise. The paired `scriptPinControlPlaneRequestId` remains immutable owner evidence on the candidate and claim and is exact-compared during admission/replay, but it is excluded from their uniqueness and derived `scriptEventId`. For plugin-owned schedules, the captured `pluginActivationEpoch` is an additional tagged dimension of due-candidate and firing-claim identity and therefore of the derived event-scope scheduler `scriptEventId`; the captured `lifecycleRevision` travels alongside as immutable non-identity lifecycle-fence evidence. Neither field is a per-command child-key dimension, and both are revalidated through admission, retry, replay, and recovery. The winning claim then derives one immutable event-scope scheduler `scriptEventId` from that complete candidate identity and propagates it into each resolved handler's normalized Trigger Identity; `pluginActivationEpoch` remains excluded from that handler identity. Contenders reuse the winning event-scope ID instead of including a generated value in the race key. `duePoint` is exactly `dueTickId:<value>` or `dueAt:<epochMillis>`; if physical storage uses nullable `dueTickId`/`dueAt` columns, the alternate field is explicitly `NULL`, never an empty/zero substitute, and both fields may not be null or populated together. For an immediate event-driven trigger, the scheduler-only fields `scheduleDefinitionId`, `duePoint`, and `triggerMode` are absent, both physical due columns are `NULL`, and the event-driven branch includes the generated stable `scriptEventId` as the occurrence discriminator. Storage must represent the event-driven versus scheduler-derived branch explicitly, for example with a discriminator or branch-specific unique constraints, rather than allowing nullable scheduler fields to alias distinct event triggers. The per-command `automationDispatchId` and `commandOrdinal` are separately unique under the same runtime timeline and link the trigger claim to each emitted command; they remain child handoff identity and do not replace the full Trigger Identity. The row retains the full schedule projection when applicable (`cadence`, `unit`, `priorityTag`, `targetScopeType`, `targetScopeId`, binding priority/exclusivity, `scheduleSemanticsHash`, the pin operation's `controlPlaneRequestId`, owner/version metadata, due-point state, and `runtimeRegionId`/`runtimeRegionEpoch`), including the captured plugin lifecycle pair when applicable; it is not reduced to this Redis checkpoint or a schedule ID alone.
- `automation:timer:{tenantRegionTag}` (target-only, once implemented)
  - Role: Coordination Redis.
  - Owner: Automation & Scripting Service.
  - Purpose: per-region timer/index structure for script intervals and timer-driven triggers; stored entries retain the complete schedule identity via payload fields including `gameInstanceId` and `playableStateNamespaceId` (plus plugin identity when applicable), despite the region-scoped key.
  - Reset behavior: target-only reset-tolerant projection once implemented; keys may be dropped by scoped coordination resets and are rebuilt from PostgreSQL-backed schedules, trigger-instance rows, and heartbeat progress. Until then, no current reset operation is defined for this unimplemented target projection.

Durable automation schedules, quotas, script configuration, and trigger-instance de-duplication live in PostgreSQL; these coordination prefixes are latency and progress hints only and must not be treated as the primary record of “which scripts should run”. Designs that introduce new automation-related coordination prefixes must register them in the reset policy matrix and document how they recover from resets.

Capacity dimensions must not be inferred from a key's apparent shape. The exact tenantless deployment-wide counters are `automation:test:capacity:{automation-test-capacity}:cluster` and `automation:readiness:capacity:{automation-readiness-capacity}:cluster`; their scoped lease variants, `automation:test:capacity:{automation-test-capacity}:cluster:lease:<tenantId>:<workItemId>` and `automation:readiness:capacity:{automation-readiness-capacity}:cluster:lease:<tenantId>:<workItemId>`, remain bound to the named tenant and work item. Tenant-scoped quota keys retain their tenant identity, and work/coordination leases such as `tick-executor-lease:{tenantRegionTag}`, `tick-events-lease:{tenantRegionTag}`, and any `automation:queue:{tenantInstanceTag}:*` entries remain bound to their tenant/game/region or work scope. A tenantless capacity counter is never a substitute for a scoped lease, and a scoped lease must not be aggregated or granted an ACL pattern as though it were a deployment-wide capacity record.

The capacity-key families are a direct-convergence migration, not a dual-read authority. During a rolling deployment, readers and writers use only the canonical builders above; any legacy capacity keys may remain visible until their existing TTLs expire, but are never summed with or preferred over canonical values. A deployment must not delete or rewrite legacy keys as part of normal admission. After all old workers are gone and the legacy TTL window has elapsed, the owner may retire the legacy compatibility note; capacity counters remain bounded TTL windows and capacity leases retain their owner-defined renewal/reacquisition TTL (currently ten minutes), so expiry or reset safely releases only disposable capacity state.

The cheat sheet and the Automation & Scripting / Game Session service docs should also expose the operator-facing outcome vocabulary for fairness-critical automation admission so duplicate-dispatch no-ops, stale-timeline rejections, and successful admissions are recognizable without reading implementation code.

### Automation Routing: Coordination vs Cache/Rate-Limit

Automation workloads split into two broad classes, with different expectations and Redis roles:

- **Gameplay-equivalent, fairness-critical automation**
  - Examples: emitted gameplay commands, automated movement, and AI that compete with player actions for the one root actor-action slot; timer-driven buffs or debuffs that affect combat state must explicitly declare whether the timer makes the actor act or applies a passive effect.
  - Redis role: **Coordination Redis**.
  - Prefixes: use the same current coordination families as player commands (for example `tick:{tenantRegionTag}:queue:<entityId>`, `tick:{tenantRegionTag}:pending`, and Game Session-owned `timer:{tenantRegionTag}`) only through Game Session-owned enqueue contracts. The Automation-owned scheduler checkpoint `script-scheduler:{tenantRegionTag}:lastTickId` (and `automation:timer:{tenantRegionTag}` where applicable) is target-only and unimplemented; it must not be read as a current Automation prefix or access grant.
  - Guarantees (target state; these are not current implementation proof):
    - Subject to the same `(regionEpoch, tickId)` timeline, leases, and lock semantics as player commands.
    - Emitted gameplay commands, automated movement, and AI are `actor_action` work competing for one root actor-action slot per eligible entity. Timer-driven buffs/debuffs declare `actor_action` when they make the actor act, or `passive_effect` when they apply a passive pulse/effect; passive work uses a separately bounded lane and does not consume the target actor slot.
  - Design rule (target state): every source declares its lane and bounded `cost_class`, and automation in this category follows the canonical [Tick System and Runtime Design](./system-architecture-ticks.md) contract plus the [Scripting Scheduler and Timer Lifecycle](./system-architecture-scripting-scheduler-and-timers.md) owner contract. It must be reviewed like core gameplay logic and is **not** allowed to depend on TTL-only caches or best-effort queues for correctness.
  - Current implementation boundary: `EnqueueAutomationCommandIfAbsent` does not yet carry or fully enforce the target lane, one-root actor-slot, or bounded-cost guarantees. Its current wire, durable-storage, and admission path remains narrower than the target contract (including the complete Trigger Identity, `commandOrdinal`, `lane`, and `cost_class`), so current enqueue success is not proof of those guarantees.
  - Canonical handoff contract (target state):
    - When work references a revocable component, the durable trigger/admission row and handoff payload retain the applicable component-revocation security-policy fence as independent parent evidence. It is included in the canonical handoff request digest and immutable readback/conflict comparison, revalidated through handoff, retry, replay, recovery, and final-effect boundaries, and excluded from Trigger Identity, Command-Handoff Identity, and their uniqueness keys; a changed or unavailable fence fails closed under the established disposition rather than minting a replacement identity.
    - Automation & Scripting creates or reuses a durable PostgreSQL trigger-instance / outbox row keyed by the applicable Trigger Identity branch. A schedule-derived pre-claim row uses `(tenantId, gameInstanceId, playableStateNamespaceId, stableOwnerKind, stableOwnerId, regionId, regionEpoch, entityId only when targetScopeType is entity-scoped, scriptId, eventType, eventSchemaVersion, scriptPatchVersion, scriptPinEpoch, isDryRun, scheduleDefinitionId, targetScopeType, targetScopeId, duePoint, triggerMode)`, plus `resumeWindowId` only when `triggerMode=CATCH_UP` and plugin identity `(pluginId, pluginVersionId, bindingId)` when applicable; `resumeWindowId` is absent otherwise. The paired `scriptPinControlPlaneRequestId` remains immutable owner evidence on the row and is exact-compared during admission, handoff, retry, replay, and recovery, but is excluded from uniqueness and derived `scriptEventId`. For plugin-owned schedules, the captured `pluginActivationEpoch` is an additional tagged dimension of due-candidate and firing-claim identity and therefore of the derived `scriptEventId`; the captured `lifecycleRevision` travels alongside as immutable non-identity lifecycle-fence evidence. Neither field is a per-command child-key dimension, and both are carried and revalidated through admission, handoff, retry, replay, and recovery per [Scripting Contracts §8](./system-architecture-scripting-contracts.md#8-plugin-version-fencing-and-control-plane-scope). The winning claim derives one immutable `scriptEventId`, and retries reuse it. An immediate event-driven row omits the scheduler-only fields and uses its generated stable `scriptEventId` to distinguish one event occurrence from another; its storage uniqueness branch must remain distinct from scheduled rows and includes the server-derived `sourceService` in its event-scope claim when the event is custom or service-specific. The immutable source Trigger Identity, including source `regionId` and `regionEpoch`, is retained on the row; current enqueue routing fields are separate. The complete per-command child handoff identity comprises the source runtime scope, optional distinct target runtime scope, `automationDispatchId`, and `commandOrdinal`; it is stored separately from the parent Trigger Identity. The row also retains `cadence`, `unit`, `priorityTag`, `targetScopeType`, `targetScopeId`, binding priority/exclusivity, `scheduleSemanticsHash`, the pin operation's `controlPlaneRequestId`, owner/version metadata, due-point state, and `runtimeRegionId`/`runtimeRegionEpoch` when those fields apply, plus the captured plugin lifecycle pair when applicable.
    - Automation & Scripting then calls a Game Session gRPC/API contract such as `EnqueueAutomationCommandIfAbsent`, carrying the complete immutable Trigger Identity and child handoff identity:
      - Parent Trigger Identity and separately carried evidence: `tenantId`, `gameInstanceId`, `playableStateNamespaceId`, source `regionId`, source `regionEpoch`, `entityId` only for an entity-scoped trigger, `scriptId`, `eventType`, `eventSchemaVersion`, `scriptPatchVersion`, `scriptPinEpoch`, `scriptEventId`, and `isDryRun`, plus applicable plugin identity `(pluginId, pluginVersionId, bindingId)` and the server-derived `sourceService` for custom or service-specific events. `playableStateScope`, paired `scriptPinControlPlaneRequestId`, and captured `lifecycleRevision` are separately carried and validated evidence; the owner request ID and `lifecycleRevision` are non-identity evidence. For plugin-owned schedules, `pluginActivationEpoch` retains its owner-defined candidate/firing-claim identity role.
      - Scheduled rows also carry `scheduleDefinitionId`, `targetScopeType`, `targetScopeId`, `triggerMode`, exactly one tagged `duePoint`: `dueTickId:<value>` or `dueAt:<epochMillis>`, and `resumeWindowId` only when `triggerMode=CATCH_UP`; immediate event-driven rows use the separate event branch, omit scheduler-only fields and `duePoint`, and carry a stable `scriptEventId`; their physical `dueTickId` and `dueAt` fields are both `NULL`.
      - Child handoff identity: complete source runtime scope, optional distinct target runtime scope, `automationDispatchId`, and `commandOrdinal`. `commandOrdinal` identifies the emitted command within the dispatch and is not replaced by `commandKind` or by `scriptEventId`.
      - Identity clarification: the source and target runtime scopes in the child handoff identity use `playableStateNamespaceId` and `targetPlayableStateNamespaceId` where applicable. `playableStateScope` and `targetPlayableStateScope` remain separately persisted, exact-validated policy/routing/authorization/migration-fence evidence and are excluded from child uniqueness.
      - Current enqueue routing fields, including `runtimeRegionId` and `runtimeRegionEpoch` when applicable, are carried separately from immutable source Trigger Identity.
      - The accepted immutable scheduling metadata is also carried explicitly: `lane` (`actor_action` or `passive_effect`) and bounded `cost_class`, as defined by the [Scripting Scheduler and Timer Lifecycle](./system-architecture-scripting-scheduler-and-timers.md) owner contract, with the current gap tracked in [Automation and Scheduler Runtime](../project-management/implementation-tracking/automation-and-scheduler-runtime.md). Game Session copies these values into the durable admission row and selected-work manifest before any tick-queue mutation. They are included in the canonical handoff request digest and durable readback/conflict comparison, but are immutable conflict fields rather than additional dimensions of the canonical command uniqueness key. The complete child handoff identity remains the source runtime scope, optional distinct target runtime scope, `automationDispatchId`, and `commandOrdinal`; the parent Trigger Identity and due-point branch remain immutable correlation and conflict/readback evidence.
      - the deterministic gameplay command payload
    - Game Session is the only service allowed to admit that command into gameplay. For the legacy Redis-staging executor, it is also the only service allowed to translate the contract into `tick:{tenantRegionTag}:queue:<entityId>` mutations.
    - Game Session first records the admission attempt in its durable command/admission ledger. Its uniqueness projection is the complete child Command-Handoff Identity: source runtime scope, optional distinct target runtime scope, `automationDispatchId`, and `commandOrdinal`. The row stores the parent Trigger Identity, canonical due-point state, entityId, target timeline, lane, cost class, and command payload hash alongside it as immutable correlation and conflict/readback evidence. For a schedule-derived handoff, the due point is required and validated as exactly one of `dueTickId:<value>` or `dueAt:<epochMillis>`; immediate event-driven handoffs omit the scheduler-only fields and both physical due fields.
    - Game Session deduplicates on that durable admission record, not on Redis queue contents. Retries, duplicate gRPC delivery, or leader changes select the row by the same complete child Command-Handoff Identity, then must present the same parent Trigger/event-scope evidence, due-point branch, `lane`, `cost_class`, and payload as immutable comparison evidence; any absent, malformed, or different immutable field is a conflicting request, not a replay/no-op, and must fail closed rather than enqueueing a second command. Immediate event-driven retries must reuse the same event Trigger Identity and applicable derived `sourceService` and consistently omit a physical due point; supplying a schedule-derived due point or schedule definition is conflicting evidence.
    - Only on the legacy Redis-staging executor, after the durable admission record is created or confirmed does Game Session invoke the region-lease Redis enqueue script for `tick:{tenantRegionTag}:queue:<entityId>`. Under accepted [ADR 0009's December revision](./decisions/adr-0009-coordination-redis-ownership-boundary.md#revision-of-26-december-2026), the regional durable command record is the queue entry, not a second Redis materialization. The exact regional automation handoff and cutover remain proposed under [ADR 0191](./decisions/adr-0191-regional-command-execution.md); existing authorization, deduplication and immutable evidence requirements are unchanged.
    - If the supplied `regionEpoch` is stale or the supplied `duePoint` is no longer valid for the active lease and tick/clock timeline, Game Session returns a non-applied outcome and Automation & Scripting re-derives the next action from durable trigger state instead of guessing from Redis.
    - Retries and recovery compare the originally admitted `lane` and `cost_class` from the durable row and selected-work manifest. Missing, changed, or contradictory values remain fenced and fail closed; recovery preserves those values and never infers or reclassifies them from source kind, queue state, or Redis.
  - Ordering point:
    - The durable trigger-instance / outbox row is the source of truth that the automation action became due.
    - The Game Session durable admission record is the source of truth that the due automation was accepted for gameplay admission.
    - For the legacy Redis-staging executor, the Game Session enqueue acknowledgement proves materialization into current Redis coordination for the region. If Redis enqueue fails after durable admission, Game Session retries materialization from the admission record or converges it to a terminal non-applied outcome under the same command-status rules used for player commands. For regional execution the accepted direction is durable queue admission, not a Redis enqueue acknowledgement; detailed regional acknowledgement and recovery mechanics remain proposed.
    - Redis keys are hot-path coordination state only; they are never the sole record that a fairness-critical automation action existed.
  - Worked example (legacy Redis-staging executor; not regional cutover):
    - A schedule for NPC `entityId=E1` becomes due at `(tenantId=7b3b074e-d597-4e9b-b96f-4f5946d26120, gameInstanceId=9a2bb6d1-74c7-4f81-a9e8-418e65f6ad78, playableStateNamespaceId=namespace-1, playableStateScope=shared, regionId=R1, regionEpoch=7, scriptPatchVersion=P3, scriptPinEpoch=4, scriptPinControlPlaneRequestId=pin-request-4, duePoint=dueTickId:420)`.
    - Automation & Scripting creates the canonical trigger claim for that due point and evaluates under the claim; before a winning evaluated-descriptor/outbox commit it has no dispatch or command-child identity. If evaluation emits one command, that first atomic commit allocates and persists `automationDispatchId=AD1` and `commandOrdinal=0`; a valid zero-command evaluation creates neither. The source trigger-claim row is unique on `(tenantId=7b3b074e-d597-4e9b-b96f-4f5946d26120, gameInstanceId=9a2bb6d1-74c7-4f81-a9e8-418e65f6ad78, playableStateNamespaceId=namespace-1, stableOwnerKind=SCRIPT, stableOwnerId=NPC_MOVE, regionId=R1, regionEpoch=7, entityId=E1, scriptId=NPC_MOVE, eventType=onInterval, eventSchemaVersion=v1, scriptPatchVersion=P3, scriptPinEpoch=4, isDryRun=false, scheduleDefinitionId=S1, targetScopeType=ENTITY, targetScopeId=E1, duePoint=dueTickId:420, triggerMode=CATCH_UP, resumeWindowId=RW1)`, plus any applicable plugin fields. `playableStateScope=shared` remains separately persisted and exact-validated policy/routing/authorization/migration-fence evidence, not a uniqueness dimension. Its `scriptPinControlPlaneRequestId=pin-request-4` remains persisted and exact-compared owner evidence on the candidate and claim, but is excluded from this uniqueness key and derived `scriptEventId`. This source trigger-claim projection is distinct from the Game Session durable admission projection, whose key is the complete child Command-Handoff Identity. The Game Session row retains the complete parent Trigger Identity and schedule projection, including the branch-specific target selector, due point, `resumeWindowId=RW1`, `cadence`, `unit`, `priorityTag`, `targetScopeType`, `targetScopeId`, binding priority/exclusivity, `scheduleSemanticsHash`, the pin operation's `controlPlaneRequestId`, owner/version metadata, due-point state, and `runtimeRegionId`/`runtimeRegionEpoch`, plus immutable `lane` and bounded `cost_class` metadata, as correlation and conflict/readback evidence.
    - After that commit, it calls `EnqueueAutomationCommandIfAbsent` with the complete Trigger Identity, including `scriptPatchVersion=P3` and `scriptPinEpoch=4`, alongside the persisted, exact-compared owner evidence `scriptPinControlPlaneRequestId=pin-request-4`; it also sends persisted `automationDispatchId=AD1`, `commandOrdinal=0`, scheduled candidate evidence `targetScopeType=ENTITY`, `targetScopeId=E1`, `triggerMode=CATCH_UP`, `resumeWindowId=RW1`, and `duePoint=dueTickId:420`, immutable `lane` and bounded `cost_class`, the target region timeline fields, and the deterministic command payload. A retry after the winning commit reuses `AD1` and its ordinal.
    - Game Session inserts or reads the durable admission row identified by the complete child Command-Handoff Identity: source runtime identity `(tenantId=7b3b074e-d597-4e9b-b96f-4f5946d26120, gameInstanceId=9a2bb6d1-74c7-4f81-a9e8-418e65f6ad78, playableStateNamespaceId=namespace-1, regionId=R1, regionEpoch=7)`, no distinct target scope, and `(automationDispatchId=AD1, commandOrdinal=0)`. The matching `playableStateScope=shared` is separately exact-validated evidence, excluded from uniqueness. It verifies the stored parent Trigger Identity and scheduled candidate evidence `targetScopeType=ENTITY`, `targetScopeId=E1`, `triggerMode=CATCH_UP`, `resumeWindowId=RW1`, and `duePoint=dueTickId:420` as immutable comparison evidence, validates the active lease, epoch, and due point for `R1`, maps the request to `tick:{tenantRegionTag}:queue:E1`, and returns `"ENQUEUED"` on the first successful materialization.
    - If the same trigger retries due to gRPC timeout with the same immutable Trigger and scheduled candidate evidence, including `targetScopeType=ENTITY`, `targetScopeId=E1`, `triggerMode=CATCH_UP`, `resumeWindowId=RW1`, and `duePoint=dueTickId:420`, Game Session sees the same durable admission row and returns a replay/no-op outcome instead of enqueuing a second command; a retry with a different due point or resume window is rejected as conflicting evidence under the same child identity.
    - If the region has already moved to `regionEpoch=8`, Game Session returns a stale-timeline outcome and Automation & Scripting re-derives what should happen next from the durable trigger-instance row instead of inferring state from Redis.

- **Best-effort, non-critical automation**
  - Examples: analytics-style background work, non-critical notifications, opportunistic refreshes that can be dropped or reordered without visible gameplay impact.
  - Redis role: **Cache/Rate-Limit Redis**.
  - Prefixes: `automation:queue:{tenantInstanceTag}:*`, `automation:quota:<tenantId>:*`, `automation:tenant-budget:<tenantId>:tier:<tier>`, `automation:test:quota:<tenantId>:script:<scriptId>:tenant`, `automation:test:quota:<tenantId>:script:<scriptId>:principal:<principalKey>`, `automation:test:capacity:{<tenant-id>}:*` where `<tenant-id>` excludes the reserved tag `automation-test-capacity`, the exact tenantless counter `automation:test:capacity:{automation-test-capacity}:cluster`, its scoped lease variant `automation:test:capacity:{automation-test-capacity}:cluster:lease:<tenantId>:<workItemId>`, `automation:readiness:capacity:{<tenant-id>}:*` where `<tenant-id>` excludes the reserved tag `automation-readiness-capacity`, the exact tenantless counter `automation:readiness:capacity:{automation-readiness-capacity}:cluster`, its scoped lease variant `automation:readiness:capacity:{automation-readiness-capacity}:cluster:lease:<tenantId>:<workItemId>`, and similar TTL-only queues, counters, and leases documented in the Redis Cache & Rate Limiting design. The two exact `:cluster` counters are deployment-wide bounded-capacity records; their `:lease:<tenantId>:<workItemId>` variants are tenant/work-scoped leases. Quota and capacity counters/leases remain TTL-only and reset-tolerant, while the current `automation:queue` reset/rebuild/resume path is unavailable and must fail closed; the target owner-reconciled queue rebuild is reset-tolerant once implemented. The `automation:queue:{tenantInstanceTag}:*` family is reserved for disposable pointers to durably admitted work and is not a silently droppable work queue; a genuinely droppable analytics or notification queue requires its own registered prefix and owner contract. None becomes durable Coordination Redis state or hard correctness authority.
  - Guarantees:
    - Cache counters and genuinely best-effort queue hints are **TTL-only, reset-tolerant**: they may reset, be dropped, duplicated, or processed late, and quota/fairness heuristics may temporarily relax or tighten.
    - Current loss of an `automation:queue:*` pointer is fenced for owner reconciliation; current queue reset/rebuild/resume remains unavailable and must fail closed. Queue rebuild/redrive from durable trigger/work-item authority is target-only and not a live recovery action. Pointer loss is not itself durable-work loss.
    - Correctness (for example, “was this workflow triggered at least once?”) must come from durable trigger tables and idempotent domain logic, not from Redis contents.
  - Design rule: features that require strong ordering, fairness relative to player actions, or at-least-once guarantees **must not** rely solely on Cache/Rate-Limit queues or pointers; they either belong in the coordination category above or should use tick-adjacent outbox/saga patterns.

When designing new automation, authors must explicitly state which category it belongs to and which Redis role/prefixes it uses, and link to the relevant tick or cache sections. Reviews should push gameplay-equivalent automation toward coordination prefixes and reserve cache-based queues for truly best-effort workloads.

---

### Redis Usage by Service

The following table summarizes how core services interact with Coordination Redis and Cache/Rate‑Limit Redis. Per‑service design docs expand on these responsibilities and describe any participation in coordination via shared helpers (for example, tick locks or auth/session keys) even when a service does not own coordination prefixes itself.

| Service | Redis Usage |
| --- | --- |
| **Account Service** | Uses **Coordination Redis** for the current legacy Account auth/session projections (`session:auth:account:*` and `session:auth:tenant:*`) plus the unversioned legacy `session:connect-token:tenant:<tenantId>:account:<accountId>:scope:<sha256(connectScopeId)>:request:<sha256(requestId)>` result map. The target-only `session:auth:token:*`, `session:auth:generation:*`, token-bound `session:auth:creation-admission:*` receipts, and versioned exact-result `session:connect-token:v1:tenant:<tenantId>:account:<accountId>:scope:<scopeHash>:request:<requestHash>` projection/envelope contract are not currently implemented and proven end-to-end. Target values require `schemaVersion: "connect-token-issuance-result-v1"`; target readers/writers never use the legacy family. The target named application principal is `account_coord_app`, an instance of the logical `coord_app` profile, restricted to these registered Account families; the durable Account operation/response envelope remains authoritative, and Redis is reset-sensitive projection state only. The declared Account-global `ratelimit:account-credential:v1:*` family is the bounded credential-abuse exception on a separate Cache/Rate-Limit process, under the [canonical cache contract](./system-architecture-redis-cache.md#account-global-credential-subjects). Its target logical principal is `account_cache_app`, an Account-only instance of `cache_app`; this declaration does not provision credentials/ACLs or establish current topology/receiving activation. The first controlled composition supports dedicated standalone only; Cluster is unavailable until separately qualified. Account's shared client uses the Coordination role only. |
| **Game Session Service** | Owns only its **Coordination Redis** tick/session families: tick queues, locks, timers, retry metadata, region leases, and Redis-backed session liveness, binding, and rebind coordination, together with their registered scripts. It also has sole read/write ownership of the **Cache/Rate‑Limit Redis** `view:room-look:*` disposable presentation/redraw helper; other services do not read or write that prefix directly. Game Session owns that prefix's presentation semantics, while the canonical [cache catalog](./system-architecture-redis-cache-reference.md) records its TTL, size, invalidation, metrics, and reset contract; shared libraries enforce defaults and guardrails without taking ownership. Durable semantic reconnect context remains Game Session-owned persistence rather than Redis session state. It does not write Account-owned current legacy `session:auth:account:*` / `session:auth:tenant:*` projections or target-only `session:auth:token:*` / `session:auth:generation:*` / `session:connect-token:v1:*` families, and it does not write Automation-owned prefixes/scripts. |
| **Automation & Scripting Service** | Owns current automation-specific prefixes such as `automation:queue:{tenantInstanceTag}:*`; the `automation:timer:{tenantRegionTag}` and `script-scheduler:{tenantRegionTag}:lastTickId` projections are target-only and unimplemented, but reserved to Automation when delivered. It does **not** own gameplay `tick:*` queues or locks. It is the target registered consumer owner for the currently unavailable `tick-events-offset:{tenantRegionTag}:{consumerId}` and `tick-events-lease:{tenantRegionTag}` records associated with the target-only, once-implemented Game Session-produced `tick-events:{tenantRegionTag}` stream; live integration uses `ObserveRuntimeTickProgress`. See the [tick event contract](./system-architecture-ticks.md#tick-events--heartbeat-stream). It reads tick heartbeats via gRPC in target-state deployments, uses PostgreSQL as the durable work source of truth, and uses **Cache/Rate‑Limit Redis** for script quotas and best-effort queue projection where documented. |
| **Spring Cloud Gateway** | **Dual-role wiring:** The native Cache/Rate‑Limit Redis client currently serves token-bucket rate limiting; the target dedicated `gateway_cache_app` principal (the Gateway instance of logical `cache_app`) and deployment proof remain required. The default-off first-walk browser implementation uses a dedicated `GatewayCoordinationConnections` client with the intended `gateway_coord_app` principal (the Gateway instance of logical `coord_app`) on Coordination Redis for the narrow one-use connect-token replay marker `gateway:connect-token:{gateway-connect-token-replay-v1}:jti:<jti>`, browser-revocation deny marker `gateway:connect-token:{gateway-connect-token-replay-v1}:deny:jti:<jti>`, and readiness/fence record `gateway:connect-token:{gateway-connect-token-replay-v1}:readiness` (whose value carries `replayAdmissionFence`). Replay consumption and browser-deny writes use pinned Coordination connections and the configured threshold-satisfying `WAITAOF` acknowledgement; an ambiguous deny write is unconfirmed. The browser owner implements these writes and never uses the rate-limit client or gameplay-coordination prefixes. Both first-walk and browser activation switches are required; this is implementation evidence, not deployment, ACL, reset or full replay qualification. Untagged replay keys from former generic writers are migration-only drift and are not target ACL state; no current browser path emits them. |
| **Logging & Admin Service** | Does not connect to Redis in the current runtime or target service role. It consumes Redis-derived health and metrics through Game Session APIs and exporters, may invoke named owner control APIs, and never receives Coordination or Cache/Rate-Limit Redis credentials. |
| **TCP Proxy Service** | No current Cache/Rate-Limit Redis runtime dependency or shared-helper use. Future proxy cache/throttling participation is target/optional, non-authoritative, and requires a dedicated `tcpproxy:*` prefix registration; it must never use Coordination Redis. |
| **Other microservices (Game Logic, Entity Management, World Management, Social & Groups, etc.)** | Do not define or own gameplay coordination prefixes; they participate in Coordination Redis **only** through shared helpers and Lua descriptors owned by Game Session (for example, `tick:{tenantRegionTag}:lock:<entityId>` for tick locks). Entity Management is the narrow exception for the registered `conflict:entity:<tenantId>:<entityId>` ConflictTracker producer: target `entity_coord_app` may access only `~conflict:entity:*`, and the reset inventory must treat this reset-tolerant, non-authoritative diagnostic family as a complete family; it does not grant tick-lock or other owner-family access. The live Entity `TickLockServiceImpl` `tick:lock:<tenantId>:<entityId>` bean is an explicitly registered legacy exception/drift family, not a second lock authority, and remains fenced from target admission until removed or routed through the canonical helper. Where they cache read‑heavy aggregates, they use **Cache/Rate‑Limit Redis** and the key patterns from the Redis Cache & Rate Limiting design. |

These boundaries are part of the **Redis Coordination Invariants** described in `system-architecture-redis.md`. In the target state, they will be enforced via shared key helpers, the Lua script registry, and CI tooling; ACLs, key/script registration, and ownership proof remain incomplete as noted above.

---

## Environment Profiles and Mappings

Redis deployments in FireMUD approximate one of three main profiles. Each environment (local dev, CI, staging, prod) documents which profile it uses and whether it behaves as an **ephemeral** stack for tail-loss and role-separation guarantees.

### Profiles

- **`dev_local`**
  - Use case: single‑developer, non‑player‑facing environments.
  - Coordination Redis:
    - `appendonly yes`, `appendfsync everysec`, `aof-use-rdb-preamble yes`.
    - Modest `maxmemory` sized for laptops and local Docker.
    - Tail‑loss SLOs relaxed but invariants and key rules still enforced.
  - Cache/Rate‑Limit Redis:
    - May run without AOF and with more aggressive eviction.
    - Configuration emphasizes low friction over durability; subject cardinality remains bounded by TTL and active-subject admission rather than collision buckets.

- **`hobby_self_hosted`**
  - Use case: small/self‑hosted FireMUD games with real players.
  - Coordination Redis:
    - `appendonly yes`, `appendfsync everysec` (or carefully documented alternative).
    - `aof-use-rdb-preamble yes`.
    - `maxmemory` sized so restarts normally complete within **30–60 seconds**.
  - Cache/Rate‑Limit Redis:
    - Sized for cache and rate‑limit workloads with eviction policies tuned for predictable behavior.
  - Tail‑loss SLOs and replay behavior are expected to match production‑like expectations, but at smaller scale.

- **`production_clustered`**
  - Use case: multi‑tenant or high‑scale deployments.
  - Coordination Redis:
    - Clustered or sharded deployments with AOF enabled.
    - Shard sizing aligned with tick workloads and tenant distributions.
    - Tail‑loss windows and restart budgets defined in SLOs and runbooks.
  - Cache/Rate‑Limit Redis:
    - Clustered or scaled deployments sized to keep cache and rate‑limit keys well within memory budgets.
    - Eviction policies tuned to preserve high‑value caches and token buckets.

### Environment Mappings

Each environment picks one of these profiles and documents the mapping:

- **Local development**
  - Approximates `dev_local`.
  - Always runs **two separate Redis deployments** (for example `redis-coord` and `redis-cache` in Docker Compose) so role separation is exercised even on laptops.
  - `docker-compose` and `./gradlew devUp` run:
    - `redis-coord` with AOF and a dedicated volume (Coordination Redis).
    - `redis-cache` without shared volumes (Cache/Rate‑Limit Redis).
  - This environment is **non‑ephemeral** for role separation: pointing `FIREMUD_REDIS_COORD_*` and `FIREMUD_REDIS_CACHE_*` to the same endpoint is treated as a misconfiguration.

- **CI and preview stacks**
  - Hosted `pr-preview` retains the normal role split and is not an exception to ADR 0171. Other preview-like stacks must document their environment class and topology explicitly.
  - One-shot test/CI stacks may use an explicit **ephemeral coordination** profile:
    - Coordination Redis may run with reduced or disabled AOF where tests are fully reset‑tolerant.
    - These stacks are **not** used to validate tail‑loss SLOs or replay guarantees.
  - In an explicitly labelled one-shot test/CI stack it is acceptable to collapse roles into a single Redis instance **only** when:
    - Tests are explicitly designed to be reset‑tolerant and do not exercise coordination tail‑loss behavior.
    - The environment is clearly labelled as “ephemeral / single-Redis” in its documentation and configuration.
    - Misconfiguration checks and dashboards still surface the fact that roles are sharing an endpoint so it cannot be mistaken for a production-like topology.

- **Staging and production**
  - Approximate `production_clustered`:
    - Coordination Redis with AOF and carefully sized shards.
    - Cache/Rate‑Limit Redis sized and monitored for cache and rate‑limit workloads.
  - These environments are **non‑ephemeral**:
    - Coordination and Cache/Rate‑Limit Redis must always be distinct deployments.
    - Any attempt to point both roles at the same endpoint is treated as a hard failure in configuration checks and health indicators.
  - Environment docs must record:
    - The chosen profile.
    - The concrete AOF, `maxmemory`, and clustering settings for each role.

When adding or modifying an environment, update its documentation to state:

- Which Redis profile it approximates.
- Whether it is allowed to behave as an ephemeral/single-Redis stack for tests.
- How its concrete settings align with the targets above.

---

## Maxmemory, Eviction, and Sizing

Coordination and Cache/Rate‑Limit Redis are sized and configured differently.

### Coordination Redis

- **Goal:** predictable restart behavior and bounded memory usage for coordination keys.
- **Requirements and recommendations:**
  - Every non-ephemeral Coordination Redis profile must configure an explicit finite positive Redis `maxmemory` bound. Container and pod resource limits do not satisfy this Redis-level requirement.
  - `maxmemory-policy=noeviction` is mandatory for every non-ephemeral Coordination Redis profile. The only permitted deviation is an explicitly labelled ephemeral one-shot test/CI stack; any non-ephemeral deviation or observed eviction is fail-closed incident evidence.
  - Keep peak memory for coordination prefixes (`tick:*`, `timer:*`, `retry:*`, `session:game:*`, `session:auth:token:*`, `session:auth:generation:*`, `tick-executor-lease:*`, etc.) within the canonical Coordination Redis budget from `system-architecture-redis-operations.md` (normally **≤ 30–40% of `maxmemory`**).
  - Use AOF preamble and rewrite settings that keep AOF size within the budgets described in **Redis Operations & Migrations**.
  - Any observed eviction remains a fail-closed incident and requires operator reconciliation before the profile is treated as healthy.

### Cache/Rate‑Limit Redis

- **Goal:** predictable cache and rate‑limit behavior under eviction.
- **Recommendations:**
  - Choose `maxmemory` and `maxmemory-policy` values that:
    - Keep eviction focused on low‑value caches first.
    - Preserve high‑value caches and token buckets as long as possible.
  - Treat eviction as normal:
    - Cache writers must tolerate keys disappearing early.
    - Rate‑limit bucketing must tolerate dropped or reset bucket keys.
  - Use metrics to track:
    - Cache hit/miss rates by prefix.
    - Eviction counts and memory usage over time.

Concrete eviction policies and sizing guidelines are detailed in **Redis Cache & Rate Limiting**.

---

## Configuration Wiring and Misconfiguration Guards

All services and tools select Redis roles via configuration, not hard‑coded URLs:

- Coordination Redis:
  - `FIREMUD_REDIS_COORD_HOST` / `FIREMUD_REDIS_COORD_PORT`  
    or `FIREMUD_REDIS_COORD_URL`.
- Cache/Rate‑Limit Redis:
  - `FIREMUD_REDIS_CACHE_HOST` / `FIREMUD_REDIS_CACHE_PORT`  
    or `FIREMUD_REDIS_CACHE_URL`.

### Redis Role Clients

`common-data-runtime` provides one client for each role. A service imports `CoordinationRedisConfiguration`, `CacheRedisConfiguration`, or both, and each injection point names its role with `@CoordinationRedis` or `@CacheRedis`. An injection point that names no role fails at startup. Each role has its own connection, credentials, TLS settings, `redis.up` gauge (tagged `redis_role`), and health check (`coordinationRedis`, `cacheRedis`). The gauge reads a cached diagnostic result without Redis I/O on the scrape thread. Each role independently probes its own connection, waiting five seconds after a check completes before the next one; it reports zero until a probe succeeds, on failure, or when the last successful probe is ten seconds old. On shutdown, Spring interrupts any running probe before stopping its connection factory, so a stalled connection attempt can release the lock the factory needs to stop. The live role health check and coordination admission gate remain separate.

For an existing non-ephemeral installation, switching a correctness-bearing prefix from the former generic Redis endpoint to its explicit role is a recovery boundary, not a rolling configuration-only change. For example, Game Session's retained `sessionctx:<tenantId>:<sessionId>:durable-effect:<effectId>` results may still be on the former generic Cache Redis endpoint. Before switching, keep affected admission, retries, and background writers fenced under the [Redis Reset & Recovery contract](./system-architecture-redis-reset-and-recovery.md). The owning service and deployment operator must positively identify the former endpoint and logical database and either preserve every still-eligible original replay result with exact value and expiry readback on its intended role, or prove that all affected original effects have reached a terminal disposition and can no longer re-enter through any supported retry or replay path. Missing, evicted, conflicting, or otherwise untrusted evidence keeps the affected scope fenced for owner recovery; an empty destination, healthy role endpoints, or a fresh process alone is not continuity proof. Do not dual-read the old Cache endpoint as an alternative replay authority. A fresh installation may proceed only with owner evidence that there are no prior obligations. The role startup checks below do not implement this cutover proof or authorize release of its fence. In particular, Account’s former Java-serialized active-session values and its new Coordination string-template decimal values are incompatible in both directions. Affected old-format sessions fail closed on the new Account deployment, and players must sign in again through a healthy Account deployment after the applicable cutover gates are satisfied. Rollback session continuity is not guaranteed and remains subject to the owning service and deployment operator’s recovery qualification under the same cutover gates.

- **Role explicitness**
  - Every service and ops script must accept a specific role's configuration, not arbitrary host/port strings.
  - Multi-role tools that speak to both deployments must tag logs and metrics with `redis_role` (`coordination` or `cache`).

- **Misconfiguration detection**
  - A service refuses to start when its Coordination and Cache settings resolve to the same endpoint.
  - A service that uses Coordination Redis also asks the servers themselves. It refuses to start when Coordination Redis may evict keys (`maxmemory-policy` is not `noeviction`), or when both roles report the same server `run_id`, which catches one server behind two names.
  - If a server cannot be asked at startup, the Coordination client stays closed: request handlers, the tick scheduler, and every other background writer are refused, and `coordinationRedis` health is down. The service keeps asking and opens the client once the servers have answered correctly.
  - Every Coordination connection checks its own server as the last step of connecting, before it carries any command. This covers reconnects and dedicated connections, so a server that was replaced after startup is refused if it may evict keys or is the cache's process, and `coordinationRedis` health is down until a safe server answers. Individual commands do no extra work.
  - The eviction setting is read for every Coordination connection. The comparison with the cache is made only for a process that has not been found separate yet, so Coordination can reconnect to a known process while the cache is down.
  - In a service that uses both roles, cache connections stay closed until the first successful process comparison and after a detected collision until separation is verified again. Each cache connection refuses any process already admitted by Coordination Redis or being checked as its replacement. If the cache's address moves to the current Coordination process, only the cache fails: `cacheRedis` health is down and Coordination goes on. A replacement Coordination process cannot be admitted until any cache channels that passed an earlier proof on that same process have closed; unrelated cache channels stay open.
  - If the first connection after startup fails its safety check, the health indicator retries with a fresh checked connection. The checks accept any safe process, not one pinned `run_id`, so the client recovers from an ordinary Redis restart by itself. Because a new process is compared with the cache, a Coordination Redis that restarts while the cache is down stays closed until the cache answers.
  - A Redis process may change from Cache to Coordination, or back, only while the services that use it are stopped. The checks run when a connection is made, so they do not notice a role change behind connections that stay open.
  - The checks do not show that the server still holds its data. A replaced or emptied Coordination Redis falls under the [Redis Reset & Recovery contract](./system-architecture-redis-reset-and-recovery.md), whose fence these checks do not implement.
  - Only an explicitly labelled one-shot ephemeral CI/test stack may share one endpoint, by setting `FIREMUD_REDIS_EPHEMERAL_TEST_SHARED_ENDPOINT=true`. The service then warns and logs both endpoints even if their ports differ, and its results are not evidence of role isolation, replay, or SLOs.
  - Dashboards should include a simple “Redis role endpoints” view showing both roles per environment.

- **Test wiring**
  - Integration and cross‑service tests should:
    - Obtain endpoints from the same style of configuration (`FIREMUD_REDIS_COORD_*` / `FIREMUD_REDIS_CACHE_*`) but point them at Testcontainers.
    - Avoid hard‑coding secrets or production endpoints.

These wiring rules are enforced for ops scripts and maintenance tooling via **Coordination Redis Ops Access & Tooling** and CI checks.

---

### Initial LOGIN context acknowledgement policy

The [initial-context family](./system-architecture-redis.md#initial-login-context-aggregate) uses a dedicated protected Game Session Coordination binding and `gamesession_coord_app`, never an ambient or Cache client. The protected profile supplies the exact binding identity, local and replica AOF acknowledgement requirements and a positive bounded acknowledgement timeout. The local AOF minimum is exactly one. A zero replica minimum is permitted only for an independently qualified single-node/no-failover profile; replicated profiles require an explicit positive replica minimum. There are no inherited Account thresholds or automatic policy defaults.

The owner pins a connection without transparent reconnect, verifies the live principal and exact registered script, performs mutation and `WAITAOF` on that connection, and independently reads the exact non-expiring postimage. Missing policy, lost acknowledgement, ambiguous readback or unavailable qualification remains held. AOF acknowledgement cannot establish restore or promotion continuity: the existing external recovery/maintenance authority must hold exact current global-family scope, fence and protected binding exclusion through the Account retirement dispatch. No production qualification provider or protected initial-context client binding is currently registered; controlled fixture execution does not supply them. Environment delivery requirements are listed in the [catalog](./infrastructure/environment-and-secrets-catalog.md#initial-login-context-coordination-policy).

### Account Creation-Admission Durability

The Account token-bound creation-admission receipt uses one pinned Coordination Redis primary connection with exactly one local AOF acknowledgement (`localAOF1`) and a configured positive replica AOF minimum. The same connection performs the owner-declared receipt mutation or exact-existing reassertion and immediately issues `WAITAOF`; a fresh independent connection pinned to the same qualified primary then reads back the exact key, canonical receipt bytes, and unchanged absolute cleanup deadline.

The external recovery authority must hold exact reset, restore, and promotion exclusion through final SQL admission and the dispatch callback. A local AOF acknowledgement and replica count do not prove future promotion or restore continuity. Missing or changed readback, an unknown acknowledgement, unavailable qualification, or an unqualified primary change remains non-admitting; process-local qualification substitutes are insufficient. No production qualification provider is currently available, and controlled loopback primary/replica fixtures are storage tests rather than production custody or full creation-path qualification. The Account admission ordering is owned by [JWT and Token Contracts](./system-architecture-jwt-and-token-contracts.md#account-tenant-creation-admission-receipt).

## Related Documentation

- `system-architecture-redis.md` – conceptual hub for Redis roles, invariants, and key naming.
- `system-architecture-redis-cache.md` – cache and rate‑limit design, prefixes, and eviction guidance.
- `system-architecture-redis-operations.md` – AOF management, reset flows, and migration runbooks.
- `system-architecture-redis-ops-access.md` – ACLs, allowed commands, and CI checks for ops tooling.
- `system-architecture-redis-design-checklist.md` – concrete design checklist for Redis changes.
- `system-architecture-testing.md` – test strategy, including Redis usage in integration and cross‑service tests.
