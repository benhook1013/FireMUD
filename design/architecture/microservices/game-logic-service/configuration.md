# Game Logic Service Configuration

This document summarizes the Game Logic Service environment and configuration contract and the proto source location.

## Core Configuration

This service follows the conventions in [Environment Variables & Secrets Management](../../infrastructure/environment-and-secrets.md).

- Unlike other services, it does not connect to PostgreSQL or Redis at runtime; those credentials may still appear in shared `.env` files only for consistency.
- TLS certificates are supplied via [`FIREMUD_GRPC_CERT_CHAIN_PATH`, `FIREMUD_GRPC_PRIVATE_KEY_PATH`, `FIREMUD_GRPC_CA_CERT_PATH`](../../infrastructure/environment-and-secrets.md#grpc-tls-certificates).
- Peer services are discovered using variables prefixed `FIREMUD_SERVICES_`, and the implementation consumes them for gRPC endpoint resolution.
- The gRPC server listens on port `6565` by default as configured in `application.yml`.
- The OpenTelemetry collector endpoint can be overridden via `OTEL_ENDPOINT`.

## FireMUD Settings Domains

The canonical per-key reference for the surfaced pre-`06` platform settings now lives in the generated artifacts below rather than being hand-maintained in this service doc:

- [Platform Settings Reference](../../generated/platform-settings-reference.md)
- [Platform Settings Schema](../../generated/platform-settings-schema.json)

Game Logic owns the operator-default `firemud.communication` behavior layer and consumes the shared `firemud.command-capabilities` policy. The generated reference carries the current defaults, descriptions, valid values or ranges, scope/owner metadata, hot-reloadability, advanced flags, and example values for those keys.

The current effective communication result is also exposed for operator/debug inspection at `/actuator/settings/effective/communication`. It resolves service-local operator defaults plus shared persisted tenant and optional game-instance overrides from the Game Design settings authority. Before accepting a direct communication RPC, Game Logic also checks the same resolved `SOCIAL` capability that Game Session applies to text-command dispatch. The shared persisted layer is merged in `common-platform-core`; this is still a bounded read model with local TTL/refresh/evict cache semantics rather than a distributed config platform.

## Dependent-Service Variables

| Variable | Purpose | Default |
| -------- | ------- | ------- |
| `FIREMUD_SERVICES_ENTITY_MANAGEMENT_SERVICE` | gRPC endpoint (host:port) for the Entity Management Service | *(none)* |
| `FIREMUD_SERVICES_WORLD_MANAGEMENT_SERVICE` | gRPC endpoint for the World Management Service | *(none)* |
| `FIREMUD_SERVICES_GAME_SESSION_SERVICE` | gRPC endpoint for the Game Session Service | *(none)* |
| `FIREMUD_SERVICES_AUTOMATION_SCRIPTING_SERVICE` | gRPC endpoint for the Automation & Scripting Service | *(none)* |
| `FIREMUD_SERVICES_SOCIAL_GROUPS_SERVICE` | gRPC endpoint for the Social & Groups Service | *(none)* |

## Ordinary First Walk

The [ordinary first walk](../../infrastructure/deployment-environments.md#ordinary-first-walk-in-playable-dev) starts Game Logic's private publication listener and its private LOOK listener, which only Game Session may call. It needs no extra settings.

## Proto Files

gRPC service definitions can be found in [`protos/game-logic/v1`](../../../../protos/game-logic/v1). Rebuild the generated code with `./gradlew generateProto` after making changes.
