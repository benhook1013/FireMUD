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

- `reset-service-db.sh`
  - Drops only the tables owned by one service's migrations plus that service's Flyway history table, then reruns that service's Flyway migrations.
  - Intended for service-scoped local rebuilds when full database wipe/clean is too broad.

- `restore-redis-aof.sh`
  - Replaces the local Coordination Redis persisted data with a provided AOF file and restarts the local Redis service.

- `restore-cluster.sh`
  - Bootstraps ConfigMaps only from the backed-up `firemud` namespace. It leaves credentials, volumes and workload release to the [recovery process](../../design/architecture/system-architecture-backup-recovery.md#kubernetes-production).

- `validate-external-credentials.sh`
  - Validates environment external-credential evidence after restore before traffic can reopen.

Account [ties some waits to one run of its database server](../../design/architecture/system-architecture-jwt-and-token-contracts.md#initial-gameplay-login-disposal), and one that has lost its connections can't be seen. So the scripts that change Account's data use the Compose PostgreSQL, close it to the network, and restart it before it opens again. The dump helpers load one transaction. For local Compose operations, explicitly select the project with `COMPOSE_PROJECT_NAME`, the database with `FIREMUD_POSTGRES_DB`, the user with `FIREMUD_POSTGRES_USER`, the literal IPv4 loopback address `127.0.0.1` with `FIREMUD_POSTGRES_HOST`, and the numeric published port with `FIREMUD_POSTGRES_PORT`. Database and user must be simple identifiers; connection strings, defaulted targets and automatic target rewrites are not accepted. The active Docker context must use a local Unix socket. The helpers require evidence that the existing running PostgreSQL container, published endpoint and database server identity match the explicitly selected target. Conflicting connection settings, missing or unreadable evidence and ambiguous identity cause refusal. Qualification requires noninteractive authentication to the selected endpoint without ambiguous ambient routing. Service resets require a supported, unambiguous existing service association and matching documented database, user and schema configuration; this does not prove arbitrary application runtime configuration. The helper preserves the original running or stopped service status and does not recreate the service. Server-wide shutdown and reopening use the separate `postgres` maintenance database. All local checkouts and databases share a host-wide lock through `flock` on `/tmp/firemud-compose-postgres-restore.lock`. Keep this directory in place. The next cooperating restore or Account reset waits for that lock. The lock coordinates only these helpers; it does not protect against out-of-band Compose recreation or replacement of the database server. Connection strings are not accepted as local restore database names. The scheduled helper needs temporary disk space for the download and the full decompressed SQL file. If loading fails, the helper leaves PostgreSQL closed. A closed, unreadable or ambiguous target is refused; the helper does not automatically reopen it to retry. Keep clients stopped, correct the failure, confirm the exact Compose project and intended database, and have the operator deliberately reopen the identified local server through the existing operator procedure before retrying from the beginning. Do not resume clients until the restore and its safety checks succeed. On any other server `restore-db.sh` and `restore-latest-db.sh` conservatively refuse a dump that may hold Account's data. The scheduled helper examines plain SQL, so even benign row content can make ownership ambiguous and cause refusal. Refusal is not proof that the dump contains Account data. Confirm backup ownership through trusted recovery evidence with the recovery owner; do not bypass the refusal or treat an ambiguous dump as safe.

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
