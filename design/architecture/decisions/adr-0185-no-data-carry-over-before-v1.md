# ADR 0185: Updating Data Before v1

## Status

Proposed - Pending Human Review

## Implementation Status

The kept world has not been installed. The owner agreed on the direction of this amendment on 2026-12-27. Its wording awaits human review. The original decision, accepted on 2026-11-28, still governs until then.

## Canonical Design

- [Database Migrations](../system-architecture-database-migrations.md)
- [Identifier Glossary](../system-architecture-identifier-glossary.md)

## Decision Record

- Human review status: Pending
- Human review date: Not yet reviewed
- Human review disposition: Pending
- Review source: `AI-AUTHORED-PENDING`
- Decision date: 2026-11-18
- Decision key: `DATA-CARRY-01`
- Primary capability: `SF-2.3` durable cross-service coordination and idempotency
- Affected capabilities: `SF-2.1`, `AR-1.5`, `PO-4.4`
- Decision owner: FireMUD human product and architecture owner
- Consultation: the owner chose disposable preview data on 2026-11-18 and asked on 2026-12-27 to keep the first persistent playtest world through updates.

## Context

Resetting a seeded test environment is usually simpler than maintaining code for old data. Resetting the [kept playtest world](./adr-0188-one-kept-playtest-world-before-v1.md) would erase accounts, characters and players' progress.

## Decision

Before v1, avoid writing code for old data by default. Until the kept playtest world is installed, all pre-v1 application data is disposable. Every other environment stays disposable after that. For disposable environments, replace the old format directly and reset and reseed after stopping writers and passing the [reset checks](../system-architecture-database-migrations.md#version-aware-migration-checklist).

Once that world is installed, write a one-time conversion when an update needs one to keep its data. Stop the old writers, convert and verify the data during the update, then start the new version. Remove the conversion step once the kept server has moved past it. Preserve applied migration history. The running game reads and writes only the new format. Do not add dual reads, dual writes or a compatibility layer.

Old and new binaries never share a database before v1. From the first v1 release, the usual expand/migrate/contract and [identifier mapping rules](./adr-0082-semantic-boundary-for-cross-service-identifier-migration.md) apply. A reset must wait while an external action is in progress or its outcome is unproved.

This decision covers data only. Security, protocol and in-flight runtime correctness rules, such as crash-recovery evidence, still apply. Before resetting any store that contains irreversible external-action results, establish that every still-eligible exact retry or reconciliation read can recover its original durable owner result under [ADR 0048](./adr-0048-durable-idempotent-operator-write-execution.md), including committed actions whose response was lost. Otherwise, prove the action family's documented retry and reconciliation window has ended and fence delayed requests from executing again before discarding the receipt. If either outcome evidence or retry eligibility is uncertain, block the reset. A provider reset or a replay rejection does not substitute for returning a result to a still-eligible retry.

## Consequences

- Preview and dev-demo deploys start with a fresh, reseeded database after the reset checks.
- If a release cannot keep the playtest data, [the updater refuses it](./adr-0188-one-kept-playtest-world-before-v1.md#decision). The installed release stays in use.

## Alternatives Considered

Resetting every world on every change would erase the ongoing playtest. Supporting old formats in the running game would make every deployment pay for a change that only one server needs once.

## Reversibility and Revisit Triggers

Ends at the first v1 release. Revisit earlier if another environment needs to keep its data.
