# FireMUD Redis Lua Patterns

This document captures shared Lua scripting patterns used by FireMUD’s Redis
coordination layer. It focuses on idempotency, lock semantics, and safe
re-invocation behavior for tick-related scripts.

> 🔗 The high-level Redis coordination model, key naming, and failure modes are
> described in [System Architecture: Redis](./system-architecture-redis.md).

## Implementation Status

The shared Redis-contract schema, owner-local descriptor contributions, aggregated Lua registry, role/prefix/slot validators, ownership enforcement, and descriptor-driven CI described here are [ADR 0176](./decisions/adr-0176-owner-local-redis-execution-with-aggregated-contracts.md) target state and are not implemented. Existing scripts and key families require reconciliation against that contract.

## Default Author/Reviewer Expectations

- New or changed scripts must fit one of the existing **script categories** and satisfy the idempotency, determinism, and `schemaVersion` rules described here.
- Compatibility decisions (for example `compatible`, `requires_region_reset`, `requires_tenant_reset`, `requires_cluster_reset`) and rollout plans are made via the **Lua Script Registry**, not by introducing per-script operational knobs. The supported caller and stored-payload version set must be evidenced for the actual rollout, rollback, recovery, and retained-data windows; this is not an automatic `N`/`N-1` promise.
- The registry is the **single source of truth** for script metadata, including:
  - Key roles and order (`KEYS[1]`, `KEYS[2]`, etc.).
  - Allowed prefixes and hash-tag assumptions.
  - The Redis role (`redis_role`) the script is allowed to talk to (for coordination scripts this is always `coordination`).
  - Reset behavior (`reset_sensitivity`) and ADR 0058 work-class outcome mapping (`loss_outcome_class`, `tail_loss_behavior`) describing how the script’s keys behave under region/tenant/cluster resets and the measured unreplicated-write exposure described in `system-architecture-redis.md` and `system-architecture-redis-reset-and-recovery.md`. Both outcome fields are required metadata, even for a script whose declared loss class is explicitly lossy or whose writes are coordination-only.

Any proposal that relies on special per-script runtime flags or bespoke operational handling should be treated as **advanced** and pushed back toward these shared patterns and the central registry.

## Script Categories and Key Families

Every coordination script belongs to a **script category** that constrains which keys it may touch and how those keys are sharded. At a high level:

| Category | Example key families | Shard-locality rules |
| --- | --- | --- |
| Region lease | `tick-executor-lease:{tenantRegionTag}` and its separate `tick:{tenantRegionTag}:meta` epoch view | Acquisition is single-key; renewal and lease-guarded coordination reads/writes only region-local keys in one `{tenantRegionTag}` hash slot. The lease value remains the opaque token only. |
| Entity lock | `tick:{tenantRegionTag}:lock:<entityId>` | A lock-acquiring invocation touches at most one entity-lock key. Multi-entity commands use owning transactions or durable effect legs rather than multi-lock Lua. |
| Tick staging / pending | `tick:{tenantRegionTag}:pending` and related effect structures | Single-key or shard-local multi-key scripts that operate entirely within one `{tenantRegionTag}` slot. |
| Timers and retries | `timer:{tenantRegionTag}`, `retry:{tenantRegionTag}` | Shard-local scripts operating on keys that share the same `{tenantRegionTag}`; no cross-slot operations. |
| Gameplay session CAS / bindings | `session:game:{tenantGameplayTag}:<gameInstanceId>:<sessionId>`, tenant-tagged `session:game:index:*:{tenantGameplayTag}:*`, and `session:game:account-admission:{tenantGameplayTag}:<accountId>:<playableStateNamespaceId>` | Gameplay session CAS/update scripts may be shard-local multi-key scripts where all gameplay-session keys share `{tenantGameplayTag}`. The final binding CAS checks the exact account-qualified barrier in that slot. These scripts do not operate on Account auth-token registry keys, tick keys, or the untagged global account index/control key in the same invocation. |
| Direct-text WORLDS UI menu CAS | `session:game:direct-text-worlds:v1:<proxyConnectionId>` | Single-key `SESSION_CAS` on Coordination Redis, with caller-observed time and original absolute `PXAT`; no Redis `TIME` or multi-key claim. The [menu owner](./system-architecture-redis.md#direct-text-worlds-ui-menu) defines the tenantless full-key hashing exception with no fixed hash tag, plus UI-only correlation, bounds and expiry. |
| Cross-tenant gameplay-session account index | `session:game:index:account:<accountId>` | This global account index cannot share every tenant gameplay slot and is never included in a shard-local gameplay CAS/Lua invocation. Game Session updates it through a separate idempotent write after the owning gameplay-session mutation and reconciles it from authoritative session bindings. Account-wide revocation uses the index as a discovery projection but verifies and mutates each tenant-local binding through its owning shard-local contract; missing or stale index entries are repaired rather than treated as authorization truth. |
| Issuer gameplay-session index | `session:game:index:issuer:{issuerIndexLayoutTag}:<issuerId>:<partitionId>` | `SESSION_ISSUER_INDEX` operations touch exactly one pinned issuer-layout partition HASH. Binding members and versioned reservation-capacity metadata share that one key and atomic boundary; full original reservation, anchor, local operation and incarnation evidence is compared. These invocations never mix issuer partitions with tenant gameplay, account, region or replay keys. |
| Account auth-token registry | `session:auth:token:<tokenHash>` | Account-owned issued-token registry operations are single-key operations for the exact token hash. The exact-token registry record is mandatory validity and per-token-revocation authority: a cryptographically valid JWT without a matching permitted record is denied, and Lua must not invent validity from absence or from a generation alone. Durable issuer/account/tenant/membership authority generations advance in Account Service; Redis entries project/read through those durable generations for validation, while Lua may enforce the stored record state but never becomes the authority for generation advancement. This is not part of gameplay session CAS. |
| Account tenant-creation admission receipt | `account-tenant-creation-admission.v1`: `tokenRecord` (`session:auth:token:<64lowerhex>`) plus `creationReceipt` (`session:auth:creation-admission:{session:auth:token:<64lowerhex>}:<creationOperationId>`) | Exactly two keys in one slot and in that order: `tokenRecord` is the untagged `FULL_KEY_ANCHOR`; `creationReceipt` declares `EXACT_FULL_KEY_ANCHOR_TAG`, whose sole nonempty tag equals the complete `tokenRecord` key bytes. No other full-key-anchor or arbitrary mixed-tag pair is accepted. |
| Gateway replay admission | `gateway:connect-token:{gateway-connect-token-replay-v1}:readiness`, `gateway:connect-token:{gateway-connect-token-replay-v1}:jti:<jti>`, and `gateway:connect-token:{gateway-connect-token-replay-v1}:deny:jti:<jti>` | The `gateway-connect-token-replay-consume/v1` descriptor is the only three-key descriptor in this category: it runs only on Coordination Redis and receives readiness/fence, replay, and deny keys in that order. The literal `{gateway-connect-token-replay-v1}` hash tag is required on all three keys so Redis Cluster executes the atomic operation in one slot; the readiness value carries `replayAdmissionFence`. The separate `gateway-connect-token-browser-revoke/v1` descriptor is a one-key deny-marker mutation using only `gateway:connect-token:{gateway-connect-token-replay-v1}:deny:jti:<jti>` with the same literal tag; it is not part of this three-key key order. Both descriptors run today only in the default-off `playable-dev` [browser connection](./microservices/spring-cloud-gateway/configuration.md#browser-connection). The current generic Cache-bound writer's only untagged output is the replay marker; it has no deny-marker, readiness, or replay-fence writer. That old replay key is migration-only drift and is not a valid descriptor shape. |
| Session-to-region bridge | `tick:{tenantRegionTag}:session-binding:<entityId>` plus `tick-executor-lease:{tenantRegionTag}` | Region-lease scripts only. They update region-authoritative gameplay bindings using caller-supplied `sessionId` / `binding_generation` and never read `session:game:*` directly inside Lua. |
| Maintenance / cleanup | Region-local maintenance keys under `tick:{tenantRegionTag}:*` or `timer:{tenantRegionTag}` | Shard-local scans and deletes constrained to one `{tenantRegionTag}` at a time; no cross-slot operations. |
| Automation helpers (coordination role only, target-only once implemented) | `script-scheduler:{tenantRegionTag}:lastTickId` and similar | This is a reserved target pattern only: no current Automation-owned coordination helper or key is implemented. Any future helper must not touch Cache/Rate-Limit prefixes. |

The Lua Script Registry encodes these category→prefix→shard rules so that callers do not hard-code prefixes or slots. New categories or key families must be added to this table and to the registry schema before scripts using them are accepted.

Automation queue-pointer enqueue and rebuild are a separate Cache/Rate-Limit descriptor boundary, not additions to the Coordination categories above. An atomic operation over `automation:queue:{tenantInstanceTag}:*` must declare `redis_role=cache`, use only queue keys for one exact `{tenantInstanceTag}` scope, and be authorized by `cache_app` for normal projection or by the target-only `automation_queue_rebuild_maint` ACL principal during an externally fenced reset/rebuild. The descriptor must carry the operation/fence, deployment generation, and exact prefix/scope admission fields described in the [Cache/Rate-Limit reset runbook](./system-architecture-redis-operations.md#external-cache-deployment-maintenance-gate); it must reject Coordination keys and `coord_app`, and its outcome must remain a best-effort pointer projection rather than durable-work authority. If the atomic enqueue/rebuild implementation uses single-key Redis commands instead of Lua, the same `redis_role`, key, slot, and ACL boundary still applies. These descriptors must be represented separately from the Coordination script categories in the ADR 0176 registry.

The Gateway replay-consume descriptor is `gateway-connect-token-replay-consume/v1`: `redis_role=coordination`, `KEYS[1]=gateway:connect-token:{gateway-connect-token-replay-v1}:readiness`, `KEYS[2]=gateway:connect-token:{gateway-connect-token-replay-v1}:jti:<jti>`, and `KEYS[3]=gateway:connect-token:{gateway-connect-token-replay-v1}:deny:jti:<jti>`. The descriptor must require the literal `{gateway-connect-token-replay-v1}` tag on every key, reject the untagged current-drift replay marker, and declare the stable outcomes `1` (marker created), `0` (already replayed), and `-1` (browser denied), with no mutation for `0` or `-1`. Focused contract tests must prove the three keys resolve to one Redis Cluster slot, reject any missing or different tag, preserve readiness/fence and deny-marker race ordering, and keep the same `KEYS` order under RESP2 and RESP3. Migration tests separately inventory/read back the current untagged replay prefix under quarantine and prove that it cannot be accepted by the target descriptor. Select and report implementation and runtime proof using [Validation and Runtime Proof](../developer-workflows/validation-and-runtime-proof.md).

While an untagged legacy `jti` marker may still represent a token accepted in its original window, replay admission remains blocked. Legacy-marker continuity requires proven exact transfer to canonical tagged authority or expiry/quarantine release gates proving the marker unusable; absence of a tagged target key alone never proves the legacy token unused. Resolving that continuity condition does not release quarantine: all ADR 0029 deadline, exact fenced probe, old-writer, and owner release gates still apply.

Browser revocation has a separate descriptor, `gateway-connect-token-browser-revoke/v1`, because its deny-marker mutation and durability acknowledgement are not the three-key replay-consume script contract. It uses `redis_role=coordination`, `KEYS[1]=gateway:connect-token:{gateway-connect-token-replay-v1}:deny:jti:<jti>`, and the token's absolute expiry (including the configured clock-skew allowance) as the bounded marker TTL. A newly created marker may return `1`. An existing marker may return `0` only as an observation; it is not by itself proof on the current connection. Before `WAITAOF`, the existing-marker path must reassert the valid marker with its unchanged original absolute expiry on the same pinned connection, or withhold `DURABLE_BROWSER_REVOKE_ACK` until durability of the original write is proven. It must never extend the expiry. Malformed or conflicting marker state is non-mutating and fails closed. Gateway must immediately issue `WAITAOF requiredLocalAofCount requiredReplicaAofCount firemud.gateway.replayConsumeAckTimeoutMs` on the same pinned connection, with the same exact two-integer threshold validation as replay consumption; only that acknowledgement yields `DURABLE_BROWSER_REVOKE_ACK`. This descriptor must require the literal `{gateway-connect-token-replay-v1}` tag and must not be folded into, or represented as, the replay-consume descriptor's three-key invocation. The default-off `playable-dev` [browser connection](./microservices/spring-cloud-gateway/configuration.md#browser-connection) implements this descriptor and its `WAITAOF` proof. The generic Cache-bound writer provides neither: it is replay-only, untagged migration drift.

Entity-lock hard rule: each Redis tick Lua invocation may acquire at most one `tick:{tenantRegionTag}:lock:<entityId>`. Piecemeal acquisition across invocations, a multi-lock whitelist, and a configurable multi-lock count are prohibited. A script fails closed when its declared or supplied key set would require more than one entity lock. Multi-entity invariants belong to an owning transaction or durable effect/workflow path, not Redis lock lifetime. See [ADR 0074](./decisions/adr-0074-one-entity-lock-per-redis-script.md).

## Idempotent Script Patterns and Examples

Tick-related scripts must be idempotent: **re-running the same script with the same `KEYS` and `ARGV` must not apply new logical effects**. To make this concrete, scripts follow a small set of patterns:

Before authoring or reviewing a new script, use this quick checklist:

- The script is **deterministic**: no RNG (`math.random`) or external/global state. Redis `TIME` is allowed only before any write to return an explicit no-mutation refusal at or after a declared cutoff, as specified in [ADR 0187](./decisions/adr-0187-redis-time-for-late-write-refusal-only.md).
- All keys are passed via `KEYS[...]` and built using shared key helpers; no hard-coded string concatenation of prefixes.
- The script’s category (region-lease, session-only, maintenance, automation, etc.) is clearly identified, and the expected **invariants** (lease token, epoch, lock tokens, session binding) are validated before any write.
- Shard-local multi-key scripts resolve all declared keys to one slot. Ordinary declarations use one shared explicit hash tag; the sole full-key-anchor exception is the Account owner-local `account-tenant-creation-admission.v1` descriptor, with exactly two keys in order: `tokenRecord` (`session:auth:token:`, `FULL_KEY_ANCHOR`) and `creationReceipt` (`session:auth:creation-admission:`, `EXACT_FULL_KEY_ANCHOR_TAG`). The second key's sole nonempty tag equals the complete bytes of the first untagged key; no other full-key-anchor or mixed-tag shape is accepted.
- Structured payloads include an explicit `schemaVersion`, and the script:
  - Maps a missing version to a legacy shape only when the registry records one unambiguous meaning and focused proof covers every versionless value in scope.
  - Understands every caller/payload version combination evidenced to coexist for the supported rollout, rollback, recovery, or retention window.
  - Returns a non-mutating `"UNSUPPORTED_SCHEMA_VERSION"` outcome for unknown versions.
- Writes are **idempotent** with respect to their inputs:
  - Lock and lease operations treat repeated acquire/refresh calls as no-ops with stable outcomes.
  - Queue/timer/effect insertion uses set-style semantics to avoid duplicate entries on replay.
- Error outcomes are explicit and non-mutating (for example `"STALE_LEASE"`, `"STALE_LOCK"`, `"SESSION_VERSION_MISMATCH"`); callers can safely retry or escalate based on return codes.
- Target-state proof requirement (the shared registry and harness are not implemented): the script has an entry in the aggregated **Lua Script Registry** (with the shared schema/registry foundation and an owning-service contribution) that describes:
  - Key roles and order (`KEYS[1]`, `KEYS[2]`, etc.).
  - Allowed prefixes and hash-tag assumptions.
  - The script category and whether it is single-key or shard-local multi-key; an entity-lock script declares and receives at most one entity-lock key.
  - The Redis role it is permitted to touch (`redis_role=coordination` for tick/session scripts).
  - Reset behavior (`reset_sensitivity` such as `safe_replay_after_reset`, `requires_region_reset`, `requires_tenant_reset`, `requires_cluster_reset`) and work-class outcome mapping (`loss_outcome_class` plus `tail_loss_behavior` such as “duplicate enqueues possible but domain-idempotent”, “pure lease op, safe to lose”).
- Tests cover at least:
  - A fresh run from an initial state.
  - A pure replay with the same `KEYS`/`ARGV` and no intervening changes.
  - A replay after partial success (for example, some keys pre-populated) to prove the script does not double-apply effects.

## Outcome Codes and Caller Contract (Required)

Redis Lua scripts are invoked from timeout, retry, and failover paths. To keep callers safe and to prevent “did this mutate?” ambiguity, every coordination script must return an explicit, low-cardinality **outcome code** as its primary result, and that outcome must imply a clear caller action.

The Lua Script Registry is the source of truth for each script’s specific outcomes, but outcomes must fit these shared categories and semantics:

- **Success / applied**
  - Examples: `"ACQUIRED"`, `"STAGED"`, `"ENQUEUED"`, `"UPDATED"`.
  - Meaning: the script performed its intended mutation (or a deterministic, idempotent update) and the caller may proceed to the next phase.
- **Replay / already-done (non-mutating)**
  - Examples: `"ALREADY_HELD"`, `"ALREADY_STAGED"`, `"NOOP"`.
  - Meaning: the script observed that the intended work is already reflected in Redis state and performed no logical new work; callers must treat this as success and continue without attempting alternate paths that would create duplicates.
- **Stale leadership / stale timeline (non-mutating, retry by reacquiring)**
  - Examples: `"STALE_LEASE"`, `"STALE_EPOCH"`, `"STALE_LOCK"`, `"OUT_OF_DATE_TICK"`.
  - Meaning: the caller’s lease/epoch/lock/tick assumptions do not match Redis’ current coordination state. Callers must stop acting under the stale context, reacquire the relevant lease/lock, and re-bootstrap from the authoritative timeline (RegionStatus/ledger + heartbeat) before retrying.
- **Validation failure (non-mutating, do not retry blindly)**
  - Examples: `"UNSUPPORTED_SCHEMA_VERSION"`, `"INVALID_ARGS"`, `"FORBIDDEN_PREFIX"`.
  - Meaning: a contract mismatch or programming/configuration error. Callers must not spin retries; they should surface an alert, increment a dedicated metric, and follow the rollout/reset guidance for the script’s `compatibility_level` and `reset_sensitivity`.
- **Contention / capacity (non-mutating, bounded retry or defer)**
  - Examples: `"LOCK_HELD_BY_OTHER"`, `"QUEUE_FULL"`, `"BUDGET_EXCEEDED"`.
  - Meaning: the script refused to mutate due to current contention or a fairness/capacity guard. Callers must apply the documented backoff/defer policy (typically “retry in a later tick” rather than tight-looping).
- **Fairness / admission deferral (non-mutating, defer to the next eligible scheduling point)**
  - Examples: `"DEFER_TO_NEXT_TICK"`, `"REMOTE_FOLLOWUP_BACKLOG"`, `"FAIRNESS_WINDOW_EXHAUSTED"`.
  - Meaning: the script preserved correctness by declining work that would violate fairness or backlog-admission policy for the current scheduling window. Callers must record the bounded deferral outcome, avoid tight retries in the same tick, and rely on the next eligible tick or backlog-clearing signal before retrying.

Hard requirements:

- Outcomes that are documented as **non-mutating** must perform no writes, not even TTL refreshes or counters, so callers can safely retry without compounding state.
- Every script must define which outcomes are retryable and under what conditions, and CI must verify that retryable non-mutating outcomes are truly side-effect-free.
- Callers must treat unknown outcomes as fatal (log, metric, alert) rather than guessing whether a mutation occurred.

### Canonical Region-Lease and Tick-Staging Result Mapping

This is the owner-facing result contract for region-lease renewal and tick-staging registry entries. The patterns below project these rules into their local key and argument checks; they do not define alternate epoch or lease outcome families. Scripts validate required arguments before inspecting coordination state, and every result listed as non-mutating performs no writes or TTL refreshes.

| Condition | Result | Caller meaning |
| --- | --- | --- |
| Caller-supplied expected `region_epoch` is missing, malformed, or unsupported | `INVALID_ARGS` | Contract/configuration error; remain fenced and do not retry blindly. |
| Caller-supplied `lease_ttl_ms` is missing, malformed, zero, or negative | `INVALID_ARGS` | The lease request is invalid and non-mutating; acquisition and renewal must apply this validation identically before touching lease state, and the caller must not retry blindly. |
| The lease key is missing, or its stored opaque token does not match the expected lease token | `STALE_LEASE` | Redis liveness possession is absent; stop acting under the lease and reacquire. |
| The metadata key is absent for renewal, or staging lacks the already-documented owner-authorized cold-start baseline, the durable first-eligible-tick guard, recovery-inactive proof, exact non-reset environment/deployment proof, or durable proof that all prior batches, effects, and commands are evidence-qualified terminal or that no unresolved work exists | `INVALID_ARGS` | No semantic epoch is available for this operation, or initialization lacks required authority/evidence; remain fenced for owner-led initialization/recovery. |
| An existing `tick:{tenantRegionTag}:meta` record has a missing/malformed current `region_epoch`, or existing tick metadata is structurally contradictory | `INVALID_ARGS` | Metadata cannot safely authorize progress; keep the region fenced for owner-led repair/recovery. |
| The expected epoch is valid but differs from the stored current `region_epoch` | `STALE_EPOCH` | The operation belongs to an old semantic timeline; abandon it and re-bootstrap from the durable owner contract. |
| `current_tick_id` is greater than the requested tick, or the requested older tick is blocked by a non-terminal stored tick | `OUT_OF_DATE_TICK` | The request belongs to an older scheduling point; perform no mutation or hot-path restaging, stop retrying under that request, and reconcile through the authoritative RegionStatus/ledger or maintenance flow before re-bootstrap. |
| The entire metadata key is genuinely absent and staging has the already-documented owner-authorized scheduler/RegionStatus baseline with the requested tick equal to the durable first-eligible tick, proves recovery is inactive, explicitly proves that the exact environment and deployment are a documented non-reset profile, and supplies durable proof that all prior batches, effects, and commands are evidence-qualified terminal or that no unresolved work exists | `STAGED` (or the applicable idempotent staging result) | Initialize the separate epoch/tick metadata and stage the requested tick; without every guard and the durable prior-work proof, remain fenced. |
| A valid expected epoch matches the stored epoch and all tick-state guards pass | `RENEWED`, `STAGED`, or the applicable replay/no-op result | The operation may continue according to the script’s local mutation contract. |

The lease key stores only the opaque Redis liveness token. `region_epoch` is a separate semantic value read from the canonical tick metadata or supplied by the durable reset/RegionStatus owner; it is never encoded into the token. Acquisition and renewal validate the caller-supplied `lease_ttl_ms` as the same positive integer before inspecting or mutating Redis; malformed, zero, or negative values return non-mutating `INVALID_ARGS`. No shared canonical minimum or maximum for the region lease TTL is currently documented, so this contract does not invent numeric bounds; establishing that shared setting and bound remains a pending owner/settings decision, after which both paths must enforce it identically. A genuinely missing metadata record may be initialized by staging only from the already-documented owner-authorized scheduler/RegionStatus baseline with the requested tick equal to the durable first-eligible tick, proof that recovery is inactive, explicit proof that the exact environment and deployment are a documented non-reset profile, and durable proof that all prior batches, effects, and commands are evidence-qualified terminal or that no unresolved work exists. Otherwise the script returns non-mutating `INVALID_ARGS` and remains fenced. No new profile or alternate cold-start authority is implied. An existing record with an unset `current_tick_id` and any other nonterminal, unknown, or contradictory metadata is `INVALID_ARGS` and remains unchanged.

### Determinism Requirements

To keep AOF replay and retries safe, Lua scripts must be **deterministic functions of their inputs and current Redis state**:

- Apart from the refusal-only cutoff guard below, scripts may only use:
  - The `KEYS` and `ARGV` provided by the caller.
  - The current contents of Redis keys they read.
- Scripts must **not**:
  - Call `math.random` or any other RNG to influence behavior or generate IDs.
  - Use a clock-based primitive to select a mutation or derive keys, members, scores, deadlines, or stored values. The only exception is Redis `TIME` read before any write to return an explicit no-mutation refusal at or after a declared cutoff, as specified in [ADR 0187](./decisions/adr-0187-redis-time-for-late-write-refusal-only.md).
  - Synthesize new identifiers (for example, random suffixes or timestamps embedded in keys, ZSET members, or values) inside the Lua code.
  - Depend on external state or side effects outside Redis (for example, global variables mutated across runs).
- When randomness or time is required for a workflow:
  - Those values are generated in the caller (for example, Java code), passed in via `ARGV`, and treated as ordinary arguments.
  - An application retry uses the **same** stable `ARGV`. With Redis effects replication, replicas and AOF replay apply the resulting writes without re-running the script.

Scripts that violate these determinism requirements cannot guarantee safe replay and must be rejected during review and CI.

### Schema Versioning and Script Evolution

Many coordination structures stored in Redis (for example `tick:{tenantRegionTag}:pending` payloads or structured `session:*` values) evolve over time. To keep script behavior compatible with both **old** and **new** shapes while preserving determinism:

- Every structured payload that may evolve must include a small, explicit `schemaVersion` field in its serialized representation.
- Scripts that read these payloads validate the schema version and required shape before any mutation. Unknown or ambiguous versions return a clear, non-mutating outcome such as `"UNSUPPORTED_SCHEMA_VERSION"`.
- Compatibility support covers every caller version and stored payload version that evidence shows may coexist during the supported rollout, rollback, recovery, or retained-data window. It may be one, two, or more versions; the registry must not imply a permanent ordinal window.
- A missing `schemaVersion` is a supported legacy default only when the script-family compatibility record identifies one unambiguous legacy shape and focused proof shows that all versionless values in scope have that meaning. Otherwise missing version is unsupported and fails without mutation.
- Migration-friendly branching:
  - Scripts branch on `schemaVersion` only to:
    - Apply added fields with sensible defaults (for example, treat absent optional fields as `nil` / default values).
    - Adjust interpretation of existing fields in a way that remains idempotent for every caller/payload version combination in the evidenced coexistence set.
  - They avoid “upgrade in place” behavior inside Lua (for example, rewriting the payload to a new shape as a side effect of reads) unless that behavior is explicitly designed and tested for replay.
- Rollout order mirrors the guidance in the Redis architecture doc:
  1. Record the evidenced caller/payload coexistence set, mutation outcomes, and smallest reset sensitivity in the registry.
  2. Deploy scripts that validate and safely handle every supported combination before writers or callers enter that coexistence window.
  3. Remove obsolete support only after deployment and retention evidence proves that coexistence is no longer possible.
- Tests for versioned scripts:
  - Exercise every caller/payload version combination in the evidenced coexistence set and the missing-version case only when the registry records a proven unambiguous legacy shape.
  - Assert that re-running the script with the same payload and `schemaVersion` is idempotent.
  - Assert that unknown or ambiguous versions do not mutate Redis state and return the expected `"UNSUPPORTED_SCHEMA_VERSION"` (or equivalent) outcome.

This document owns the evidence-scoped compatibility, deterministic script, validation, and outcome contract, including immutable version-specific scripts and the smallest fenced reset when coexistence is impossible. The rollout document owns adopter/runbook mechanics, the registry records per-script evidence, and [ADR 0084](./decisions/adr-0084-evidence-scoped-redis-lua-compatibility.md) explains why the contract was accepted.

### Script Categories and Validation Hedge

Not every mutating script participates in the same coordination context. For clarity and review, scripts are grouped into a small set of categories, each with its own validation rules.

The Lua Script Registry contract defined above is the owner-facing mapping from script name to category, key roles, required invariants, outcomes, and reset metadata. The following category sections project that shared contract into local key and argument behavior; they do not define a second registry or result vocabulary.

#### Region-lease scripts (tick and coordination)

These scripts operate on region-scoped coordination keys (`tick:{tenantRegionTag}:*`, `timer:{tenantRegionTag}`, `retry:{tenantRegionTag}`, `tick-executor-lease:{tenantRegionTag}`) and must run under an active region lease. The canonical authority, durable fence, and staging boundary remain owned by the [tick executor contract](./system-architecture-ticks.md#region-authority-and-tick-executor).

Lease acquisition is the explicit exception to the active-lease-token precondition: its single-key acquire script has no expected active token and atomically claims only an absent or expired `tick-executor-lease:{tenantRegionTag}` key with a caller-generated unique opaque token and caller-supplied positive `lease_ttl_ms`. Malformed, zero, or negative TTL input returns non-mutating `INVALID_ARGS`; otherwise acquisition returns only `ACQUIRED` or `BUSY`. Acquisition proves Redis liveness possession only; it does not read or encode the semantic `region_epoch`. Every post-acquisition script retains the expected lease-token and separate expected `region_epoch` checks below.

Every post-acquisition region-lease script must perform the following validations before executing any writes:

- **Lease token and epoch** – re-read `tick-executor-lease:{tenantRegionTag}` and compare its stored opaque lease token to the same supplied token. Read the separate expected `region_epoch` input and compare it with the current `region_epoch` in `tick:{tenantRegionTag}:meta`; the epoch is never encoded into the opaque lease token. Apply the [canonical result mapping](#canonical-region-lease-and-tick-staging-result-mapping); no failure result mutates Redis.
- **Lock tokens** – for each `tick:{tenantRegionTag}:lock:<entityId>` key included in `KEYS`, compare the stored token to the expected value. Any mismatch or absence yields a `"STALE_LOCK"` result without mutation.
- **`tickId` guard via meta** – when touching `tick:{tenantRegionTag}:pending` or other tick-scoped structures, use the canonical metadata key `tick:{tenantRegionTag}:meta` as the monotonic guard: read `current_tick_id` from that hash and verify it is ≤ the requested `tickId` before staging new work. Commit/cleanup scripts abort if the guard indicates the requested `tickId` is out of order so only the intended tick makes progress. Any `tickId` fields embedded inside `pending` payloads are informational only and must not be used as guards.
- **`current_tick_state` gate via meta** – region-lease scripts must also read `current_tick_state` from `tick:{tenantRegionTag}:meta` and obey the canonical state machine from the Redis hub doc:
  - A new tick may be initialized only from a genuinely missing meta record outside reset recovery when the already-documented owner-authorized baseline and durable first-eligible-tick guard, recovery-inactive proof, explicit proof that the exact environment and deployment are a documented non-reset profile, and durable proof that all prior batches, effects, and commands are evidence-qualified terminal or that no unresolved work exists are present, or from a valid terminal state (`APPLIED` or `ABANDONED`) of the immediately prior tick. The recovery baseline `current_tick_id = -1`, `current_tick_state = APPLIED` is advanced only by the explicit fenced `-1 → 0` staging CAS described below.
  - Replays for the same tick may continue only while `current_tick_state in {STAGED, RESOLVING}`.
  - Hot-path scripts must never advance `current_tick_id` past a non-terminal tick.

The Redis operations docs and metrics catalog should treat `current_tick_state` transitions as first-class observability surfaces so operators can tell whether regions are stuck in `STAGED` or `RESOLVING`, how often ticks terminate as `APPLIED` vs `ABANDONED`, and whether stale-timeline outcomes correlate with reset or recovery activity.

Once ADR 0176 is implemented, these checks will be enforced via the aggregated Lua Script Registry descriptors, the owning service's generated key-builder helpers, and CI linting so reviewers can automatically catch regressions. The registry and validators are target-state controls; they are not current implementation evidence. In that target state, scripts that cannot make these validations will not be accepted for tick/coordination prefixes.

#### Session-only scripts

Session scripts operate only on gameplay session keys that share one `{tenantGameplayTag}` and do **not** run under a region lease. The normal mutating set is:

- `session:game:{tenantGameplayTag}:<gameInstanceId>:<sessionId>`
- `session:game:index:character:{tenantGameplayTag}:<playableStateNamespaceId>:<characterId>` — the target one-active-character key for controller identity `{tenantId, playableStateNamespaceId, characterId}`; server-derived `playableStateScope` remains binding/routing evidence, and its value/evidence retains `sessionId`, `gameInstanceId`, and `bindingGeneration`. The existing `<gameInstanceId>:<characterId>` index is current implementation drift.
- canonical tenant-scoped account index: `session:game:index:account-tenant:{tenantGameplayTag}:<accountId>`
- `session:game:index:tenant:{tenantGameplayTag}`
- `session:game:index:realm-grant:{tenantGameplayTag}:<grantScopeId>` when the binding is private/playtest grant-gated, where `grantScopeId` is the exact canonical `grant/v1` scope ID for the complete Account-owned tuple

The final binding CAS additionally reads `session:game:account-admission:{tenantGameplayTag}:<accountId>:<playableStateNamespaceId>` as a checked key in the same gameplay slot; it never mutates that barrier. The separate one-key CLOSED installer owns its mutation, under the [account-admission barrier contract](./system-architecture-session-behavior.md#global-account-active-binding-index). The global account index remains excluded from this invocation.

`session:game:index:account-tenant:{tenantGameplayTag}:<accountId>` is the canonical tenant-scoped account index key. It must not be shortened to `session:game:index:account:<accountId>`; that is a separate cross-tenant discovery index and is never part of a shard-local Lua invocation.

The lifecycle-qualified realm-grant key is enabled only through the [canonical versioned `grant/v1` direct cutover and shared index-key builder](./system-architecture-redis.md#canonical-grant-authority-stream-scope-codec). Lua callers receive the fully built key and never normalize or concatenate selector fields independently. This Lua-local consequence requires an immutable Account v1 grant inventory and checkpoint: affected Account grant mutations and inventory changes remain fenced while Game Session rebuilds the complete expected key set from that exact inventory/checkpoint and reads back the rebuilt v1 key/index set before activation. During enumeration, build, exact readback, and activation, affected legacy grant producers and consumers, runtime/index readers, and every non-migration grant-index writer remain quiesced or fenced; only the migration operation may write unless an atomic switch of all writers is proven. Readers never dual-read or fall back to the legacy key; legacy entries remain non-authoritative until post-activation proof permits their removal. An incomplete rebuild, concurrent non-migration write, unexpected legacy entry, crash, or contradictory readback keeps the affected scope fenced and resumes the same migration operation. Focused proof reuses the codec's canonical round-trip, malformed-input, tuple-distinctness, and collision-resistance vectors and demonstrates that every session writer, reader, Lua caller, reconciler, and reset path receives the same helper-built key rather than introducing a second key grammar.

The target one-active-character binding owner and takeover semantics are defined in [ADR 0132](./decisions/adr-0132-namespace-scoped-single-character-controller.md) and [Session Behavior](./system-architecture-session-behavior.md#session-and-identity-management); these Lua rules record only the shard-local key and CAS consequences.

These scripts must instead validate session-specific invariants:

- **Session key and binding** – always require the full expected controller identity `{tenantId, playableStateNamespaceId, characterId}`. `playableStateScope` is server-derived from the complete current admission-pointer result and is binding/routing evidence, not caller authority or controller identity. For first-admission/provisional creation, including creation of a takeover target when no session record exists, the complete current admission-pointer result supplies the valid server-derived scope; the create CAS must validate that result with the full identity and binding evidence and store the scope atomically with the candidate, and must not accept a caller-selected scope. For updates, reconnect/resume, or takeover against an existing session record, the script must require a present, valid stored scope and exact-compare it with the server-derived expected value. Missing, malformed, stale, or mismatched scope on an existing record is a non-mutating rejection with no write or TTL refresh; the script must not infer scope from `gameInstanceId`, `playableStateNamespaceId`, or caller-selected input. The value/evidence `{sessionId, gameInstanceId, bindingGeneration}` must also be present in `ARGV` or the stored session payload. A token hash may be an additional credential check, but token-hash-only evidence is not an alternative to the full identity and binding evidence; the Account-owned `session:auth:*` contract owns auth-token registry checks. The current runtime's `{tenantId, gameInstanceId, characterId}` identity/index is implementation drift and must not be treated as the target key.
- **Expiry and logical window** – enforce the logical expiry rules described in the session design (for example, do not revive sessions whose logical expiry timestamp has passed, even if the Redis TTL has not).
- **Optional CAS fields** – when scripts implement compare-and-set semantics on session payloads (for example, update only if a `version` or `lockToken` field matches), they must:
  - Treat mismatched versions as non-mutating outcomes (for example, `"SESSION_VERSION_MISMATCH"`).
  - Avoid partial updates that would leave the payload in a mixed version or conflicting binding state.

These rules keep session scripts lightweight while still protecting reconnect and binding invariants. They deliberately avoid a region lease so that session operations are not coupled to tick leadership, but they still behave deterministically and idempotently around reconnection windows. In Redis Cluster, their atomicity boundary is the tenant-scoped `{tenantGameplayTag}` slot only; anything region-local still goes through the separate bridge step.

Session scripts must not attempt to mutate region-scoped gameplay binding keys in the same invocation. Region-local gameplay authority lives under `tick:{tenantRegionTag}:session-binding:<entityId>` and is updated only by region-lease scripts using the monotonic `binding_generation` carried from the session contract. As a result:

- `session:game:*` is authoritative for reconnect eligibility, session CAS fields, and the latest desired binding generation.
- `tick:{tenantRegionTag}:session-binding:<entityId>` is authoritative for whether gameplay in a specific region currently recognizes that session.
- Any cross-region takeover or disconnect flow is implemented as a session-only step plus one or more per-region lease-guarded steps; it is never a single Lua invocation spanning both key families.

#### Session-to-region bridge scripts

To make the session/region split implementable in cluster mode, Game Session owns a small category of **session-to-region bridge** scripts with these rules:

- They are registered as **region-lease scripts**, not session-only scripts.
- They operate only on region-local keys such as `tick:{tenantRegionTag}:session-binding:<entityId>` plus the region lease key for the same `{tenantRegionTag}`.
- They receive the expected `sessionId` and `binding_generation` via `ARGV` from an already-validated session flow.
- They return explicit non-mutating outcomes such as `"STALE_SESSION_GENERATION"`, `"STALE_LEASE"`, or `"ALREADY_BOUND"` when the requested bridge mutation should not proceed.

This keeps cluster-slot correctness simple: the bridge step never needs to read `session:game:*` directly inside Lua, and the session step never writes region-local gameplay keys.

Registry and ops expectations for this category:

- Registry metadata should identify session-to-region bridge scripts explicitly so CI and reviewers can verify they touch only region-local binding keys plus the region lease.
- Outcome enums should include bridge-specific stale-generation results such as `"STALE_SESSION_GENERATION"` and replay/no-op results such as `"ALREADY_BOUND"` or `"ALREADY_UNBOUND"` where applicable.
- The Redis operations docs and metrics catalog should name these outcomes explicitly so operators can distinguish reconnect/takeover races from lease loss or generic script failures.

#### Maintenance and non-lease scripts

Some maintenance or dev-tools scripts may operate on coordination prefixes outside the normal tick/session flow (for example, inspecting or cleaning up keys for a paused tenant/game-instance/region). These scripts:

- Run only in **maintenance contexts** (for example, dev-tools jobs or coordination reset tooling) and must not be invoked from hot-path gameplay.
- Must respect the same shard-local and key-shape rules as tick scripts (for example, operate on one `{tenantRegionTag}` at a time).
- May skip lease validation **only** when the surrounding tool guarantees that ticks are paused for affected scopes and that no active executor is running; in that case they still:
  - Avoid partial mutations that would violate idempotency or schema assumptions.
  - Prefer to delegate destructive operations (for example, wiping a region) to the shared coordination reset tooling rather than hand-editing keys.

Scripts that do not clearly fit one of these categories should be refactored until their validation story is explicit. Region-lease scripts are the default for tick/coordination flows; session-only scripts and maintenance scripts are narrow exceptions with tighter scope and clearly defined behavior.

#### Account Tenant-Creation Admission Script

The Account-owned creation-admission receipt script is the sole Coordination Redis contract allowed to use the exact two-key anchor pair `session:auth:token:<64lowerhex>` and `session:auth:creation-admission:{session:auth:token:<64lowerhex>}:<creationOperationId>`. Its descriptor declares `KEYS[1]` as `FULL_KEY_ANCHOR` and `KEYS[2]` as `EXACT_FULL_KEY_ANCHOR_TAG`, requiring the complete tag bytes to equal the complete untagged token key in `KEYS[1]`. The owner key builder and descriptor enforce this exact pair; they do not relax ordinary same-tag requirements or permit arbitrary mixed-tag pairs.

The script compares the existing token record with the exact frozen original and permits only an exact active, logically unexpired token match. It atomically creates an immutable operation-bound receipt, refuses changed existing bytes, and may reassert an exact existing receipt by writing identical bytes with the same caller-supplied absolute `PXAT` deadline. That exact reassertion is a physical write for a fresh same-connection durability acknowledgement, not a TTL extension. The script uses only supplied `KEYS` and caller-time `ARGV`; it does not call Redis `TIME` or make the SQL admission decision.

The caller must use the pinned Account Coordination connection for the owner-declared mutation, configured local and positive replica `WAITAOF` thresholds, and an independent fresh pinned exact-key readback. Qualification and continuity requirements belong to [Redis Usage & Profiles](./system-architecture-redis-usage-and-profiles.md#account-creation-admission-durability). Any unavailable acknowledgement, changed or missing readback, or unqualified promotion/reset state remains non-admitting. SQL final admission and the original-operation bounds remain owned by [JWT and Token Contracts](./system-architecture-jwt-and-token-contracts.md#account-tenant-creation-admission-receipt).

### Automation Scripts and Cluster Slotting

Automation-related Redis operations follow stricter slotting rules to avoid `CROSSSLOT` errors and keep coordination boundaries clear:

The Automation & Scripting Service does not construct or invoke `tick:*` keys. Game Session owns the gameplay tick builders, Lua, and mutation boundary; Automation hands work to Game Session through the documented gRPC contract. ADR 0176's shared foundation supplies only the common schema, aggregated registry, and validation surface for these owner-local contributions unless a mutation later gains multiple legitimate independently deployed executors. The shared foundation does not supply executable `tick:*` builders through `firemud-common`.

- Scripts that operate on `automation:queue:{tenantInstanceTag}:*` keys:
  - Use only `automation:queue:{tenantInstanceTag}:*` keys for a single runtime instance scope in `KEYS`; all such keys must share the same `{tenantInstanceTag}` hash tag and Redis Cluster slot.
  - Must not include `tick:*` keys in the same invocation.
- Cross-boundary rules:
  - Automation scripts **never** perform multi-key operations that span both `automation:*` and `tick:*` prefixes in one `EVAL`/`EVALSHA` call.
  - Automation work is projected under `automation:queue:*` and handed off to Game Session via gRPC; only Game Session scripts mutate `tick:*` prefixes.
  - Current live timer rows may expose an optional `dueTickId` alongside the existing due-state fields and derived projections; live Redis scripts must not assume that the tagged `duePoint` migration shape is already present. In target state, schedule-derived work uses the complete due-candidate and firing-claim projection defined by the [Scripting Scheduler and Timer Lifecycle](./system-architecture-scripting-scheduler-and-timers.md#script-timers-vs-tick-timers): it includes mandatory `stableOwnerKind` and `stableOwnerId`, `entityId` only for an entity-scoped target, `resumeWindowId` only for `triggerMode=CATCH_UP`, the exact script pin, `isDryRun`, and applicable plugin provenance. For plugin-owned candidates, `pluginActivationEpoch` is a tagged candidate/firing-claim and derived-`scriptEventId` identity field, while `lifecycleRevision` is required non-identity fence evidence. The winning claim derives `scriptEventId` from that complete candidate identity; it is not a pre-claim input, and retries reuse the derived value. Scheduled rows require exactly one tagged `duePoint`, either `dueTickId:<value>` or `dueAt:<epochMillis>`; both forms, neither form, empty values, and zero placeholders are invalid. Immediate event rows use the distinct event-driven identity branch, omit scheduler-only fields and `duePoint`, and have both physical `dueTickId` and `dueAt` columns explicitly `NULL`. A versioned migration must translate live due fields before enforcing the target tagged form. The per-command `automationDispatchId` plus `commandOrdinal` is the suffix of the complete source/optional-target-scoped Command-Handoff Identity and must not be replaced by `scriptEventId` or `commandKind` alone.
  - Before invoking the Redis enqueue script, Game Session must insert or confirm a durable admission row whose uniqueness key is the complete [Command-Handoff Identity](./system-architecture-scripting-normative-contract-tables.md#command-handoff-identity-target-state): source runtime scope, optional distinct target runtime scope, `automationDispatchId`, and `commandOrdinal`. When a distinct target applies, its `targetGameInstanceId`, `targetPlayableStateNamespaceId`, `targetRegionId`, and `targetRegionEpoch` are part of that optional target runtime identity; `targetPlayableStateScope` remains separately persisted and exact-validated target policy/routing/authorization/fence evidence, not a uniqueness input. The parent Trigger Identity, due point, command payload, and any current-routing fields outside the immutable source/optional-target scopes are retained as immutable comparison and readback evidence; they do not extend command identity. Scheduled rows retain exactly one tagged due point (`dueTickId:<value>` or `dueAt:<epochMillis>`); immediate event rows use the separate immediate branch and keep scheduler-only fields and both physical due columns `NULL`. Redis enqueue scripts may project that complete Command-Handoff Identity into an idempotent member key for hot-path dedupe; the dispatch-plus-ordinal suffix alone is insufficient because `automationDispatchId` is not globally unique. The durable admission row and durable trigger-instance uniqueness projection remain the authorities used after resets, gRPC retries, and failover.

Once ADR 0176's target descriptor validation is implemented, CI must reject automation Lua/descriptors that construct or reference any `tick:*` key; Game Session alone uses its owner-local tick builders.

From a correctness perspective, `automation:queue:*` and related automation caches are always treated as **best-effort buffers**:

- Scripts and callers must assume that queued items can be lost, duplicated, or reordered within the bounds described in the Redis hub doc.
- Any automation contract that requires “exactly once” semantics or durable ordering must record its authoritative state in PostgreSQL or another durable store and use `automation:queue:*` only as a convenience layer for scheduling, not as the sole record of work.
- For gameplay-equivalent automation, Automation & Scripting's authoritative due-work record is a durable PostgreSQL trigger-instance or outbox row keyed by the applicable Trigger Identity branch. Game Session's target authoritative admission and comparison evidence follow the complete Command-Handoff contract above; parent Trigger Identity, `scriptEventId`, and `outboxWorkItemId` remain correlation only. Game Session may use the dispatch-plus-ordinal suffix under the complete scoped Redis key/projection as the member-level dedupe discriminator when enqueueing into `tick:{tenantRegionTag}:queue:<entityId>`, but that suffix is not a standalone child identity and Redis is only the materialized coordination buffer. The live enqueue proto is narrower and must not be described as satisfying this target contract until it carries the missing fields.
- The Redis operations docs and metrics catalog should name stale automation-dispatch outcomes explicitly (for example duplicate-dispatch no-op, stale epoch rejection, stale due-tick rejection) so on-call operators can separate healthy idempotent suppression from broken automation admission.

### Script Complexity and Runtime Limits

To prevent Redis from stalling, tick-related scripts are bounded in keys touched and execution time:

- **Key limit** – each script invocation touches at most one lock key, one `pending` key, and a handful of other coordination keys (`timer`, `retry`, `queue`). Scripts that need to touch large key ranges must be split into smaller, bounded operations or moved out of the hot tick path.
- **Runtime limit** – scripts should finish well within tick latency targets (for example < 10‑20 ms). The registry annotates each script with a `max_execution_ms` hint, observability tracks percentiles, and CI flags scripts that routinely hit their budget.
- **No large scans** – `SCAN`, `HSCAN`, or cursor-based iterations are prohibited in tick scripts; maintenance helpers use those commands outside the tick loop with explicit scope and throttling.

Enforcing these limits prevents future scripts from violating hash-slot assumptions or blocking Redis for other regions.

Bulk key-walking is reserved for **offline maintenance tooling**, not tick execution:

- Long-running maintenance tasks that need to inspect many keys or perform future supported cleanup flows (for example, old locks, timers, or mis-shaped coordination keys) should:
  - Live in dedicated maintenance scripts and dev-tools jobs, not in the hot tick/session loop.
  - Use `SCAN` with strict prefix filters, small batch sizes, and explicit rate limiting or sleeps between batches.
  - Operate on well-scoped prefixes (for example, a single `{tenantRegionTag}` or tenant) rather than scanning the entire keyspace.
- Detailed guidance on maintenance scripts and coordination reset lives in the Redis operations and reset documentation; this Lua patterns doc is focused on **hot-path** behavior.

- **Pattern 1 – Lease/lock token validation (guard-then-no-op)**
  - Every post-acquisition mutating script begins by validating the current lease and, where applicable, lock tokens:
    - Read `tick-executor-lease:{tenantRegionTag}` and compare its stored token to the `leaseToken` passed in `ARGV`.
    - For each entity lock key, compare the stored lock token to the expected token in `ARGV`.
  - If any token does not match, the script returns a **non-mutating outcome** such as `"STALE_LEASE"` or `"STALE_LOCK"` and performs **no writes**. Callers interpret this as “retry under the new lease” rather than as partial progress.
  - Region lease **renewal** uses a small, dedicated compare-and-extend helper that follows the same pattern:
    - Inputs:
      - `KEYS[1] = tick-executor-lease:{tenantRegionTag}`
      - `KEYS[2] = tick:{tenantRegionTag}:meta`
      - `ARGV[1] = expectedLeaseToken`
      - `ARGV[2] = expectedRegionEpoch`
      - `ARGV[3] = lease_ttl_ms`
    - Behavior (sketch):
      - Validate `expectedRegionEpoch` as a required supported epoch input, then read the separate current epoch from `KEYS[2]`. Read `KEYS[1]` only for its opaque token. Apply the [canonical result mapping](#canonical-region-lease-and-tick-staging-result-mapping); each failure is non-mutating.
      - If the token and epoch match, extend the TTL via `PEXPIRE` (or `SET ... PX ... XX`) and return `"RENEWED"`; renewal never advances `executorFence` or writes epoch state into the lease value.
      - `"RENEWED"` is Redis-local liveness proof only. It does not authorize staging or effect dispatch until the tick owner completes durable fence installation or revalidation and the required same-token post-install check.
    - Callers treat `"STALE_LEASE"` as loss of leadership for that `<tenantId, gameInstanceId, regionId>` and stop acting as executor, matching the lease semantics described in the Redis architecture document.

- **Pattern 2 – Compare-and-set on `region_epoch` + `tickId` (monotonic guards)**
  - Scripts that touch `tick:{tenantRegionTag}:pending` treat both `region_epoch` and `tickId` as monotonic guards:
    - Inputs include:
      - The separate expected `region_epoch` in `ARGV`; it is not encoded into the opaque lease token associated with `tick-executor-lease:{tenantRegionTag}`.
      - The requested `tickId` for the staged work.
    - The script reads the current epoch/tick metadata from the canonical metadata key:
      - `KEYS` must include `tick:{tenantRegionTag}:meta` (a hash as defined in the Redis architecture doc).
      - The script loads `region_epoch` and `current_tick_id` from that hash.
      - The script also loads `current_tick_state` and refuses to advance to a newer tick while the stored state is non-terminal.
    - Behavior (hot-path tick staging/cleanup):
      - Validate the caller-supplied expected `region_epoch` input and compare it with the separate stored `region_epoch`; apply the [canonical result mapping](#canonical-region-lease-and-tick-staging-result-mapping), and keep the caller fenced on any non-mutating validation or stale result until it re-bootstraps. Ordinary executor handoff changes only `executorFence` and does not bump `region_epoch`.
      - For hot-path tick execution, callers must only invoke staging/cleanup scripts with `requestedTickId` equal to the scheduler’s current tick for that region (as derived from RegionStatus/ledger); under that assumption:
        - If the entire `meta` key is genuinely missing, the caller presents the already-documented owner-authorized scheduler/RegionStatus baseline with `requestedTickId` equal to the durable first-eligible tick, proves recovery is inactive, explicitly proves that the exact environment and deployment are a documented non-reset profile, and supplies durable proof that all prior batches, effects, and commands are evidence-qualified terminal or that no unresolved work exists, the script may initialize `region_epoch`, `current_tick_id = requestedTickId`, and `current_tick_state = STAGED` before staging new effects.
        - If any of that baseline authority, first-eligible-tick guard, recovery-inactive proof, exact non-reset environment/deployment proof, or durable prior-work proof is missing, the script returns non-mutating `INVALID_ARGS` and remains fenced. No alternate caller, baseline, environment, deployment, or recovery state may authorize initialization.
        - If `current_tick_id` is unset while the existing `meta` key contains any other state or metadata, the script returns non-mutating `"INVALID_ARGS"`; it must not repair the record or stage effects, and the region remains fenced.
        - If `current_tick_id == requestedTickId` and `current_tick_state in {STAGED, RESOLVING}`, the script proceeds and treats existing effect entries as already staged (see Pattern 3).
        - If `current_tick_id < requestedTickId` for an ordinary terminal tick (`current_tick_id >= 0`), the script may only advance to the newer tick when the stored `current_tick_state` is terminal (`APPLIED` or `ABANDONED`) and `requestedTickId` is the immediate next scheduler tick for that region.
        - If `current_tick_id > requestedTickId`, or if the stored state for an older tick is non-terminal, the script returns the canonical non-mutating `OUT_OF_DATE_TICK` outcome and does not modify state; callers must not attempt to re-stage older ticks through these hot-path scripts and should instead rely on ledger-driven replay/maintenance flows to reconcile older work.
      - Recovery rule:
        - The fenced recovery owner may initialize and verify `tick:{tenantRegionTag}:meta` with `current_tick_id = -1` and `current_tick_state = APPLIED`. This is Redis staging metadata only, remains distinct from durable PostgreSQL `lastCommittedTickId = -1`, and does not grant hot-path recovery authority.
        - After the owner-defined recovery release, the first fenced staging CAS must accept only `requestedTickId = 0` and atomically advance exactly `-1 → 0` and `APPLIED → STAGED`; no other requested tick may treat `-1` as an ordinary terminal prior tick. Subsequent ticks follow the ordinary immediate-next-tick terminal transition.
        - These hot-path scripts are intentionally **not** the mechanism for reconstructing a lost older tick after coordination loss or reset.
        - First implementation replays older work directly from durable tick-batch manifests and ledger rows without re-materializing that old tick into `pending`.
        - Older-tick recovery records `APPLIED` or `ABANDONED` only in the durable ledger/reconciliation state under the older tick's original epoch and persisted mutation `effect_id`; `root_effect_id` remains separately retained as lineage and reconciliation context. It must not overwrite or regress `tick:{tenantRegionTag}:meta`. Redis `pending` contents alone are never sufficient evidence that the current epoch scheduler timeline may move on, and tick metadata updates are limited to that current timeline.
        - If FireMUD later introduces a dedicated recovery-restage script, it must be registered as a separate maintenance script category with its own explicit invariants, compatibility mode, and runbook entry; it must not silently reuse the normal tick staging contract.
        - Such a recovery-restage path is not considered specified or implementable until the corresponding maintenance runbook in the Redis operations docs names the entrypoint, scope restrictions, and post-run verification steps.

- **Pattern 3 – Immutable pending-envelope identity and replay (target state; no collision-prone staging)**
- Each target staged member in `pending` carries an immutable envelope whose logical identity is the exact `tick_batch_id` plus the collision-safe participant/target projection: `(tenant_id, game_instance_id, playableStateNamespaceId, regionId, regionEpoch, tickId, mutation EffectId (effect_id), typed_operation, target_aggregate_type, target_aggregate_id)`. `playableStateScope` remains immutable envelope and exact-comparison/readback evidence, but is not a pending-member uniqueness dimension. The envelope also carries the exact immutable request payload/digest needed to resolve one durable ledger row. The enclosing `root_effect_id` is retained as immutable lineage/conflict evidence but is excluded from member uniqueness, so it cannot collapse sibling mutations. Envelope construction must reject a missing, malformed, or ambiguous typed operation or exact target; `effect_key` remains descriptor metadata only and is never the pending member identity or replay authority. Physical encoding may use a hash, set/ZSET member, or another registered representation, but it must preserve this complete logical envelope unchanged. Current Game Session `gamesession:tick:pending:*` entries instead use the narrower command envelope documented by [Tick Execution Flows](./system-architecture-tick-execution-flows.md#implementation-notes); complete Pattern 3 producer, consumer, replay, and focused proof remain an implementation gap.
- Before adding or replaying a staged member, the script compares the complete envelope and bound request payload, including the mutation `effect_id`, typed operation, participant/target projection, and immutable request digest; `root_effect_id` remains lineage/conflict evidence and `effect_key` remains descriptor metadata. An exact full-envelope/request-payload match returns the prior stored staging/replay outcome without creating another member or changing its payload or TTL. Distinct envelopes may share an `effect_key` when their complete identities differ; an exact identity with conflicting immutable envelope or request-payload evidence, including a differing bound `root_effect_id`, is a conflict/fail-closed result and must not overwrite or merge the existing member. Replay uses the mutation `effect_id`/participant identity, never `effect_key` or the enclosing root alone.
  - Missing, malformed, ambiguous, partial, or conflicting envelopes are non-mutating failures. Exact-envelope duplicate handling is local staging idempotency only; domain services still use their participant guards and Game Session still performs durable batch/ledger exact-set validation.

- **Pattern 4 – Queue insertion with uniqueness**
  - When scripts enqueue work (for example timers or retryable actions), they use data structures that naturally deduplicate:
    - ZSET-based queues use `ZADD` with a unique member identifier (effect key or command ID) only when the owning queue contract declares that value to be the complete member identity; this excludes `tick:pending`, which follows Pattern 3's full immutable envelope. Scripts check `ZSCORE` first and only call `ZADD` when the member is not already present.
    - For simple sets of flags or participants, scripts use `SADD` and ignore the return value except for observability; repeated `SADD` calls with the same member are safe no-ops.
  - This ensures that retries or replays do not create duplicate queue entries even when callers re-invoke the script.

- **Pattern 5 – Read/modify/write as a pure function of Redis state**
  - Scripts treat Redis as the single source of truth for coordination state during their execution:
    - They compute new values solely from the current contents of their keys plus the provided arguments.
    - They do not make assumptions about previous in-process computations; if a script is re-run after a crash or timeout, it sees whatever Redis currently holds and recomputes its result accordingly.
  - Combined with domain-level idempotency, this ensures that even if a script is run multiple times around failover, the final coordination state is consistent with the observed domain state.

- **Pattern 6 – Idempotency tests for every script**
  - Each Lua script has unit tests that:
    - Invoke the script once with a given key/value setup and record the resulting keyspace.
    - Invoke it again with the **same** `KEYS`/`ARGV` and assert that:
      - Return values indicate replay/no-op where appropriate.
      - The Redis keyspace is unchanged by the second invocation for all outcomes documented as non-mutating (including no TTL refreshes, counters, or other Redis writes).
  - For scripts that enqueue items, tests also cover the “replay after partial success” case: pre-populate keys to simulate a partially completed first run, then re-invoke the script and confirm it **does not** add duplicate entries or regress state.

New tick-related scripts are expected to adopt these patterns (or motivated variants) and include tests that prove re-invocation safety before they are accepted.

## Worked Example: Simple Lock-Acquire Script

As a concrete illustration, a simplified lock-acquire Lua script follows these patterns:

- **Inputs**
  - `KEYS[1]` – `tick:{tenantRegionTag}:lock:<entityId>`
  - `ARGV[1]` – `lockToken`
  - `ARGV[2]` – `leaseToken`
  - `KEYS[2]` – `tick-executor-lease:{tenantRegionTag}` (optional, when validating lease)

- **Behavior (sketch)**
  1. Read `KEYS[2]` (lease) and verify its token matches `ARGV[2]`; if not, return `"STALE_LEASE"` without writing.
  2. Read `KEYS[1]`:
     - If absent, set `KEYS[1] = ARGV[1]` with TTL `lock_ttl_ms` and return `"ACQUIRED"`.
     - If present and equal to `ARGV[1]`, treat as replay and return `"ALREADY_HELD"` without modifying TTL.
     - If present and different, return `"LOCK_HELD_BY_OTHER"` without modifying the key.

- **Idempotency properties**
  - Re-running the script with the same `KEYS`/`ARGV` after a successful acquire returns `"ALREADY_HELD"` and leaves the key unchanged.
  - Re-running after a failed lease or conflicting lock returns the same status and performs no writes.

Unit tests for this script would:

- Set up a fresh keyspace, call the script once, and assert that:
  - The lock key exists with the expected token and TTL.
  - The return value is `"ACQUIRED"`.
- Call the script again with the same `KEYS`/`ARGV` and assert that:
  - The lock key’s value is unchanged.
  - The TTL has not been extended unexpectedly (unless explicitly designed to refresh).
  - The return value is `"ALREADY_HELD"`.

- Simulate a conflicting holder by setting a different token in `KEYS[1]` and assert that the script returns `"LOCK_HELD_BY_OTHER"` and does not overwrite the existing token.

## Script Rollout Compatibility and Reset Sensitivity

Script changes must be rolled out in a way that respects both AOF replay semantics and the reset model described in `system-architecture-redis-reset-and-recovery.md`:

- **Compatibility levels**
  - `compatible` – purely additive changes (for example, new return fields or additional observability) that preserve the accepted-input set, outcomes, fencing, idempotency, and mutation semantics. Any validation that can reject a previously valid caller or payload requires the versioned/reset path. These may be rolled out without coordination resets as long as callers tolerate older results.
  - `requires_region_reset` / `requires_tenant_reset` / `requires_cluster_reset` – changes that alter key shapes or semantics in ways that cannot be safely mixed with old behavior. These must run alongside the corresponding coordination reset flows and are expected to be rare.
  - If a rollout requires an epoch boundary to avoid mixed old/new semantics, classify it as the corresponding `requires_*_reset` scope and execute the full reset handshake (pause ticks → bump `region_epoch` → reconcile ledger → resume). Do not treat `region_epoch` bumps as a routine rollout mechanism outside this compatibility contract.
- **Registry as the source of truth**
  - The Lua Script Registry records a `compatibility_level` (or equivalent) and `reset_sensitivity` for each script and version.
  - Upgrades that move a script into a stricter compatibility level must be reflected in the registry before rollout, and their expected reset scope must be documented in design docs and runbooks.
- **AOF replay and schemaVersion**
  - `schemaVersion` changes must support every caller and stored-payload version in the evidenced coexistence set; unknown or ambiguous versions, including unproven missing versions, must fail before mutation with `"UNSUPPORTED_SCHEMA_VERSION"` or the equivalent so AOF replay cannot apply effects with mismatched schemas.
  - When a reset-required change is introduced, operators follow the reset runbooks so that any surviving AOF history for old scripts is discarded for the relevant scope rather than replayed under incompatible semantics.

## Target-State Lua Script Registry and CI Expectations (Not Implemented)

The registry, validators, ownership enforcement, generic test harness, and CI checks in this section are target state and are not currently implemented. Once delivered, all coordination-related Lua scripts contribute entries to one aggregated **Lua Script Registry**. The shared Redis-contract foundation owns the registry schema and aggregation; each owning service contributes entries and retains executable Lua for exclusive key families. For each script, the registry records:

- Script identifier and file path.
- Expected `KEYS` and `ARGV` ordering and allowed prefixes (including hash-tag rules).
- Script category (for example, tick lock, timer queue, session CAS) and reset-tolerance assumptions.
- The Redis role the script is allowed to target (for coordination scripts this is strictly `coordination`; they must never reference Cache/Rate-Limit prefixes such as `inventory:*`, `view:*`, `ratelimit:*`, or `automation:queue:*`).
- Reset and coordination-loss metadata:
  - `reset_sensitivity` describing which reset scopes (region, tenant, cluster) must be considered when changing script behavior or key shape.
  - `loss_outcome_class` naming the ADR 0058 work class and its required loss/recovery disposition.
  - `tail_loss_behavior` describing what is expected to happen if the script’s writes are lost or replayed within the measured unreplicated-write exposure (for example “pure lease; safe to lose”, “can enqueue duplicates; relies on domain idempotency”, “must not silently drop without a corresponding ledger row”).
  - Shard-locality metadata for multi-key scripts, including whether all `KEYS` must share the same `{tenantRegionTag}`, `{tenantInstanceTag}`, `{tenantGameplayTag}`, or fixed `{gateway-connect-token-replay-v1}` hash tag and slot.

The registry descriptors are sufficient to **drive a generic test harness** over owner-local or genuinely shared sources: any coordination script must be invokable in isolation using the registry metadata (script identifier, expected `KEYS`/`ARGV`, and allowed prefixes). Callers must not hard-code key names or slots that diverge from their owner descriptor.

CI enforces the following invariants for registered scripts:

- Every Lua file under the coordination scripting path has a corresponding registry entry; unregistered scripts fail CI.
- Scripts pass determinism checks (no RNG and no `TIME` outside the refusal-only cutoff guard) and are covered by idempotency tests similar to the patterns in this document.
- Registry metadata is validated against tests so that `KEYS`/`ARGV` expectations stay in sync with callers.
- Registry entries for coordination scripts are rejected if:
  - They declare a Redis role other than `coordination`, or
  - They reference prefixes that belong to Cache/Rate-Limit Redis, or
  - They omit required `reset_sensitivity`, `loss_outcome_class`, or `tail_loss_behavior` metadata.
- For scripts that declare shard-local multi-key behavior, CI verifies that:
  - All declared `KEYS` resolve to one slot. Ordinary shapes share one declared hash tag (for example `{tenantRegionTag}` or the fixed `{gateway-connect-token-replay-v1}`). The sole full-key-anchor exception is the Account owner-local `account-tenant-creation-admission.v1` descriptor: exactly two keys in order, `tokenRecord` (`session:auth:token:`, `FULL_KEY_ANCHOR`) and `creationReceipt` (`session:auth:creation-admission:`, `EXACT_FULL_KEY_ANCHOR_TAG`), with the second key's sole nonempty tag equal to the complete bytes of the first untagged key. No other full-key-anchor or arbitrary mixed-tag shape is admitted; and
  - No script attempts cross-slot operations under the `coordination` role.

## Call-Side Time and Randomness Contract

Determinism requirements forbid randomness inside Lua and allow Redis `TIME` only for the refusal-only cutoff guard above. Callers must:

- Generate any required timestamps or random tokens in application code and pass them via `ARGV`.
- Treat those values as **stable inputs** to an exact retry of the same invocation and identity: reuse its `ARGV`. A separately authorized fresh handoff preparation is a new invocation with its own nonce, not a retry that can replace the old identity. Redis effects replication applies the already generated writes.
- Avoid embedding current time or random suffixes in Redis key names from inside Lua; any such keys must be constructed by callers and passed in through `KEYS`.
- For timer scripts, pass `now_ms` (or equivalent) via `ARGV` and treat it as the sole time source for comparisons; scripts must not invoke Redis `TIME`.
- For retry scripts, pass tick-timeline inputs (for example `current_tick_id`, `next_eligible_tick_id`, and expected `region_epoch`) via `ARGV`; retry eligibility is based on tick IDs rather than wall-clock time.

CI and code review treat violations of this contract (for example, using `TIME` to select a write or synthesizing random IDs in Lua) as blocking issues.

## Related Documentation

- [System Architecture: Redis](./system-architecture-redis.md)
- [System Architecture: Redis Cache & Rate Limiting](./system-architecture-redis-cache.md)
- [Tick System and Runtime Design](./system-architecture-ticks.md)
- [Transaction Strategies](./system-architecture-transactions.md)
