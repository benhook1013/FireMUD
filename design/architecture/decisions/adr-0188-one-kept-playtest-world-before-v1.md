# ADR 0188: One Kept Playtest World Before v1

## Status

Proposed - Pending Human Review

## Implementation Status

Not implemented. The server tooling is in [`dev-tools/hosted/playtest`](../../../dev-tools/hosted/playtest/README.md) and nothing is installed.

## Canonical Design

- [CI/CD](../system-architecture-cicd.md)
- [Database Migrations](../system-architecture-database-migrations.md)
- [Backup & Disaster Recovery](../system-architecture-backup-recovery.md)

## Decision Record

- Human review status: Pending
- Human review date: Not yet reviewed
- Human review disposition: Pending
- Review source: `AI-AUTHORED-PENDING`
- Decision date: 2026-12-26
- Decision key: `PLAYTEST-WORLD-01`
- Primary capability: `PO-4.4` smoke, canary, incident evidence, and architecture conformance proof
- Affected capabilities: `SF-2.3`, `AR-1.5`
- Decision owner: FireMUD human product and architecture owner
- Consultation: on 2026-12-26 the owner asked for current `develop` on this server as the ongoing playtest; whether its world is kept through updates is what this record asks them to settle

## Context

[ADR 0185](./adr-0185-no-data-carry-over-before-v1.md) makes all pre-v1 data disposable and says dev-demo deploys always start empty. It asks to be revisited when an environment is declared to hold data worth keeping. An ongoing playtest is such an environment: a world, accounts and characters that vanish with each update can't be played in for long.

## Decision

Exactly one environment, the playtest server that runs current `develop`, keeps its data through updates. Every other pre-v1 environment stays disposable.

An update keeps the world when the new version only adds migrations after the ones already applied. It stops every service, copies the data, and then runs the new migrations. A version that changed or removed an applied migration, or that adds one before it, is refused before anything changes.

ADR 0185 otherwise stands. No legacy tables, compatibility readers or mappings are written for the playtest world, and a schema change may still replace a representation or edit an unmerged migration. When a version is refused, for this or any other reason that it can't take the existing data, the installed version keeps running, and the owner decides between a new world and waiting. Nothing resets the playtest world automatically.

Updates wait until nobody is connected, for at most a day. A connection needs no sign-in, so a stranger could otherwise hold them up for ever. A failed update restores the previous data and version. An encrypted backup is taken every day and copied off the server.

On this single-server installation, backup and restore move PostgreSQL and Coordination Redis together, taken at one moment with every service stopped, and never one without the other. This differs from [ADR 0015](./adr-0015-online-backup-and-environment-wide-cold-start-recovery.md) and from [Redis Persistence](../system-architecture-backup-recovery.md#redis-persistence), which say that Redis is never restored from a backup and that PostgreSQL comes back with an empty Coordination Redis. Those rules stay in force everywhere else. Here PLAY needs records from both stores, and an empty Redis would refuse every player.

## Alternatives Considered

- **Start empty on every deploy, as ADR 0185 says now.** Simplest, but nothing done in a playtest would last.
- **Promise migrations for the playtest world.** This brings back the compatibility work that ADR 0185 removed, for one environment.

## Consequences

- The playtest server can fall behind `develop` until the owner agrees to a new world.
- The world is a convenience for playtesting, not a promise. It gives no evidence for production upgrades or recovery.
- Dev-demo's own workflow, which resets its namespace, is replaced by the playtest server and removed once that runs.

## Reversibility and Revisit Triggers

Ends at the first v1 release, when ordinary migration rules apply everywhere. Revisit if refused updates become frequent, or when anyone other than the owner plays there.
