# ADR 0190: Mutual TLS for internal Telnet forwarding

## Status

Accepted

## Implementation Status

This amendment grants no deployment approval. Public readiness still requires the [proof specified by ADR 0033](./adr-0033-public-player-facing-telnet-requires-tls.md#implementation-and-proof-obligations).

## Canonical Design

- [Public Telnet TLS modes](../system-architecture-protocol-bridging.md#public-telnet-tls-modes)
- [TCP Proxy TLS and trust surfaces](../microservices/tcp-proxy-service/configuration.md#tls-and-trust-surfaces)
- [Telnet TLS deployment](../infrastructure/deployment-environments.md#telnet-tls-deployment)

## Decision Record

- Decision date: 2026-12-28
- Decision key: `SEC-03-EDGE-MTLS`
- Primary capability: `PO-2.2` WebSocket, Telnet, TCP proxy, and protocol bridging
- Affected capabilities: `SF-1.3`, `PO-2.1`
- Decision owner: FireMUD human product and architecture owner
- Consultation: On 2026-12-28 at 12:39 NZDT, the owner approved only the change to require encryption and mutual authentication between the public Telnet edge and TCP Proxy.
- Human review status: Completed
- Human review date: 2026-12-28
- Human review disposition: Accepted
- Review source: `SEC-03-EDGE-MTLS`

## Context

[ADR 0033](./adr-0033-public-player-facing-telnet-requires-tls.md#public-transport-boundary) requires TLS for public Telnet. When a dedicated edge terminates client TLS, its protection ends at the edge. The original design relied on restricting the next hop to the same server.

## Decision

The public Telnet edge must use mutual TLS to forward the player stream to TCP Proxy. The edge verifies TCP Proxy's certificate. TCP Proxy accepts only the configured edge identity.

This amends only the internal forwarding rule in `SEC-03`. Direct TCP Proxy TLS and the ban on public plaintext Telnet remain unchanged.

## Alternatives Considered

Keeping the restricted listener alone would leave the stream unencrypted on that hop. A PROXY header cannot authenticate its sender.

## Consequences

The edge and TCP Proxy need certificates and rotation procedures. Under the [existing edge protocol](../system-architecture-protocol-bridging.md#public-telnet-tls-modes), one plaintext PROXY header precedes the handshake on the same connection. TCP Proxy trusts the address and processes Telnet data only after authenticating the edge and verifying the source address against the handshake. Operators must prove that unauthorized peers and mismatched addresses are refused.

## Reversibility and Revisit Triggers

Revisit the trust boundary if the forwarding path changes. A failed handshake leaves the edge path unavailable without a plaintext fallback.
