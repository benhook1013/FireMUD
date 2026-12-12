# Account Service

## Overview

Manages user accounts and authentication for the platform. It stores profile data and is the sole service that creates and signs JWTs. These tokens authorize access to meta/control services, first-party player bootstrap, and gameplay connect-token issuance. First-party gameplay clients call Account Service-owned bootstrap and discovery surfaces through the Gateway before opening `/ws/game/**`; Game Session then consumes the gateway-verified connect context during in-band `LOGIN` and `PLAY`. Credential-bearing Telnet and non-bootstrap gameplay login still reaches Account Service indirectly through Game Session's internal `Authenticate` call.

## Implementation Status

- The current Account source/currentness cut adds local persistence and writer-fencing consequences to the existing Account ownership boundary. Physical CI executed the inspection-lock, TRUNCATE and disclosure-source regressions successfully; its trigger-catalog fixture failed and is corrected. Final optional-inventory settlement and malformed source-vector corrections require replacement physical CI. See the [player-access implementation tracker](../../../project-management/implementation-tracking/player-access-and-session.md#current-status) for exact proof scope and status. This does not activate public JOIN, logout-all authority, hosted-terms workflows, or creator UI; see the [runtime and data status](./runtime-and-data.md#implementation-status).
- Provider-specific external identity linking is target-state only; no provider is advertised until its server-verified authorization, global subject uniqueness, recovery, unlink, and end-to-end login proof are complete.
- The caller-asserted external-link persistence/service scaffold remains unsupported implementation drift, but its REST route is removed and the exact legacy public-edge path is denied. No provider integration is advertised or externally available.
- Credential-bearing gameplay `Authenticate` and its verified-email challenge authenticate global Account identity without a tenant or membership prerequisite. The resulting private delegation token is account-scoped; Game Session retains any bootstrap tenant only as local transport context, and selected-target membership, grant, and entitlement remain separate `JOIN`/`PLAY` checks.
- Account is the target authority for the hosted Creator Party, identified operator and hosted-terms catalog, and acceptance/currentness evidence under [ADR 0180](../../decisions/adr-0180-account-owned-hosted-terms-acceptance-gate.md); changed-term notice, decline, continuity, and lifecycle consequences are separately governed by [ADR 0181](../../decisions/adr-0181-changed-hosted-terms-decline-and-existing-content-continuity.md). Current source-only persistence does not register the hosted-terms workflow. The fixed server environment-evidence adapter exists but remains deliberately unregistered and supplies no genuine input delivery; authenticated publication, registry/runtime binding, creator UI, and downstream write-gate proof remain absent. Organization support is not enabled.
- Future managed-creator-commerce financial/provider reconciliation and entitlement authority are a separate target-only boundary under [ADR 0179](../../decisions/adr-0179-firemud-managed-creator-commerce-boundary.md); it does not expand hosted-terms acceptance/currentness authority or enable marketplace commerce, and no marketplace route or payout workflow is enabled.

The controlled, default-off checkout receiving fixture registers isolated Account-global `AuthLogin` with the shared credential-abuse owner. Production registration and runtime qualification of the reconciled stack remain held. The protected-input and physical-store proof holds are recorded in the [player-access tracker](../../../project-management/implementation-tracking/player-access-and-session.md#isolated-registered-checkout-receiving); family ownership and bounded standalone behavior are defined by the [canonical cache contract](../../system-architecture-redis-cache.md#account-global-credential-subjects).

### Responsibilities

- Registration and login flows, including password resets
- Issuing exact short-lived JWT profiles for permitted destinations, including:
  - `control-ui` JWTs for first-party admin/creator web UIs via `/auth/login`;
  - `player-bootstrap` JWTs for first-party gameplay bootstrap; and
  - receiver-specific private player-delegation JWTs only where an approved workload must carry Account authority, currently `game-session-account-delegation` for Account Service; workload-only gRPC uses mTLS without a bearer token
- Issuing first-party player bootstrap tokens and gameplay connect tokens for `/ws/game/**` admission.
- Tracking tenant-scoped profiles and achievements.
- Maintaining Account-side relationship/projection references for Entity-owned actor discovery; Entity Management owns persisted actor rows and gameplay state.
- Managing subscription status and ban enforcement.
- Self-service account recovery for compromised or lost credentials.
- Account-selected `PASSWORD` and verified-email `EMAIL_OTP` login modes.
- Hosted Creator Party, operator/terms currentness, and acceptance evidence authority for official hosted creator content; Game Design consumes this authority and owns the content mutation gate. Signer and changed-term behavior remain target-only under [ADR 0180](../../decisions/adr-0180-account-owned-hosted-terms-acceptance-gate.md) and [ADR 0181](../../decisions/adr-0181-changed-hosted-terms-decline-and-existing-content-continuity.md).

## Key Features

- Account registration and login.
- Profile management and email notifications.
- Profiles store a display name, bio, game history, and achievements.
- Password reset and verification flows.
- Subscription tracking with ban management.
- Owns the target **Stripe** hosting-plan billing and recurring hosting-subscription boundary; current provider lifecycle and entitlement proof remain partial. Incomplete `CreateSubscription` fails closed before mutation until caller-bound billing ownership, durable request identity, instrument selection, and provider-confirmed activation exist. `CreatePaymentIntent`, `CreateDonation`, and `RefundPayment` currently return `FAILED_PRECONDITION` in `PaymentGrpcService` before dispatch to `PaymentService` or any provider; the generic payment persistence/service/provider substrate remains unsupported. These RPCs are not advertised product paths. One-time and creator/player commerce remain future-gated under [ADR 0179](../../decisions/adr-0179-firemud-managed-creator-commerce-boundary.md).
- Expose Account relationship/projection data for actor discovery and access checks; do not create or own persisted gameplay actors.
- gRPC APIs cover authentication, account lifecycle, export/delete, runtime/admission, membership, realm-grant, entitlement, profile, and hosting-billing operations; generic payment scaffolds do not widen that capability boundary. The canonical API inventory is [API Contracts](./api-contracts.md).

## Document Map

- [API Contracts](./api-contracts.md)
  - public and internal auth/account/hosting-billing surfaces, gated legacy payment scaffolds, canonical errors, and proto/OpenAPI ownership.
- [Runtime and Data](./runtime-and-data.md)
  - JWT issuance, session-related data ownership, PostgreSQL/Redis boundaries, and account-state invariants.
- [Operations](./operations.md)
  - readiness/liveness, operational notes, and local verification or testing guidance.
- [Configuration](./configuration.md)
  - environment variables, service discovery, TLS, and service-local configuration source locations.
- [Subscription Management Design](./subscription-management.md)
  - subscription lifecycle and entitlement-specific design detail.
- [Stripe Integration Design](./stripe-integration.md)
  - Stripe-specific payment and webhook integration contracts.

## Dependencies

- **Internal:**
  - Logging & Admin Service for audit logging.
  - Game Session Service consumes tokens to create gameplay sessions.
- **External:** PostgreSQL for account data, Redis for transient session data.

> See [**Gateway Architecture**](../../system-architecture-gateway.md),
[**Deployment Environments**](../../infrastructure/deployment-environments.md),
and [**Protocol Bridging**](../../system-architecture-protocol-bridging.md) for
details on shared infrastructure components.

## Related Documentation

- [Subscription Management Design](./subscription-management.md)
- [Stripe Integration Design](./stripe-integration.md)
- [Authentication & Authorization](../../system-architecture-authentication.md)
- [Security Architecture](../../system-architecture-security.md)
- [Multi-Tenancy](../../system-architecture-multi-tenancy.md)
- [System Architecture Overview](../../system-architecture-overview.md)
- [Service Responsibility Matrix](../../service-responsibility-matrix.md)
- [User Journeys – Sign Up](../../../product/user-journeys/players.md#1-sign-up)
- [User Journeys – Purchases and Subscriptions](../../../product/user-journeys/players.md#6-purchases-and-subscriptions)
- [User Journeys – Account Data Export](../../../product/user-journeys/players.md#9-account-data-export)
- [User Journeys – Account Deletion](../../../product/user-journeys/players.md#10-account-deletion)
- [Redis Architecture](../../system-architecture-redis.md)
- [gRPC API Style & Versioning Guidelines](../../system-architecture-grpc.md)
- [Shared Libraries Overview](../../system-architecture-shared-libraries.md)
- [Database Migrations](../../system-architecture-database-migrations.md)
- [Backup & Disaster Recovery](../../system-architecture-backup-recovery.md)
- [Logging & Monitoring](../../system-architecture-logging-monitoring.md)
- [Testing Strategy](../../system-architecture-testing.md)
- [CI/CD Pipeline](../../system-architecture-cicd.md)

- [System Architecture Diagram](../../system-architecture-diagram.md)
- [System Context Diagram](../../system-context-diagram.md)
