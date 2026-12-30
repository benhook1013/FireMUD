# Restore Helpers

This directory contains FireMUD restore and state-reset tooling.

The scripts here cover three related lanes:

- local PostgreSQL restore/reset helpers
- Redis/local state restore helpers
- Kubernetes or recovery-adjacent validation helpers

## Script Map

- `restore-db.sh`
  - Restores a PostgreSQL dump created by `dev-tools/backups/backup-db.sh`.

- `restore-latest-db.sh`
  - Downloads the most recent `pg_dump` from object storage and restores it into the local PostgreSQL database.
  - Needs a target database without the dumped schemas. The scheduled dump creates objects and does not replace existing ones, so an existing schema makes the load fail and roll back, and leaves the local PostgreSQL closed. The script does not check this first.

- `reset-service-db.sh`
  - Drops only the tables owned by one service's migrations plus that service's Flyway history table, then reruns that service's Flyway migrations.
  - Intended for service-scoped local rebuilds when full database wipe/clean is too broad.

- `restore-redis-aof.sh`
  - Replaces the local Coordination Redis persisted data with a provided AOF file and restarts the local Redis service.

- `restore-cluster.sh`
  - Bootstraps ConfigMaps only from the backed-up `firemud` namespace. It leaves credentials, volumes and workload release to the [recovery process](../../design/architecture/system-architecture-backup-recovery.md#kubernetes-production).

- `validate-external-credentials.sh`
  - Validates environment external-credential evidence after restore before traffic can reopen.

Account [ties some waits to one run of its database server](../../design/architecture/system-architecture-jwt-and-token-contracts.md#initial-gameplay-login-disposal), and one that has lost its connections can't be seen. So the scripts that change Account's data use the Compose PostgreSQL, close it to the network, and restart it before it opens again. The dump helpers load one transaction. For local Compose operations, explicitly select the project with `COMPOSE_PROJECT_NAME`, the database with `FIREMUD_POSTGRES_DB`, the user with `FIREMUD_POSTGRES_USER`, the literal IPv4 loopback address `127.0.0.1` with `FIREMUD_POSTGRES_HOST`, and the numeric published port with `FIREMUD_POSTGRES_PORT`. Database and user must be simple identifiers; connection strings, defaulted targets and automatic target rewrites are not accepted. The active Docker context must use a local Unix socket. The helpers require evidence that the existing running PostgreSQL container, published endpoint and database server identity match the explicitly selected target. Conflicting connection settings, missing or unreadable evidence and ambiguous identity cause refusal. Qualification requires noninteractive authentication to the selected endpoint without ambiguous ambient routing. Service resets require a supported, unambiguous existing service association and matching documented database, user and schema configuration; this does not prove arbitrary application runtime configuration. An initially stopped or missing service is refused before mutation. This helper requires the correct named service in the selected project to be running and all clients to remain stopped until the reset finishes. If the service cannot start, for example after a failed migration, this helper cannot repair it; stop and consult the owner. For an initially running service whose association is proved, the helper restarts the same pinned container after repair and does not recreate the service. Server-wide shutdown and reopening use the separate `postgres` maintenance database. All local checkouts and databases share a host-wide lock through `flock` on `/tmp/firemud-compose-postgres-restore.lock`. Keep this directory in place. The next cooperating restore or Account reset waits for that lock. The lock coordinates only these helpers; it does not protect against out-of-band Compose recreation or replacement of the database server. Connection strings are not accepted as local restore database names. The scheduled helper needs temporary disk space for the download and the full decompressed SQL file. If loading fails, the helper leaves PostgreSQL closed. A closed, unreadable or ambiguous target is refused; the helper does not automatically reopen it to retry. Follow the interrupted local recovery guidance below before retrying. On any other server `restore-db.sh` and `restore-latest-db.sh` conservatively refuse a dump that may hold Account's data. If either helper cannot finish checking the dump, it refuses the remote restore. The scheduled helper examines plain SQL, so even benign row content can make ownership ambiguous and cause refusal. Refusal is not proof that the dump contains Account data. Confirm backup ownership through trusted recovery evidence with the recovery owner; do not bypass the refusal or treat an ambiguous dump as safe.

## Interrupted local PostgreSQL recovery

If a restore leaves PostgreSQL closed, keep clients and affected workloads stopped. Confirm the exact local Compose project, existing database server, intended database and responsible recovery owner. Preserve and review the failed restore evidence and trusted backup provenance. Coordinate exclusively with the recovery owner under the same host-wide cooperative restore lock; do not proceed if another operation is active or if out-of-band changes cannot be excluded.

These helpers do not provide an interrupted-restore reopen procedure. The recovery owner must establish target identity and provenance and approve a deliberate reopen method for that identified local server before any retry. If identity, provenance, exclusive coordination or an approved method cannot be established, leave the server closed and escalate to the recovery owner. Do not use a different server, automatic reopen or an improvised recovery procedure. After a deliberately authorized reopen and correction of the original failure, restart the restore from the beginning so its target and safety checks run again. Keep clients stopped until the restore and its safety checks succeed. This local helper guidance is not authorization to reopen player-facing traffic; the [current operator fallback](../../design/architecture/system-architecture-redis-reset-and-recovery.md#current-operator-fallback) remains fail-closed when required recovery evidence is unavailable.

## Kubernetes bootstrap

Use `restore-cluster.sh <backup-name> [target-namespace]`. The target defaults to `FIREMUD_K8S_NAMESPACE` or `firemud`. For a drill, prepare the target namespace before running the manual workflow. Require Kubernetes quota admission and an unscoped ResourceQuota named `firemud-restore-quarantine` with `spec.hard.pods` set to `"0"`. Wait for the controller to report the same limit and zero usage. Scale Account to zero if present and wait for **all** pods in the target to disappear. An empty namespace without the quota fails the check.

The helper checks quarantine before and after Velero runs. It never changes the quota or starts workloads. Keep the quota in place until the recovery controller authorizes release. A completed bootstrap alone provides no evidence that a recovered service can accept traffic.

## Choosing The Right Script

- Use `restore-db.sh` or `restore-latest-db.sh` for local PostgreSQL restore flows.
- Use `reset-service-db.sh` for a service-scoped local schema rebuild.
- Use `restore-redis-aof.sh` only for local Redis debugging or reconstruction.
- Use `restore-cluster.sh` and `validate-external-credentials.sh` only when working on recovery or Kubernetes restore flows.

## Related Docs

- [system-architecture-backup-recovery.md](../../design/architecture/system-architecture-backup-recovery.md)
- [system-architecture-post-restore-hardening.md](../../design/architecture/system-architecture-post-restore-hardening.md)
