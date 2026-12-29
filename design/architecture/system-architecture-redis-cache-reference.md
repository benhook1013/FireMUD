# FireMUD System Architecture: Redis Cache & Rate Limiting Reference

This companion document holds the reference-heavy material for Redis cache and rate limiting. The parent policy doc covers cache ownership, invalidation rules, consistency expectations, and canonical cache policy.

## Implementation Status

The `room:*` Class A cache contract below is target-state only. It is not a current correctness path until World Management has an opaque room component version and a proven invalidation path. Namespace-backed `inventory:*` and explicitly instance-scoped `inventory:room-ground:*` cache adoption is likewise target-state; current readers remain authoritative until Entity Management's owner-version/event validation is proven. Current readers must not substitute `worldSnapshotId` or `roomDynamicVersion` for that component version; they must use authoritative reads when the target validation contract is unavailable. A cache-embedded version, TTL, or invalidation event alone is not currentness proof. The current Game Session `ratelimit:<sessionId>` key is likewise a legacy implementation: `SessionRateLimiterImpl` writes it through the role-qualified Cache/Rate-Limit client (`@CacheRedis`), with a one-second window/TTL. The source wiring selects the Cache/Rate-Limit endpoint; deployed endpoint/keyspace and ACL enforcement proof remain incomplete. It must be registered as current legacy state, its writer stopped, and its maximum one-second TTL allowed to elapse with an empty-key readback before unversioned target rate-limit helpers consume the shared family; an adopter that cannot prove that drain must use a distinct versioned prefix. The current Game Session `lookcache:<tenantId>:<legacySessionOrInstanceId>` writer is also legacy implementation drift: it is disposable and non-authoritative, but its incomplete scope and ten-minute TTL cannot satisfy target causal room-read semantics. Current composition remains authoritative/uncached until the target `view:room-look:*` contract is proven. The future reader, invalidation, and version-advance rules below remain normative.

The current Automation implementation also emits `automation:test:quota:*`, `automation:test:capacity:*`, and `automation:readiness:capacity:*` families. They are named in the catalog below as Cache/Rate-Limit, Class B, reset-tolerant projections. Current readiness and dry-run capacity counter/lease reservations pass two keys with one shared tenant or fixed-family hash tag to each Lua invocation, so each pair occupies one Redis Cluster slot and is not inherently `CROSSSLOT`. Central ownership registration, canonical key encoding, durable charge/admission, reset, retention, and idempotent lease-accounting proof remain incomplete; the same-slot shape alone does not establish a supported clustered workload. The current Game Session `IpConnectionLimiter` has a distinct live limitation: registration passes the untagged `ipconn:<address>` and `sessionip:<sessionId>` keys to one Lua invocation, which can return `CROSSSLOT` when those keys hash to different Redis Cluster slots; this is in addition to the raw-address/privacy drift. The target must follow ADR 0087's one-mutation/one-opaque-subject-bucket boundary, with session lifecycle correlation kept outside any exact cross-key atomicity requirement; no final reverse-index shape is assumed here. Destructive resets additionally require the external, generation-bound [Cache deployment maintenance gate](./system-architecture-redis-operations.md#external-cache-deployment-maintenance-gate), not a fence key stored in the cache being reset.

## Cache Adoption Checklist

When introducing or changing a cache/rate-limit prefix, designs must answer the following questions before implementation and CI should enforce that the answers are reflected in this reference doc and the owning service README as the target state:

- Update the cache prefix catalog and any worked examples first.
- Update the owning service README’s Redis section.
- Note where the cache adoption checklist and canonical examples live for that service.
- Record the prefix pattern, owner, correctness class, Redis role, authoritative version source, invalidation mechanism, TTL range, size budget, metrics, and reset behavior.
- For Class A caches, record the exact authoritative version, fence, or equivalent owner-controlled proof location that readers validate during the operation; a version stored only in the cache payload is insufficient.
- For Class B caches, record the correctness fallback path when authoritative reads are still required.
- Record per-environment TTL expectations (`dev_local`, `hobby_self_hosted`, `production_clustered`) and the reset policy matrix entry.
- Do not treat a prefix as accepted until the owning service docs and observability references are in sync with this reference document.
- Cache/rate-limit prefixes must bind to the Cache/Rate-Limit Redis role only; they must never rely on Coordination Redis.

### Worked Example – Namespace-Backed Inventory Cache (`inventory:<tenantId>:<playableStateNamespaceId>:<containerId>`, Class A)

This example shows a correctness-critical cache owned by Entity Management.

- Prefix (namespace-backed only): `inventory:<tenantId>:<playableStateNamespaceId>:<containerId>`.
- Source of truth: PostgreSQL tables for entities, items, and containment.
- Version source: the container’s authoritative `version` or `lastModified` field exposed by Entity Management.
- Cache payload: `containerId`, `tenantId`, the version field, and the item records required for hot reads.
- Read path: the owning service obtains the current authoritative version/fence, compares the complete cache scope and payload version during the operation, and rebuilds from PostgreSQL if the entry is missing, stale, wrong-scope, or unverifiable.
- Invalidation: item/container change events delete or refresh the affected key.
- Write discipline: when populating or refreshing the cache, write the value and TTL atomically (single command or script) so partially refreshed entries are never visible.
- Reset behavior: caches are reset-tolerant and repopulate lazily after a drop.
- Metrics: hit/miss counters, key-count gauges, and oversize counters.

### Canonical World Management Cache Contracts (`world-dynamic:*` and `room:*`, Class A)

The first supported World Management Class A caches are intentionally narrow and room-scoped. The `room:*` contract is target-state only until its required opaque component version and invalidation path exist.

- `world-dynamic:<tenantId>:room-dynamic:<gameInstanceId>:<roomInstanceId>`
  - Owner: World Management Service.
  - Authoritative source: the room-instance dynamic-state row in World Management PostgreSQL.
  - Required version field: `roomDynamicVersion`.
  - Payload scope: room-local dynamic fields that affect correctness-critical world decisions.
  - Payload exclusions: must not include rendered LOOK text, inventory/container contents, occupant/entity lists, or any data whose authoritative owner is another service.
  - Invalidator of record: World Management write paths that mutate room dynamic state.
- `room:<tenantId>:<gameInstanceId>:<roomInstanceId>`
  - Owner: World Management Service.
  - Authoritative source: World Management’s room snapshot/read model.
  - Required scope, version, and payload fields: the owner-validated `regionId` and `regionEpoch`, plus the exact opaque World-owned room component version (see [Canonical Room Runtime Contract](./system-architecture-overview.md#canonical-room-runtime-contract)), are stored alongside the room snapshot payload.
  - Version-advance rule: the World-owned room component version must advance on both topology-visible changes and any included dynamic-state changes.
  - Payload scope: navigation and visibility metadata needed for correctness-critical reads.
  - Payload exclusions: must not include presentation-only rendered room views, chat/history windows, or inventories/occupant rosters unless an explicit cross-service contract makes them part of the authoritative room snapshot.
  - Invalidator of record: topology-visible publish/activation paths, snapshot-fed dynamic mutations, instance lifecycle transitions that rebuild or retire the room snapshot, and owner region-epoch changes.
  - Refresh discipline: write the room payload, exact owner scope (`regionId`, `regionEpoch`), component version, and TTL atomically; a missing or unverifiable scope/version is an authoritative-read miss and must be rebuilt before serving. A region-epoch change invalidates the prior entry and prevents cross-epoch reuse.
  - Reader contract:
  - Only `world-dynamic:*` and `room:*` may participate in correctness-critical World Management movement, pathfinding, and visibility decisions.
  - Only World Management may consume these Class A entries for correctness-sensitive decisions. It must validate `world-dynamic:*` against the current authoritative `roomDynamicVersion`. A `room:*` entry always requires the exact owner `regionId`/`regionEpoch` scope and opaque World-owned room component version and cannot be validated by `roomDynamicVersion` alone.
  - This `room:*` reader contract is target state only until the required opaque component version and invalidation path exist; current readers must not substitute `worldSnapshotId` or `roomDynamicVersion`.
  - Fall back to authoritative reads if the version cannot be verified.
  - TTL-only world or presentation caches must use distinct prefixes and must not be substituted for these Class A contracts.

### Cache/Rate-Limit Key Catalog

Cache/Rate-Limit Redis hosts prefixes that are not part of the coordination log and may be evicted under pressure. This table is the canonical CI/code-review-enforced registry for non-coordination Redis prefixes: new cache/rate-limit prefixes must be added here, labeled with their role, correctness class, and reset behavior, and reflected in the owning service docs before implementation is accepted.

| Prefix | Role | Correctness Class | Reset Tolerance | Owner / Semantics |
| --- | --- | --- | --- | --- |
| `inventory:<tenantId>:<playableStateNamespaceId>:<containerId>` | Cache | Versioned (Class A) | Reset-tolerant | Entity Management namespace-backed inventory/container aggregates only; the complete scope/version contract remains in the [canonical cache owner](./system-architecture-redis-cache.md#key-naming-and-overwrite-expectations). |
| `inventory:room-ground:<tenantId>:<gameInstanceId>:<roomInstanceId>:<containerId>` | Cache | Versioned (Class A) | Reset-tolerant | Entity Management explicitly instance-scoped S3 synthetic room-ground holder; see the [canonical cache owner](./system-architecture-redis-cache.md#key-naming-and-overwrite-expectations) for complete scope semantics. |
| `character-cache:<tenantId>:<playableStateNamespaceId>:<characterId>` | Cache | Versioned (Class A) | Reset-tolerant | Entity Management cached character graphs for hot reads. |
| `world-dynamic:<tenantId>:room-dynamic:<gameInstanceId>:<roomInstanceId>` | Cache | Versioned (Class A) | Reset-tolerant | World Management room-scoped dynamic-state cache. |
| `room:<tenantId>:<gameInstanceId>:<roomInstanceId>` | Cache | Versioned (Class A) | Reset-tolerant | World Management correctness-critical room snapshot cache; payload stores and validates owner `regionId`/`regionEpoch` with the opaque component version, atomically with refresh/TTL, and invalidates on epoch change. |
| `view:room-look:<tenantId>:<gameInstanceId>:<roomInstanceId>:<sessionId>:<viewerContextHash>:<policyContextHash>:<readFenceHash>` | Cache | TTL-only (Class B) | Reset-tolerant | Target-only Game Session-owned disposable presentation/redraw helper; see the [canonical Class-B contract](./system-architecture-redis-cache.md#canonical-viewroom-look-class-b-contract). Current `ResolveLook` behavior is uncached and no focused proof establishes this prefix. The cache remains non-authoritative and disposable: unavailable or untrusted cache/fence evidence falls back to authoritative uncached `ResolveLook`, and it is never semantic reconnect context, frame/output replay, a transcript archive, or a delivery ledger. |
| `lookcache:<tenantId>:<legacySessionOrInstanceId>` | Cache (current legacy only; target role unapproved) | Legacy disposable projection (not target Class B) | Reset-tolerant for disposable loss | Current Game Session writer only. The ten-minute payload is non-authoritative, but the legacy session/game-instance scope lacks viewer, policy, and causal read-fence identity; a clustered cache reset may delete and verify this family only while the external, generation-bound Cache deployment maintenance gate is held through deletion and verification. Remove/drain this writer or migrate to the exact `view:room-look:*` contract before target helpers consume it; otherwise continue authoritative uncached composition. This prefix is not target Class B authority. |
| `ipconn:<address>` and `sessionip:<sessionId>` | Cache / Rate-Limit (current legacy implementation drift) | Legacy heuristic (not target Class B authority) | Reset-tolerant heuristic loss | Game Session owns the current paired raw-address counter and session reverse-map. Entries use the current connection TTL (`GAME_SESSION_CONN_TTL_SEC`, default 3600 seconds); a reset may temporarily relax or tighten abuse limits and can leave the pair incomplete, but must not be treated as durable authority. Current registration passes both untagged keys to one Lua invocation, which can return `CROSSSLOT` on Redis Cluster when the keys hash to different slots; this is in addition to the raw-address/privacy defect covered by ADR 0087. The target must use one mutation on one opaque subject bucket and keep session lifecycle correlation outside exact cross-key atomicity; no final reverse-index shape is assumed here. |
| `screenbuffer:<tenantId>:<gameInstanceId>:<characterId>` | Cache | TTL-only (Class B) | Reset-tolerant | Current Game Session disposable hot-cache prefix for durable semantic reconnect context; PostgreSQL `resume_transcript_entry` rows remain authoritative. This prefix is distinct from `view:room-look:*` and never serves as semantic authority. Current keying is `gameInstanceId`-based; target reconnect scope is `{tenantId, playableStateNamespaceId, characterId}` under ADR 0134, so namespace-key migration and complete reconnect-envelope/generation proof remain implementation gaps. The row records prefix semantics, not current endpoint/role wiring. |
| `chat:say:<tenantId>:<senderAccountId>`, `chat:whisper:<tenantId>:<playableStateNamespaceId>:<characterId>`, `chat:tell:<tenantId>:<conversationId>`, `chat:guild:<tenantId>:<guildId>`, `chat:city:<tenantId>:<cityId>`, `chat:account:<tenantId>:<accountId>` | Cache | TTL-only (Class B) | Reset-tolerant | Social & Groups short-lived chat projections; current `SAY` is sender-account scoped. Any future gameplay-SAY projection must publish its exact recipient/view scope and original-view contract rather than infer it from a bare character ID. See the [canonical `chat:whisper` Class-B contract](#canonical-social--groups-chatwhisper-class-b-contract). |
| `chat:whisper:<tenantId>:<accountId>` | Cache | TTL-only (Class B) | Reset-tolerant | Legacy `ChatService` account-keyed whisper implementation-drift prefix (`chat:whisper:%d:%d`); it does not provide the target playable-state/character scope and remains a reset-tolerant disposable projection during migration. |
| `automation:queue:{tenantInstanceTag}:*` | Cache / Rate-Limit | TTL-only (target Class B; current reset/rebuild unavailable) | **Current queue reset/recovery is unavailable and must fail closed**; the implementation's rebuild query selects only `PENDING_EVALUATION`, but it lacks owner/CAS reconciliation and cannot establish a safe disposition for existing `EVALUATING` rows, so this projection must not be flushed, rebuilt, or resumed as a supported current operation. Once the owner-reconciled target path is implemented and proven, it may be reset and rebuilt from durable work. | Automation & Scripting derived work-item pointers; PostgreSQL remains authoritative. See the [Automation & Scripting runtime/data owner contract](./microservices/automation-scripting-service/runtime-and-data.md#redis-roles-and-prefixes) and [API implementation status](./microservices/automation-scripting-service/api-contracts.md#implementation-status). The current queue implementation has no per-list TTL/trim or declared key-count/payload-size envelope; those are adoption/proof gaps, not implied bounds. |
| `automation:quota:<tenantId>:*`, `automation:tenant-budget:<tenantId>:tier:<tier>`, `automation:test:quota:<tenantId>:script:<scriptId>:tenant`, `automation:test:quota:<tenantId>:script:<scriptId>:principal:<principalKey>`, `automation:test:capacity:{<tenant-id>}:*`, `automation:test:capacity:{automation-test-capacity}:cluster*`, `automation:readiness:capacity:{<tenant-id>}:*`, `automation:readiness:capacity:{automation-readiness-capacity}:cluster*` | Cache / Rate-Limit | TTL-only (Class B) | Reset-tolerant | Automation & Scripting per-script quota and tenant-budget counters, one-minute dry-run/test tenant/principal quota counters, exact tenantless cluster capacity counters paired with tenant/work-scoped leases, and bounded tenant/cluster `PUBLISH_READINESS` capacity reservations. Capacity counter/lease pairs share the documented hash tag (`{<tenant-id>}` for tenant-scoped pairs and fixed family tags for cluster pairs) so their Lua operations remain in one Redis Cluster slot. The owner settings and capacity bounds are defined in the [Automation service configuration](./microservices/automation-scripting-service/configuration.md#service-specific-variables); the implementation uses one-minute counter windows and ten-minute capacity-lease TTLs. The counters/leases are disposable Cache/Rate-Limit projections, not Coordination Redis state, and are not rebuilt from Redis after reset. The catalog currently has no per-prefix key-count or serialized-payload envelope for these families; do not infer one from the concurrency limits until the owner declares and proves it. Durable trigger/work-item/readiness state and execution correctness remain in PostgreSQL and the owning service. |
| `ratelimit:<tenantId>:<subjectHash>:<timeWindow>` | Cache / Rate-Limit | TTL-only (Class B) | Reset-tolerant | Spring Cloud Gateway and other edge/credential rate-limit buckets. Each individual subject has one opaque stable hash; no modulo collision pool or request-derived shard is used. Reset-induced heuristic shifts are acceptable, while hard authority remains outside evictable Redis. |
| `ratelimit:account-credential:v1:*` | Cache / Rate-Limit | TTL-only (Class B) | Reset-tolerant heuristic loss | Account-global source/candidate and separate coarse pressure buckets. See the [owning contract](./system-architecture-redis-cache.md#account-global-credential-subjects) for exact privacy, single-key admission, fixed expiry, memory/refusal and standalone limits. Declared target `account_cache_app` ownership is not a deployed credential/ACL grant or production activation. |
| `ratelimit:<sessionId>` | Cache / Rate-Limit (current legacy) | Legacy heuristic (not target Class B authority) | Reset-tolerant heuristic loss | Game Session's live `SessionRateLimiterImpl` command limiter. It uses the Cache/Rate-Limit client; the one-second counter/TTL is disposable and loss may relax or tighten heuristic limits. Cache-only writer registration and ACL proof do not make the legacy arity compatible with target helpers. Before any unversioned target `ratelimit:*` helper is enabled, stop the legacy writer, allow the maximum one-second TTL to elapse, and prove empty-key readback; an adopter that cannot prove that drain must use a distinct versioned prefix. |

The current `automation:queue:{tenantInstanceTag}:*` implementation is not yet TTL-only: its enqueue and rebuild paths append to Redis lists without `EXPIRE`, `LTRIM`, or another bound. Target adoption requires configuration-backed `SCRIPT_OUTBOX_QUEUE_POINTER_TTL_SECONDS` and `SCRIPT_OUTBOX_QUEUE_MAX_POINTERS_PER_KEY` (exact values remain environment/service settings), applied atomically with every enqueue and rebuild. Truncation or expiry is acceptable only as pointer loss: Automation must re-drive from eligible durable PostgreSQL work-item rows, and reset/rebuild release requires every eligible durable identity to be rematerialized or durably settled. That release also requires the external, generation-bound Cache deployment maintenance gate to remain held through deletion, post-reset verification, and the authorized rebuild/readback; because the current gate and safe rebuild path are unavailable, queue reset/rebuild must fail closed. Until that policy and focused retention, memory-pressure, and rebuild proof exist, this is implementation/proof drift rather than a proven TTL-only cache. Separately, the live `AutomationRedisKeys.tenantInstanceTag` concatenates raw IDs, and `requirePart` rejects only null or blank values; delimiter collisions and braces that alter Redis Cluster hash tags are not prevented. `AutomationQueueServiceImpl` passes persisted identity fields to the builder during enqueue and rebuild, and `AutomationQueuePublicationSupport` forwards rows without validating those fields. This remains implementation drift until the shared encoded tuple or canonical UUID-boundary contract is enforced at those paths.

### Canonical Social & Groups `chat:whisper` Class-B Contract

The target gameplay `WHISPER` projection uses the exact recipient scope `{tenantId, playableStateNamespaceId, characterId}` and the key `chat:whisper:<tenantId>:<playableStateNamespaceId>:<characterId>`. It is distinct from account-scoped direct messaging under `chat:account:<tenantId>:<accountId>`. This is a Social & Groups Class-B, TTL-only cache for a short-lived projection. Its authority and owner-specific settings are defined by [ADR 0149](./decisions/adr-0149-communication-type-specific-history-and-retention.md), [Social & Groups Runtime and Data](./microservices/social-groups-service/runtime-and-data.md#redis-role-and-prefixes), and [Social & Groups Configuration](./microservices/social-groups-service/configuration.md#service-specific-variables); the applicable reset behavior is recorded in the [Redis reset policy matrix](./system-architecture-redis-reset-and-recovery.md#reset-policy-matrix-prefix-summary).

The live Social request/DTO/entity/schema and `ChatService` key remain account-keyed as `chat:whisper:<tenantId>:<accountId>`. That is implementation drift and must not serve player-history reads or cache refills that could mix characters or playable-state namespaces belonging to one account. The cross-service proto/DTO/entity/schema/key migration and original-view proof remain tracked gaps; this catalog does not claim that migration is implemented.

- The current service defaults remain a `7200`-second TTL through `FIREMUD_CHAT_WHISPERS_TTL_SECONDS` and a maximum of `50` messages through `FIREMUD_CHAT_WHISPERS_MAX_MESSAGES`. These are implementation settings; the target scope does not change the budgets.
- Redis is a rebuildable, non-authoritative projection. Cache loss, expiry, reset, miss, or unavailable Redis may fall back to authoritative Social/PostgreSQL history or rebuild the window from persisted history only when that communication type promises durable player history; otherwise there is no recovered window. Cache refill never supplies safety or idempotency data and must not change retention, erasure, or recipient disclosure.
- Metrics follow the `chat:*` family contract: `cache.chat_hits_total` and `cache.chat_misses_total` with chat-type labels, plus key-count gauges where available.
- The target reset matrix entry `chat:whisper:<tenantId>:<playableStateNamespaceId>:*` is reset-tolerant: dropping the buffer may create gaps or a non-contiguous transient Redis projection for the affected namespace. Reads for a communication type that promises durable player history use or fall back to authoritative Social/PostgreSQL history, so reset/TTL loss does not create a durable-history entitlement gap. The live account-keyed prefix remains an implementation migration gap.
- Current focused proof is limited to `ChatServiceImplTest.whisperCachesSeparatelyFromTell` in [ChatServiceImplTest](../../services/social-groups-service/src/test/java/unit/net/firedevops/firemud/socialgroups/service/impl/ChatServiceImplTest.java), which checks the live account-keyed write, TTL assignment, and separation from `TELL`. No regression currently proves actual TTL expiry, target-scope recomputation, Redis reset loss, or authoritative-history fallback. Those missing signals, together with the scope migration above, keep the target prefix from being implementation-ready.
- Environment-specific adoption remains an explicit gap: no `dev_local`, `hobby_self_hosted`, or `production_clustered` override values or environment-specific reset evidence are currently declared. Do not infer or invent those values; this prefix must remain an adoption gap until the owning service configuration, observability references, and reset evidence define them.

CI and code review checks are expected to:

- Fail when new cache/rate-limit prefixes are introduced without being registered in this catalog.
- Ensure automation and cache tooling bind these prefixes to the Cache/Rate-Limit Redis role, not Coordination Redis.
- Preserve the contract that `automation:queue:*` and related automation caches remain best-effort buffers rather than authoritative logs.

### Cache Invalidation Policy Table

| Prefix / Aggregate | Example Key | Policy | Notes |
| --- | --- | --- | --- |
| Namespace-backed inventory/container views | `inventory:<tenantId>:<playableStateNamespaceId>:<containerId>` | Versioned | Entity Management validates the container or aggregate `version`/`lastModified` field in PostgreSQL; namespace-backed scope only. |
| Instance-scoped room-ground containers | `inventory:room-ground:<tenantId>:<gameInstanceId>:<roomInstanceId>:<containerId>` | Versioned | Entity Management validates the authoritative holder version and invalidates on holder/item changes; reset-tolerant and complete instance scope follow the [canonical cache owner](./system-architecture-redis-cache.md#key-naming-and-overwrite-expectations). |
| Character graphs | `character-cache:<tenantId>:<playableStateNamespaceId>:<characterId>` | Versioned | Backed by character graph rows with explicit versioning. |
| Dynamic world aggregates | `world-dynamic:<tenantId>:room-dynamic:<gameInstanceId>:<roomInstanceId>` | Versioned | Backed by authoritative room-instance dynamic-state rows with `roomDynamicVersion`; invalidated on dynamic-state writes and relevant instance lifecycle changes. |
| Room topology snapshots | `room:<tenantId>:<gameInstanceId>:<roomInstanceId>` | Versioned | Target-only cached room snapshots carry owner `regionId`/`regionEpoch` alongside the opaque World-owned component version; refresh/TTL is atomic, epoch changes invalidate, and current readers use authoritative reads when scope/version proof is unavailable. |
| Room LOOK views | `view:room-look:<tenantId>:<gameInstanceId>:<roomInstanceId>:<sessionId>:<viewerContextHash>:<policyContextHash>:<readFenceHash>` | TTL-only | See the [canonical Class-B contract](./system-architecture-redis-cache.md#canonical-viewroom-look-class-b-contract): target-only Game Session ownership, complete read-fence keying and unavailable-fence fallback, at most 5-second TTL, 32 KiB payload, four live variants per admitted session, exact-context invalidation, and uncached authoritative `ResolveLook` fallback. |
| Short-lived chat buffers | `chat:say:<tenantId>:<senderAccountId>`, `chat:whisper:<tenantId>:<playableStateNamespaceId>:<characterId>`, `chat:guild:<tenantId>:<guildId>`, `chat:city:<tenantId>:<cityId>`, etc. | TTL-only | Rolling windows of recent messages with fixed-size buffers; current `SAY` uses a sender-account projection, while any future gameplay-SAY recipient/view projection must publish its exact scope and original-view contract. Target gameplay `chat:whisper` follows the [canonical Class-B contract](#canonical-social--groups-chatwhisper-class-b-contract), while the live Social request/DTO/entity/schema/key remains account-keyed as the documented migration gap. |

### Cache Size and Complexity Budgets

- Each cache prefix should document an expected key-count envelope per tenant, not just a generic “bounded” claim.
- Lists, sets, or sorted sets must declare a maximum length and enforce it via trimming or eviction logic.
- Serialized payloads should stay within a predictable size envelope, typically in the “tens of kilobytes” range rather than unbounded blob storage.
- Rate-limit prefixes should document a modest per-tenant active-subject-key envelope across all live time windows so profiling can catch runaway cardinality without using collision pools.

### Recommended Cache Metrics by Prefix Family

- `inventory:*` (including `inventory:room-ground:*`) - hit/miss counters plus optional key-count and oversize counters.
- `character-cache:*` - hit/miss counters plus optional key-count gauges.
- `world-dynamic:*` / `room:*` - hit/miss counters plus key-count gauges where available.
- `view:room-look:*` - hit/miss, recompute, write-skip reason, oversize, active-key/variant-budget, and Redis-failure metrics as specified by the [canonical Class-B contract](./system-architecture-redis-cache.md#canonical-viewroom-look-class-b-contract).
- `chat:*` - hit/miss counters plus chat-type gauges where helpful.
- `automation:queue:*` / `automation:quota:*` / `automation:tenant-budget:*` / `automation:test:quota:*` / `automation:test:capacity:*` / `automation:readiness:capacity:*` - queue, quota, and bounded-capacity counters or leases; service metrics should make best-effort loss, expiry, and any durable re-admission/reconciliation visible across tenant and cluster variants.
- Prefix tags should stay consistent across services so dashboards can reason about cache behavior by aggregate family rather than by one-off metric names.

### Future Work / TODO

- Keep `inventory:*` (including `inventory:room-ground:*`) and `character-cache:*` definitions in sync with Entity Management.
- Keep `world-dynamic:*` and `room:*` definitions in sync with World Management.
- Update owning service docs with cache class, TTL strategy, reset tolerance, and example key shapes.

### Testing Caches

- Class A caches should cover miss-to-populate, version mismatch refresh, event-driven invalidation, and reset repopulation.
- Class B caches should cover TTL expiry, recomputation, and acceptable degradation on cache loss.
- Class A test coverage should explicitly assert the authoritative version field and fallback-read path named in the adoption checklist.
- Class B test coverage should explicitly assert the correctness fallback path for reads that cannot trust cached data.
- New cache prefixes must identify where those tests live and how regressions surface.

### Cache Metrics Catalog

- Emit hit/miss counters with consistent prefix and service labels.
- Add TTL and size histograms where useful.
- Use prefix tags that let dashboards reason about cache health per aggregate family.
- Highlight request paths that couple cache usage and tick identity too closely.

## Related Documentation

- [Redis Cache & Rate Limiting](./system-architecture-redis-cache.md)
- [System Architecture: Redis](./system-architecture-redis.md)
- [FireMUD Redis Lua Patterns](./system-architecture-redis-lua-patterns.md)
- [Tick System and Runtime Design](./system-architecture-ticks.md)
- [Transaction Strategies](./system-architecture-transactions.md)
