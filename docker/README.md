# Docker Resources

This directory holds the local Docker/Compose runtime surfaces for FireMUD. Run commands from the repository root.

Copy `.env.sample` to `.env` in the repository root before running the local Compose stack. `.env.sample` is the canonical source for local default credentials and service settings; `docker-compose.yml` intentionally reads from `.env` instead of repeating those defaults inline. The Gradle-managed `devUp` task can create and synchronize this file for you.

## Local Docker Lanes

Use the lane that matches what you are trying to prove:

- Source-built Compose stack
  - Uses `docker/docker-compose.yml` plus `docker/docker-compose.override.yml`
  - Builds current boot jars, then builds service images from `services/*/build/libs`
  - Use the canonical `dev-tools/verify-fresh-bootstrap.sh` entrypoint for source-built smoke
- Local prebuilt-image Compose stack
  - Adds `docker/docker-compose.local-images.override.yml`
  - Uses application images from Gradle `bootBuildImage` and the separately built `pg-dump-cron` image
  - Best for `./gradlew devUp` / `devDown`
- GHCR smoke-image stack
  - Adds `docker/docker-compose.smoke-images.override.yml`
  - Pulls `ghcr.io/benhook1013/*:${SMOKE_IMAGE_TAG}`
  - Must be driven with `SMOKE_IMAGE_TAG=<tag>`
  - Best for image-tag smoke proof and CI-aligned runtime validation

## Canonical Commands

Source-built local stack:

```bash
dev-tools/ensure-local-compose-env.sh
export FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT="${FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT:-${XDG_DATA_HOME:-$HOME/.local/share}/firemud/local-compose-mtls}"
dev-tools/certs/ensure-local-compose-mtls.sh "$FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT"
dev-tools/build-compose-service-jars.sh
docker compose -f docker/docker-compose.yml -f docker/docker-compose.override.yml -f docker/docker-compose.local-mtls.override.yml up --build -d
docker compose -f docker/docker-compose.yml -f docker/docker-compose.override.yml -f docker/docker-compose.local-mtls.override.yml down
```

For ordinary local development, prefer `./gradlew devUp` and `./gradlew devDown`. The Gradle task builds the base image, application images, and `pg-dump-cron` image, prepares the local per-workload mTLS certificates, synchronizes the local Compose environment, and waits for the requested services to become ready. The raw source-built commands above use the same local mTLS profile while iterating directly on the Compose build path. Set `FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT` to use another absolute host directory; the default is `$XDG_DATA_HOME/firemud/local-compose-mtls` or `$HOME/.local/share/firemud/local-compose-mtls`.

Canonical smoke/bootstrap proof:

```bash
export FIREMUD_SMOKE_RUN_ID="local-$(date +%s)-$$"
export COMPOSE_PROJECT_NAME="firemud-smoke-${FIREMUD_SMOKE_RUN_ID}"
export FIREMUD_SMOKE_OWNERSHIP_TOKEN="$(openssl rand -hex 32)"
# Run the fresh/bootstrap restart chain in the single owning resource session below.


```

By default these entrypoints run the read-only `LOGIN` -> `PLAY` -> `LOOK` baseline over both transports. The fresh-bootstrap and restart-state chain below intentionally reuses the same explicit run ID/project and ownership token; image smoke uses a separate run ID/project and a fresh token. Fresh-bootstrap and image smoke perform authenticated teardown after claiming their deployment by default, including on proof failure or a handled signal. Restart-state preserves the retained deployment during ownership verification and pre-Compose checks (environment, certificates, admission capability and jar build); a refusal before the first Compose mutation leaves the containers, volumes and ownership claim intact, even without `--keep-running`. The original owner must complete cleanup using the scoped helper below (the automated chain's enclosing EXIT trap already does so); do not start a new proof session against a retained live project. Once restart-state arms cleanup immediately before its first Compose mutation, its default final cleanup disposes the run-owned deployment, including on proof failure or a handled signal. `--keep-running` explicitly retains the stack and claim for authenticated manual inspection/direct teardown; the caller must retain the original token and perform final owner-guarded teardown. Successful probes with failed or ambiguous cleanup are an overall failure; an earlier failed-proof status remains the primary exit status. A retained live project prevents admission to a new expensive proof session, even with its original capability; continuation proofs must stay within the original owning resource session. Do not use keep mode to park completed automated stacks.

The owner-guarded `stop_run_owned_compose_project` helper in [`run-owned-compose.sh`](../dev-tools/smoke/run-owned-compose.sh) is the cleanup path. It requires the original run ID, Compose project name, and capability, plus the same Compose files (including the smoke-image override and matching tag for image smoke). It performs the guarded `down -v` and releases the marker only after project resources are absent. Do not remove the marker manually. The helper stores only a capability digest in its private marker; local runs derive that digest from the ownership token.

Automated local chains that need a retained intermediate stack must run within one resource session, covering builds, startup, probes, and final cleanup. The same session admits nested Gradle without releasing its user-wide lock. With the run identity and token exported as above, run from the repository root. Cleanup uses config-only values to parse the Compose files, so missing or invalid retained fixture material cannot block authenticated teardown. Startup and restart still require validated fixture inputs. The same guard releases a verified empty claim without running Compose teardown.

```bash
bash dev-tools/validation/run-locked-gradle.sh --resource-session bash -e -c '
  source dev-tools/smoke/run-owned-compose.sh
  cleanup() {
    status=$?
    trap - EXIT
    trap "" INT TERM HUP
    if ! stop_run_owned_mtls_compose_project \
      -f docker/docker-compose.yml \
      -f docker/docker-compose.override.yml \
      -f docker/docker-compose.grpc-mtls.override.yml; then
      ((status != 0)) || status=1
    fi
    exit "$status"
  }
  trap cleanup EXIT
  trap "exit 130" INT
  trap "exit 143" TERM
  trap "exit 129" HUP
  bash dev-tools/verify-fresh-bootstrap.sh --keep-running
  bash dev-tools/verify-restart-state.sh --keep-running
'
```

The session lock serializes other local Gradle and runtime proof sessions across worktrees through teardown. Exact project IDs also remain in the existing resource metadata after the session exits or its owner dies. Subsequent local admission performs bounded read-only checks for only those projects; running or unavailable container state blocks heavy work. After original-capability teardown or scoped recovery, an ordinary retry automatically clears the resource hold when containers are stopped or absent. Retained volumes/networks alone do not block heavy admission, while failed full teardown still retains the separate smoke ownership marker and failed cleanup disposition. It cannot guarantee Docker cleanup after SIGKILL, WSL shutdown, or daemon unavailability. Unknown cleanup retains the ownership fence and requires owner recovery; never reconstruct the token from the marker or reclaim an unmarked deployment. Hosted CI may explicitly retain a stack for its bounded post-proof log inspection and existing final authenticated teardown.

For a separate disposable image proof, choose a new identity and token:

```bash
export FIREMUD_SMOKE_RUN_ID="local-image-$(date +%s)-$$"
export COMPOSE_PROJECT_NAME="firemud-smoke-${FIREMUD_SMOKE_RUN_ID}"
export FIREMUD_SMOKE_OWNERSHIP_TOKEN="$(openssl rand -hex 32)"
# Placeholder only: replace with the published full commit SHA before running.
SMOKE_IMAGE_TAG=0123456789abcdef0123456789abcdef01234567 dev-tools/verify-smoke-images.sh
```

The 40-hex value shown above is a placeholder, not a usable image tag. Obtain a tested, published commit-SHA tag from [Build Runtime Images](../.github/workflows/runtime-images.yml), or the immutable `pr-merge-<merge SHA>` tag for an exact PR merge, then pass it as `SMOKE_IMAGE_TAG`. The image smoke script requires a non-empty tag but does not itself prove the tag's source or validation lineage.

`SMOKE_IMAGE_LOCAL_ONLY=true` is supported only when matching tagged FireMUD images are already present locally. It sets their pull policy to `never`, while external dependency images may still be pulled.

The PR Full-Stack Smoke job also sets `SMOKE_MINIO_LOCAL_ONLY=true` after building the pinned MinIO server and client sources. It passes unique local image tags and the build-reported `sha256:` IDs to `dev-tools/verify-smoke-images.sh`; the wrapper verifies the tags still resolve to those IDs and that the optional PR Compose overlay renders those tags with `pull_policy: never`. Leave this option unset for ordinary published smoke so the canonical Compose files continue to own dependency image selection.

Do not request mutating parity through these entrypoints; the wrappers reject `SMOKE_MUTATION_EXTENSION=true` until independent transport state exists. Do not treat `docker/docker-compose.smoke-images.override.yml` as a standalone ad hoc compose file. Its contract is to be driven through the explicit ID/project binding defined in [Testing: player-flow smoke and reset boundaries](../design/architecture/system-architecture-testing.md#player-flow-smoke-and-reset-boundaries), with `SMOKE_IMAGE_TAG=<tag>` passed to `dev-tools/verify-smoke-images.sh`; the script writes the required local env override and runs the baseline smoke flow by default. For a stack whose first-party admission is intentionally held, explicitly set `FIREMUD_SMOKE_ADMISSION_QUALIFICATION=held`; it checks public readiness and published-port ownership, sends the classified Gateway handshake from inside the run-owned Gateway container to its loopback listener, checks real Telnet denial, and then runs the existing direct backend positive proof. The loopback handshake does not prove host-published Gateway ingress or successful public admission; both limits and the exact qualification contract are documented in [Testing: player-flow smoke and reset boundaries](../design/architecture/system-architecture-testing.md#player-flow-smoke-and-reset-boundaries).

Fresh-bootstrap and image smoke intentionally use guarded `down -v` teardown for their claimed Compose project, deleting that project's `postgres-data`, `redis-coord-data`, and `minio-data` volumes. Restart-state preserves named volumes during restart; its default final proof cleanup disposes them once cleanup has been armed for Compose mutation. A preflight refusal before that point retains the original deployment and claim for its owner, and explicit `--keep-running` retains them. `devDown` preserves named volumes. This disposes a test deployment; it is not authority to reset Coordination Redis. Follow the owning [Redis reset and recovery](../design/architecture/system-architecture-redis-reset-and-recovery.md) contract for reset questions.

These entrypoints exercise the existing direct backend flow, not installed protected LOGIN. The private WebSocket fixture and its mTLS listener do not claim protected LOGIN, PLAY or LOOK. Those claims require the installed proof with genuine Account and Game Session Pod receipts. The old Compose signer fixtures remain available for isolated contract tests, not as a runtime signer proof.

Gradle-managed local prebuilt-image stack:

```bash
./gradlew devUp
./gradlew devDown
```

`./gradlew buildDockerImages` builds the shared base image, all application images through `bootBuildImage`, and `pg-dump-cron` through its separate `buildPgDumpCronImage` task. Local image names and the canonical project version are maintained in [`docker-compose.local-images.override.yml`](docker-compose.local-images.override.yml) and [`gradle.properties`](../gradle.properties).

## Local Compose mTLS Certificate Recovery

The local certificate helper preserves retained authority and workload files and refuses to replace expired, incomplete, or inconsistent material. To recover, stop the ordinary local stack, choose a new dedicated absolute certificate root, and start the stack with that root:

```bash
./gradlew devDown
export FIREMUD_LOCAL_COMPOSE_MTLS_CERT_ROOT="$HOME/.local/share/firemud/local-compose-mtls-recovery-$(date +%Y%m%d%H%M%S)"
./gradlew devUp
```

Keep the old certificate root and persistent application data. Do not delete retained certificates or reset volumes as part of this recovery. This profile supplies local development transport identity only; it does not establish production identity or run-owned smoke authority.

## Local Runtime Notes

- Compose service discovery uses Docker DNS plus the defaults in service `application.yml` files and the local Compose env overrides; it does not depend on a separate Spring `dev` profile lane.
- `docker-compose.override.yml` and `docker-compose.local-images.override.yml` provide the base plaintext local settings. Ordinary `devUp` appends `docker-compose.local-mtls.override.yml`, which enables internal gRPC mTLS for all application services and mounts only each service's read-only leaf directory and the public CA certificate. The private CA key stays in the owner-only host certificate root and is not mounted into containers. The four World lifecycle mutations require this exact Game Session workload mTLS transport, without an application bearer; the plaintext base layers cannot start or stop a session. This local `dev`-namespace identity is transport evidence; it does not create or mount the run-owned smoke receipt/capability files or establish authored-source authority. See the canonical [Security Architecture](../design/architecture/system-architecture-security.md) and [mTLS workload identity decision](../design/architecture/decisions/adr-0038-explicit-jwt-profiles-and-mtls-workload-identity.md).
- Entity Management waits for the healthy Account service before starting in this profile. This dependency prepares authenticated transport and startup ordering; it does not establish that the demo seeder invokes the client. Current invocation and proof status belong to [Entity Runtime and Data](../design/architecture/microservices/entity-management-service/runtime-and-data.md). Account's persisted UUID/provenance checks and Entity's owner/provenance guards remain defined by the [Account API](../design/architecture/microservices/account-service/api-contracts.md#account-uuid-response-and-rest-selector-identity) and [Entity API](../design/architecture/microservices/entity-management-service/api-contracts.md#ordinary-account-ownership).
- Gateway and TCP Proxy use process liveness for container health only in this ordinary local profile, allowing `devUp` to finish startup while their traffic-admission readiness remains deliberately `OUT_OF_SERVICE`. Other application containers retain readiness probes. This does not qualify public gameplay admission: the [Gateway admission hold](../design/architecture/microservices/spring-cloud-gateway/configuration.md#coordination-redis) and [TCP traffic readiness](../design/architecture/microservices/tcp-proxy-service/operations.md#readiness-and-liveness-contract) remain authoritative, and canonical smoke and deployment probes are unchanged.
- The Compose stack also runs `pg-dump-cron`, which writes rotated PostgreSQL dumps under `docker/backups/`.
- The scripted smoke clients require Python 3 and the `websocket-client` package; see [Smoke Tests for Login + PLAY + LOOK](../design/developer-workflows/login-session-smoke-tests.md#requirements) for the client prerequisites and transport-specific controls.

## PostgreSQL 19 and Retained Data

Local Compose and hosted preview use the pinned PostgreSQL 19 image with `PGDATA=/var/lib/postgresql/19/docker` and the PostgreSQL volume mounted at `/var/lib/postgresql`, matching the [official image's PostgreSQL 19 layout](https://github.com/docker-library/docs/blob/master/postgres/README.md#pgdata). Compose retains the existing `postgres-data` volume identity. Its entrypoint guard and the preview init-container guard allow an empty fresh volume or a complete PostgreSQL 19 cluster at `19/docker`; they refuse an old Compose cluster at the volume root, an old preview cluster at `pgdata/`, a retained PostgreSQL 18 cluster at `18/docker`, and every other nonempty layout. Startup does not convert a retained cluster or treat it as a fresh database.

Before v1, use a fresh PostgreSQL 19 application database and reseed it; do not restore a PostgreSQL 18 or older application dump into the upgraded local or preview stack. An older dump carries its previous Flyway history and SQL functions, which do not represent a clean PostgreSQL 19 installation. Keep the source volume or PVC untouched while settling the reset prerequisites. Do not copy data files between major versions or repair Flyway history to make a retained store look like a fresh install.

Follow the [database migration guide](../design/architecture/system-architecture-database-migrations.md) and the [ADR 0185 reset safety gate](../design/architecture/decisions/adr-0185-no-data-carry-over-before-v1.md#decision). Quiesce affected writers so old and new binaries never share the application database. Do not begin a reset if any external action is in progress or its outcome is unproved. Preserve access to the original durable result for every still-eligible retry or reconciliation read. If that is not possible, first prove the documented retry and reconciliation window has ended and that delayed requests are fenced; otherwise stop. Once the gate is satisfied, start against an empty PostgreSQL 19 volume and reseed. Backup artifacts remain useful for their documented purposes; this is not a supported retained-application upgrade or production restore procedure.
