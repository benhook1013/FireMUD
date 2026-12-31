# Game Session Service Configuration

**Target-state:** Script pin epochs, current pins, and rollout history are durable Game Session state, not configurable defaults. For instance-scoped gameplay/runtime Automation admission, no service-local stale-pin grace period or operator override may authorize work when the authoritative tuple cannot be read. Tenant-readiness `onLoad` remains pre-instance-pin: it carries only candidate `scriptPatchVersion`, omits `gameInstanceId`, runtime scope, and `scriptPinEpoch`, and cannot emit gameplay work or effects. Any future preparation, timeout, or cleanup tuning must preserve exact tuple fencing and must not turn routine script rollback into a full gameplay pause.

## Implementation Status

Live pin/convergence reads now expose the authoritative `{scriptPatchVersion, scriptPinEpoch, controlPlaneRequestId}` observation, and instance-bound Automation admission carries and validates the positive epoch. The current-pin/request-result ledger commits atomically with the owner tuple; complete append-only rollout history, bounded authoritative history readback, complete history fields and focused history proof, complete source/target command identity, and remote final-effect fencing remain implementation/proof gaps. See the [Game Session runtime and tick coordination tracker](../../../project-management/implementation-tracking/game-session-runtime-and-tick-coordination.md#active-gaps).

The StartSession owner-redemption composition is separately conditional and disabled by default at `firemud.start-session-operator-authorization.enabled`. Enabling it requires an explicit `owner-claim-lease`, the workload namespace, the existing database/transaction owners, and configured Account peer/mTLS client material. Missing startup inputs fail composition; enabling this preparation boundary does not launch an instance, activate gameplay, or expose an external operator ingress. The contextual configuration test is not full-service runtime proof.

## Environment Variables

Game Session follows the configuration scheme from [Environment Variables & Secrets Management](../../infrastructure/environment-and-secrets.md). It requires the [PostgreSQL credentials](../../infrastructure/environment-and-secrets.md#postgresql-credentials) and [Redis connection](../../infrastructure/environment-and-secrets.md#redis-connection) variables.

TLS certificates are supplied via [`FIREMUD_GRPC_CERT_CHAIN_PATH`, `FIREMUD_GRPC_PRIVATE_KEY_PATH`, `FIREMUD_GRPC_CA_CERT_PATH`](../../infrastructure/environment-and-secrets.md#grpc-tls-certificates). Peer services can be discovered using variables prefixed `FIREMUD_SERVICES_`. The OpenTelemetry collector endpoint can be overridden via `OTEL_ENDPOINT`.

The authenticated TCP gameplay receiver uses a separate internal TLS listener, disabled by default and distinct from the configured ordinary HTTP port. [Security Architecture](../../system-architecture-security.md#authenticated-tcp-gateway-to-game-session-receiving) owns the mTLS trust and custody contract. The [environment and secrets catalog](../../infrastructure/environment-and-secrets-catalog.md#authenticated-tcp-gameplay-bridge) records the deployed bindings.

| Variable | Purpose | Default |
| -------- | ------- | ------- |
| `GAME_TICK_DURATION_MS` | Tick cadence (`tick_interval_ms`): target interval between ticks for a region | `1000` |
| `GAME_TICK_BUDGET_MS` | Tick work budget (`tick_budget_ms`): soft execution budget for one tick, not the lock TTL; the shared bootstrap derives about `0.8 x GAME_TICK_DURATION_MS`, while `lock_ttl_ms` is resolved and calibrated separately under [ADR 0073](../../decisions/adr-0073-evidence-calibrated-tick-budgets-and-lock-ttls.md) | Derived |
| `GAME_SOLO_TICK_BUDGET_MS` | Execution budget for isolated solo ticks | `500` |
| `GAME_TICK_MAX_COMMANDS` | Max commands staged from the queue each tick | `50` |
| `FIREMUD_SERVICES_GAME_LOGIC_SERVICE` | gRPC endpoint (`host:port`) for Game Logic Service | *(none)* |
| `GAME_LOGIC_READINESS_URL` | Internal Game Logic actuator readiness URL bound to `game.logic.readiness-url`; required explicitly in `prod` | Local: `http://game-logic-service:8080/actuator/health/readiness`; `prod`: empty, unready |
| `FIREMUD_SERVICES_WORLD_MANAGEMENT_SERVICE` | gRPC endpoint (`host:port`) for World Management Service | `world-management-service:6565` |
| `FIREMUD_SERVICES_ENTITY_MANAGEMENT_SERVICE` | gRPC endpoint (`host:port`) for Entity Management Service | `entity-management-service:6565` |
| `FIREMUD_CONFLICT_TTL_SECONDS` | TTL for conflict hotspot tracking in Redis | `300` |
| `FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_ENABLED` | Enables the separate mTLS listener for authenticated TCP gameplay receiving. | `false` (hosted Helm: `true`) |
| `FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_PORT` | Port for the separate listener; must differ from the ordinary HTTP port. | `8444` (hosted Helm: `8444`) |

## FireMUD Settings Domains

The canonical per-key reference for the surfaced pre-`06` platform settings now lives in the generated artifacts below rather than being hand-maintained in this service doc:

- [Platform Settings Reference](../../generated/platform-settings-reference.md)
- [Platform Settings Schema](../../generated/platform-settings-schema.json)

Game Session currently owns the operator-default `firemud.*` layer for these surfaced domains:

- `firemud.presentation`
- `firemud.reconnection`
- `firemud.command-history`
- `firemud.command-capabilities`
- `firemud.movement`
- `firemud.world-topology`

The generated reference carries the current defaults, descriptions, valid values or ranges, scope/owner metadata, hot-reloadability, advanced flags, and example values for those keys.

## Configuration Notes

`GAME_LOGIC_READINESS_URL` is non-secret deployment configuration, separate from the gRPC `host:port`. Kustomize's `firemud-config` and hosted Helm's shared configuration provide the internal URL. An absent production binding leaves readiness false. Accepted URL shape and the required Ping/HTTP conjunction remain owned by [Operations: Readiness and Liveness](./operations.md#readiness-and-liveness).

- Settings distribution follows [ADR 0113](../../decisions/adr-0113-bounded-pull-settings-distribution-with-freshness-classes.md): Game Session consumes revisioned snapshots through a bounded local cache and must retain revision, age, provenance, and degraded/expired state in its effective-settings diagnostics. The current short TTL plus explicit refresh/evict behavior is a local implementation seam; class-specific freshness outcomes and an authoritative fence for restrictive settings remain gaps. No generalized push channel or concrete TTL is implied.
- Environment variables configure PostgreSQL through `DatabaseAutoConfiguration`, and the Coordination and Cache/Rate-Limit Redis connections through the [role clients](../../system-architecture-redis-usage-and-profiles.md#redis-role-clients).
- `.env.sample` contains example values for local development.
- [Deployment Environments](../../infrastructure/deployment-environments.md) remains the canonical source for concrete environment examples and deployment-specific binding expectations.
- The service enforces multi-tenant isolation for protected service-owned tables and Redis keys that carry tenant scope; those Redis keys are prefixed with the tenant value as outlined in [Multi-Tenancy](../../system-architecture-multi-tenancy.md). The current `/actuator/settings/effective` diagnostic read is an explicit authorization exception documented below, not proof of complete cross-tenant isolation.
- Service discovery for downstream gRPC calls uses `ServiceEndpointsProperties` and mTLS identities issued through cert-manager.
- `firemud.presentation`, `firemud.reconnection`, `firemud.command-history`, `firemud.command-capabilities`, `firemud.movement`, and `firemud.world-topology` remain file/env-backed operator defaults.

- Tenant/game overrides for these surfaced domains now come from the shared Game Design settings authority rather than service-local file/env maps.
- The generated per-key schema/reference for those domains is the canonical operator/admin-facing documentation surface; this service doc keeps only the Game Session-specific ownership and runtime notes.
- The current resolved result of that bounded read surface is available for operator/debug inspection at `/actuator/settings/effective`. With a persisted `sessionId` it resolves settings against the stored session scope; without one it can synthesize scope from query parameters such as `tenantId`, `gameInstanceId`, and `bootstrapGameInstanceId`.
- **Current authorization gap:** the endpoint is admitted by the shared HTTP `PRIVILEGED` setting, which accepts a privileged role scoped to any tenant, but its query selectors and persisted `sessionId` are not bound to that role's tenant. This permits a tenant-scoped operator to inspect another tenant's effective settings; existing malformed-input tests do not prove cross-tenant denial. Target configuration keeps global operator access explicit and requires exact scoped-tenant/session binding, target-tenant generation, and `privileged_control` where the global branch applies, with fail-closed negative proof.
- That response now also exposes a first-class `prompt` section, resolved `commandCapabilities`, and the scoped shared `communicationOverrides` view Game Session sees for the same scope, so command availability and the 02.10 communication/prompt neighborhood are inspectable from one session-oriented surface. The fully merged effective `communication` result remains owned by Game Logic at `/actuator/settings/effective/communication`.
- In addition to the raw domain payloads, that response now includes normalized subgroup views for the live room-view/transcript seams plus movement/topology seams so operators can inspect `transcriptRendering`, `reconnectionPolicy`, `reconnectBuffer`, `movementPostMoveView`, `worldTopologyScopeModel`, and `worldTopologyRegionBehavior` directly without reverse-mapping service property classes.
- Reconnection sections retain bounded diagnostics for the current tenant/game-instance resolver and envelope when a persisted override is disregarded because its merged byte bounds are invalid; the next valid layer remains effective. In the target state, `reconnection.buffer` precedence and runtime-replacement inheritance use stable `{tenantId, playableStateNamespaceId}`, not `gameInstanceId`. That stable namespace scope is target-only until the current `gameInstanceId` resolver/envelope and actuator/query diagnostics migrate; current diagnostic inputs remain tenant/game-instance based.
- `firemud.world-topology` now resolves to one canonical effective topology shape in Game Session: any region-capable configuration is normalized to `scopeModel=REGION_AREA_AND_MAP` with `regionsEnabled=true`, and the normalized effective result is what the actuator surface publishes.
- The current precedence inside Game Session is:

`firemud.*` operator defaults, then tenant-scoped persisted overrides from Game Design, then the applicable more-specific persisted override from Game Design. Current ordinary domains and `reconnection.buffer` resolution use game-instance scope. Target `reconnection.buffer` precedence and replacement inheritance use stable `{tenantId, playableStateNamespaceId}` scope so runtime replacement inherits its bounds without copying; that target scope is not current resolver, envelope, or actuator/query behavior until the migration is implemented.

- The bounded shared authority is still not the final centralized effective-settings platform:
  - `common-platform-core` now supplies the shared merged persisted override layer, but Game Session still owns the final merge into its typed operator defaults;
  - operator caps and preset expansion are not applied there yet;
  - invalidation is bounded/local rather than a distributed push model: readers use a short TTL cache plus explicit per-scope refresh/evict semantics;
  - and there is still no generalized config-distribution fabric.

- Bounded semantic reconnect context, including its retention/resource controls, scope, and non-authority semantics, is owned by [Input, Output, and Presentation](../../system-architecture-input-output-and-presentation.md#canonical-resume-context-model) and [ADR 0134](../../decisions/adr-0134-bounded-durable-semantic-reconnect-context.md). This service document links that owner rather than duplicating the full contract. Prompt/status output remains excluded from semantic reconnect context unless a future explicit transcript policy says otherwise.
- The owner documentation records the current implementation/proof gaps for oversized-single-entry handling and namespace/schema-envelope accounting; this service document does not claim strict hard-ceiling enforcement.
- The older internal reconnect-adjacent rendered-room snapshot helper is no longer part of the surfaced settings model and should not be treated as an authoritative `LOOK` cache.

## Authenticated TCP Receiving

The [Security Architecture](../../system-architecture-security.md#authenticated-tcp-gateway-to-game-session-receiving) owns the dedicated Gateway-to-Game Session mTLS configuration and custody contract. This receiver requires distinct same-namespace workload leaves and a separately reachable internal TLS port; the ordinary HTTP/WebSocket route and shared legacy TLS leaf cannot supply its authority. Public receiving composes only actual protected LOGIN/lobby source owners. Missing source qualification remains unavailable rather than selecting numeric entitlement or legacy credential fallback. See the [player access tracker](../../../project-management/implementation-tracking/player-access-and-session.md) for current proof and missing provider boundaries.

`AuthenticatedGameplayRuntimeConfiguration` is separately disabled unless `firemud.game-session.authenticated-gameplay.enabled=true`. When explicitly selected, ordinary dependency injection requires an independently delivered `InitialGameplayLoginRedisBinding`, `InitialGameplayLoginCoordinationQualification`, `AccountAsymmetricJwtVerifier` and `CanonicalPlayerRouteReadService`, together with the receiving owners' SQL, transaction and client dependencies. Missing authority fails startup rather than silently skipping composition based on component-scan order. Neither source opt-in below selects this runtime composition. No deployment enables this selector, and no production external maintenance qualifier exists, so authenticated LOGIN remains unavailable outside the first walk, whose composition below supplies its own.

The admitted teardown owner is a further default-off opt-in. With both that selector and `firemud.game-session.admitted-teardown.enabled=true`, `AdmittedGameplayTeardownConfiguration` registers the [owner](./runtime-and-data.md) that LOGOUT and connection close use, together with its durable sweep, every `firemud.game-session.admitted-teardown.sweep-ms` milliseconds (default `15000`). The ordinary admission composition must supply its SQL, Coordination, script, tenant-tag, issuer and Account sources and the live connections; without them startup fails. No deployment enables it.

Every authenticated direct-text connection, Telnet or browser, is closed with status 1001 `idle_timeout` when it sends no command for 15 minutes while signed in, or for two minutes while signed out, and after ten continuous minutes signed out however much it sends. That ten-minute window starts when the connection opens or loses a successful login, including when a replacement password fails. Further refusals or another `LOGOUT` while signed out leave the deadline unchanged. A connection whose command is still running is left alone. The check runs every `firemud.game-session.idle-connections.sweep-ms` milliseconds (default `15000`). Every command except a no-op counts once for activity and the connection’s allowance, including regional commands such as `LOOK` and `MOVE`. Each connection may send 20 commands at once and then ten a second; one above that is answered `RATE_LIMIT` and not run. After the third refused `LOGIN` in a row the connection gets its answer and is closed with status 1008 `policy_violation`.

The `playable-dev` first-walk PLAY composition watches Account for [changes to served admissions](./runtime-and-data.md#served-admissions-and-their-recheck) over the existing admission lease mTLS channel. It needs no extra switch. Notices wake the checker directly. `firemud.game-session.admitted-sessions.recheck-ms` (default `5000`) is the pause between periodic passes. The 25 and 50 second limits are fixed. Startup rejects a pause of zero or less or more than five seconds. This is nominal design headroom, not a measured or guaranteed window for physical socket closure; the configured pause does not independently bound scheduler delay or transport closure.

Ordinary PLAY is another default-off opt-in. With the authenticated runtime selected and `firemud.game-session.ordinary-first-walk-admission.enabled=true`, `OrdinaryFirstWalkAdmissionConfiguration` registers the ordinary admission owner outside the `installed-play-kind` profile. Startup fails unless the composed `OrdinaryFirstWalkAdmission` is supplied. Only the [ordinary first walk](#ordinary-first-walk) supplies it. That composition accepts only `playable-dev`. It selects the character that Entity already assigned to the player, asks World to place it at the published start room, and takes the issuer, INITIAL barrier and region incarnation from the current first-walk registration. The same composition [settles expired attempts](./runtime-and-data.md#expired-attempts-that-never-reached-final) without a further switch. One instance serves the process, because its region custody holds the only grant of each region.

### Initial LOGIN protected sources

`InitialGameplayLoginProtectedSourcesConfiguration` is disabled unless `firemud.game-session.initial-gameplay-login.protected-sources.enabled=true` is explicitly delivered. It composes only the dedicated initial-context Coordination connection provider and binding over independently delivered inputs. It does not register a public-key source, JWT cache or verifier.

The remaining required properties share the `firemud.game-session.initial-gameplay-login.protected-sources` prefix:

- `coordination.uri` is an independently delivered Secret-backed value with the exact `rediss` scheme, explicit host/port, `gamesession_coord_app` principal, nonempty credential and `/0` database. Query and fragment options are rejected. TLS peer/hostname verification is enabled, and the provider never consumes the ambient Redis factory or its endpoint.
- `coordination.command-timeout-millis` is explicit and between 1 and 60,000 milliseconds.
- `coordination.protected-binding-id` must identify the independently protected deployment binding. Configuration does not attest that identity or create maintenance authority.
- `coordination.profile`, `coordination.required-local-aof-count`, `coordination.required-replica-aof-count` and `coordination.acknowledgement-timeout-millis` select the existing [initial-context acknowledgement policy](../../system-architecture-redis-usage-and-profiles.md#initial-login-context-acknowledgement-policy). Selecting `SINGLE_NODE_NO_FAILOVER` does not qualify the deployment as no-failover.

The owner-local Lettuce provider disables reconnect before opening any binary connection and owns its dedicated client lifecycle. Each initial-context invocation owns its physical connection; the existing helper retains live principal, registered-script, same-connection acknowledgement and readback enforcement. Endpoint/TLS/ACL provisioning and deployment custody remain external prerequisites.

This Redis source opt-in supplies neither a steady-state asymmetric verifier nor `InitialGameplayLoginCoordinationQualification`; the existing authenticated runtime composition requires both. The separately configured steady-state consumer below supplies only the former, while the external maintenance qualification remains unavailable outside the first walk. Account's `GetCurrentReadinessReceiverMetadata` and the Game Session protected readiness identity/JWKS readers belong to finite rotation-readiness operations with complete, unexpired plans. They are not ordinary LOGIN trust sources and are not composed here. The steady-state consumer below obtains Account-owned current publication provenance independently of readiness-plan lifetime under the [JWT verification and rotation contract](../../system-architecture-jwt-and-token-contracts.md#signing-key-rotation-contract-normative). This configuration registers no readiness receiver or gameplay endpoint, provisions no source, and establishes no LOGIN success, protected admission or runtime activation. Detailed current proof and remaining qualification belong to [Player Access and Session](../../../project-management/implementation-tracking/player-access-and-session.md#initial-private-gameplay-login-issuance-source-intake).

### Steady-state Account public-JWKS

`firemud.game-session.account-public-jwks.enabled=true` explicitly composes the private Account read client, protected public projection source, `AccountPublicJwksCache` and `AccountAsymmetricJwtVerifier`. It is disabled by default and independent of the initial-context Redis configuration. `maximum-cache-age-millis` under that prefix is explicit and bounded to 2,000 through 300,000 milliseconds. A lifecycle-owned fixed-delay task refreshes at half that age and stops with the context; outages never renew the cached snapshot's age. The retryable qualified-mount publication-lag boundary is defined in [Steady-State Account Public-JWKS Provenance](./api-contracts.md#steady-state-account-public-jwks-provenance). It installs no mismatched snapshot and never renews cache age or admits an unknown key. Other invalid source or key evidence refuses cached keys until explicit requalification; remembered fingerprints and hard-denied keys retain their existing cache enforcement. A terminal scheduled refresh refusal logs `SOURCE_REJECTED` once at ERROR for that cache lifecycle; temporary unavailability escaping the finite fresh-cache allowance logs `SOURCE_UNAVAILABLE` at WARN and remains retryable. Neither diagnostic includes source evidence or exception details.

Size `maximum-cache-age-millis` to at least twice the expected maximum projection propagation delay, plus margin for scheduling and the two sequential Account source reads. The fixed-delay refresh runs at half that age, so a publication just before refresh may leave only about half the original cache lifetime for convergence. The 300,000 ms upper bound may prevent this sizing for a slower environment; known-key verification then refuses with `SOURCE_UNAVAILABLE` after the original snapshot expires until a stable refresh succeeds. Unknown keys remain unavailable during publication lag even while the old snapshot is fresh.

Enabling this consumer couples Game Session startup to Account availability: both initial source qualification and the initial cache refresh must succeed before the context starts. Each successful source load, including every scheduled refresh, performs two sequential Account reads around protected projection checks. Each Account read checks current owner/publication state and performs at least one Kubernetes principal review, two namespace reads and a ConfigMap read. Size refresh intervals and deployment rollout concurrency for that Account and Kubernetes API load. Cache refreshes share one in-flight source load without holding the cache monitor during I/O; still-fresh known-key lookups and hard-cutover invalidation remain available while it runs, and stale lookups wait for that load rather than using expired keys.

The client requires existing non-plaintext workload certificate/key/CA settings, a valid `firemud.grpc.workload-namespace`, and the Account endpoint from ordinary service discovery. The protected public projection remains fixed at `/var/run/secrets/firemud/jwks/jwks.json`, with the [infrastructure public projection modes and delivery rules](../../infrastructure/environment-and-secrets-overview.md#authentication--jwt). Reads use a finite deadline and response-message limit, attach no bearer token, and verify the exact Account workload URI. Missing or contradictory custody fails closed; the mounted path is not provenance by itself. The [API consequence](./api-contracts.md#steady-state-account-public-jwks-provenance) and [implementation tracker](../../../project-management/implementation-tracking/player-access-and-session.md#initial-private-gameplay-login-issuance-source-intake) distinguish source composition from deployed trust, external maintenance qualification and gameplay activation. No deployment enables this feature in this slice.

## Ordinary First Walk

The [ordinary first walk](../../infrastructure/deployment-environments.md#ordinary-first-walk-in-playable-dev) also needs the mounted `game-session-coordination/` Redis user, `issuer-observer/` and `pod/uid`. It serves the launch reads and the install tool's launch call.

It also serves Entity's roster reads, Account's published realm source and, on `127.0.0.1` for the install tool, the one assignment command. These need no extra setting. The operator CA must have the subject `CN=FireMUD playable-dev installation operator CA` and path length zero.

Letting players in needs its own settings, all together; startup refuses and names what is missing or wrong. With none of the first three switches on, Game Session only launches.

| Setting | Value |
| --- | --- |
| `firemud.game-session.ordinary-first-walk-admission.enabled` | `true` |
| `firemud.game-session.authenticated-gameplay.enabled` | `true` |
| `firemud.game-session.admitted-teardown.enabled` | `true` |
| `firemud.game-session.account-public-jwks.enabled` | `true` |
| `firemud.game-session.account-public-jwks.maximum-cache-age-millis` | `2000` to `300000` |
| `firemud.canonical-gameplay-roster-owner-read.enabled` | `true` |
| `firemud.canonical-game-instance-launch-association-owner-read.enabled` | `true` |
| `firemud.first-walk.coordination-binding-id` | The storage digest of the registered Coordination Redis, `sha256:` and 64 hex digits |
| `firemud.services.account-service` | Its `playable-dev` cluster DNS name on port 6565 |

The [browser connection](../spring-cloud-gateway/configuration.md#browser-connection) additionally needs `firemud.first-walk.browser.enabled=true`, `firemud.gameplay.authenticated-listener.enabled=true` with its port and TLS bundle, and Gateway's public key mounted at `connect-context-verification/public.pem`. Game Session trusts only that key for browser connect contexts.

Turning these switches off also stops the two sweeps that finish what players already started: [expired attempts](./runtime-and-data.md#expired-attempts-that-never-reached-final) and the teardown of ended sessions. Close the public entrance first, leave Game Session running until the query below returns 0, and only then switch PLAY off.

```sql
SELECT (SELECT count(*) FROM game_session_canonical_gameplay_binding_inventory WHERE lifecycle <> 'TERMINAL')
     + (SELECT count(*) FROM game_session_original_new_admitted_logout_intent i
          LEFT JOIN game_session_original_new_admitted_teardown t ON t.logout_id = i.logout_id
         WHERE t.state IS DISTINCT FROM 'RETIRED');
```

What is still open stays open, with its character occupied and its Account usage counted, until PLAY is switched on again.

The generic LOGIN Coordination sources and the pre-v1 gate waivers must stay off, because this mode supplies its own. In first-walk mode the canonical route, roster and decision reads come from the private listeners instead of the generic clients.

LOGIN's Coordination qualification is World's current registration: the fence is the registration revision, and each check reads World, this Pod and the live Redis again. It detects a Redis reset, restore or promotion but cannot hold one off. The install tool must therefore revoke the registration before it touches Coordination Redis.
