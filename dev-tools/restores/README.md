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

Account [ties some waits to one run of its database server](../../design/architecture/system-architecture-jwt-and-token-contracts.md#initial-gameplay-login-disposal), and one that has lost its connections can't be seen. So the scripts that change Account's data use the Compose PostgreSQL, close it to the network, and restart it before it opens again. The dump helpers load one transaction. With the local Compose server, an explicit `FIREMUD_POSTGRES_DB` names the restore database; otherwise the container's configured database is used. Server-wide shutdown and reopening use the separate `postgres` maintenance database. All local checkouts and databases share a host-wide lock through `flock` on `/tmp/firemud-compose-postgres-restore.lock`. Keep this directory in place. The next restore or Account reset waits until the first finishes closing, loading and reopening the server. Connection strings are not accepted as local restore database names. The scheduled helper needs temporary disk space for the download and the full decompressed SQL file. If loading fails, the helper leaves PostgreSQL closed. Correct the failure and rerun the restore before resuming clients. On any other server `restore-db.sh` and `restore-latest-db.sh` refuse a dump that holds Account's data.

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
