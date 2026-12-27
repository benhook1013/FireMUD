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
- Consultation: the owner requested an ongoing playtest on 2026-12-26 and agreed on the direction for keeping its data on 2026-12-27. The wording awaits human review.

## Context

Accounts, characters and progress need to last across updates for the playtest to be useful. [ADR 0185](./adr-0185-no-data-carry-over-before-v1.md) describes how pre-v1 updates handle data.

## Decision

Once installed, the playtest server keeps one world through updates to `develop`. Nothing resets it automatically.

Updates wait until nobody is connected, for at most a day. Even a connection that never signs in could otherwise delay updates indefinitely. The installer refuses a version that cannot keep the existing data, including one that changes or removes an applied migration or inserts a migration before one already applied. The installed version keeps running. The usual fix is a new release with a one-time conversion during the update. Starting a new world is the fallback and needs the owner's agreement.

For an update, stop the services and copy the data before applying new migrations. If the update fails, restore the previous version and its data. Take an encrypted backup every day and copy it off the server.

On this single-server installation, backup and restore move PostgreSQL and Coordination Redis together, taken at one moment with every service stopped, and never one without the other. This differs from [ADR 0015](./adr-0015-online-backup-and-environment-wide-cold-start-recovery.md) and from [Redis Persistence](../system-architecture-backup-recovery.md#redis-persistence), which say that Redis is never restored from a backup and that PostgreSQL comes back with an empty Coordination Redis. Those rules stay in force everywhere else. Here PLAY needs records from both stores, and an empty Redis would refuse every player.

## Alternatives Considered

Automatically starting a fresh world would keep the server current at the cost of everyone's progress. Waiting for a safe update lets people continue playing.

## Consequences

- The playtest server can fall behind `develop` while a conversion is prepared.
- The playtest gives no evidence for production upgrades or recovery.
- Once the playtest server runs, it replaces the dev-demo workflow that resets its namespace.

## Reversibility and Revisit Triggers

Ends at the first v1 release, when ordinary migration rules apply everywhere. Revisit if refused updates become frequent, or when anyone other than the owner plays there.
