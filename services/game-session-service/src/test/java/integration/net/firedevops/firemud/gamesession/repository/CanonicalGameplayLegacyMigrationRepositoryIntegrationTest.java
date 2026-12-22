package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayLegacyMigrationReadback;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayLegacyMigrationSourceSnapshot;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayLegacyMigrationStorageIdentity;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class CanonicalGameplayLegacyMigrationRepositoryIntegrationTest {
  private static final String MIGRATION_LOCATION =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void finiteDriverInventoryCoversFreshOwnerAndSagaMigrations() {
    String schema = "gs_drv_" + UUID.randomUUID().toString().replace("-", "");
    String sagaLocation =
        "filesystem:"
            + Path.of("../common-saga/src/main/resources/db/migration/saga")
                .toAbsolutePath()
                .normalize();
    // The integration test classpath also carries other services' Flyway resources.
    var flyway =
        CanonicalGameplayMigrationDriverMain.configuredFlyway(schema, dataSource(schema))
            .locations(MIGRATION_LOCATION, sagaLocation)
            .load();
    try {
      var sources =
          CanonicalGameplayMigrationDriverMain.migrationSourceInventory(flyway.info().all());
      CanonicalGameplayMigrationDriverMain.requireCompletePackagedMigrationSources(sources);
      assertThatThrownBy(() ->
              CanonicalGameplayMigrationDriverMain.requireCompletePackagedMigrationSources(
                  sources.subList(1, sources.size())))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("packaged migration source inventory was incomplete");

      flyway.migrate();
      flyway.validate();

      var applied =
          CanonicalGameplayMigrationDriverMain.migrationSourceInventory(flyway.info().all());
      CanonicalGameplayMigrationDriverMain.requireCompletePackagedMigrationSources(applied);
      assertThat(applied).isEqualTo(sources);
      assertThat(flyway.info().pending()).isEmpty();
      var catalog =
          CanonicalGameplayMigrationDriverMain.readPhysicalSchemaSnapshot(dataSource(schema));
      assertThat(catalog.triggers())
          .anySatisfy(row ->
              assertThat(row)
                  .contains("game_instances_run_owned_fixture_running_completion")
                  .containsIgnoringCase("WHEN")
                  .containsIgnoringCase("OLD.status")
                  .containsIgnoringCase("NEW.status"));
      assertThat(
              CanonicalGameplayMigrationDriverMain.readPhysicalSchemaSnapshot(dataSource(schema)))
          .isEqualTo(catalog);
      dslForSchema(dataSource(schema), schema);
    } finally {
      dropSchema(schema);
    }
  }

  @Test
  void durableFenceAndPhysicalIdentityDoNotPublishV31BeforeReadback() {
    String schema = "gs_legacy_migration_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = dataSource(schema);
    try {
      migrate(schema, dataSource);
      DSLContext dsl = dslForSchema(dataSource, schema);
      var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
      var repository = new CanonicalGameplayLegacyMigrationRepository(dsl, inventory);
      UUID cohortId = UUID.randomUUID();
      UUID writerFence = UUID.randomUUID();
      var identity = identity();
      var operation = repository.begin(cohortId, writerFence, identity);
      var fencedCohort =
          new CanonicalGameplayLegacyMigrationOwner.FencedCohort() {
            @Override
            public UUID cohortId() {
              return cohortId;
            }

            @Override
            public UUID legacyWriterFence() {
              return writerFence;
            }

            @Override
            public CanonicalGameplayLegacyMigrationStorageIdentity storageIdentity() {
              return identity;
            }

            @Override
            public void requireStillFenced(
                CanonicalGameplayLegacyMigrationStorageIdentity expectedIdentity) {
              assertThat(expectedIdentity).isEqualTo(identity);
            }
          };

      assertThat(operation.state())
          .isEqualTo(CanonicalGameplayLegacyMigrationOperation.State.FENCED);
      var initialDisposition =
          java.util.Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT disposition_state FROM game_session_canonical_binding_legacy_disposition"
                      + " WHERE singleton_id = 1"),
              "initial legacy disposition row");
      assertThat(initialDisposition.get("disposition_state", String.class)).isEqualTo("REQUIRED");
      assertThatThrownBy(() -> repository.publishVerified(operation.operationId(), fencedCohort))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessageContaining("Only exact complete readback");
      assertThat(repository.read(operation.operationId()).state())
          .isEqualTo(CanonicalGameplayLegacyMigrationOperation.State.FENCED);
      var retainedDisposition =
          java.util.Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT disposition_state FROM game_session_canonical_binding_legacy_disposition"
                      + " WHERE singleton_id = 1"),
              "retained legacy disposition row");
      assertThat(retainedDisposition.get("disposition_state", String.class)).isEqualTo("REQUIRED");
    } finally {
      dropSchema(schema);
    }
  }

  @Test
  void futureRevisionRowsBlockInsteadOfDisappearingFromTheCanonicalSnapshot() {
    String schema = "gs_legacy_future_revision_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = dataSource(schema);
    try {
      migrate(schema, dataSource);
      DSLContext dsl = dslForSchema(dataSource, schema);
      CanonicalGameplayBindingInventoryRepositoryIntegrationTest.seedActiveSource(
          dsl,
          CanonicalGameplayBindingInventoryRepositoryIntegrationTest.identity(
              "dddddddd-dddd-4ddd-8ddd-dddddddddddd"));
      dsl.execute(
          "UPDATE game_session_canonical_binding_inventory_clock"
              + " SET inventory_revision = 7 WHERE singleton_id = 1");

      var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
      var repository = new CanonicalGameplayLegacyMigrationRepository(dsl, inventory);
      var operation = repository.begin(UUID.randomUUID(), UUID.randomUUID(), identity());
      var canonical = inventory.readSnapshot();
      assertThat(canonical.inventoryRevision()).isEqualTo(java.math.BigInteger.valueOf(7));
      assertThat(canonical.bindings()).isEmpty();

      assertThatThrownBy(() ->
              repository.captureSnapshots(
                  operation.operationId(), emptyLegacySnapshot(), canonical))
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .hasMessageContaining("rows beyond the inventory clock");
      assertThat(repository.read(operation.operationId()).state())
          .isEqualTo(CanonicalGameplayLegacyMigrationOperation.State.FENCED);
      var inventoryRowCount =
          java.util.Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT count(*) AS row_count FROM game_session_canonical_gameplay_binding_inventory"),
              "canonical inventory row count");
      assertThat(inventoryRowCount.get("row_count", Long.class)).isEqualTo(1L);
    } finally {
      dropSchema(schema);
    }
  }

  @Test
  void nonemptyLegacyInventoryBlocksBeforeAnyIndexRebuildOrSourceDeletion() {
    String schema = "gs_legacy_nonempty_source_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = dataSource(schema);
    try {
      migrate(schema, dataSource);
      DSLContext dsl = dslForSchema(dataSource, schema);
      var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
      var repository = new CanonicalGameplayLegacyMigrationRepository(dsl, inventory);
      var cohortId = UUID.randomUUID();
      var writerFence = UUID.randomUUID();
      var identity = identity();
      var cohort =
          new CanonicalGameplayLegacyMigrationOwner.FencedCohort() {
            @Override
            public UUID cohortId() {
              return cohortId;
            }

            @Override
            public UUID legacyWriterFence() {
              return writerFence;
            }

            @Override
            public CanonicalGameplayLegacyMigrationStorageIdentity storageIdentity() {
              return identity;
            }

            @Override
            public void requireStillFenced(
                CanonicalGameplayLegacyMigrationStorageIdentity expectedIdentity) {
              assertThat(expectedIdentity).isEqualTo(identity);
            }
          };
      var retainedSourceRows = new ArrayList<>(List.of("sessionctx:tenant:retained"));
      var rebuildCalls = new AtomicInteger();
      var owner =
          new CanonicalGameplayLegacyMigrationOwner(
              repository,
              inventory,
              () -> cohort,
              ignored ->
                  new CanonicalGameplayLegacyMigrationSourceSnapshot(
                      completeLegacyFamilies(),
                      List.of(
                          new CanonicalGameplayLegacyMigrationSourceSnapshot.Entry(
                              CanonicalGameplayLegacyMigrationSourceSnapshot.Family
                                  .TENANT_SESSION_CONTEXT,
                              "sha256:" + "a".repeat(64),
                              CanonicalGameplayLegacyMigrationSourceSnapshot.Disposition
                                  .UNMAPPABLE))),
              new CanonicalGameplayLegacyMigrationOwner.NamespaceIndexOwner() {
                @Override
                public void rebuildExact(
                    CanonicalGameplayLegacyMigrationOwner.FencedCohort ignoredCohort,
                    CanonicalGameplayLegacyMigrationSourceSnapshot legacySnapshot,
                    net.firedevops.firemud.gamesession.binding
                            .CanonicalGameplayBindingInventorySnapshot
                        canonicalSnapshot) {
                  rebuildCalls.incrementAndGet();
                  retainedSourceRows.clear();
                }

                @Override
                public CanonicalGameplayLegacyMigrationReadback readBackExact(
                    CanonicalGameplayLegacyMigrationOwner.FencedCohort ignoredCohort,
                    net.firedevops.firemud.gamesession.binding
                            .CanonicalGameplayBindingInventorySnapshot
                        canonicalSnapshot) {
                  throw new AssertionError("readback must not run for a blocked retained source");
                }
              });

      var operation = owner.migrate();

      assertThat(operation.state())
          .isEqualTo(CanonicalGameplayLegacyMigrationOperation.State.BLOCKED);
      assertThat(operation.blockedReason()).isEqualTo("UNMAPPABLE_SOURCE_RECORD");
      assertThat(rebuildCalls.get()).isZero();
      assertThat(retainedSourceRows).containsExactly("sessionctx:tenant:retained");
      var blockedDisposition =
          java.util.Objects.requireNonNull(
              dsl.fetchOne(
                  "SELECT disposition_state FROM game_session_canonical_binding_legacy_disposition"
                      + " WHERE singleton_id = 1"),
              "blocked legacy disposition row");
      assertThat(blockedDisposition.get("disposition_state", String.class)).isEqualTo("REQUIRED");
    } finally {
      dropSchema(schema);
    }
  }

  @Test
  void ownerRetainsOriginalAdapterFailureAndSuppressedBlockPersistenceFailure() {
    String schema = "gs_legacy_owner_failure_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = dataSource(schema);
    try {
      migrate(schema, dataSource);
      DSLContext dsl = dslForSchema(dataSource, schema);
      var inventory = new CanonicalGameplayBindingInventoryRepository(dsl);
      var repository = new CanonicalGameplayLegacyMigrationRepository(dsl, inventory);
      UUID cohortId = UUID.randomUUID();
      UUID writerFence = UUID.randomUUID();
      var identity = identity();
      IllegalStateException originalFailure =
          new IllegalStateException("source snapshot adapter failed after cohort fencing");
      var cohort =
          new CanonicalGameplayLegacyMigrationOwner.FencedCohort() {
            @Override
            public UUID cohortId() {
              return cohortId;
            }

            @Override
            public UUID legacyWriterFence() {
              return writerFence;
            }

            @Override
            public CanonicalGameplayLegacyMigrationStorageIdentity storageIdentity() {
              return identity;
            }

            @Override
            public void requireStillFenced(
                CanonicalGameplayLegacyMigrationStorageIdentity expectedIdentity) {
              assertThat(expectedIdentity).isEqualTo(identity);
            }
          };
      var owner =
          new CanonicalGameplayLegacyMigrationOwner(
              repository,
              inventory,
              () -> {
                // This test-only constraint forces owner.block() to fail after the adapter error.
                dsl.execute(
                    "ALTER TABLE game_session_canonical_legacy_migration_operation"
                        + " ADD CONSTRAINT reject_owner_block_for_test"
                        + " CHECK (state <> 'BLOCKED') NOT VALID");
                return cohort;
              },
              ignored -> {
                throw originalFailure;
              },
              new CanonicalGameplayLegacyMigrationOwner.NamespaceIndexOwner() {
                @Override
                public void rebuildExact(
                    CanonicalGameplayLegacyMigrationOwner.FencedCohort ignoredCohort,
                    CanonicalGameplayLegacyMigrationSourceSnapshot legacySnapshot,
                    net.firedevops.firemud.gamesession.binding
                            .CanonicalGameplayBindingInventorySnapshot
                        canonicalSnapshot) {
                  throw new AssertionError("rebuild must not run after source capture fails");
                }

                @Override
                public CanonicalGameplayLegacyMigrationReadback readBackExact(
                    CanonicalGameplayLegacyMigrationOwner.FencedCohort ignoredCohort,
                    net.firedevops.firemud.gamesession.binding
                            .CanonicalGameplayBindingInventorySnapshot
                        canonicalSnapshot) {
                  throw new AssertionError("readback must not run after source capture fails");
                }
              });

      assertThatThrownBy(owner::migrate)
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class)
          .satisfies(failure -> {
            assertThat(failure.getCause()).isSameAs(originalFailure);
            assertThat(originalFailure.getSuppressed()).hasSize(1);
            assertThat(originalFailure.getSuppressed()[0])
                .hasMessageContaining("reject_owner_block_for_test");
          });
      UUID operationId =
          java.util.Objects.requireNonNull(
                  dsl.fetchOne(
                      "SELECT operation_id FROM game_session_canonical_legacy_migration_operation"
                          + " WHERE cohort_id = ?",
                      cohortId),
                  "migration operation row")
              .get("operation_id", UUID.class);
      assertThat(repository.read(operationId).state())
          .isEqualTo(CanonicalGameplayLegacyMigrationOperation.State.FENCED);
    } finally {
      dropSchema(schema);
    }
  }

  private static CanonicalGameplayLegacyMigrationStorageIdentity identity() {
    return new CanonicalGameplayLegacyMigrationStorageIdentity(
        "cluster-uid",
        "namespace-uid",
        "producer-pod-uid",
        "container-id",
        "node-uid",
        "987654321",
        42L,
        "postgres-volume-uid",
        "redis-run-id",
        "redis-volume-uid");
  }

  private static CanonicalGameplayLegacyMigrationSourceSnapshot emptyLegacySnapshot() {
    return new CanonicalGameplayLegacyMigrationSourceSnapshot(completeLegacyFamilies(), List.of());
  }

  private static EnumSet<CanonicalGameplayLegacyMigrationSourceSnapshot.Family>
      completeLegacyFamilies() {
    return EnumSet.of(
        CanonicalGameplayLegacyMigrationSourceSnapshot.Family.TENANT_SESSION_CONTEXT,
        CanonicalGameplayLegacyMigrationSourceSnapshot.Family.SESSION_ALIAS_CONTEXT,
        CanonicalGameplayLegacyMigrationSourceSnapshot.Family.GAMEPLAY_IDENTITY_CONTEXT,
        CanonicalGameplayLegacyMigrationSourceSnapshot.Family.GAMEPLAY_NAME_CONTEXT,
        CanonicalGameplayLegacyMigrationSourceSnapshot.Family.MOVEMENT_EFFECT,
        CanonicalGameplayLegacyMigrationSourceSnapshot.Family.DURABLE_EFFECT);
  }

  private static void migrate(String schema, DriverManagerDataSource dataSource) {
    CanonicalGameplayIssuerTestFixtures.migrateSchema(dataSource, schema, MIGRATION_LOCATION, null);
  }

  private static DriverManagerDataSource dataSource(String schema) {
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName("org.postgresql.Driver");
    // Testcontainers already appends loggerLevel=OFF to the JDBC URL, so add currentSchema with
    // '&' to keep both parameters and bind later repository connections to Flyway's schema.
    String jdbcUrl = postgres.getJdbcUrl();
    String separator = jdbcUrl.contains("?") ? "&" : "?";
    dataSource.setUrl(jdbcUrl + separator + "currentSchema=" + schema);
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    return dataSource;
  }

  private static DSLContext dslForSchema(DriverManagerDataSource dataSource, String schema) {
    DSLContext dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    var schemaReadback = dsl.fetchOne("SELECT current_schema() AS actual_schema");
    assertThat(schemaReadback.get("actual_schema", String.class)).isEqualTo(schema);
    var operationReadback =
        dsl.fetchOne(
            "SELECT to_regclass('game_session_canonical_legacy_migration_operation')::text"
                + " AS relation_name");
    assertThat(operationReadback.get("relation_name", String.class))
        .isEqualTo("game_session_canonical_legacy_migration_operation");
    return dsl;
  }

  private static void dropSchema(String schema) {
    try (var connection =
            java.sql.DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    } catch (Exception failure) {
      throw new IllegalStateException("Failed to dispose legacy migration test schema", failure);
    }
  }
}
