# ADR 0189: Same-process connect-token consume uncertainty

## Status

Accepted

## Implementation Status

This narrow consume-only amendment is accepted target state. It is not player-facing qualification, permission to activate the default-off browser mode, or approval of the outstanding deny, capacity-quarantine, or OPEN proof gaps.

## Canonical Design

- [Single-use gameplay connect-token carriage](./adr-0029-single-use-gameplay-connect-token-carriage.md)
- [Gateway configuration: browser connection](../microservices/spring-cloud-gateway/configuration.md#browser-connection)
- [Redis architecture](../system-architecture-redis.md)
- [Redis keyspace and ownership cheatsheet](../system-architecture-redis-cheatsheet.md)

## Decision Record

- Decision date: 2026-12-27
- Decision key: `EDGE-04-CONSUME-UNCERTAINTY`
- Primary capability: `PO-2.1` Gateway routing and edge controls
- Affected capabilities: `SF-1.3`, `AA-2.1`, `PO-2.2`, `PO-2.4`
- Decision owner: FireMUD human product and architecture owner
- Consultation: human owner approval of the narrow consume-only exception on 2026-12-27 Pacific/Auckland
- Human review status: Completed
- Human review date: 2026-12-27
- Human review disposition: Accepted
- Review source: `EDGE-04-CONSUME-UNCERTAINTY`

## Context

[ADR 0029](./adr-0029-single-use-gameplay-connect-token-carriage.md) defines shared single-use token replay authority and quarantine on loss of replay-domain continuity. A consume response or durability acknowledgement can be unavailable even while the same Redis process retains its replay state. The human owner approved refusing the individual browser attempt in that narrow case, rather than requiring a shared quarantine solely because its consume outcome is uncertain.

## Decision

- If a connect-token consume write or its durability acknowledgement cannot be confirmed, refuse that browser handshake. Do not admit it or report a durable consume acknowledgement. The client must obtain a fresh connect token, not retry the same token.
- This consume uncertainty alone does not require a shared quarantine only while the same Redis process, the same replay domain, and replay-marker continuity are established. Any marker that was written remains authoritative; absence of an acknowledgement does not authorize deleting a marker, extending expiry, or treating a token as newly admissible. The existing signed token, fence, marker, and durability checks remain mandatory for any later admission.
- A restart, reset of the shared replay domain, promotion, or any other event that breaks or cannot establish marker continuity still requires the established full shared quarantine before admission. The readiness record remains bound to the Redis run ID and the existing fence, cutoff, deadline, recovery proof, and reopen rules.
- This is an amendment only to the consume-uncertainty quarantine trigger in ADR 0029. All other rules of that ADR remain in force. An uncertain deny write is still an unconfirmed revocation and is not an approved exception to shared quarantine. No new OPEN or capacity-quarantine exception is authorized. The existing default-off implementation gaps remain unqualified for general player-facing admission.

## Alternatives Considered

- Quarantine the shared replay domain for every uncertain consume even when its continuity remains established: the previous broader trigger also interrupts unrelated browsers.
- Admit an uncertain consume or reuse its token: not accepted; neither outcome proves the existing single-use durability boundary.

## Consequences

The one uncertain browser attempt fails closed without making unrelated browsers wait for quarantine when the shared replay domain is proven continuous. This does not weaken the required durability acknowledgement for any admitted attempt. Proof must distinguish a same-process uncertain consume from a changed run ID, reset, promotion, or unproved replay-domain continuity. The existing deny and OPEN proof obligations and explicit activation approval remain separate.

## Reversibility and Revisit Triggers

Reverting to quarantine on every uncertain consume would preserve the previous fail-closed boundary at the cost of broader interruption. Revisit this specific exception if the same Redis process and replay-domain continuity cannot be established. Neither reconsideration nor this decision authorizes a different token lifetime, a deny-write exception, or a change to the OPEN policy.
