# Spring Cloud Gateway Configuration

## Implementation Status

The current Gateway `RequestRateLimiter` derives keys from raw client IP rather than the target versioned opaque subject hash. Canonicalization, shared helper adoption, HMAC key delivery/rotation, privacy and cardinality proof, and legacy-key expiry remain implementation work.

The dedicated TCP Proxy TLS listener and exclusive ADR 0169 trust-profile selection are implemented in Gateway runtime. The #2713 Helm candidate wires the private Gateway ↔ TCP Proxy bridge with the listener Service, credential mounts and environment, TCP Proxy client credential consumption, and exact-port NetworkPolicy. Private bridge live hosted-preview proof remains pending. Controller-owned identity issuance/projection, rotation/readiness, emergency withdrawal evidence, and exact-head hosted peer-handshake proof remain separate incomplete work. Public Telnet TLS and transport-complete/playable hosted proof remain the #2795 delivery slice. Listener TLS material is loaded at startup and watched for coherent certificate/key/CA renewal. New handshakes select the replacement context; an unhealthy reload refuses new gameplay traffic and readiness while retaining the last valid context. This does not establish hosted rotation proof, and emergency withdrawal still requires deployment-controller proof that every old pod and established bridge was forcibly terminated.

## Configuration Sources

Spring Cloud Gateway reads its configuration from a small set of sources. The full environment variable catalog and deployment-wide patterns live in [Environment Variables & Secrets Management](../../infrastructure/environment-and-secrets.md).

| Source | Purpose | Authority |
| --- | --- | --- |
| `application.yml` | Base Spring profile configuration such as ports, gRPC settings, and default filters like `RequestRateLimiter` and `Retry`. | Service-local; environment variable mapping lives in Env & Secrets. |
| `routes.yml` | Target canonical baseline route definitions for HTTP and WebSocket paths and backend URIs, parameterized by environment variables for upstream targets. | Target service-local baseline. Current code still owns routes in `CanonicalGatewayRoutesConfiguration`; the resource and `spring.config.import` are not implemented. |
| `FIREMUD_SERVICES_*` | Service discovery overrides for backend targets reached from the gateway. | See [Service Discovery](../../infrastructure/environment-and-secrets.md#service-discovery). |
| `FIREMUD_REDIS_COORD_HOST` / `FIREMUD_REDIS_COORD_PORT` | Coordination Redis endpoint used by the target Gateway replay/deny/readiness client. | See [Redis Connection](../../infrastructure/environment-and-secrets.md#redis-connection). The current generic client does not consume this binding and remains migration drift. |
| `FIREMUD_GATEWAY_REPLAY_DOMAIN` | **Target non-secret replay-domain pin.** Must equal exactly `gateway-connect-token-replay-v1`; Gateway startup, target key helpers, ACL/prefix declarations, migration/reset tooling, and preflight use this value to produce the fixed `{gateway-connect-token-replay-v1}` hash tag. | Target-only; current Gateway configuration/helper does not consume it. |
| `FIREMUD_REDIS_CACHE_HOST` / `FIREMUD_REDIS_CACHE_PORT` | Cache/Rate-Limit Redis endpoint used by the gateway `RequestRateLimiter` filter. | See [Redis Connection](../../infrastructure/environment-and-secrets.md#redis-connection). |
| `firemud.gateway.header-trust.*` | Header-trust and canonicalization configuration enforced by `HeaderTrustFilter` for public ingress versus trusted proxy sources. | Service-local gateway trust boundary; behavior must stay aligned with [Gateway Architecture](../../system-architecture-gateway.md#header-trust-model). |
| `FIREMUD_GATEWAY_TCP_PROXY_TLS_*` / `FIREMUD_GATEWAY_TCP_PROXY_TRUST_*` | Dedicated internal TLS listener material, environment classification, and the one selected TCP Proxy trust profile. | Service-local implementation of [ADR 0169](../../decisions/adr-0169-exclusive-environment-bound-tcp-proxy-trust.md); exact variables are listed below. |
| `FIREMUD_GATEWAY_GAMEPLAY_BRIDGE_AUTHENTICATED_UPSTREAM_URL` and `FIREMUD_GATEWAY_GAMEPLAY_BRIDGE_TLS_*_PATH` | Dedicated verified-origin `wss` client for authenticated TCP gameplay receiving. | See the [environment and secrets catalog](../../infrastructure/environment-and-secrets-catalog.md#authenticated-tcp-gameplay-bridge); custody and trust rules belong to [Security Architecture](../../system-architecture-security.md#authenticated-tcp-gateway-to-game-session-receiving). |
| `firemud.gateway.backendUnavailableGraceMs` / `firemud.gateway.backendUnavailableRecoverySuccessCount` | Target gameplay-route backend-unavailable elapsed-time cutoff and recovery hysteresis knobs. The grace value must be positive and no greater than ADR 0013's 30,000 ms hard cutoff; ordinary qualifying recovery targets 10 seconds. | Not implemented in the current bound properties or bridge. Canonical behavior lives in [Gateway Architecture](../../system-architecture-gateway.md#backend-unavailable-grace-window), [Reconnection Strategy](../../system-architecture-reconnection.md#backend-unavailable-scenarios), and [ADR 0013](../../decisions/adr-0013-bounded-invisible-non-edge-restart-recovery.md). |
| `FIREMUD_GRPC_CERT_CHAIN_PATH`, `FIREMUD_GRPC_PRIVATE_KEY_PATH`, `FIREMUD_GRPC_CA_CERT_PATH` | TLS certificate and key paths for the gateway internal gRPC management plane. | See [gRPC TLS Certificates](../../infrastructure/environment-and-secrets.md#grpc-tls-certificates). |
| `OTEL_ENDPOINT` | OpenTelemetry collector endpoint for traces. | See [Observability](../../infrastructure/environment-and-secrets.md#observability). |

For the TCP Proxy -> Gateway WebSocket mTLS hop, the TCP Proxy client identity and trust bundle use `FIREMUD_GATEWAY_WS_*` variables on the TCP Proxy side, while the gateway listener certificate and trusted client CA are configured on the gateway TLS listener surface as described in [Gateway Architecture](../../system-architecture-gateway.md#tls-termination-for-gateway) and [Protocol Bridging](../../system-architecture-protocol-bridging.md#websocket-bridge-configuration). Do not treat `FIREMUD_GRPC_*` as the authoritative configuration for that WebSocket listener. Gateway HTTP management tooling separately uses `FIREMUD_GATEWAY_HTTP_CLIENT_CERT_CHAIN_PATH`, `FIREMUD_GATEWAY_HTTP_CLIENT_PRIVATE_KEY_PATH`, and `FIREMUD_GATEWAY_HTTP_CA_CERT_PATH` as documented in the [environment and secrets catalog](../../infrastructure/environment-and-secrets-catalog.md#gateway-http-management-plane-tls-target-state); these files and identities are not interchangeable with gRPC or WebSocket credentials.

### Hosted preview trusted configuration

The trusted default-branch workflow treats the hosted preview Gateway configuration as an exact contract. The rendered `firemud-config` must match the canonical `previewStack.sharedConfig` values from the trusted Helm values file; only the two source-only MinIO credential entries are removed before the artifact is applied. Unknown, missing, or changed shared configuration is rejected. In particular, Gateway bridge and route URI variables, `SPRING_APPLICATION_JSON`, and `JAVA_TOOL_OPTIONS` are not accepted through the shared ConfigMap.

The hosted artifact validator checks the Gateway Deployment's per-container `env` and `envFrom` against the managed listener, trust, and routing settings. For `previewStack.jvm.javaToolOptions` and `previewStack.jvm.mallocArenaMax`, it accepts both values from the [shared JVM profile](../../infrastructure/deployment-environments.md#pr-preview-environment) or both variables absent from the rendered Deployment. Omitting only one variable, supplying a different value, or adding a configuration reference fails validation. Update the trusted Helm defaults and the validator together when adding a legitimate setting.

The hosted Gateway pod also has default-deny egress. Its only permitted destinations are cluster DNS, the five canonical HTTP route services on TCP/8080 (`account-service`, `game-design-service`, `game-session-service`, `logging-admin-service`, and `social-groups-service`), Game Session on TCP/8444 for the dedicated authenticated mTLS WebSocket receiver at `/ws/game/tcp`, Cache/Rate-Limit Redis on TCP/6379, and the OpenTelemetry collector on TCP/4317. This egress boundary prevents a surviving configuration or runtime override from turning the Gateway into an arbitrary network proxy.

### TCP Proxy TLS listener

`FIREMUD_GATEWAY_TCP_PROXY_TLS_ENABLED=true` enables a second Reactor Netty listener that is distinct from the public `SERVER_PORT`. It exposes only `/ws/game`, `/ws/game/**`, and the readiness/liveness probe paths. The public listener cannot satisfy TCP Proxy trust even when a caller presents a certificate because admission also requires the configured internal local port and TLS peer context.

| Variable | Purpose |
| --- | --- |
| `FIREMUD_GATEWAY_TCP_PROXY_TLS_BIND_ADDRESS` | Internal listener bind address; defaults to `127.0.0.1` for a local-only disabled-by-default listener. Deployments that expose the listener through a Kubernetes Service must explicitly set this to `0.0.0.0`. |
| `FIREMUD_GATEWAY_TCP_PROXY_TLS_PORT` | Dedicated internal listener port; defaults to `8443` and must differ from the public server port. |
| `FIREMUD_GATEWAY_TCP_PROXY_TLS_CERT_CHAIN_PATH` | Filesystem path to the Gateway listener certificate chain. |
| `FIREMUD_GATEWAY_TCP_PROXY_TLS_PRIVATE_KEY_PATH` | Filesystem path to the matching Gateway listener private key. |
| `FIREMUD_GATEWAY_TCP_PROXY_TLS_CLIENT_CA_PATH` | Environment-owned client trust bundle required by every certificate-bound profile and forbidden by `development_cidr`. |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_ENVIRONMENT` | Canonical deployable environment class: `local-dev`, `pr-preview`, `dev-demo-cluster`, `hobby-self-hosted`, `staging`, or `production`. Runtime tests additionally accept `isolated-test` as a test-only trust-policy sentinel, not a canonical deployable class; the exact canonical set is owned by [Deployment Environments](../../infrastructure/deployment-environments.md#canonical-environment-classes). |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_PROFILE` | Exactly one of `production_uri`, `migration_dns`, `breakglass_fingerprint`, or `development_cidr`. |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_URI_SAN` | Exact canonical `spiffe://firemud/ns/<namespace>/sa/tcp-proxy-service` identity for `production_uri`. |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_DNS_SAN` | Exact lowercase ASCII DNS SAN for `migration_dns`. |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_MIGRATION_OWNER` / `FIREMUD_GATEWAY_TCP_PROXY_TRUST_MIGRATION_REASON` / `FIREMUD_GATEWAY_TCP_PROXY_TRUST_MIGRATION_EXPIRES_AT` | Required ownership, reason, and RFC 3339 expiry for `migration_dns`. Profile expiry is a runtime boundary: it is enforced at startup and on every new admission, then terminates the listener and established bridges. It is distinct from emergency withdrawal of an otherwise-unexpired identity. |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_FINGERPRINT_SHA256` | One exact leaf SHA-256 fingerprint for `breakglass_fingerprint`. |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_INCIDENT_REFERENCE` / `FIREMUD_GATEWAY_TCP_PROXY_TRUST_BREAKGLASS_EXPIRES_AT` | Required incident reference and RFC 3339 expiry for `breakglass_fingerprint`. Profile expiry is a runtime boundary: it is enforced at startup and on every new admission, then terminates the listener and established bridges. It is distinct from emergency withdrawal of an otherwise-unexpired identity. |
| `FIREMUD_GATEWAY_TCP_PROXY_TRUST_DEVELOPMENT_CIDR` | The one exact source CIDR for `development_cidr`; that mode still requires TLS but deliberately does not request a client certificate. |

Certificate-bound profiles require a peer certificate that chains to the configured client CA, is currently valid, includes the `clientAuth` extended-key usage, and satisfies only the selected identity predicate. Settings for any inactive profile fail startup. `development_cidr` is accepted only for `local-dev` or `isolated-test` without the Spring `prod` profile. The legacy plaintext test-header mode remains limited to explicit `test`, `dev`, or `local` Spring profiles and cannot coexist with the dedicated listener; it is not a hosted fallback.

An explicit certificate-instance revocation, identity removal, or emergency trust withdrawal of otherwise-unexpired material is a disruptive boundary even with ordinary listener credential renewal. Unlike runtime profile expiry, the deployment controller or authorized control path must terminate every old Gateway pod and its established TCP Proxy bridges even when replacement pods remain unready, so stale in-memory trust cannot continue serving. A rollout request by itself is not proof of withdrawal; completion evidence must show that no old listener process or bridge remains. Ordinary watched credential renewal is not revocation or trust-profile replacement; existing bridges still require that explicit withdrawal boundary.

### Installed TCP gameplay readiness

The Spring property `firemud.gateway.gameplay.bridge.installed-tcp-readiness-enabled` defaults to `false`. When explicitly enabled alongside the dedicated TCP Proxy TLS listener, the listener permits `GET /internal/gameplay/tcp/readiness` and the filter requires the dedicated listener, authenticated peer and no query string. Nonmatching method, query or trust returns HTTP 404. The filter uses the existing authenticated Gateway-to-Game Session mTLS client to check the same path on its configured Game Session authority, with a 22-second timeout. It returns HTTP 204 only when that upstream returns 204, the client generation is still current and the TCP Proxy peer still authenticates; missing client, upstream refusal or failure returns HTTP 503. The response is marked `no-store`. Unhealthy listener TLS material also refuses readiness.

This switch is an explicit installed-fixture opt-in, not ordinary gameplay readiness or public first-party admission. The Game Session side must separately supply the authenticated readiness receiver and its installed fixture final-admission and world-selection owners for the exact `dev` namespace. The Gateway and TCP Proxy changes alone do not provide that receiver; without genuine owner qualification the relay remains unavailable. Pair it with the default-off [TCP Proxy protected gameplay readiness property](../tcp-proxy-service/configuration.md#websocket-mtls-to-spring-cloud-gateway) (24-second probe budget), not a generic actuator-health success. The held fixture proof does not authorize ordinary hosted or production admission.

## Route State and Baseline Configuration

- Spring Cloud Gateway is stateless and sits in the DMZ alongside the TCP Proxy Service.
- Target route configuration lives in `routes.yml`, imported by `application.yml` and reloaded on startup. Current code remains Java-owned until that convergence lands.
- **Current hosted-route consequence:** the static Java route catalog exposes only `GET /api/design/ping` and `GET /api/design/templates`, stripping the first two path segments. It has no static asset-upload route; privileged dynamic route APIs can still add in-memory overrides and are not production-safe route authority. Official-hosted asset-upload readiness remains unproved pending the exact Account-owned hosted-terms/currentness gate and its proof.
- The target files define the baseline route set for each environment.
- Explicitly enabled dev/test route APIs may overlay bounded in-memory changes on one disposable runtime; player-facing environments use only the version-controlled baseline and must fail startup if mutation is enabled.
- The default route configuration defines the core service routes required for local Docker Compose environments.

## Redis Role and Prefixes

### Coordination Redis

- The target Gateway replay/deny/readiness client uses the Gateway-owned non-secret `FIREMUD_GATEWAY_REPLAY_DOMAIN` pin, which must equal exactly `gateway-connect-token-replay-v1`; its key/domain representation and reset contract follow the canonical [Redis architecture](../../system-architecture-redis.md), [Redis usage and profiles](../../system-architecture-redis-usage-and-profiles.md), and [Redis reset and recovery](../../system-architecture-redis-reset-and-recovery.md) owner documents and are intentionally not restated here. Target startup and preflight reject any missing, unknown, or mismatched value. Outside the default-off [browser connection](#browser-connection), current `GameplayHandshakeFilter` has no Redis client and neither reads nor writes replay markers: the dedicated public `X-Firemud-Connect-Token` header is rejected as unsupported, a missing cookie returns `CONNECT_TOKEN_MISSING`, and a presented `Firemud-Connect-Token` cookie returns `CONNECT_REPLAY_PROTECTION_UNAVAILABLE`. The gameplay-route readiness indicator reports `OUT_OF_SERVICE` while canonical Account connect-context production, shared replay fencing, and dedicated Gateway signing keys remain unqualified. The legacy untagged replay-marker family is not a current authorization path and cannot authorize a cookie handshake.

### Cache/Rate-Limit Redis

- **Target state:** Spring Cloud Gateway uses Cache/Rate-Limit Redis exclusively for rate limiting and any future gateway-local caches; replay/deny/readiness state never uses this endpoint.
- It connects via `FIREMUD_REDIS_CACHE_HOST` and `FIREMUD_REDIS_CACHE_PORT` as documented in [Redis Connection](../../infrastructure/environment-and-secrets.md#redis-connection) and [Redis Cache & Rate Limiting](../../system-architecture-redis-cache.md).
- Target rate-limit buckets and related keys follow the isolated `ratelimit:<tenantId>:<subjectHash>:<timeWindow>` pattern, canonical subject-hash helper, and explicit loss semantics described in [Rate-Limit Bucket Design](../../system-architecture-redis-cache.md#rate-limit-bucket-design).
- Tenant markers in keys are for isolation and observability only. Limit values and policy decisions remain global and are not derived at Spring Cloud Gateway from tenant identity.
- These rate-limit structures are best-effort TTL-only counters, not durable correctness state.
- Spring Cloud Gateway does not read or write gameplay chat caches (`chat:*`) or other service-owned cache prefixes.

Changes to gateway Redis usage should be reviewed against:

- [Redis Architecture](../../system-architecture-redis.md)
- [Redis Cache & Rate Limiting](../../system-architecture-redis-cache.md)
- [Redis Operations & Migrations](../../system-architecture-redis-operations.md)
- [Redis Design Checklist](../../system-architecture-redis-design-checklist.md)

Any additional gateway-local caches must explicitly declare whether they are strongly validated or best-effort TTL-only and be registered in the Cache/Rate-Limit Redis key catalog.

## Runtime and TLS Invariants

- The HTTP server listens on `SERVER_PORT` (typically `8080`), and the gRPC server listens on port `6565` as configured in `application.yml`.
- **Target-state JWT and presence boundary:** Spring Cloud Gateway does not validate or parse ordinary JWTs for routed gameplay or admin traffic, does not require JWT signing material for those routes, and does not own gameplay login, session, or presence state. Downstream services, especially Game Session, remain responsible for those concerns. The target gameplay-connect exception is `/ws/game/**`: Gateway validates the short-lived connect credential and emits the owner-defined signed downstream context only after the canonical signature, claim, expiry, scope, replay-readiness, and atomic-consume checks. **Current first-party implementation, outside the default-off [browser connection](#browser-connection):** `GameplayHandshakeFilter` does not parse a gameplay-connect credential, sign a context, or consult/consume replay state. It rejects a presented cookie with `CONNECT_REPLAY_PROTECTION_UNAVAILABLE`, and gameplay-route readiness is `OUT_OF_SERVICE` pending canonical Account production, shared replay fencing, and dedicated Gateway signing-key qualification. The separate trusted TCP Proxy admission path remains available under its existing trust profile.
- Admin and other meta/control services validate JWTs themselves. The gateway `JwtAuthFilter` only enforces the presence of an `Authorization` header on protected routes and forwards tokens unchanged.
- External TLS is terminated by the load balancer.
- Ordinary Spring Cloud Gateway backend routes use in-cluster `http://` and `ws://` endpoints under their existing Gateway trust, header-canonicalization, and NetworkPolicy controls; those route exceptions do not establish authenticated TCP receiving authority. That receiver uses a separate verified-origin `wss://` connection to Game Session with the dedicated client identity and trust paths documented in the [environment and secrets catalog](../../infrastructure/environment-and-secrets-catalog.md#authenticated-tcp-gameplay-bridge), under the [Security Architecture](../../system-architecture-security.md#authenticated-tcp-gateway-to-game-session-receiving). Internal service-to-service gRPC traffic uses mTLS as described in the [Security Architecture](../../system-architecture-security.md).
- When internal WebSocket clients such as the TCP Proxy Service connect over `wss://` to `/ws/game/**`, the host used in `GATEWAY_WS_URL` must match a name present in the Gateway certificate SANs so SNI and hostname verification succeed. Using a bare IP or an unrelated hostname causes client-side TLS failure, and those failures should remain visible in TCP Proxy bridge metrics and logs.

## Dependencies

- Internal dependencies:
  - Game Session Service and other backend services via configured ordinary `http://` and `ws://` route targets, which remain explicit in-cluster exceptions.
  - Game Session's authenticated TCP receiver via its dedicated verified-origin `wss://` endpoint and Gateway client mTLS identity; see the [environment and secrets catalog](../../infrastructure/environment-and-secrets-catalog.md#authenticated-tcp-gameplay-bridge) and [Security Architecture](../../system-architecture-security.md#authenticated-tcp-gateway-to-game-session-receiving).
  - TCP Proxy Service, which forwards Telnet traffic into the gateway.
- External dependency:
  - Spring Cloud Gateway infrastructure.

See [Gateway Architecture](../../system-architecture-gateway.md), [Deployment Environments](../../infrastructure/deployment-environments.md), and [Protocol Bridging](../../system-architecture-protocol-bridging.md) for the shared topology.

## Authenticated TCP Receiving

The [Security Architecture](../../system-architecture-security.md#authenticated-tcp-gateway-to-game-session-receiving) owns the dedicated Gateway-to-Game Session mTLS configuration and custody contract. This receiver requires distinct same-namespace workload leaves and a separately reachable internal TLS port; the ordinary HTTP/WebSocket route and shared legacy TLS leaf cannot supply its authority. Public receiving composes only actual protected LOGIN/lobby source owners. Missing source qualification remains unavailable rather than selecting numeric entitlement or legacy credential fallback. See the [player access tracker](../../../project-management/implementation-tracking/player-access-and-session.md) for current proof and missing provider boundaries.

## Ordinary First Walk

In an [ordinary first walk](../../infrastructure/deployment-environments.md#ordinary-first-walk-in-playable-dev), the Gateway adds no port besides the private TCP Proxy listener described above. It refuses to start unless its authenticated upstream is Game Session's `playable-dev` TCP receiver on port 8444, and its private TCP Proxy listener is on with trust profile `production_uri` for exactly the `playable-dev` TCP Proxy. The fixture readiness relay must be off. The private listener then also serves `/actuator/health/firstWalk`, which TCP Proxy polls; the Deployment must use the same path for readiness, because the strict `readiness` group stays down in this mode, and must set `MANAGEMENT_ENDPOINT_HEALTH_SHOWCOMPONENTS=always` or that path answers 404. The public `/ws/game` socket stays closed unless the browser connection below is also switched on.

### Browser Connection

`firemud.first-walk.browser.enabled=true`, set beside `firemud.first-walk.enabled=true` on Gateway, Account and Game Session, opens the public `/ws/game` socket by single-use connect token only, under [ADR 0029](../../decisions/adr-0029-single-use-gameplay-connect-token-carriage.md). It is off by default, exists only in `playable-dev`, and Telnet depends on none of it. Outside this mode every browser connection stays refused.

Gateway uses the same `firemud.services.account-service` endpoint and workload certificate as its public JWKS read. It checks the exact `spiffe://firemud/ns/playable-dev/sa/account-service` identity before sending the [browser sign-in](../account-service/api-contracts.md#browser-sign-in-on-the-first-walk). Gateway applies the existing route rate limit before reading credentials and skips the retry filter and its request body cache. Gateway allows 8 KiB and five seconds for the JSON body, then five seconds including scheduling for one blocking call off the event loop. It makes no retry or HTTP fallback.

The order for one connection is: `POST /api/account/auth/player-bootstrap`, discovery (and JOIN where needed) under `/api/account/auth/bootstrap/`, `POST /api/account/auth/connect-token`, then the `/ws/game` upgrade with the cookie Account set. All tabs of a browser share that cookie, so the page also shows that the token is its own: it offers the WebSocket subprotocols `firemud.play` and then the `requestId` it sent to `connect-token`. Gateway selects `firemud.play`. Gateway checks Origin, cookie, signature, times and that request id, consumes the token once in Coordination Redis, waits for the durability acknowledgement, and only then opens its authenticated upstream connection. The token is spent even if that upgrade then fails. The player then sends `LOGIN` without credentials inside the signed connect context's lifetime (at most 30 seconds), once per token, and `PLAY`, `LOOK` and moves as on Telnet. The context's lifetime is checked when the socket opens and at `LOGIN`; the first `PLAY` may come later, because it checks the realm, the player's access and the token's exact target again. Game Session answers with the same plain text as on Telnet, not with structured envelopes. The external JOIN route opens only while both switches are on.

If the initial world list fails to load, **Retry loading worlds** repeats discovery with the current sign-in. It never resends the password. An expired or revoked sign-in returns the player to the sign-in form.

**Log out** stops reconnects on this page, sends `LOGOUT` on its open socket and closes it. The page starts [Account logout](../account-service/api-contracts.md#browser-logout) and then posts to `/ws/game/connect-token/revoke` with the original connect request ID in `X-CSRF-Token`. Gateway checks the configured Origin and proof, denies a matching live cookie and clears it. An absent cookie succeeds. A different tab's valid cookie fails the proof and stays in place. The bootstrap bearer goes only to Account. The page keeps retry information in memory. Once it sends logout, it needs Account’s confirmation and a successful cookie revoke before it shows “Logged out”. A lost reply, HTTP 503 or HTTP 401 leaves logout unconfirmed even after expiry. The page still tries to clear the cookie on 401. **Retry logout** repeats any unconfirmed Account call with the same bearer and request ID.

Only if the sign-in has already expired before the first logout attempt does the page skip Account. It counts the sign-in lifetime from request dispatch, clears the cookie and waits for any late connect token to expire. This wait allows for the latest possible sign-in issue time at response receipt, plus the sign-in lifetime, 30 seconds for the connect token and five seconds of clock skew.

Account's public JWKS read is Gateway's only source of verification keys. A write whose reply or durability acknowledgement is lost refuses the connection and closes the shared readiness record. If Redis can't be reached for that either, the same Gateway process closes the record before its next operation; until then other Gateway processes, or this one after a restart, may still find it open. [ADR 0029](../../decisions/adr-0029-single-use-gameplay-connect-token-carriage.md) requires the shared record to close at that moment, so this mode does not meet it yet and stays inside `playable-dev`. The gap admits nobody twice. While the same Redis process runs, it still holds any marker it wrote, and every Gateway sees it. A Redis that lost the marker is another process with another run ID, and the consume script refuses every token until a full quarantine under that ID has ended. A token whose marker was never written was refused here, so at most one connection can still come from it, and only within its 30 seconds. An unreachable Redis only refuses while that lasts. A Redis above 90% of its memory limit refuses and also closes the shared record, so the operator must reopen it afterwards; it never evicts a marker. A new or reset Coordination Redis therefore starts closed, and stays closed until the ADR 0029 deadline has passed and the installation operator reopens it.

| Gateway input | Value |
| --- | --- |
| `firemud.first-walk.browser.origins` | The exact allowed browser origins, comma separated |
| `firemud.gateway.replay-domain` | `gateway-connect-token-replay-v1` |
| `firemud.gateway.connect-token-clock-skew-ms`, `firemud.gateway.replay-consume-ack-timeout-ms` | Optional; 5000 and 1000 |
| `gateway-coordination/{username,password,ca.crt}` mount | Redis user `gateway_coord_app` on `redis-coord` port 6380, limited to the `gateway:connect-token:{gateway-connect-token-replay-v1}:*` keys |
| `connect-context-signing/private.pem` mount | RSA key that signs the connect context. Only Gateway may read it; [Game Session](../game-session-service/configuration.md#ordinary-first-walk) mounts the public half |
| Operator listener | `127.0.0.1` on `FirstWalkPorts.GATEWAY_OPERATOR`, operator CA only: read the admission state, and reopen it after a fresh probe |

No install tool supplies these inputs yet, so the switch cannot be turned on in an installed `playable-dev`.
