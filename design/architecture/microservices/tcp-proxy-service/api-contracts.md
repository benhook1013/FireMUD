# TCP Proxy Service API Contracts

## Target Reconnect Contract

After actual edge loss, the Telnet transport carries the owner-defined `WORLDS` -> credential-bearing `LOGIN` -> authenticated `REALMS` -> conditional `JOIN` -> conditional `CHARS`/character creation when required -> `PLAY` sequence. The proxy may carry the owner-defined conditional `JOIN`, which may create missing or `INACTIVE` public membership only when `allowPublicJoin=true`, a fresh positive applicable entitlement result, and the canonical fresh authority/membership checks all pass; an unavailable or negative gate fails closed with no mutation. `PLAY` requires existing `ACTIVE` membership. The proxy neither decides nor mutates membership. [Authentication](../../system-architecture-authentication.md#direct-text-realms-to-join-scope-normative) owns credential, membership, entitlement, and target-admission policy; [Game Session](../game-session-service/protocols.md) owns command-front-door handling, command acceptance, and gameplay binding. This document records only the transport consequence. The proxy does not replay input, frames, bytes, or MCP traffic onto the new transport. Gateway owns the top-level close taxonomy, and a close reason never proves whether a command committed.

## Implementation Status

Current proxy routing and receiving-service behavior support an abbreviated returning-member `LOGIN` -> `PLAY` path when current membership and character gates pass. Current proxy routing still bootstraps a hidden default and does not enforce `WORLDS` as a prerequisite; Account emits lifecycle state and an independent membership-authority generation, and current text `PLAY` validates them after fresh entitlement evaluation and before later actor/binding checks; see [Game Session protocols](../game-session-service/protocols.md). The proxy does not classify membership lifecycle. `NotifyDisconnect` remains a best-effort advisory signal; the current caller makes one bounded attempt, while the target contract tolerates late or repeated delivery. Its current Game Session receiver returns bounded acknowledgements after read-only metadata checks without suspending shared state or invoking presence effects; [Game Session runtime status](../game-session-service/runtime-and-data.md#reconnection-and-disconnect-handling) records that containment and its remaining binding-fence limits.

## Service Interactions

The proxy does not expose a public client API. Instead it emits a gRPC event for internal coordination:

- **NotifyDisconnect** – a best-effort advisory liveness hint keyed by `{proxyConnectionId, disconnectSequence}`. It can help correlate a Telnet socket closure but does not suspend or resume a gameplay session or resume command queues. The current proxy caller rejects incomplete deduplication identity before the RPC. The Game Session receiver sequence-deduplicates only for complete identity (nonblank `proxyConnectionId` and positive `disconnectSequence`) and performs bounded, read-only metadata checks on the remaining path. It returns `UNAVAILABLE` if an attempted deduplication outcome cannot be established. Its compatibility acknowledgment when deduplication is skipped does not attest that deduplication occurred. It has no shared suspension or presence effects.

Actual current cleanup follows the exact-owned WebSocket close path; when its established Proxy-to-Gateway bridge is lost, the TCP Proxy closes the corresponding Telnet socket. `NotifyDisconnect` neither substitutes for that closure nor authorizes replay of client input or prior outbound frames, bytes, or MCP traffic. The TCP Proxy never replays Telnet input, and connection-local buffers are cleared when the TCP socket closes. Namespace/controller fencing remains a proof gap under [ADR 0132](../../decisions/adr-0132-namespace-scoped-single-character-controller.md); the current bounded single-attempt notification below remains independent of cleanup.

The proxy is an edge component, not the owner of resumable gameplay state or external close translation. One live Telnet socket owns one established inbound TCP Proxy -> Gateway WebSocket bridge. Under [ADR 0013](../../decisions/adr-0013-bounded-invisible-non-edge-restart-recovery.md), Gateway may retain that inbound bridge while replacing or rebinding its distinct outbound Gateway -> Game Session connection; successful bounded rebind is invisible to the Telnet client. If the TCP Proxy -> Gateway bridge itself drops after establishment, the proxy closes the live Telnet socket and never opens a replacement bridge behind it. The proxy preserves no authoritative gameplay state for Gateway's upstream recovery. If safe backend recovery cannot complete within the configured positive `firemud.gateway.backendUnavailableGraceMs` grace window, capped at 30,000 ms, Gateway closes with `backend_unavailable` and the proxy surfaces the corresponding explicit Telnet disconnect rather than keeping an indefinitely stalled TCP session. No input, frame, byte, or MCP replay occurs. Gateway owns the top-level close taxonomy, and a close reason never proves whether a command committed.

The current proxy schedules one asynchronous `NotifyDisconnect` RPC attempt for a connection with ready bootstrap context when its Telnet socket closes. The client applies a fixed 2,000 ms gRPC deadline. It does not retry transport failures or application errors, including `RESOURCE_EXHAUSTED` and `UNAVAILABLE`; ordinary WebSocket/Telnet cleanup and authoritative liveness detection remain independent. The target bounded retry contract is not implemented by this path.

The previously specified target uses `TCP_PROXY_NOTIFY_DISCONNECT_MAX_RETRY_MS` to bound total elapsed retry time after Telnet socket close, with a target default of 5,000 ms. The target uses bounded exponential backoff for transport failures and treats only `RESOURCE_EXHAUSTED` as retryable among application response codes. Beyond that window, independent Game Session liveness detection and Redis timeouts reconcile missing hints. This is the target timing used by the deduplication retention contract, not an active caller setting or a current retry guarantee.

The proxy logs application failures and increments bounded app-error metrics, without inventing high-cardinality codes. More detailed context belongs in logs and traces rather than in the canonical error-code surface.

### `NotifyDisconnect` Error Codes

| Code | Meaning | Retry behaviour |
| --- | --- | --- |
| `OK` | Event accepted and processed successfully. The Game Session implementation may set this explicitly, and the TCP Proxy normalizes responses that omit an `error` field to `OK` so callers always see a concrete code. | Never retried. |
| `INVALID_ARGUMENT` | Request was structurally or semantically invalid. | Permanent contract failure; do not retry. |
| `NOT_FOUND` | Target session or game instance was not found or has already been cleaned up. | Permanent contract failure; do not retry. |
| `PERMISSION_DENIED` | Caller identity is authenticated but not authorized for the target event sink/session scope. | Permanent contract failure; do not retry. |
| `FAILED_PRECONDITION` | Event shape is valid but the target session state cannot accept it right now. | Permanent contract failure for that event; do not retry. |
| `RESOURCE_EXHAUSTED` | Consumer-side capacity guardrail hit while processing disconnect hints. | No retry in the current caller. |
| `UNAVAILABLE` | The receiver could not establish the disconnect deduplication outcome; it stopped before metadata validation or any lifecycle effect. | No retry in the current caller. |

Additional codes may be introduced later, but they must remain few in number and be added here when introduced.

### Correlation and Header Contract

The proxy generates `proxyConnectionId` when the Telnet socket is accepted and uses one stable identifier for the lifetime of that TCP connection. Every initial WebSocket bridge-establishment handshake attempt while that Telnet socket is still alive re-sends the same `proxyConnectionId` as `X-Proxy-Connection-Id`; once a bridge has been established, losing it fails the Telnet session closed rather than starting another handshake behind the live socket.

The human-facing Telnet post-edge path is fresh public `WORLDS` before `LOGIN`, authenticated `REALMS` after `LOGIN`, and target-only conditional `JOIN` for public-production membership. With fresh public-join policy enabled (`allowPublicJoin=true`), missing or `INACTIVE` membership transitions to `ACTIVE` and returns the authoritative snapshot; an existing `ACTIVE` membership returns the exact current snapshot idempotently. With public joining disabled, `JOIN` returns `PUBLIC_PRODUCTION_ADMISSION_DENIED` without mutation. Before target `JOIN` or `PLAY`, the path requires a fresh positive entitlement result in addition to applicable membership, public-policy, and realm-grant evidence; entitlement failure fails closed and must not mutate membership. The path then performs conditional `CHARS`/allowed character creation when no valid selected character is already resolved, and then `PLAY`. The current returning-member compatibility behavior may use the abbreviated `LOGIN` -> `PLAY` path after the receiving service confirms current membership and character gates; it does not replace the target fresh-discovery sequence. Typed `SESSION` lines are no longer part of the Telnet contract.

The proxy may still forward `X-Proxy-Game-Instance-Id` and `X-Proxy-Tenant-Id` when those values come from server-owned defaults or an explicitly selected future transport adapter. It also forwards the coherent server-owned bootstrap routing bundle as `X-World-Slug`, `X-Realm-Slug`, and positive `X-Pointer-Version`; the three routing headers are all present or all absent. This generic metadata is advisory context only and cannot alter authentication, canonical routing, or gameplay-admission authority. Spring Cloud Gateway strips proxy-owned metadata from public ingress, accepts it only on the authenticated TCP Proxy hop, rejects a partial or malformed routing bundle, emits `X-Firemud-Connection-Mode: trusted_tcp_proxy`, and forwards the validated advisory values to Game Session. These headers must never bypass direct credential `LOGIN` + `PLAY`.

Client-IP ownership follows the same pattern: the proxy recovers the real client IP via PROXY protocol on the internal-only listener, sets `X-Proxy-Client-IP` on the authenticated internal bridge, and Gateway canonicalizes that into `X-Client-IP` only after authenticating the proxy identity. Public ingress must never be allowed to set these proxy-owned headers directly.

Game Session must treat `NotifyDisconnect` as strictly advisory and idempotent:

- If a `NotifyDisconnect` arrives after the session has already been rebound to a new socket, the event is ignored for state changes.
- Missing events are tolerated because disconnects are also detected at the Gateway and Game Session layers.
- Duplicate events for the same `{proxyConnectionId, disconnectSequence}` and older `disconnectSequence` values for a given `proxyConnectionId` are handled without side effects.

## Failure Modes and Expectations

- Loss or delay of `NotifyDisconnect` events must never leave players stuck logged in or unable to resume; Game Session is responsible for independently detecting liveness via WebSocket/TCP close and Redis-backed timeouts.
- Late or repeated deliveries must remain harmless and must not change observable gameplay behavior; the current caller makes no retry.
- In practice, losing events at this layer should only slow down session cleanup or metrics accuracy slightly, not introduce new correctness states.

## Logging and Correlation

For operators and developers, `NotifyDisconnect` is designed to be easy to correlate end-to-end:

- The TCP Proxy logs Telnet socket lifecycle events with a stable `proxyConnectionId` field, along with connection-level tags such as `tenantId`, `gameInstanceId` when known, and client IP or `X-Proxy-Client-IP`.
- Spring Cloud Gateway propagates `X-Proxy-Connection-Id` only on authenticated TCP Proxy -> Gateway hops and strips it from public ingress, then produces a canonical `X-Client-IP` header.
- Game Session logs login, resume, takeover, and disconnect-processing events using the same `proxyConnectionId` and `{gameInstanceId, tenantId}` values captured during session binding.
- The `tcpproxy.disconnect.notify.transport_failure` and `tcpproxy.disconnect.notify.app_error` meters remain bounded-label metrics only. Correlation to specific `{proxyConnectionId, disconnectSequence}` values belongs in structured logs and traces rather than metric labels.

Their definitions live in [`tcp_proxy_service.proto`](../../../../protos/tcp-proxy/v1/tcp_proxy_service.proto).

## REST and gRPC Endpoints

### REST

- `GET /ping` – basic health check returning `"pong"`.

```bash
curl http://localhost:8080/ping
```

### gRPC

- `Ping(PingRequest) returns (PingResponse)` – connectivity check.
- `NotifyDisconnect(NotifyDisconnectRequest) returns (NotifyDisconnectResponse)` – implemented by the Game Session Service as an internal-only event sink that the TCP Proxy Service calls when a Telnet client disconnects; it is not exposed as a TCP Proxy inbound RPC.

All RPC definitions live in [`tcp_proxy_service.proto`](../../../../protos/tcp-proxy/v1/tcp_proxy_service.proto).

```bash
# Production diagnostic context (mTLS). This file-based grpcurl form applies to
# SECRET_BACKED and CERT_MANAGER bindings: resolve the endpoint, TLS authority,
# and operator-tool paths from the selected canonical
# operator-credential-binding/v1 record and its source-specific delivery—the
# named Secret or declared Certificate output—during deployment preflight. For
# WORKLOAD_IDENTITY, do not invent certificate/key files or another grpcurl
# representation: invoke the provider/platform-native operator tooling for the
# projected identity and trust bundle, preserving the same binding-resolved
# endpoint and authority. These are not service environment variables and must
# not use FIREMUD_GRPC_* workload paths. The authority must match the endpoint
# certificate SAN selected by that binding.
grpcurl \
  -cacert "/secure/operator/<binding-resolved-grpc-ca-bundle>.crt" \
  -cert "/secure/operator/<binding-resolved-client-cert-chain>.crt" \
  -key "/secure/operator/<binding-resolved-client-private-key>.key" \
  -authority "<binding-resolved-grpc-authority>" \
  "<binding-resolved-grpc-endpoint>" \
  tcp_proxy.v1.TcpProxyService/Ping
```
