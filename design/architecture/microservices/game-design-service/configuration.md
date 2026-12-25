# Game Design Service Configuration

## Implementation Status

The target configuration separates the private authenticated S3 API (`ASSET_STORE_ENDPOINT`) from the gateway/CDN `/assets/**` delivery base (`ASSET_STORE_PUBLIC_BASE_URL`). The current first slice uses one `ASSET_STORE_ENDPOINT` for both S3 operations and generated manifest URLs; `ASSET_STORE_PUBLIC_BASE_URL` is not implemented or bound, so public delivery remains unavailable. The environment-variable table below remains the canonical configuration contract.

## Environment Variables

Configuration uses the conventions defined in [Environment Variables & Secrets Management](../../infrastructure/environment-and-secrets.md). This service relies on the [PostgreSQL credentials](../../infrastructure/environment-and-secrets.md#postgresql-credentials).

TLS certificates are supplied via [`FIREMUD_GRPC_CERT_CHAIN_PATH`, `FIREMUD_GRPC_PRIVATE_KEY_PATH`, `FIREMUD_GRPC_CA_CERT_PATH`](../../infrastructure/environment-and-secrets.md#grpc-tls-certificates). Peer services can be discovered using variables prefixed `FIREMUD_SERVICES_`.
For example, set `FIREMUD_SERVICES_AUTOMATION_SCRIPTING_SERVICE` to override the default gRPC endpoint used by `ServiceEndpointsProperties`.
The OpenTelemetry collector endpoint can be overridden via `OTEL_ENDPOINT` (see [Environment Variables & Secrets Management](../../infrastructure/environment-and-secrets.md)).

Additional variables specific to this service:

| Variable | Purpose | Default |
| -------- | ------- | ------- |
| `FIREMUD_SERVICES_AUTOMATION_SCRIPTING_SERVICE` | gRPC endpoint for the Automation & Scripting Service | *(none)* |

## Redis Role and Prefixes

- The Game Design Service does **not** use Redis at runtime. It neither reads nor writes Coordination Redis or Cache/Rate-Limit Redis; all state lives in PostgreSQL and external asset storage as described in the parent service doc and sibling design docs.

## Asset Store

Published assets are uploaded to an S3-compatible bucket. Configure the client with:

| Variable | Purpose | Default |
| -------- | ------- | ------- |
| `ASSET_STORE_ENDPOINT` | Private authenticated S3-compatible API used by Game Design reads and writes | *(none)* |
| `ASSET_STORE_PUBLIC_BASE_URL` | Gateway/CDN `/assets/**` base used for generated manifest links (target-only) | *(none)* |
| `ASSET_STORE_BUCKET` | Bucket used for published assets | *(none)* |
| `ASSET_STORE_REGION` | Region name for the S3 client | `ap-southeast-2` |
| `ASSET_STORE_ACCESS_KEY` | Access key for the bucket | *(none)* |
| `ASSET_STORE_SECRET_KEY` | Secret key for the bucket | *(none)* |
| `ASSET_STORE_FROZEN_SNAPSHOT_CACHE_MAX_ENTRIES` | Maximum process-local frozen export snapshots retained; a new uncached scope fails closed at capacity rather than evicting retry evidence | `256` |

## Ordinary First Walk

The [ordinary first walk](../../infrastructure/deployment-environments.md#ordinary-first-walk-in-playable-dev) also needs `firemud.first-walk.public-asset-origin`, the public HTTPS `/assets` base URL that a release records. It replaces, and refuses to run beside, `firemud.game-design.pending-world-launch-read.enabled`.
