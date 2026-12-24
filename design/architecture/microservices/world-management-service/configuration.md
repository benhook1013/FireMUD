# World Management Service Configuration

## Environment Variables

World Management uses the configuration scheme defined in [Environment Variables & Secrets Management](../../infrastructure/environment-and-secrets.md).

- It depends on PostgreSQL credentials and Redis connection variables from the shared environment catalog.
- TLS certificates are supplied via `FIREMUD_GRPC_CERT_CHAIN_PATH`, `FIREMUD_GRPC_PRIVATE_KEY_PATH`, and `FIREMUD_GRPC_CA_CERT_PATH`.
- Peer services can be discovered using variables prefixed `FIREMUD_SERVICES_`.
- The OpenTelemetry collector endpoint can be overridden via `OTEL_ENDPOINT`.

Additional variables configure world-data caching and housekeeping:

| Variable | Purpose | Default |
| -------- | ------- | ------- |
| `WORLD_ROOM_CACHE_TTL_SECONDS` | Seconds to retain room data in the cache | `60` |
| `WORLD_INSTANCE_EXPIRATION_HOURS` | Hours before a transient instance expires | `24` |
| `WORLD_EVENT_CHECK_DELAY_MS` | Delay between event-processing checks in ms | `60000` |

## Configuration Source Locations

- Runtime configuration defaults live in `services/world-management-service/src/main/resources/application.yml`.
- gRPC contract definitions referenced by this service live under [`../../../../protos/world-management/v1`](../../../../protos/world-management/v1).
- Design-time API semantics and service behavior remain owned by [`api-contracts.md`](./api-contracts.md), while this document owns the service-local configuration surface and discovery overrides.

## Local Override Notes

- Override the World Management endpoint locally via `FIREMUD_SERVICES_WORLD_MANAGEMENT_SERVICE` when running Gateway or Game Session against custom world servers.
- Some developer helpers refer to the same value as `WORLD_SERVICE_ENDPOINT`; the canonical environment variable remains `FIREMUD_SERVICES_WORLD_MANAGEMENT_SERVICE`.
- The same override is wired into the `LOOK` cross-service tests so the sample world and entity fixtures stay consistent when running against custom world servers.

## Ordinary First Walk

The [ordinary first walk](../../infrastructure/deployment-environments.md#ordinary-first-walk-in-playable-dev) also needs `firemud.first-walk.cluster-uid`, `namespace-uid`, `generation`, `world-deployment-uid`, `world-image` and `target-sha256`, and the mounted `target/target.json`, which must belong to the same installation. `preparation-timeout` is optional (default two minutes, at most five). World's registration still decides every launch, placement and move; starting the listeners grants nothing. Its private LOOK listener accepts only Game Logic.
