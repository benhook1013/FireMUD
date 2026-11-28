# FireMUD System Architecture: Database Migrations

This document is the current target authority for SQL persistence, schema ownership, migration compatibility, and cross-service identifier migration classification and routing. Each service owns its logical PostgreSQL schema and applies its own Flyway history; reusable migration artifacts are adopter-local, not a central schema authority. For identifier migrations, this document classifies and routes the change; concrete mapping and workflow authority remains with the affected relationship or version-graph owner under [ADR 0082](./decisions/adr-0082-semantic-boundary-for-cross-service-identifier-migration.md).

## Implementation Notes

- FireMUD’s SQL target state is `jOOQ + Flyway`, with Flyway as the canonical schema authority and `jOOQ` generation/execution as the intended runtime access model for SQL-backed services.
- The `02.19` convergence family is now closed at the platform boundary: SQL-backed services use `jOOQ + Flyway`, and repo-wide Hibernate/JPA runtime support has been removed rather than preserved as a second persistence path.
- Plain or dynamic SQL is permitted only as a narrow, proven escape hatch for a PostgreSQL feature that the applicable generated jOOQ/DSL surface cannot express; it is not a second repository or schema model.
- The target contract below is authoritative even where implementation notes identify incomplete migration wiring, generated-code adoption, or focused proof.

---

## Migration Tool

- **Flyway** is used for all schema migrations.
- The root `build.gradle.kts` applies the `org.flywaydb.flyway` plugin and adds
  `flyway-core`, `flyway-database-postgresql`, and the PostgreSQL driver for
  every SQL-backed service module under `services/`.
- Versioned SQL files live under each service in `src/main/resources/db/migration/`.
- Migrations follow the `V<version>__<description>.sql` naming convention.
- Every service-local module begins with a `V1` baseline migration. On unsquashed services that is still usually `V1__init.sql`; on destructive pre-v1 squash targets it becomes a canonical `V1__baseline.sql` that replaces the older local chain.
- Shared saga migrations live in the `common-saga` module under `src/main/resources/db/migration/saga`. Current standalone service configurations broadly retain the combined `classpath:db/migration,classpath:db/migration/saga` Flyway locations as implementation drift, including services without a classified Saga workflow; the target permits that location only for an explicitly classified adopter. A multi-service runtime that shares one classpath must instead select service-scoped migration locations so duplicate `V1__baseline.sql` resources cannot collide. [`RuntimeRegionStatusRepositoryIntegrationTest`](../../services/game-session-service/src/test/java/integration/net/firedevops/firemud/gamesession/repository/RuntimeRegionStatusRepositoryIntegrationTest.java) demonstrates the existing scoped-location pattern by pointing Flyway only at the game-session service's `src/main/resources/db/migration` directory; dedicated multi-service-startup proof remains absent. Machine-enforced adopter opt-in and repository-wide classification remain unimplemented.
- `spring.flyway.enabled=true` in `application.yml` triggers migration execution on startup.
- SQL-backed service `application.yml` files also carry an explicit `spring.flyway.table` contract in the same `flyway_schema_history_<service_schema>` form used by local destructive reset tooling and hosted/runtime manifests, so plain service boot does not silently fall back to bare `flyway_schema_history`.
- Generated `jOOQ` sources derive from these migrated schemas rather than from a second hand-maintained SQL model.
- The shared `jOOQ` foundation exposes a canonical `:service:generateJooq` task that derives DSL code directly from `src/main/resources/db/migration/*.sql`.
- Flyway reads connection settings from the `FIREMUD_POSTGRES_*` environment variables described in
  [Environment & Secrets](./infrastructure/environment-and-secrets.md).
- Local destructive reset and standalone Gradle Flyway workflows also need the owning service schema and Flyway history table to stay aligned with the runtime service configuration. In this repo that means local tooling should preserve `SERVICE_SCHEMA`, `SPRING_FLYWAY_TABLE`, `FLYWAY_SCHEMAS`, `FLYWAY_DEFAULT_SCHEMA`, and `FLYWAY_TABLE` instead of silently falling back to `public` and the default `flyway_schema_history`.
- SQL migrations are the default and Java-based callbacks are avoided. Game Session's remote-followup target-instance/effect identity and gameplay-command recovery-index DDL are now direct SQL in its `V1__baseline.sql`; Java migrations are no longer active for that service. Remaining migration and focused-proof gaps are recorded in the [shared runtime and persistence tracker](../project-management/implementation-tracking/shared-runtime-contracts-and-persistence.md#packet-5-tail-and-packet-6-p0-status-and-proof-gaps).

## Per-Service Organization

- Every microservice maintains its own migration folder and changelog.
- Service Flyway migrations own only schema-scoped objects in that service's schema. Shared database- or cluster-scoped objects such as extensions, roles, and cluster settings have one platform/database owner and a versioned infrastructure/database migration lineage; service migrations may assert those prerequisites but must not independently create or upgrade them.
- Schemas are isolated: services never modify each other's tables.
- Tables reside in dedicated schemas for each service to ensure isolation.
  Schema names match the owning service (for example `account_service`). See
  [Multi-Tenancy](./system-architecture-multi-tenancy.md) for details.
- Shared schema components such as the Saga tables are defined in the
  `common-saga` module with reusable migration artifacts, but are still applied
  **inside each adopting service schema**:
  - The `common-saga` module contains the shared saga table migrations described in
    [System Architecture – Transactions](./system-architecture-transactions.md).
  - **Target-state adopter rule:** Only services that adopt these shared tables include `common-saga` as a dependency and expose both `classpath:db/migration` and `classpath:db/migration/saga` to Flyway at startup. Current standalone configurations may still expose the combined locations, including for services without a classified Saga workflow; that is implementation drift, not adopter classification, until the repository-wide classification and machine-enforced opt-in are complete.
  - Saga tables are created inside the owning service schema via the shared `${serviceSchema}.saga_*` migrations rather than a separate dedicated `saga` schema.
- New migrations are committed alongside service code so history stays with the owning service.

Shared migration artifacts use a collision-free versioning convention relative to adopter-local migrations. Default Flyway ordering and validation remain enabled. Before allocating a new service-local version, inspect the immutable receiving parent’s complete effective migration set, including every shared location loaded by that service; the new version must be strictly greater than that combined local/shared frontier. A new shared migration must be strictly greater than every adopting service’s effective frontier, so a service-local extension cannot make the next shared migration an ignored lower version. Compare added artifacts against the receiving parent with the existing Flyway version checker, and prove fresh bootstrap and upgrade from the actual installed combined history. A manually dispatched CI run must supply the receiving parent’s full immutable commit SHA; CI fetches that exact commit when needed and fails if it is unavailable so the same parent comparison remains in force. Re-version only never-applied candidate artifacts when correcting allocation; preserve their SQL bytes and every applied artifact’s filename and checksum. An applied shared migration is never renumbered, rewritten, or silently replaced; a shared change is a new compatible migration under that convention. A physical PostgreSQL cluster or database may host multiple service schemas, but that does not permit cross-service DDL, foreign keys, direct table reads, or one service to advance or repair another service's Flyway history.

### Sealed Runtime-Family Catalog Epochs

The owner-local catalogs for [World](./microservices/world-management-service/api-contracts.md#owner-local-runtime-family-catalog-read), [Entity](./microservices/entity-management-service/api-contracts.md#owner-local-runtime-family-catalog-read), [Automation](./microservices/automation-scripting-service/api-contracts.md#owner-local-runtime-family-catalog-read), [Social](./microservices/social-groups-service/api-contracts.md#owner-local-runtime-family-catalog-read), and [Game Session](./microservices/game-session-service/runtime-and-data.md#owner-local-runtime-family-catalog) seal installed PostgreSQL definitions, classifications and counted Flyway history. Every subsequent owner or adopted shared migration that changes these inputs requires an explicit next owner epoch in its reviewed forward migration batch. End that batch with the owner-local catalog installation and seal after the other definitions are installed; an ordinary new Flyway history row can itself change the catalog even when payload tables are untouched.

Keep the census function, catalog-installation history exclusions and successful-installation predicate aligned. A catalog installer's own Flyway row is recorded after its SQL runs, so its exact successful installation must be independently qualified as in World V1047; sealing a snapshot before that row appears without the corresponding owner binding is insufficient. Preserve every prior epoch, snapshot, applied migration and checksum. Never edit history or reseal an old epoch to make a failed read pass.

For an intentional drop or rename of a classified relation, the reviewed forward migration must update the owner-local classification in the same transaction as the DDL. Temporarily remove only the classification immutability trigger needed for that change, replace the affected classification rows, and restore that trigger before sealing the next epoch. Preserve historical snapshots and epochs. The [Game Session catalog owner](./microservices/game-session-service/runtime-and-data.md#owner-local-runtime-family-catalog) provides the concrete census and exact post-SQL installation-marker contract. A new payload table or counted history row also needs the next seal, even when no classification row is removed. Prove fresh bootstrap, upgrade from retained installed history, refusal before the new seal and exact new-epoch readback on disposable PostgreSQL.

PostgreSQL upgrades can change rendered routine, view, constraint, trigger, type or sequence definitions. If the upgraded engine changes sealed bytes, reads remain failed closed until a reviewed forward catalog installation explicitly seals the next epoch against that installed engine and migration history. Prove the upgrade and new-epoch readback on disposable PostgreSQL with retained rows before relying on the new catalog, then reacquire dependent snapshots under their owning contracts. Unavailable or contradictory evidence is not an empty catalog or permission to auto-repair history.

### Objective Compatibility Gates

Every shape-changing migration evaluates two independent questions:

1. Can an older and newer application binary read or write the database during deployment, rollback, recovery, or another supported compatibility window?
2. Does retained durable data, including any non-Retired game version, still require the old representation to remain readable or reconstructable?

If either answer is yes, use expand/migrate/contract. Expand introduces a representation compatible with supported readers and writers; migrate backfills and verifies retained data; contract removes the old representation only after binary compatibility, rollback, and every retained-data or game-version dependency has ended under its owning lifecycle and retention policy.

Direct replacement is allowed only when both answers are no and all call sites, tests, migrations, generated SQL access, deployment configuration, and documentation can converge atomically. Before v1, [ADR 0185](decisions/adr-0185-no-data-carry-over-before-v1.md) makes pre-v1 application data disposable, so it need not carry over. Its reset gate still requires preserving eligible irreversible external-action results or proving their retry and reconciliation window has ended and fencing delayed execution before discarding those receipts; if unresolved, do not reset. The qualifying evidence is service- and environment-specific and must be recorded with the change. Retired or unsupported representations need not remain executable forever, but contraction must not outrun a declared obligation.

These gates apply equally to service-local schemas and adopter-local shared migrations. A fixed time window cannot override an actively retained game version or durable-data obligation.

### Version-Aware Migration Checklist

Before applying a destructive or shape-changing migration, apply the two compatibility gates above. Follow this checklist when supported binary overlap or retained data requires the old representation. For disposable pre-v1 data, apply [ADR 0185](decisions/adr-0185-no-data-carry-over-before-v1.md) and its independent reset-safety gate. Use the checklist for any remaining supported compatibility or retention obligation:

1. **Enumerate non-Retired versions**
   - Query the Game Design Service’s version metadata (or the service-local
     mirror of version state) to list all `version_id` values that are not in
     the Retired state (also referred to as “Archived” in some UIs) for the affected tenants.
   - Confirm which tables and columns participate in those versions’ template
     graphs (for example via ERD diagrams or schema documentation).
2. **Assess dependencies on the fields being changed**
   - For each non-Retired version, determine whether the column/table or JSON
     field being dropped, narrowed, or repurposed is still used in:
     - Published templates (world, entity, or asset mappings),
     - Procedural generation metadata, or
     - Runtime feature/config records that must remain readable for rollback.
   - If any non-Retired version still depends on the field, delay destructive
     changes and use additive migrations plus data backfills instead.
3. **Provide fixtures for older versions**
   - Maintain at least one fixture or seed dataset per major schema era that
     includes representative versioned graphs. Migration tests in CI should
     apply new migrations over these fixtures to ensure old versions remain
     loadable.
4. **Handle JSON/metadata schema versions**
   - When changing JSON structures (for example generator params or config
     blobs), introduce an explicit `schemaVersion` or equivalent discriminator.
   - Write migrations and code paths that can still read older `schemaVersion`
     values until all non-Retired versions that rely on them have been
     retired or upgraded.
5. **Align with version lifecycle**
   - Only drop or repurpose fields once all versions that depend on the old
     semantics have been Retired, in line with the lifecycle defined in
     [Versioning & Runtime Configuration](./system-architecture-versioning-runtime.md).
6. **Enforce deploy-order compatibility (expand/migrate/contract)**
   - Apply schema and code changes in three phases:
     - **Expand** – add new schema elements and ship dual-read/dual-write compatible code.
     - **Migrate** – backfill and verify old + new representations while mixed service versions are still running.
     - **Contract** – remove deprecated paths/columns only after compatibility windows and retirement checks pass.
   - Never combine incompatible reader/writer changes in one deploy step when services may roll independently.
7. **Run mixed-version CI checks**
   - CI must include at least one scenario where new migrations run with a mixed old/new service set (old readers with new schema and new readers with old-era data fixtures).
   - Destructive contract-phase migrations are blocked unless mixed-version compatibility checks and fixture-based rollback reads pass.

Services that own versioned templates (such as Game Design, World Management,
Entity Management, and Asset Storage) should reference this checklist in their
local docs and treat it as part of their migration review process.

Once a service has no active compatibility obligation, it may converge directly only when the objective evidence and atomic-convergence conditions above are recorded; project phase labels do not substitute for that evidence.

Direct replacements that take blocking DDL or change writer uniqueness require a quiesced deployment boundary when rolling old/new overlap is unsafe. The boundary must come from trusted deployment control, not a PR-controlled Helm value or a static `Recreate` strategy alone: first close the canonical writer Services and prove their EndpointSlices have no endpoints, then scale their owners to zero and prove that no old writer Pods remain before a new binary can start. Restore Service selectors only after the writers are stopped and verified; a failed closure or drain blocks activation and requires operator verification before retry. The migration itself must inspect its known schema prerequisites and reject unresolved active claims or retained-data conflicts before destructive DDL; an unknown environment state blocks activation. Recovery is roll-forward only: resolve the reported preflight conflict under its data owner and retry the same release or a corrected forward migration; do not restart old binaries against the changed uniqueness contract.

### Game Design script-patch identity migration preflight

Game Design migrations V26 and V27 are coordinated/recreate and roll-forward-only. Close and drain Game Design writers under the procedure above before activation; a pre-V26 binary must not overlap either migration or be restarted after V26 has changed participant-digest identity. Before either migration, use the deployed Game Design `SERVICE_SCHEMA` value (the `application.yml` default is `public`) to select and verify the target schema in the same `psql` session. Replace the example value with the exact deployed setting, then run the read-only preflight queries below and retain their results with the deployment record:

```sql
\set service_schema 'public'
SET search_path TO :"service_schema";
SELECT current_schema() AS selected_schema, current_schemas(false) AS search_path_schemas;
```

Confirm `selected_schema` matches the deployed Game Design `SERVICE_SCHEMA` before continuing. V26 requires exactly one distinct positive base candidate for each retained script-patch recorded-digest row. Run this diagnostic before V26; it lists rows with zero or multiple candidate bases, along with candidate base and script-only version IDs. V27 rejects every retained script-only version with an incomplete effective identity, including `DRAFT` rows, and every duplicate `(tenant_id, base_version_id, script_patch_version)` tuple, also including `DRAFT` rows. Neither migration chooses a retained winner or deletes conflicting evidence.

List unresolved V26 recorded-patch base mappings:

```sql
SELECT recorded.id AS recorded_digest_id,
       recorded.tenant_id,
       recorded.scope_value AS script_patch_version,
       COUNT(DISTINCT version_row.base_version_id) AS positive_base_count,
       COALESCE(
           ARRAY_AGG(DISTINCT version_row.base_version_id ORDER BY version_row.base_version_id)
               FILTER (WHERE version_row.id IS NOT NULL),
           ARRAY[]::BIGINT[]
       ) AS candidate_base_version_ids,
       COALESCE(
           ARRAY_AGG(DISTINCT version_row.id ORDER BY version_row.id)
               FILTER (WHERE version_row.id IS NOT NULL),
           ARRAY[]::BIGINT[]
       ) AS candidate_script_version_ids
FROM publish_recorded_participant_digest AS recorded
LEFT JOIN version AS version_row
  ON version_row.tenant_id = recorded.tenant_id
 AND version_row.script_patch_version = recorded.scope_value
 AND version_row.is_script_only = TRUE
 AND version_row.base_version_id IS NOT NULL
 AND version_row.base_version_id > 0
WHERE recorded.publish_type = 'SCRIPT_PATCH'
GROUP BY recorded.id, recorded.tenant_id, recorded.scope_value
HAVING COUNT(DISTINCT version_row.base_version_id) <> 1
ORDER BY recorded.tenant_id, recorded.id;
```

For every returned row, the Game Design data owner must adjudicate the exact recorded digest against authoritative retained publication evidence and identify the one correct positive base. Zero candidates or multiple candidates remain unresolved until that owner records a justified disposition; do not infer a base from lifecycle state or choose among candidates automatically. Resolve the retained evidence under owner authority before retrying V26, then rerun the diagnostic and require zero rows. Do not rewrite either migration to bypass unresolved history.

List unresolved V26 script-patch attempt participant evidence. V25 may leave a nonfailed attempt without a positive base when its exact version identity could not be recovered; V26 then cannot scope its participant evidence from the parent attempt. This query lists each affected participant row, the attempt's stored identity, and any exact retained version candidate for owner adjudication:

```sql
SELECT attempt.id AS publish_attempt_id,
       attempt.tenant_id,
       attempt.status AS attempt_status,
       attempt.version_id AS attempt_version_id,
       attempt.script_patch_version AS attempt_script_patch_version,
       attempt.base_version_id AS attempt_base_version_id,
       participant.id AS participant_digest_id,
       participant.participant_key,
       participant.scope_value,
       candidate.id AS candidate_version_id,
       candidate.base_version_id AS candidate_base_version_id
FROM publish_attempt_participant_digest AS participant
JOIN publish_attempt AS attempt
  ON attempt.id = participant.publish_attempt_id
LEFT JOIN version AS candidate
  ON candidate.id = attempt.version_id
 AND candidate.tenant_id = attempt.tenant_id
 AND candidate.is_script_only = TRUE
 AND candidate.script_patch_version = attempt.script_patch_version
WHERE attempt.publish_type = 'SCRIPT_PATCH'
  AND attempt.status <> 'FAILED'
  AND (attempt.base_version_id IS NULL OR attempt.base_version_id <= 0)
ORDER BY attempt.tenant_id, attempt.id, participant.id;
```

For every returned participant row, the Game Design data owner must compare the attempt and candidate identities with authoritative retained publication evidence and determine whether one exact positive base is justified. A missing candidate, mismatched candidate identity, or candidate with a null/nonpositive base remains unresolved; do not infer identity from another tenant-wide patch row or lifecycle state. Resolve or quarantine the retained attempt only under the owner's documented disposition, preserve its participant evidence, and rerun the diagnostic before retrying V26. Failed attempts are excluded because the V26 guard intentionally excludes their participant evidence. The attempt's exact version identifier is unique, so this lookup has no candidate-group ambiguity to adjudicate; the recorded-digest query above separately reports its potentially ambiguous patch-to-base mapping.

List incomplete identities with their lifecycle state:

```sql
SELECT id, tenant_id, version_state, base_version_id, script_patch_version
FROM version
WHERE is_script_only = TRUE
  AND (
      base_version_id IS NULL
      OR base_version_id <= 0
      OR script_patch_version IS NULL
      OR script_patch_version = ''
  )
ORDER BY tenant_id, id;
```

List duplicate effective identities and all candidate version IDs:

```sql
SELECT tenant_id, base_version_id, script_patch_version,
       COUNT(*) AS row_count,
       ARRAY_AGG(id ORDER BY id) AS version_ids,
       ARRAY_AGG(version_state ORDER BY id) AS version_states
FROM version
WHERE is_script_only = TRUE
  AND base_version_id IS NOT NULL
  AND base_version_id > 0
  AND script_patch_version IS NOT NULL
  AND script_patch_version <> ''
GROUP BY tenant_id, base_version_id, script_patch_version
HAVING COUNT(*) > 1
ORDER BY tenant_id, base_version_id, script_patch_version;
```

For each returned row, the Game Design data owner must establish the effective identity from authoritative retained publication evidence. Correct an incomplete tuple only when that evidence proves one positive base and non-empty patch identity. For duplicates, retain any published, active, or otherwise referenced version and do not infer a winner from lifecycle ordering or delete retained publication evidence. If multiple non-disposable retained versions still claim the same tuple, keep V27 blocked until an owner-approved forward disposition preserves their required reads. A conflicting draft may be quarantined and removed only after the owner confirms it is an abandoned `DRAFT`, has no release bundle or active/launch/remap dependency, and has no dependent publish attempt or artifact workflow that still requires it. Check incoming foreign keys before removal with:

```sql
SELECT conrelid::regclass AS referencing_table,
       conname,
       pg_get_constraintdef(oid) AS constraint_definition
FROM pg_constraint
WHERE contype = 'f'
  AND confrelid = 'version'::regclass
ORDER BY conrelid::regclass::text, conname;
```

This catalog query identifies enforced references, not all domain-level reachability; the owner must also check release bundles, launch descriptors, remap sets, publish attempts, and asset workflows for the exact candidate IDs. If the draft cannot be proved disposable, the migration remains blocked for owner adjudication. After correction or approved draft removal, rerun both queries and require zero rows before retrying the same release. Never broaden the migration to rewrite or delete retained rows to make V27 pass.

[ADR 0185](decisions/adr-0185-no-data-carry-over-before-v1.md) requires every pre-v1 dev-demo deploy to use a fresh, reseeded database after the reset-safety gate. Until the fresh-deploy target is implemented, the trusted dev-demo workflow uses a clean namespace reset for ordinary pushes. A push that first adds the Game Session or Automation V2 Flyway migration, Account V25 profile-identity migration, or an Account V1040.1, V1040.2, V1040.3, V1040.5, or V1040.6 capacity-origin migration in the trusted deployed-to-target range instead preserves the runtime database and uses the quiesced activation path. That path first proves the reserved nonmatching selector does not match a Pod, replaces each canonical Account, Game Session, and Automation Service selector, verifies each readback, and waits until all matching EndpointSlices contain no endpoints. It then scales all three writers to zero. Before restoring the canonical Service selectors, it verifies that each existing Deployment has observed its current generation at zero desired replicas, that the writer ReplicaSets request zero replicas, and that no writer Pods remain. If selector mutation, endpoint observation, scaling, or drain proof fails, the helper aborts before migration activation and attempts to leave the canonical Services closed. If closure cannot be verified or reapplied, an operator must verify and repair admission before retrying. Account writer quiescence also protects V25 profile uniqueness and the supported capacity-origin refusal guards and slot backfill. Edits or deletions of an existing supported migration fail before namespace mutation because retained-database and Flyway checksum state are uncertain. Other Flyway migrations in the exact deployed-to-target Git range fail detection before namespace mutation until explicit trusted support exists; non-migration pushes retain the clean reset. Both pushes and redispatches use only the exact deployed-head annotation from the owned `dev` namespace as the classification base and require valid Git ancestry to the target. A supplied push before-SHA can add an ancestry check but never replaces that deployed-head base. Missing or ambiguous namespace evidence stops the workflow before namespace mutation. All dev-demo namespace deletions refuse pending deployment and bootstrap annotations and bind the verified namespace UID and fresh resource version to deletion. The ordinary reset also requires the classified UID and deployed head to match the current namespace. Retained activation refuses either hold during classification and rechecks both when recording the migration intent. The workflow records the run, attempt, source head and target head in a pending deployment annotation on the exact namespace before quiescing writers or applying Helm. On the clean path it binds the hold to the UID returned by the owned Namespace creation. After Helm succeeds, a single version-fenced namespace update records the target head and transfers that exact deployment hold to the same attempt's bootstrap hold on both paths. The hold remains in place during readiness. Bootstrap intent capture verifies the exact held namespace and attempt before sending. If readiness fails before bootstrap sends, the hold still protects the deployed release. Any unresolved hold blocks later deployment classification before namespace mutation until the deployment owner verifies the exact namespace, Helm release and Flyway state. If the namespace already records the target SHA, classification stops before namespace mutation. A failed rollout or smoke check after the Helm release was recorded requires inspecting the existing release and migration state. Re-running that target must not convert the retained activation into an ordinary namespace reset.

The trusted dev-demo classifier holds Account V1040.4 before namespace mutation. The deployment owner must provide an enforced fence that excludes old Account, Game Session, and Automation writers through the diagnostic and admission of the exact new Helm workloads. The existing [read-only Account preflight](../../dev-tools/deploy/run-dev-account-v1040-4-probe.sh) can verify the deployed V1040–V1040.3 Flyway prefix and check for duplicate admission-attempt UUIDs. Duplicate data requires an Account-owned forward disposition. Deployment and Pod readbacks show state only at each observation, and dev-demo deploy/destroy concurrency does not exclude independent controller or operator mutations. A passing diagnostic therefore cannot authorize activation.

Account V1040.7 changes the retained refusal constraint to admit a new outcome. The trusted classifier holds that exact migration before namespace mutation, including when it appears in the same range as V1040.4. The deployment owner must establish an approved retained activation boundary with the affected writers and consumers stopped before enabling that path.

Account V1040.9 requires a typed cause on newly written capacity refusal decisions. Its forward check leaves historical refusal rows and existing checksums unchanged. The hosted dev-demo classifier keeps this unlisted migration held before startup until the deployment owner qualifies its retained activation.

Hosted candidate previews may activate a migration only when the trusted path independently proves both an isolated fresh database and absence of old writers. A newly recreated namespace or a manifest value is not database provenance when backing storage may be retained. If the preview credential cannot verify that proof, skip or fail the candidate activation before modifying its namespace; use the trusted post-merge quiesce path instead.

Migration changes use the canonical [Validation and Runtime Proof](../developer-workflows/validation-and-runtime-proof.md) workflow to select formatting, checks, and runtime proof, with execution results recorded in PR/CI evidence and, when applicable, synchronized into the owning implementation tracker. This document does not duplicate that workflow or act as a validation ledger.

#### Verification after the dev-demo target is recorded

The trusted workflow records `firemud.dev/last-dev-demo-head-sha` after staged deployment succeeds, before the remaining readiness, bootstrap and TCP smoke steps. That annotation records deployment, not successful runtime qualification. The [deployment classifier](../../dev-tools/deploy/detect-hosted-v2-migration-activation.sh) deliberately refuses the same target SHA; do not clear, rewind or replace the annotation, reset the namespace, or rerun Helm merely to repeat validation. The verification-only procedure below applies to an existing release whose original smoke-account bootstrap completed; it is not a workflow-resume or bootstrap-recovery mechanism. An authorized operator may verify that release and repeat only its remaining checks:

1. Arrange an exclusive verification window with the dev-demo deployment owner before the first readback. The owner must exclude concurrent deploys, destroys, reconciler redispatches, and manual mutations of the release or runtime namespace until the final readback. If that window cannot be secured or maintained, stop; readbacks alone cannot rule out an intervening change.
2. Recover the exact target SHA, namespace UID, Helm release name and revision, image identities, selected certificate profile, rendered manifest and values from the original deployment evidence. Before collecting new evidence, verify and record the exact Helm revision, owned `dev` namespace UID, and target SHA from its deployed-head annotation against that original deployment. Read the existing Helm release status and manifest and compare the running workloads and image identities with that exact revision. Missing original identities, a changed release, mixed target, incomplete deployment or ambiguous namespace stops verification and requires deployment-owner recovery; this procedure neither deploys nor authorizes repair.
3. Have each affected database owner verify the actual configured service schema and Flyway history against the target's immutable migration set, including exact versions, script names, checksums and successful installation. Retain that read-only result with the original deployment record. Missing, failed or contradictory history blocks continuation. Do not use `flywayRepair`, edit history, rerun migrations or infer migration success from the namespace annotation or Pod readiness.
4. Repeat the remaining readiness checks from the [trusted dev-demo workflow](../../.github/workflows/dev-demo.yml), using its original runtime/requester credential separation and selected certificate profile. The existing [`wait-for-hosted-runtime-rollouts.sh`](../../dev-tools/hosted/shared/wait-for-hosted-runtime-rollouts.sh) accepts `dev 120`. For the hosted-controller profile, also run [`wait-for-hosted-identity.sh`](../../dev-tools/hosted/preview/wait-for-hosted-identity.sh) with `dev-demo`, the exact target SHA, `dev` and `900`, then the workflow's operator `hosted-bridge` preflight against the retained rendered artifact, release and Telnet NodePort. Verify the workflow's application readiness endpoints too; rollout completion alone is not application readiness. Missing original inputs or any failed readiness check leaves qualification incomplete.
5. Confirm that the original smoke-account bootstrap completed and use that existing account, world, hostname, port and TLS trust configuration with [`hosted-login-look-smoke.sh`](../../dev-tools/hosted/shared/hosted-login-look-smoke.sh). Supply the original `SMOKE_TELNET_HOST`, `TCP_PORT`, `SMOKE_LOGIN_EMAIL`, `SMOKE_PASSWORD`, `SMOKE_WORLD` and any explicit CA input through their protected channels; never print credentials or weaken TLS or expected `LOGIN`/`PLAY`/`LOOK` outcomes. If bootstrap did not complete, stop for separately authorized Account/bootstrap recovery rather than creating replacement data as part of verification.
6. After collecting the readiness and smoke evidence and before releasing the window, read back and record the same Helm revision, owned namespace UID, and deployed target SHA. If any identity differs or cannot be verified, the new evidence does not qualify the release. Retain the before and after identities, readiness results, and smoke transcript together, explicitly separate from the original failed run. A failed repeat remains failed qualification; it is not permission to reset or redeploy.

#### When the original dev-demo bootstrap is incomplete or uncertain

A recorded target with an unsuccessful, skipped, cancelled, or unprovable bootstrap is not eligible for the verification-only smoke step. An Account creation response, a bootstrap Pod phase, an email lookup, or the presence of an authored world alone is not a durable success record for the exact original account and world. If the deployment owner cannot identify the original attempt and retained target, stop rather than infer them from the current namespace or a newer run. A source review can demonstrate this interruption window without identifying a historical incident.

For workflow versions with bootstrap evidence retention, obtain the original run and attempt's `dev-demo-bootstrap-intent-<run>-<attempt>` and, if present, `dev-demo-bootstrap-result-<run>-<attempt>` artifacts from that exact trusted run. The intent is retained before any bootstrap send. It records the workflow and attempt, the deployed-to-target comparison, namespace UID, deployed Helm revision, rendered-input digests and the stable Game Session request ID. The result retains only the Account UUID and the Game Session instance, tenant, template and numeric owner identifiers returned by the original bootstrap. It is available only after successful bootstrap and retains the exact intent. Keep both artifacts with the original deployment evidence before artifact expiry. These records give owners exact correlation inputs for their inspection. Verify the actual deployed image identities and Flyway history and have the owners establish the Account-to-Game Session identity mapping and World installation from their authoritative state.

Before owner readbacks, an operator may locally check that the downloaded intent and successful result match the expected original run, attempt, target SHA, namespace UID, Helm revision, Account UUID and Game Session instance. With the two artifact files saved locally as `intent.json` and `result.json`, run one command, substituting values from the original deployment evidence and retained result:

```sh
python3 dev-tools/hosted/dev-demo/write-bootstrap-result.py verify intent.json result.json \
  --run-id "$RUN_ID" --attempt "$ATTEMPT" --target-sha "$TARGET_SHA" \
  --namespace-uid "$NAMESPACE_UID" --helm-revision "$HELM_REVISION" \
  --account-uuid "$ACCOUNT_UUID" --game-session-id "$GAME_SESSION_ID"
```

The command prints only `bootstrap receipt verified` or `bootstrap receipt refused`. It checks artifact consistency and correlation only; it does not prove database state, account ownership, or the Game Session-to-World installation. Those facts still require the affected owners' independent authoritative readbacks below. A missing or refused result does not establish that bootstrap had no effect.

If bootstrap succeeds but the result upload fails, the workflow attempts to keep one verified result of up to 8 KiB in the `firemud.dev/pending-dev-demo-bootstrap-result` annotation on the same namespace UID and hold. Only the authorized namespace manager preserves it, using the current resource version. Read it with the original intent and apply the same verification procedure as for an uploaded result. Keep the hold and receipt through owner recovery. When authorized recovery resolves that exact hold, retire its receipt with it. Obtain the affected owners’ authoritative readbacks before repeating smoke. An absent result may reflect cancellation, lost response, cleanup or artifact retention failure, or genuinely unstarted bootstrap. An older run may have neither artifact. A positive no-start continuation would require all affected owners to prove the exact original operation had no effect and a durable fence to exclude any delayed original execution before they permit another attempt. The current workflow does not provide that proof or a repair path.

Keep the ordinary same-target refusal. Do not clear the annotation, create a new target to obtain a clean reset, rerun Helm, rerun player bootstrap, or use a different account or world. For a separately authorized owner recovery, the deployment owner first establishes the original attempt and retains the namespace UID, target SHA, Helm revision and exact Flyway evidence described above. Account then correlates the original bootstrap and exact Account UUID, and the Game Session and World owners confirm the exact installed authored-world binding and the durable bootstrap result. If any evidence is missing, ambiguous or mismatched, preserve the existing release and stop. Only if those owners establish that the original bootstrap had already completed may an authorized operator return to the verification-only procedure with that exact account and world. This handoff does not implement or authorize a resume or repair when completion cannot be established.

Qualify any future owner recovery mechanism on a disposable release before offering it to operators. At minimum prove interruption before durable bootstrap, durable bootstrap with the response lost, and wrong or missing account/world binding. In each refusal case verify that the original namespace UID, Helm revision, recorded SHA, and Flyway history remain unchanged, and that no replacement account, world, or bootstrap write occurs. In the completed-original case verify the same durable identities and a new smoke transcript without replaying deployment or bootstrap. Keep disposable proof separate from any production incident record.

### Cross-Service Identifier Migration

Classify each identifier migration before changing storage or wire shape:

- Preserve the existing logical identifier when referent, ownership scope, cardinality, and domain meaning are unchanged and only database representation, column name, wire representation, or storage encoding changes. Apply the relevant reader/writer compatibility gates.
- Allocate a new identifier and create an explicit durable, typed old-to-new mapping when logical identity changes, including material semantic replacement, ownership/scope change, split, or merge. Mappings are idempotent, record type and lineage, and remain while retained versions, durable records, retries, reconciliation, audit, or rollback may reference the old identity. Splits and merges cannot use one ambiguous alias.
- The authoritative owner of the affected relationship or version graph coordinates the migration. Game Design owns published template and release graphs and validates World, Entity, configuration, asset, and automation references; other identifier families use their own domain authority. Services do not rewrite another owner's records or infer mappings from identifier shape.
- Published and Active release attestations are immutable. Replacements or explicitly authorized re-attestations create new records and lineage. Launch-critical consumers fail closed on unknown manifest `schemaVersion`; representation-compatible additive evolution may remain within a supported version.

Cross-service identifier migrations are design-time workflows, not ad-hoc SQL rewrites. The current implementation and proof of a complete durable migration workflow remain incomplete; target conformance must not be inferred from partial remap records or launch gates.

Runtime replacement adds a mandatory local schema consequence: each service that owns runtime state must record whether a family is S1 namespace-stable, S2 mapping-dependent, or S3 disposable. S1/S2 durable identity uses the tenant, `playableStateNamespaceId`, and owning-domain identity; immutable `playableStateScope` is separately persisted and exact-validated as policy/routing/authorization evidence, and the current `gameInstanceId` is validated separately as the active-instance authorization fence. Only an owner-declared S3 family includes `gameInstanceId` in durable identity. Unknown, unowned, or unclassified families block cutover. A `remapSetId` echoed by a caller is evidence to resolve, not proof that the owning service validated and applied the mapping. The lifecycle owner registry must include every new instance-owned family and its idempotent cleanup/acknowledgement contract before launch paths write it. Concrete scheduler and tick/effect family classifications belong to those owner documents; this migration rule does not assign every runtime row one blanket class. See [ADR 0122](./decisions/adr-0122-stable-playable-state-namespaces-for-runtime-replacement.md) and [ADR 0123](./decisions/adr-0123-database-authoritative-temporal-coordinated-world-lifecycle.md).

Runtime migration validation must keep `gameInstanceId` separate from S1/S2 identity and validate the exact runtime scope at the authoritative mutation boundary. The scope predicate and its active-instance authorization token must be checked atomically with enqueue, claim, or mutation, or immediately before apply against that authoritative token; a detached precheck cannot authorize later work. A stale, missing, or mismatched scope token fails closed.

Design-time multi-owner Draft tables likewise retain owner-local revisions/epochs and immutable base digests. Migrations must preserve durable per-owner outcomes and the synchronized commit-fence/read projection; they must not introduce a global epoch or cross-service foreign-key/transaction dependency. See [ADR 0129](./decisions/adr-0129-durable-fenced-multi-owner-draft-commits.md).

Release-attestation records are part of the same migration surface:

- Any schema change that alters the meaning of publish digests, asset manifest hashes, or frozen generation-config identities must update the `published_release_bundle` writer/reader contracts in lockstep.
- `published_release_bundle` is persisted in the Game Design Service schema and its migrations are owned by Game Design. Other services may consume the attestation only through the canonical `GetPublishedReleaseBundle(tenantId, versionId)` read contract and must not define independent schema ownership for that record.
- Activation and repair workflows must continue to understand prior non-Retired attestation schema versions until the corresponding versions are retired or explicitly re-attested.

For manifest-like metadata such as the asset `manifest.json` files generated by Game Design Service, schema evolution follows the same rules:

- **Target-state manifest rule:** Each manifest includes an explicit `schemaVersion` field as described in `microservices/game-design-service/asset-storage.md`. The current first-slice manifest is a plain filename-to-URL map without that field, so schema-versioned manifest discovery is not currently available.
- New manifest fields and semantics are introduced under a new `schemaVersion`, and clients must remain able to read existing non-Retired manifest versions until the corresponding game versions are retired.
- Published/Active attested releases must not be migrated in place to a different manifest schema version by rerunning export unless a separate re-attestation workflow explicitly defines that contract.
- If a runtime consumer cannot interpret a manifest `schemaVersion` for a launch-critical release, it must fail closed rather than guessing field locations or object keys.

### Examples of Versioned World and Entity Migrations

The following examples illustrate how to apply the version-aware guidelines to common schema changes:

- **Expanding world coordinates** – changing from `(x, y)` to `(x, y, z)`:
  - Add a new nullable `z` column and update code to treat `NULL` as a default plane for existing versions.
  - Backfill `z` for all non-Retired versions where a meaningful value is known; otherwise leave it `NULL`.
  - Only once all versions that rely on the old two-dimensional semantics are Retired should code stop treating `NULL` specially, and only then consider dropping legacy helper fields if any were introduced.

- **Evolving generator configuration JSON** – adding new parameters to procedural-generation rules:
  - Introduce a new `schemaVersion` for the generator config blob and add new fields alongside existing ones, defaulting them when absent.
  - Update World Management to continue understanding older `schemaVersion` values and to persist a new `schemaVersion` only for newly created versions or generation runs.
  - Delay removal or repurposing of old fields until all versions that depend on the old schema have been Retired; see also `system-architecture-procedural-generation.md` for generator-specific guidance.

- **Splitting item stats into a new table** – moving some columns off the main item template table:
  - Create a new stats table keyed by the same primary key as the item template and backfill rows for all existing items in non-Retired versions.
  - Update Entity Management read paths to join the new table while still tolerating missing rows during the backfill period.
  - Once backfill and verification are complete, mark the old columns as deprecated in documentation and stop writing to them for new versions.
  - Only after all versions that relied on the old columns have been Retired should you consider dropping or repurposing those columns.

## CI/CD Execution

- Flyway runs automatically when a migration-bearing service container starts only after the deployment path has established its compatibility, data-preflight, and writer-quiescence gates. If any migration fails, application startup aborts so issues are caught early; this is not an unconditional or PR-controlled activation.
- In development you can run `./gradlew flywayMigrate` for a single service.
- Execute this task from the service directory or prefix the project name (e.g.,
  `./gradlew :account-service:flywayMigrate`).
- You can also run `./gradlew :service:flywayInfo`, `flywayClean`, or `flywayRepair` to troubleshoot local databases. **Use `flywayClean` with caution** because it drops tables.
- For service-scoped local rebuilds, use [`dev-tools/restores/reset-service-db.sh`](../../dev-tools/restores/reset-service-db.sh) instead of `flywayClean`. It drops only the tables created by that service's migrations plus that service's Flyway history table, and saga-backed services also include the shared saga tables in that destructive scope before rerunning `flywayMigrate` for the same service. The script waits for local Postgres readiness, exports standard `FLYWAY_*` connection variables, and preserves the owning service schema plus Flyway history table (`SERVICE_SCHEMA`, `SPRING_FLYWAY_TABLE`, `FLYWAY_SCHEMAS`, `FLYWAY_DEFAULT_SCHEMA`, `FLYWAY_TABLE`) before rerunning migrations. Pass `--dry-run` first if you want to inspect the destructive scope.
- Run `./gradlew :service:flywayValidate` to verify migrations before committing.
- The CI pipeline runs `flywayValidate` for all services to catch migration issues early.
- Runtime-target uniqueness migrations must preflight existing durable duplicates and fail closed
  when any are found; they must not choose a row, delete duplicates, or silently rewrite ownership.
  The operator must investigate and reconcile the duplicate `(tenant_id, game_instance_id)` rows
  under the owning service's data-recovery procedure, verify one canonical row per runtime target,
  and rerun the migration. A concurrently created or invalid index may be retried only after the
  same preflight passes; an invalid index is not evidence that the uniqueness contract is safe.
- See [DEVELOPER_SETUP.md](../../DEVELOPER_SETUP.md) for the environment variables needed to connect to your local PostgreSQL instance. Copy the `FIREMUD_POSTGRES_*` values from `.env.sample` into `.env` so Flyway can connect locally.
- During deployment GitHub Actions builds and pushes the Docker image and Kubernetes restarts the service after the required gates are established; the execution is automated, but activation remains gated.
- On startup the container executes Flyway against its database schema before the Spring application fully starts, within that gated deployment path.
- The [`dev-tools/docs/generate-erd.sh`](../../dev-tools/docs/generate-erd.sh) script uses Flyway to clean and migrate temporary databases when generating ERD diagrams.
- Diagrams are written to `design/erd/` and the CI workflow collects this
   directory as an artifact.

Migrations run automatically at service startup only after the deployment path's compatibility, data-preflight, and writer-quiescence gates pass. The current dev-demo retained-database exception uses the writer-quiesce and retained-data checks described above. The accepted pre-v1 dev-demo target is a fresh, reseeded database after the reset-safety gate. The current hosted PR candidate-preview path blocks changed SQL migrations because it cannot prove an isolated fresh database or absence of old writers; it does not claim fresh-database proof or silently fall back to trusted dev-demo activation. A failed or uncertain proof is not an automatic migration. Other environments must establish the equivalent owner-specific gates before activating a migration.

---

## Related Documentation

- [Backup & Disaster Recovery](./system-architecture-backup-recovery.md)
- [CI/CD Pipeline](./system-architecture-cicd.md)
