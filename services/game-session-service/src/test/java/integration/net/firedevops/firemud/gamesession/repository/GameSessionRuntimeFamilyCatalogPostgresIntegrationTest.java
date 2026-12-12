package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import integration.net.firedevops.firemud.gamesession.repository.CanonicalHumanPublicationOwnerTestFixtures;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog.FactKind;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog.FreshDisposition;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog.GapId;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog.RetentionDisposition;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog.Role;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalog.StateClass;
import net.firedevops.firemud.common.gamesession.GameSessionRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.publication.RealmEntryPolicy;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamesession.dto.CreateCanonicalRealmCatalogRequest;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate.ConnectionSettings;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real combined Game Session/Saga filesystem/PostgreSQL source tests, never an H2 pg_catalog model.
 * Populated predecessor identities/bytes are controlled retention fixtures. Private catalog rows
 * use real Game Session owners with stipulated upstream publication evidence, not private
 * credential issuance, Account/World authority, Redis custody, process-death recovery or
 * whole-FRESH proof. Positive tests deliberately do not skip when Docker is absent. Execution is
 * delegated to Main.
 */
@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class GameSessionRuntimeFamilyCatalogPostgresIntegrationTest {
  private static final String MIGRATIONS =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();
  private static final String SAGA_MIGRATIONS =
      "filesystem:"
          + Path.of("../common-saga/src/main/resources/db/migration/saga")
              .toAbsolutePath()
              .normalize();
  private static final String HISTORY = "flyway_schema_history_game_session_service";
  private static final String CURRENT_SCHEMA = "gs_catalog_current";
  private static final ForkPostgresDatabaseTemplate CURRENT_DATABASES =
      new ForkPostgresDatabaseTemplate(connection ->
          migration(source(CURRENT_SCHEMA, connection), CURRENT_SCHEMA, HISTORY, null).migrate());
  private static final String SNAPSHOTS = "game_session_runtime_family_catalog_snapshot";
  private static final String EPOCHS = "game_session_runtime_family_catalog_epoch";
  private static final String CLASSIFICATIONS = "game_session_runtime_family_classification";
  private static final String GAPS = "game_session_runtime_catalog_non_sql_gap";

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @BeforeAll
  static void awaitReady() {
    PostgresBackedServiceTestSupport.awaitPostgresJdbcReady(postgres);
  }

  @Test
  void currentCombinedChainSealsEveryEmptyTableActualRenamesComponentsAndExplicitBlockingGaps() {
    try (Fixture f = fixture(null)) {
      Map<String, String> before = f.rows(f.tables());
      var evidence = f.owner().capture(request());
      var catalog = evidence.catalog();
      assertThat(catalog.catalogEpoch()).isEqualTo(9);
      assertThat(
              catalog.schemaFacts().stream()
                  .filter(fact -> fact.kind() == FactKind.TABLE)
                  .map(GameSessionRuntimeFamilyCatalog.SchemaFact::identity)
                  .toList())
          .containsExactlyInAnyOrderElementsOf(f.tables());
      assertThat(catalog.families().stream().filter(family -> family.component().isEmpty()).count())
          .isEqualTo(f.tables().size());
      for (String name : List.of("gameplay_command", "remote_followup")) {
        assertThat(catalog.families())
            .anySatisfy(family -> {
              assertThat(family.familyId()).isEqualTo(name);
              assertThat(family.stateClass()).isEqualTo(StateClass.UNKNOWN);
              assertThat(family.freshDisposition())
                  .isEqualTo(FreshDisposition.STATE_CLASS_UNKNOWN_BLOCKING);
            });
      }
      assertThat(catalog.families())
          .anySatisfy(family -> {
            assertThat(family.familyId()).isEqualTo("game_manifest");
            assertThat(family.stateClass()).isEqualTo(StateClass.UNRESOLVED);
            assertThat(family.freshDisposition())
                .isEqualTo(FreshDisposition.UNSUPPORTED_SOURCE_BLOCKING);
            assertThat(family.ownerConsequence())
                .contains("legacy", "tenant", "Not build or FRESH authority");
          });
      for (String name :
          List.of(
              "tick_batch",
              "tick_effect",
              "remote_followup_result",
              "script_pin_operation",
              "game_session_region_runtime_status",
              "game_session_region_timeline_preparation")) {
        assertThat(catalog.families())
            .anySatisfy(family -> {
              assertThat(family.familyId()).isEqualTo(name);
              assertThat(family.freshDisposition())
                  .isEqualTo(FreshDisposition.RUNTIME_EVIDENCE_BLOCKING);
            });
      }
      assertThat(catalog.families())
          .anySatisfy(family -> {
            assertThat(family.familyId()).isEqualTo("player_command_history");
            assertThat(family.role()).isEqualTo(Role.AUDIT);
          });
      for (String name :
          List.of(
              "saga_instance",
              "saga_step",
              HISTORY,
              "gs_canonical_account_coverage_snapshot_issuer_obligation",
              "gs_canonical_account_coverage_snapshot_region_obligation",
              "game_session_canonical_account_admission_fence_intent_cohort_ro",
              "game_session_canonical_account_admission_fence_intent_barrier_t",
              "game_instances.script_patch_version",
              "gameplay_command.declared_effects_json",
              "game_session_canonical_binding_transition.admission_request_id",
              "game_session_canonical_realm_catalog.private_preparation_request_id",
              "game_session_private_catalog_revision_history",
              "game_session_current_private_catalog_revisions")) {
        assertThat(catalog.families()).anyMatch(family -> family.familyId().equals(name));
      }
      assertPrivateRevisionClassifications(catalog);
      assertPrivateRuntimeClassification(catalog);
      assertThat(catalog.families())
          .noneMatch(family ->
              family.familyId().equals("redis_session")
                  || family.familyId().equals("tick_queue")
                  || family.familyId().equals("issuer_redis_index"));
      assertThat(catalog.families())
          .allSatisfy(family -> assertThat(family.ownerConsequence()).isNotBlank());
      assertThat(catalog.nonSqlGaps())
          .extracting(GameSessionRuntimeFamilyCatalog.NonSqlGap::id)
          .containsExactly(GapId.values());
      assertThat(catalog.schemaFacts())
          .anyMatch(fact -> fact.kind() == FactKind.ROUTINE)
          .anyMatch(fact -> fact.kind() == FactKind.MIGRATION)
          .anyMatch(fact ->
              fact.kind() == FactKind.TRIGGER
                  && fact.identity()
                      .equals(
                          "game_session_region_owner_transfer.gs_region_owner_transfer_frozen_insert"))
          .anyMatch(fact ->
              fact.kind() == FactKind.TRIGGER
                  && fact.identity()
                      .equals(
                          "game_session_original_new_capacity_execution.gs_capacity_execution_initial_dispatch"))
          .anyMatch(fact -> fact.kind() == FactKind.SEQUENCE);
      assertThat(
              catalog.schemaFacts().stream()
                  .filter(fact -> fact.kind() == FactKind.MIGRATION)
                  .map(GameSessionRuntimeFamilyCatalog.SchemaFact::identity)
                  .toList())
          .contains(
              "catalog-installation:1057",
              "catalog-installation:1058",
              "catalog-installation:1059",
              "catalog-installation:1060",
              "catalog-installation:1061",
              "catalog-installation:1062",
              "catalog-installation:1063",
              "catalog-installation:1065",
              "catalog-installation:1065.0.13")
          .noneMatch(identity ->
              identity.contains(":1057:")
                  || identity.contains(":1058:")
                  || identity.contains(":1059:")
                  || identity.contains(":1060:")
                  || identity.contains(":1061:")
                  || identity.contains(":1062:")
                  || identity.contains(":1063:")
                  || identity.contains(":1065:")
                  || identity.contains(":1065.0.13:"));
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(catalog_epoch) FROM "
                          + EPOCHS
                          + " ORDER BY catalog_epoch DESC LIMIT 1")
                  .get(0, Boolean.class))
          .isTrue();
      before.remove(SNAPSHOTS);
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      for (String table :
          List.of(
              "game_instances",
              "gameplay_admission_pointer",
              "game_session_canonical_realm_catalog",
              "game_session_initial_playtest_preparations",
              "game_session_private_playtest_selections",
              "game_session_current_private_playtests",
              "gameplay_command",
              "tick_batch",
              "tick_effect")) {
        assertThat(f.count(table)).as(table).isZero();
      }
    }
  }

  @Test
  void actualConfiguredHistoryIsBoundWithoutHardcodedHistoryAlias() {
    for (String history :
        List.of("flyway_schema_history_public", "flyway_schema_history_custom_gs")) {
      try (Fixture f = fixture(null, history)) {
        var evidence = f.owner().capture(request());
        assertThat(evidence.catalog().families())
            .anySatisfy(family -> {
              assertThat(family.familyId()).isEqualTo(history);
              assertThat(family.freshDisposition()).isEqualTo(FreshDisposition.CONTROL_ONLY);
            });
        assertThat(f.owner().readExact(evidence.request())).isEqualTo(evidence);
        assertThat(
                f.dsl
                    .fetchSingle("SELECT to_regclass(?) IS NULL", f.schema + "." + HISTORY)
                    .get(0, Boolean.class))
            .isTrue();
      }
    }
  }

  @Test
  void exactReplayReconstructionAndIndependentReadbackRetainSnapshotAndRejectChangedNamespace() {
    try (Fixture f = fixture(null)) {
      Request read = request();
      var original = f.owner().capture(read);
      assertThat(f.owner().capture(read)).isEqualTo(original);
      assertThat(f.owner().readExact(read)).isEqualTo(original);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
      var another = f.owner().capture(request());
      assertThat(another.snapshotId()).isNotEqualTo(original.snapshotId());
      assertThat(another.catalog().exactBytes()).isEqualTo(original.catalog().exactBytes());
      assertThat(f.evidence(read))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT evidence_digest FROM " + SNAPSHOTS + " WHERE read_request_id=?",
                      read.readRequestId())
                  .get(0, String.class))
          .isEqualTo(original.digest());
      var foreignConfig =
          new GameSessionRuntimeFamilyCatalogRepository(f.dsl, f.manager, f.schema, "other");
      assertThatThrownBy(() -> foreignConfig.capture(new Request(read.readRequestId(), "other")))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().readExact(request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(2);
    }
  }

  @Test
  void concurrentExactRetriesConvergeOnOneCommittedSnapshot() throws Exception {
    try (Fixture f = fixture(null);
        var workers = Executors.newFixedThreadPool(2)) {
      Request read = request();
      var start = new CountDownLatch(1);
      var first =
          workers.submit(() -> {
            start.await();
            return f.owner().capture(read);
          });
      var second =
          workers.submit(() -> {
            start.await();
            return f.owner().capture(read);
          });
      start.countDown();
      var evidence = first.get(30, TimeUnit.SECONDS);
      assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(evidence);
      assertThat(f.owner().readExact(read)).isEqualTo(evidence);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
    }
  }

  @Test
  void viewOptionsDriftRefusesReadsRetriesAndNewRequestsWithoutChangingRetainedRows() {
    for (String change :
        List.of(
            "ALTER VIEW catalog_probe_view SET (security_invoker=true)",
            "ALTER VIEW catalog_probe_view SET (security_barrier=true)",
            "ALTER MATERIALIZED VIEW catalog_probe_materialized SET (fillfactor=70)")) {
      try (Fixture f = fixture("1056")) {
        // Create actual PostgreSQL views before the real catalog migrations install their seals.
        f.dsl.execute("CREATE VIEW catalog_probe_view AS SELECT id,description FROM game_manifest");
        f.dsl.execute(
            "CREATE MATERIALIZED VIEW catalog_probe_materialized AS SELECT id,description FROM game_manifest WITH NO DATA");
        migration(f.source, f.schema, f.history, null).migrate();
        var original = f.owner().capture(request());
        assertThat(original.catalog().catalogEpoch()).isEqualTo(9);
        assertThat(original.catalog().schemaFacts())
            .anyMatch(fact ->
                fact.kind() == FactKind.VIEW && fact.identity().equals("catalog_probe_view"))
            .anyMatch(fact ->
                fact.kind() == FactKind.VIEW
                    && fact.identity().equals("catalog_probe_materialized"));
        Map<String, String> before = f.rows(f.tables());
        var definitions =
            f.dsl.fetch(
                "SELECT relname,pg_get_viewdef(c.oid,true),reloptions::text FROM pg_class c"
                    + " JOIN pg_namespace n ON n.oid=c.relnamespace"
                    + " WHERE n.nspname=? AND c.relkind IN ('v','m') ORDER BY relname",
                f.schema);
        f.dsl.execute(change);
        var changed =
            f.dsl.fetch(
                "SELECT relname,pg_get_viewdef(c.oid,true),reloptions::text FROM pg_class c"
                    + " JOIN pg_namespace n ON n.oid=c.relnamespace"
                    + " WHERE n.nspname=? AND c.relkind IN ('v','m') ORDER BY relname",
                f.schema);
        assertThat(changed.getValues(0, String.class))
            .isEqualTo(definitions.getValues(0, String.class));
        assertThat(changed.getValues(1, String.class))
            .isEqualTo(definitions.getValues(1, String.class));
        assertThat(changed.getValues(2, String.class))
            .isNotEqualTo(definitions.getValues(2, String.class));
        assertThatThrownBy(() -> f.owner().readExact(original.request()))
            .as(change)
            .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        assertThatThrownBy(() -> f.owner().capture(original.request()))
            .as(change)
            .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        assertThatThrownBy(() -> f.owner().capture(request()))
            .as(change)
            .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        // Includes every epoch, exact snapshot bytes and original installed-history row.
        assertThat(f.rows(before.keySet())).isEqualTo(before);
        assertThat(f.evidence(original.request()))
            .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
        assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
        assertThat(f.count(EPOCHS)).isEqualTo(original.catalog().catalogEpoch());
      }
    }
  }

  @Test
  void evenAnEmptyUnknownTableInvalidatesReadbackAndRefusesNewCapture() {
    try (Fixture f = fixture(null)) {
      var original = f.owner().capture(request());
      f.dsl.execute("CREATE TABLE unknown_runtime_family(id BIGINT PRIMARY KEY)");
      assertThat(f.count("unknown_runtime_family")).isZero();
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .hasMessageContaining("Unclassified or changed");
      assertThatThrownBy(() -> f.owner().capture(request()))
          .hasMessageContaining("Unclassified or changed");
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
    }
  }

  @Test
  void addDropRenameChangeTableColumnConstraintIndexSequenceOrRoutineCannotReuseOldSeal() {
    for (String change :
        List.of(
            "ALTER TABLE game_manifest ADD COLUMN future_state TEXT",
            "ALTER TABLE game_manifest DROP COLUMN description",
            "ALTER TABLE game_manifest RENAME COLUMN description TO changed_description",
            "ALTER TABLE game_manifest ADD CONSTRAINT catalog_probe CHECK(id>0)",
            "ALTER TABLE game_manifest RENAME TO renamed_manifest",
            "DROP TABLE game_manifest",
            "CREATE INDEX catalog_probe ON game_manifest(version_id)",
            "ALTER SEQUENCE game_manifest_id_seq INCREMENT BY 2",
            "CREATE FUNCTION future_runtime_writer() RETURNS INTEGER LANGUAGE SQL AS 'SELECT 1'",
            "ALTER FUNCTION guard_initial_gameplay_login_journal() RENAME TO renamed_login_guard",
            "CREATE OR REPLACE FUNCTION guard_initial_gameplay_login_journal() RETURNS TRIGGER LANGUAGE plpgsql AS $$ BEGIN RETURN NEW; END; $$")) {
      try (Fixture f = fixture(null)) {
        var original = f.owner().capture(request());
        f.dsl.execute(change);
        assertThatThrownBy(() -> f.owner().readExact(original.request()))
            .as(change)
            .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> f.owner().capture(request()))
            .as(change)
            .isInstanceOf(RuntimeException.class);
        assertThat(f.evidence(original.request()))
            .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
        assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
      }
    }
  }

  @Test
  void changedClassificationInvalidatesWithoutChangingRetainedEvidence() {
    try (Fixture f = fixture(null)) {
      var original = f.owner().capture(request());
      f.addComponent();
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().capture(request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
    }
  }

  @Test
  void priorAndLaterHistoryAndOwnSuccessfulScriptRemainSeparateInstallationChecks() {
    try (Fixture f = fixture(null)) {
      var original = f.owner().capture(request());
      f.dsl.execute("UPDATE " + f.history + " SET checksum=checksum+1 WHERE version='1'");
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
    }
    try (Fixture f = fixture(null)) {
      var original = f.owner().capture(request());
      f.dsl.execute(
          "INSERT INTO "
              + f.history
              + "(installed_rank,version,description,type,script,checksum,installed_by,execution_time,success)"
              + " VALUES(10000,'1066','controlled later migration','SQL','V1066__probe.sql',1,current_user,0,true)");
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
    }
    try (Fixture f = fixture(null)) {
      for (String version :
          List.of("1057", "1058", "1059", "1060", "1061", "1062", "1063", "1065", "1065.0.13")) {
        String columns =
            "installed_rank,version,description,type,script,checksum,installed_by,execution_time,success";
        var original =
            f.dsl.fetchSingle(
                "SELECT " + columns + " FROM " + f.history + " WHERE version=?", version);
        for (String change :
            List.of("success=false", "script='wrong_installation.sql'", "type='JDBC'")) {
          try {
            f.dsl.execute("UPDATE " + f.history + " SET " + change + " WHERE version=?", version);
            assertOwnInstallationHistoryUnqualified(f);
          } finally {
            f.dsl.execute(
                "UPDATE " + f.history + " SET success=?,script=?,type=? WHERE version=?",
                original.get("success", Boolean.class),
                original.get("script", String.class),
                original.get("type", String.class),
                version);
          }
        }
        try {
          f.dsl.execute("DELETE FROM " + f.history + " WHERE version=?", version);
          assertOwnInstallationHistoryUnqualified(f);
        } finally {
          f.dsl.execute(
              "INSERT INTO " + f.history + "(" + columns + ") VALUES (?,?,?,?,?,?,?,?,?)",
              original.intoArray());
        }
        try {
          f.dsl.execute(
              "INSERT INTO "
                  + f.history
                  + "("
                  + columns
                  + ")"
                  + " SELECT 10000,version,description,type,script,checksum,installed_by,execution_time,success"
                  + " FROM "
                  + f.history
                  + " WHERE version=?",
              version);
          assertOwnInstallationHistoryUnqualified(f);
        } finally {
          f.dsl.execute("DELETE FROM " + f.history + " WHERE installed_rank=10000");
        }
      }
      assertThat(f.owner().capture(request()).catalog().catalogEpoch()).isEqualTo(9);
    }
  }

  private static void assertOwnInstallationHistoryUnqualified(Fixture f) {
    assertThatThrownBy(() -> f.owner().capture(request()))
        .hasMessageContaining("No durable Game Session catalog epoch");
    assertThat(f.count(SNAPSHOTS)).isZero();
  }

  @Test
  void explicitNewOwnerEpochRetainsButInvalidatesOldRequestsAndRejectsReusedOrSkippedEpochs() {
    try (Fixture f = fixture(null)) {
      var original = f.owner().capture(request());
      long currentEpoch = original.catalog().catalogEpoch();
      long nextEpoch = currentEpoch + 1;
      long previousEpochCount = f.count(EPOCHS);
      f.addComponent();
      for (long invalid : new long[] {1, currentEpoch, nextEpoch + 1}) {
        assertThatThrownBy(() -> f.installEpoch(invalid))
            .hasMessageContaining("exact classified installed schema");
      }
      // Controlled explicit owner revision, not an exposed registry/runtime mutation API.
      f.installEpoch(nextEpoch);
      assertThatThrownBy(() -> f.owner().capture(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      var revised = f.owner().capture(request());
      assertThat(revised.catalog().catalogEpoch()).isEqualTo(nextEpoch);
      assertThat(revised.catalog().digest()).isNotEqualTo(original.catalog().digest());
      assertThat(f.count(EPOCHS)).isEqualTo(previousEpochCount + 1);
    }
  }

  @Test
  void metadataEpochAndSnapshotGuardsRefuseMutationStaleBytesAndChangedExactSqlFrames() {
    try (Fixture f = fixture(null)) {
      var original = f.owner().capture(request());
      for (String table : List.of(CLASSIFICATIONS, GAPS, EPOCHS, SNAPSHOTS)) {
        assertThatThrownBy(() -> f.dsl.execute("DELETE FROM " + table))
            .hasMessageContaining("immutable");
        assertThatThrownBy(() -> f.dsl.execute("TRUNCATE " + table + " CASCADE"))
            .hasMessageContaining("immutable");
        String column =
            table.equals(CLASSIFICATIONS)
                ? "family_id"
                : table.equals(GAPS) ? "gap_id" : "catalog_epoch";
        assertThatThrownBy(() -> f.dsl.execute("UPDATE " + table + " SET " + column + "=" + column))
            .hasMessageContaining("immutable");
      }
      for (String consequence : List.of(" ", "\t")) {
        assertThatThrownBy(() ->
                f.dsl.execute(
                    "INSERT INTO "
                        + CLASSIFICATIONS
                        + " VALUES('game_manifest.description','game_manifest','description','SOURCE','UNRESOLVED',"
                        + "'UNSUPPORTED_SOURCE_BLOCKING','UNRESOLVED_RETAINED',?)",
                    consequence))
            .hasMessageContaining("ck_gs_runtime_family_consequence");
      }
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "INSERT INTO "
                      + EPOCHS
                      + "(catalog_epoch,catalog_bytes,catalog_digest)"
                      + " SELECT catalog_epoch+1,catalog_bytes,catalog_digest FROM "
                      + EPOCHS
                      + " ORDER BY catalog_epoch DESC LIMIT 1"))
          .hasMessageContaining("exact classified installed schema");
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "INSERT INTO "
                      + SNAPSHOTS
                      + "(read_request_id,target_namespace,request_bytes,request_digest,snapshot_id,catalog_epoch,catalog_digest,evidence_bytes,evidence_digest)"
                      + " SELECT ?,target_namespace,request_bytes,request_digest,?,catalog_epoch,catalog_digest,evidence_bytes,evidence_digest"
                      + " FROM "
                      + SNAPSHOTS
                      + " WHERE read_request_id=?",
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  original.request().readRequestId()))
          .hasMessageContaining("complete exact request and evidence");
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "INSERT INTO "
                      + SNAPSHOTS
                      + "(read_request_id,target_namespace,request_bytes,request_digest,snapshot_id,catalog_epoch,catalog_digest,evidence_bytes,evidence_digest)"
                      + " SELECT ?,target_namespace,request_bytes,request_digest,?,catalog_epoch,'sha256:'||repeat('0',64),evidence_bytes,evidence_digest"
                      + " FROM "
                      + SNAPSHOTS
                      + " WHERE read_request_id=?",
                  UUID.randomUUID(),
                  UUID.randomUUID(),
                  original.request().readRequestId()))
          .hasMessageContaining("new owner epoch required");
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
    }
  }

  @Test
  void postCommitDriftFailsReadbackButLeavesTheOriginalSnapshotRetained() {
    try (Fixture f = fixture(null)) {
      // Controlled inter-transaction race, using real commits; no production callback is added.
      var changeAfterFirstCommit =
          new PlatformTransactionManager() {
            private boolean captured;

            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
              return f.manager.getTransaction(definition);
            }

            @Override
            public void commit(TransactionStatus status) {
              f.manager.commit(status);
              if (!captured) {
                captured = true;
                f.addComponent();
              }
            }

            @Override
            public void rollback(TransactionStatus status) {
              f.manager.rollback(status);
            }
          };
      var owner =
          new GameSessionRuntimeFamilyCatalogRepository(
              f.dsl, changeAfterFirstCommit, f.schema, "test");
      Request read = request();
      assertThatThrownBy(() -> owner.capture(read))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
      assertThat(
              GameSessionRuntimeFamilyCatalogCodec.evidenceFromStored(f.evidence(read)).request())
          .isEqualTo(read);
      assertThatThrownBy(() -> f.owner().readExact(read))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
    }
  }

  @Test
  void captureUsesIndependentCommittedTransactionsAndRejectsRealAmbientSql() {
    try (Fixture f = fixture(null)) {
      var evidence = f.owner().capture(request());
      // A new data source/manager/repository has no capture transaction or Java snapshot to reuse.
      var independent =
          source(
              f.schema,
              new ConnectionSettings(
                  f.source.getUrl(), f.source.getUsername(), f.source.getPassword()));
      var independentDsl =
          DSL.using(new TransactionAwareDataSourceProxy(independent), SQLDialect.POSTGRES);
      var restarted =
          new GameSessionRuntimeFamilyCatalogRepository(
              independentDsl, new DataSourceTransactionManager(independent), f.schema, "test");
      assertThat(restarted.readExact(evidence.request())).isEqualTo(evidence);
      var transaction = new TransactionTemplate(f.manager);
      assertThatThrownBy(() -> transaction.execute(status -> f.owner().capture(request())))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("independent");
      assertThatThrownBy(
              () -> transaction.execute(status -> f.owner().readExact(evidence.request())))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("independent");
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
    }
  }

  @Test
  void freshCapacityBaselineSealsExactDispatchGuardsAndCompleteTriggerEvents() {
    try (Fixture f = fixture("1065")) {
      var constraints = f.constraints();
      String receiptBinding =
          constraints.get(
              "game_session_region_owner_transfer_item.gs_region_fence_receipt_dispatch_incarnation");
      assertThat(receiptBinding).isEqualTo(expectedReceiptBinding(f) + ":true");
      assertThat(constraints)
          .hasEntrySatisfying(
              "game_session_original_new_capacity_execution.gs_capacity_execution_record_bytes",
              sql -> assertThat(sql).contains("octet_length(canonical_execution) <= 1048064"))
          .hasEntrySatisfying(
              "game_session_original_new_capacity_execution.gs_capacity_terminal_record_bytes",
              sql -> assertThat(sql).contains("octet_length(terminal_readback) <= 512"))
          .hasEntrySatisfying(
              "game_session_capacity_evidence_charge.gs_capacity_evidence_charge_account_denial_kind",
              sql ->
                  assertThat(sql)
                      .contains("CAPACITY_QUOTA_EXCEEDED", "CAPACITY_EVALUATION_EXPIRED"))
          .hasEntrySatisfying(
              "game_session_region_timeline_preparation.gs_region_timeline_prepared_has_no_claim",
              sql -> assertThat(sql).contains("initialization_claim_generation IS NULL"));
      assertThat(f.indexes())
          .hasEntrySatisfying(
              "gs_region_fence_dispatch_execution",
              // Keyed by execution_digest alone: one dispatch per execution across transfers.
              sql ->
                  assertThat(sql)
                      .contains("UNIQUE", "(execution_digest)")
                      .endsWith("WHERE (fence_dispatch_id IS NOT NULL)"))
          .hasEntrySatisfying(
              "gs_region_fence_receipt_execution",
              sql -> assertThat(sql).contains("fence_readback IS NOT NULL"))
          .hasEntrySatisfying(
              "gs_capacity_evidence_charge_active",
              sql -> assertThat(sql).contains("account_denial_id IS NULL"));
      assertCapacityTransferGuardBodies(f);
      assertCapacityTransferTriggerShapes(f);
    }
    try (Fixture current = fixture(null)) {
      assertThat(current.indexes())
          .hasEntrySatisfying(
              "gs_region_fence_dispatch_execution",
              sql ->
                  assertThat(sql)
                      .contains("UNIQUE", "(execution_digest)")
                      .endsWith("WHERE (fence_dispatch_id IS NOT NULL)"))
          .hasEntrySatisfying(
              "gs_region_fence_receipt_execution",
              sql ->
                  assertThat(sql)
                      .contains("(execution_digest)")
                      .endsWith("WHERE (fence_readback IS NOT NULL)"))
          .hasEntrySatisfying(
              "gs_capacity_evidence_charge_active",
              sql ->
                  assertThat(sql)
                      .contains("account_denial_id IS NULL")
                      .contains("account_send_state IS DISTINCT FROM 'RELEASED_UNSENT'"));
      assertThat(current.constraints())
          .containsEntry(
              "game_session_region_owner_transfer_item.gs_region_fence_receipt_dispatch_incarnation",
              expectedReceiptBinding(current) + ":true")
          .hasEntrySatisfying(
              "game_session_original_new_capacity_execution.gs_capacity_execution_record_bytes",
              sql -> assertThat(sql).contains("octet_length(canonical_execution) <= 1048064"))
          .hasEntrySatisfying(
              "game_session_original_new_capacity_execution.gs_capacity_terminal_record_bytes",
              sql -> assertThat(sql).contains("octet_length(terminal_readback) <= 512"));
      assertCapacityTransferGuardBodies(current);
      assertCapacityTransferTriggerShapes(current);
    }
  }

  private static void assertCapacityTransferGuardBodies(Fixture f) {
    assertThat(f.routines())
        .hasEntrySatisfying(
            "reject_gs_capacity_close_after_final_receipt()",
            sql ->
                assertThat(sql)
                    .contains(
                        "t.status='COMMITTED'",
                        "t.original_new_capacity_execution_digest=OLD.execution_digest",
                        "t.admission_request_id=OLD.request_id"))
        .hasEntrySatisfying(
            "require_gs_region_transfer_successor_installation()",
            sql ->
                assertThat(sql)
                    .contains(
                        "s.owner_service='game-session-service' AND NOT s.paused",
                        "s.owner_instance_id=NEW.new_owner_id",
                        "s.executor_fence=NEW.new_owner_fence",
                        "s.lease_token_correlation=NEW.new_lease_correlation",
                        "FOR UPDATE"));
  }

  private static String expectedReceiptBinding(Fixture f) {
    // Let PostgreSQL render the expected predicate on matching column types, normalizing casts
    // while keeping the receipt-incarnation predicate's grouping significant.
    return f.dsl.connectionResult(connection -> {
      var session = org.jooq.impl.DSL.using(connection, org.jooq.SQLDialect.POSTGRES);
      session.execute(
          "CREATE TEMP TABLE expected_receipt_binding (fence_dispatch_id UUID,"
              + " fence_readback BYTEA, incarnation_digest VARCHAR(71),"
              + " fence_dispatch_incarnation VARCHAR(71),"
              + " CONSTRAINT expected_receipt_binding CHECK ("
              + "fence_dispatch_id IS NULL OR ("
              + "fence_dispatch_id <> '00000000-0000-0000-0000-000000000000'::uuid"
              + " AND (fence_readback IS NULL OR (incarnation_digest IS NOT NULL"
              + " AND fence_dispatch_incarnation IS NOT NULL"
              + " AND incarnation_digest = fence_dispatch_incarnation)))))");
      try {
        return session
            .fetchSingle(
                "SELECT pg_get_constraintdef(oid,true) FROM pg_constraint"
                    + " WHERE conname='expected_receipt_binding'")
            .get(0, String.class);
      } finally {
        session.execute("DROP TABLE expected_receipt_binding");
      }
    });
  }

  private static void assertCapacityTransferTriggerShapes(Fixture f) {
    var current = f.owner().capture(request());
    Map<String, Integer> expectedEventMasks =
        Map.of(
            "game_session_region_owner_transfer_item.gs_region_owner_transfer_item_guard", 31,
            "game_session_region_owner_transfer.gs_region_transfer_successor_installation", 17,
            "game_session_original_new_capacity_execution.gs_original_new_capacity_execution_no_truncate",
                34);
    var triggerFacts =
        f.dsl.fetch(
            "SELECT c.relname||'.'||t.tgname AS identity,t.tgtype::integer AS event_mask,"
                + " t.tgenabled::text AS enabled,t.tgdeferrable,t.tginitdeferred,"
                + " t.tgattr::text AS update_columns,"
                + " 'sha256:'||encode(sha256(convert_to(jsonb_build_array("
                + " pg_get_triggerdef(t.oid,true),t.tgenabled,t.tgtype,t.tgdeferrable,t.tginitdeferred"
                + " )::text,'UTF8')),'hex') AS digest"
                + " FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid"
                + " JOIN pg_namespace n ON n.oid=c.relnamespace"
                + " WHERE n.nspname=? AND NOT t.tgisinternal",
            f.schema);
    expectedEventMasks.forEach((identity, eventMask) -> {
      var trigger =
          triggerFacts.stream()
              .filter(row -> identity.equals(row.get("identity", String.class)))
              .findFirst()
              .orElseThrow();
      boolean deferred = identity.endsWith(".gs_region_transfer_successor_installation");
      assertThat(trigger.get("event_mask", Integer.class)).isEqualTo(eventMask);
      assertThat(trigger.get("update_columns", String.class)).isEmpty();
      assertThat(trigger.get("enabled", String.class)).isEqualTo("O");
      assertThat(trigger.get("tgdeferrable", Boolean.class)).isEqualTo(deferred);
      assertThat(trigger.get("tginitdeferred", Boolean.class)).isEqualTo(deferred);
      assertThat(current.catalog().schemaFacts())
          .filteredOn(fact -> fact.kind() == FactKind.TRIGGER && fact.identity().equals(identity))
          .singleElement()
          .satisfies(fact ->
              assertThat(fact.definitionDigest()).isEqualTo(trigger.get("digest", String.class)));
    });
  }

  @Test
  void capacityAndTransferUpgradePreservesAConstraintBackedCharge() {
    try (Fixture f = fixture("1065")) {
      var charge = seedPredecessorCapacityCharge(f);
      UUID attempt = charge.attemptId();
      UUID admission = charge.admissionId();
      var before =
          f.dsl.fetchSingle(
              "SELECT to_jsonb(c)::text, xmin::text FROM game_session_capacity_evidence_charge c"
                  + " WHERE admission_attempt_id=?",
              attempt);

      migration(f.source, f.schema, f.history, "1065.0.13").migrate();

      var after =
          f.dsl.fetchSingle(
              "SELECT (to_jsonb(c)-'account_send_state'-'account_send_evidence_expires_at'"
                  + " -'account_unsent_released_at'-'account_send_skipped_at'"
                  + " -'account_send_expiry_confirmed_at')::text, xmin::text,"
                  + " account_send_state IS NULL AND account_send_evidence_expires_at IS NULL"
                  + " AND account_unsent_released_at IS NULL AND account_send_skipped_at IS NULL"
                  + " AND account_send_expiry_confirmed_at IS NULL AS unclassified"
                  + " FROM game_session_capacity_evidence_charge c WHERE admission_attempt_id=?",
              attempt);
      assertThat(after.get(0, String.class)).isEqualTo(before.get(0, String.class));
      assertThat(after.get(1, String.class)).isEqualTo(before.get(1, String.class));
      assertThat(after.get("unclassified", Boolean.class)).isTrue();
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE game_session_canonical_binding_transition SET status='ABORTED',"
                      + " admission_orphan_cleanup_id=?, inventory_revision=inventory_revision+1"
                      + " WHERE transition_id=?",
                  UUID.randomUUID(),
                  admission))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure)
                    .hasMessageContaining(
                        "Original capacity abort requires settlement of its capacity charge");
              });
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT status FROM game_session_canonical_binding_transition WHERE transition_id=?",
                      admission)
                  .get(0, String.class))
          .isEqualTo("PROVISIONAL");
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT xmin::text FROM game_session_capacity_evidence_charge"
                          + " WHERE admission_attempt_id=?",
                      attempt)
                  .get(0, String.class))
          .isEqualTo(before.get(1, String.class));
      assertThatThrownBy(() ->
              f.dsl.transaction(configuration ->
                  DSL.using(configuration)
                      .execute(
                          "UPDATE game_session_capacity_evidence_charge SET account_send_state='RELEASED_UNSENT'"
                              + ", account_send_evidence_expires_at=clock_timestamp()"
                              + ", account_unsent_released_at=clock_timestamp()"
                              + " WHERE admission_attempt_id=?",
                          attempt)))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure)
                    .hasMessageContaining(
                        "Capacity evidence charge identity and settlement history are immutable");
              });
    }
  }

  private record PredecessorCapacityCharge(byte[] binding, UUID admissionId, UUID attemptId) {}

  private static PredecessorCapacityCharge seedPredecessorCapacityCharge(Fixture f) {
    var target =
        CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(f.source).playableTarget();
    var binding =
        CanonicalGameplayBindingRuntimeTestFixtures.seedCandidateAndPreparedTransition(
            f.dsl, target);
    CanonicalGameplayBindingRuntimeTestFixtures.markProvisional(f.dsl, target, binding);
    var transition =
        f.dsl.fetchSingle(
            "UPDATE game_session_canonical_binding_transition"
                + " SET original_new_candidate_bytes=?,"
                + " original_new_candidate_digest='sha256:'||encode(sha256(?),'hex'),"
                + " original_new_candidate_state='DISPATCH_POSSIBLE'"
                + " WHERE candidate_binding_ref=? RETURNING transition_id,admission_request_id,original_new_candidate_digest",
            binding,
            binding,
            binding);
    UUID admission = transition.get("transition_id", UUID.class);
    UUID tenant = target.canonicalTenantId();
    f.dsl.execute(
        "INSERT INTO game_session_canonical_tenant_gameplay_tag"
            + " (tenant_id,allocation_version,tenant_gameplay_tag) VALUES (?,1,?)",
        tenant,
        "g1-" + tenant.toString().replace("-", ""));
    f.dsl.execute(
        "INSERT INTO game_session_capacity_evidence_budget"
            + " (tenant_id,maximum_records,maximum_binding_bytes,maximum_retained_records)"
            + " VALUES (?,1,1048576,3)",
        tenant);
    UUID attempt = UUID.randomUUID();
    f.dsl.execute(
        "INSERT INTO game_session_capacity_evidence_charge"
            + " (admission_attempt_id,tenant_id,request_id,admission_id,capacity_rearm_fence,"
            + " mutation_digest,candidate_digest,selected_owner_id,selected_owner_fence)"
            + " VALUES (?,?,?,?,1,?,?,'legacy-test-owner',1)",
        attempt,
        tenant,
        transition.get("admission_request_id", UUID.class),
        admission,
        "a".repeat(64),
        transition.get("original_new_candidate_digest", String.class));
    return new PredecessorCapacityCharge(binding, admission, attempt);
  }

  /** Populates only the retained SQL shape under the predecessor's production constraints. */
  private static Request request() {
    return new Request(UUID.randomUUID(), "test");
  }

  private static void assertPrivateRuntimeClassification(GameSessionRuntimeFamilyCatalog catalog) {
    assertThat(catalog.families())
        .anySatisfy(family -> {
          assertThat(family.familyId()).isEqualTo("game_session_private_fresh_runtime_allocations");
          assertThat(family.role()).isEqualTo(Role.CONTROL);
          assertThat(family.stateClass()).isEqualTo(StateClass.NOT_PAYLOAD);
          assertThat(family.freshDisposition()).isEqualTo(FreshDisposition.CONTROL_ONLY);
          assertThat(family.retentionDisposition())
              .isEqualTo(RetentionDisposition.IMMUTABLE_RETAINED);
          assertThat(family.ownerConsequence()).contains("provenance", "no running instance");
        });
  }

  private static void assertPrivateRevisionClassifications(
      GameSessionRuntimeFamilyCatalog catalog) {
    for (var expected :
        List.of(
            Map.entry(
                "game_session_private_catalog_revision_history",
                RetentionDisposition.IMMUTABLE_RETAINED),
            Map.entry(
                "game_session_current_private_catalog_revisions",
                RetentionDisposition.OWNER_POLICY_RETAINED))) {
      assertThat(catalog.families())
          .anySatisfy(family -> {
            assertThat(family.familyId()).isEqualTo(expected.getKey());
            assertThat(family.role()).isEqualTo(Role.CONTROL);
            assertThat(family.stateClass()).isEqualTo(StateClass.NOT_PAYLOAD);
            assertThat(family.freshDisposition()).isEqualTo(FreshDisposition.CONTROL_ONLY);
            assertThat(family.retentionDisposition()).isEqualTo(expected.getValue());
            assertThat(family.ownerConsequence()).isNotBlank();
          });
    }
  }

  private static Fixture fixture(String target) {
    return fixture(target, HISTORY);
  }

  private static Flyway migration(
      DriverManagerDataSource source, String schema, String history, String target) {
    var configuration =
        Flyway.configure()
            .dataSource(source)
            .schemas(schema)
            .defaultSchema(schema)
            .table(history)
            .locations(MIGRATIONS, SAGA_MIGRATIONS)
            .placeholders(Map.of("serviceSchema", schema));
    if (target != null) configuration.target(target);
    return configuration.load();
  }

  private static DriverManagerDataSource source(String schema, ConnectionSettings connection) {
    var source =
        new DriverManagerDataSource(connection.url(), connection.username(), connection.password());
    source.setSchema(schema);
    return source;
  }

  private static Fixture fixture(String target, String history) {
    if (target == null && HISTORY.equals(history)) {
      return currentFixture();
    }
    String schema = "gs_catalog_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        source(
            schema,
            new ConnectionSettings(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    try {
      migration(source, schema, history, target).migrate();
      return new Fixture(
          schema, history, source, dsl, new DataSourceTransactionManager(source), null);
    } catch (RuntimeException failed) {
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      throw failed;
    }
  }

  private static Fixture currentFixture() {
    var database = CURRENT_DATABASES.checkout();
    try {
      var source = source(CURRENT_SCHEMA, database.connectionSettings());
      var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
      return new Fixture(
          CURRENT_SCHEMA, HISTORY, source, dsl, new DataSourceTransactionManager(source), database);
    } catch (RuntimeException | Error failed) {
      try {
        database.close();
      } catch (RuntimeException | Error cleanup) {
        failed.addSuppressed(cleanup);
      }
      throw failed;
    }
  }

  private record Fixture(
      String schema,
      String history,
      DriverManagerDataSource source,
      DSLContext dsl,
      DataSourceTransactionManager manager,
      ForkPostgresDatabaseTemplate.Database database)
      implements AutoCloseable {
    GameSessionRuntimeFamilyCatalogRepository owner() {
      return new GameSessionRuntimeFamilyCatalogRepository(dsl, manager, schema, "test");
    }

    long count(String table) {
      return dsl.fetchSingle("SELECT count(*) FROM " + table).get(0, Long.class);
    }

    byte[] evidence(Request request) {
      return dsl.fetchSingle(
              "SELECT evidence_bytes FROM " + SNAPSHOTS + " WHERE read_request_id=?",
              request.readRequestId())
          .get(0, byte[].class);
    }

    List<String> tables() {
      return dsl.fetch(
              "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace"
                  + " WHERE n.nspname=? AND c.relkind IN ('r','p','f') ORDER BY c.relname",
              schema)
          .getValues(0, String.class);
    }

    Map<String, String> rows(Collection<String> tables) {
      Map<String, String> result = new LinkedHashMap<>();
      for (String table : tables) {
        result.put(
            table,
            dsl.fetchSingle(
                    "SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]'::jsonb)::text FROM "
                        + table
                        + " t")
                .get(0, String.class));
      }
      return result;
    }

    Map<String, String> classificationRows() {
      return dsl.fetch(
              "SELECT family_id,to_jsonb(classification)::text||':'||xmin::text FROM "
                  + CLASSIFICATIONS
                  + " classification ORDER BY family_id")
          .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    }

    List<String> historyRows(boolean excludeCatalogInstalls) {
      return dsl.fetch(
              "SELECT to_jsonb(h)::text FROM "
                  + history
                  + " h"
                  + (excludeCatalogInstalls
                      ? " WHERE version IS DISTINCT FROM '1057' AND version IS DISTINCT FROM '1058' AND version IS DISTINCT FROM '1059' AND version IS DISTINCT FROM '1060' AND version IS DISTINCT FROM '1061' AND version IS DISTINCT FROM '1062' AND version IS DISTINCT FROM '1063'"
                      : "")
                  + " ORDER BY installed_rank")
          .getValues(0, String.class);
    }

    List<String> sequencePositions() {
      return dsl.fetch(
              "SELECT sequencename||':'||coalesce(last_value::text,'unused') FROM pg_sequences"
                  + " WHERE schemaname=? ORDER BY sequencename",
              schema)
          .getValues(0, String.class);
    }

    Map<String, String> guards() {
      return dsl.fetch(
              "SELECT c.relname||'.'||t.tgname,pg_get_triggerdef(t.oid,true)||':'||t.tgenabled::TEXT"
                  + " FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace"
                  + " WHERE n.nspname=? AND NOT t.tgisinternal ORDER BY c.relname,t.tgname",
              schema)
          .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    }

    Map<String, String> constraints() {
      return dsl.fetch(
              "SELECT c.relname||'.'||k.conname,pg_get_constraintdef(k.oid,true)||':'||k.convalidated"
                  + " FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid JOIN pg_namespace n ON n.oid=c.relnamespace"
                  + " WHERE n.nspname=? ORDER BY c.relname,k.conname",
              schema)
          .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    }

    Map<String, String> routines() {
      return dsl.fetch(
              "SELECT p.proname||'('||pg_get_function_identity_arguments(p.oid)||')',pg_get_functiondef(p.oid)"
                  + " FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace"
                  + " WHERE n.nspname=? AND p.prokind IN ('f','p') ORDER BY 1",
              schema)
          .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    }

    Map<String, String> indexes() {
      return dsl.fetch(
              "SELECT indexname,indexdef FROM pg_indexes WHERE schemaname=? ORDER BY indexname",
              schema)
          .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    }

    void addComponent() {
      dsl.execute(
          "INSERT INTO "
              + CLASSIFICATIONS
              + " VALUES('game_manifest.description','game_manifest','description','SOURCE','UNRESOLVED',"
              + "'UNSUPPORTED_SOURCE_BLOCKING','UNRESOLVED_RETAINED','Controlled component revision; legacy source still blocks FRESH.')");
    }

    void installEpoch(long epoch) {
      dsl.execute(
          "INSERT INTO "
              + EPOCHS
              + "(catalog_epoch,catalog_bytes,catalog_digest)"
              + " SELECT ?,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (SELECT gs_runtime_family_catalog_bytes(?) AS bytes) revision",
          epoch,
          epoch);
    }

    void populatePrivateCatalogAllocation() {
      // Match the existing initial-playtest proof: upstream producers are stipulated by its
      // publication fixture, while every retained Game Session row uses its real guarded owner.
      var transaction = new TransactionTemplate(manager);
      UUID tenant = UUID.randomUUID();
      UUID registration = UUID.randomUUID();
      UUID sourceOperation = UUID.randomUUID();
      String requestDigest =
          AuthoredWorldSourceDigest.requestDigest(
              "test", registration, tenant, "source-tenant", "source-world", "Source World");
      var evidence =
          new AuthoredWorldSourceEvidence(
              1,
              "test",
              registration,
              sourceOperation,
              requestDigest,
              tenant,
              "source-tenant",
              "source-world",
              "Source World",
              731L,
              "controlled-source-game",
              "NEW_GAME_ROW",
              AuthoredWorldSourceDigest.evidenceDigest(
                  "test",
                  registration,
                  sourceOperation,
                  requestDigest,
                  tenant,
                  "source-tenant",
                  "source-world",
                  "Source World",
                  731L,
                  "controlled-source-game",
                  "NEW_GAME_ROW"));
      var sourceOwner = new GameSessionAuthoredWorldSourceRepository(dsl);
      var intake =
          Objects.requireNonNull(
              transaction.execute(status -> sourceOwner.register(UUID.randomUUID(), evidence)));
      transaction.executeWithoutResult(status ->
          new GameSessionFreshTenantAssociationRepository(dsl)
              .associateFresh(
                  UUID.randomUUID(),
                  "test",
                  intake,
                  CanonicalHumanPublicationOwnerTestFixtures.creationEvidence(evidence)));
      var catalogRequest =
          new CreateCanonicalRealmCatalogRequest(
              UUID.randomUUID(),
              "test",
              tenant,
              intake.operationId(),
              "source-public",
              "Source Public",
              true,
              true,
              "SHARED",
              "PRESEEDED_ONLY",
              null,
              null);
      var privatePolicy =
          RealmEntryPolicy.parse(
              """
              {"schemaVersion":1,"worldSlug":"source-world","worldDisplayName":"Source World",
              "realmSlug":"private-playtest","realmDisplayName":"Private Playtest","visible":true,
              "publicProduction":false,"stateScope":"ISOLATED","entryPolicy":"PRESEEDED_ONLY"}
              """,
              JsonMapper.builder().build());
      UUID version = UUID.randomUUID();
      var published =
          CanonicalHumanPublicationOwnerTestFixtures.publishedSet(
              catalogRequest,
              evidence,
              version,
              72L,
              "controlled-publish-" + UUID.randomUUID(),
              "release-bundle:" + version,
              "generation-1",
              3L,
              List.of(privatePolicy));
      var catalogs = new GameSessionCanonicalRealmCatalogRepository(dsl);
      var preparedCatalog = catalogs.prepareInitialPublicProduction(catalogRequest, published);
      var catalog =
          Objects.requireNonNull(
              transaction.execute(
                  status -> catalogs.createInitialPublicProduction(preparedCatalog)));
      var preparationRequest =
          new GameSessionInitialPlaytestLifecycleRepository.Request(
              UUID.randomUUID(),
              "test",
              tenant,
              catalog.worldSlug(),
              privatePolicy.realmSlug(),
              catalog.realmId(),
              catalog.creationRequestId(),
              catalog.catalogRevision(),
              intake.operationId(),
              version,
              published.publishedReleaseBundleRef(),
              published.publishedReleaseBundleDigest(),
              GameSessionInitialPlaytestLifecycleRepository.InitializationMode.FRESH,
              dsl.fetchSingle("SELECT clock_timestamp()")
                  .get(0, OffsetDateTime.class)
                  .toInstant()
                  .plusSeconds(3600));
      var preparation =
          Objects.requireNonNull(
                  transaction.execute(status ->
                      new GameSessionInitialPlaytestLifecycleRepository(dsl)
                          .prepare(preparationRequest)))
              .preparation();
      var privateTargets = new GameSessionPrivateFreshTargetRepository(dsl);
      var serializable = new TransactionTemplate(manager);
      serializable.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
      var allocation =
          Objects.requireNonNull(
              serializable.execute(status ->
                  privateTargets.allocate(
                      new GameSessionPrivateFreshTargetRepository.Request(
                          UUID.randomUUID(),
                          preparationRequest.requestId(),
                          preparation.playtestLifecycleId()))));
      assertThat(allocation.replayed()).isFalse();
      assertThat(
              privateTargets.readByPreparation(
                  preparationRequest.requestId(), preparation.playtestLifecycleId()))
          .contains(allocation.snapshot());
      assertThat(allocation.snapshot().catalogRevision()).isEqualTo(1);
      assertThat(allocation.snapshot().admissionAllowed()).isFalse();
    }

    void populatePredecessor() {
      // SQL fixture values preserve existing bytes; none is passed off as a live authority
      // producer.
      dsl.execute(
          "INSERT INTO game_instances(tenant_id,runtime_version,owner_account_id,status) VALUES(7001,'legacy',9,'STOPPED')");
      dsl.execute(
          "INSERT INTO game_manifest(version_id,description) VALUES('unqualified-legacy','retain unresolved lineage')");
      dsl.execute(
          "INSERT INTO feature_flag(tenant_id,name,enabled) VALUES(7001,'retained-override',false)");
      dsl.execute(
          "INSERT INTO gameplay_command(command_id,tenant_id,game_instance_id,session_id,account_id,character_id,command_name,"
              + "sanitized_command_text,requires_solo_tick,execution_outcome,gameplay_result,accepted_at,command_text,declared_effects_json)"
              + " VALUES('retained-command',7001,1,3,9,7,'LOOK','LOOK',false,'ACCEPTED','PENDING',CURRENT_TIMESTAMP,'LOOK','[]')");
      dsl.execute(
          "INSERT INTO player_command_history(tenant_id,game_instance_id,character_id,command_text,accepted_at)"
              + " VALUES(7001,1,7,'LOOK',CURRENT_TIMESTAMP)");
      dsl.execute(
          "INSERT INTO resume_transcript_entry(tenant_id,game_instance_id,character_id,protocol_text,line_count,byte_size,appended_at)"
              + " VALUES(7001,1,7,'retained',1,8,CURRENT_TIMESTAMP)");
      dsl.execute(
          "INSERT INTO script_pin_operation(tenant_id,game_instance_id,control_plane_request_id,operation_kind,"
              + "target_script_patch_version,expected_pin_kind,actor_principal,reason,mutation_digest,outcome,resulting_script_patch_version,resulting_script_pin_epoch)"
              + " VALUES(7001,1,'retained-pin','SET','patch','EXPECT_UNPINNED','controlled','retained',?,'COMMITTED','patch',1)",
          "a".repeat(64));
      dsl.execute(
          "INSERT INTO tick_batch(tick_batch_id,tenant_id,game_instance_id,region_epoch,executor_fence,batch_source,status,"
              + "requires_solo_tick,command_count,staged_at,selected_work_manifest_json)"
              + " VALUES('retained-batch',7001,1,1,'retained-fence','PLAYER','STAGED',false,1,CURRENT_TIMESTAMP,'{}')");
      dsl.execute(
          "INSERT INTO tick_effect(effect_id,tick_batch_id,command_id,effect_type,target_aggregate,status,staged_at,effect_key)"
              + " VALUES('retained-effect','retained-batch','retained-command','MOVE','actor','STAGED',CURRENT_TIMESTAMP,'retained-effect-key')");
      dsl.execute(
          "INSERT INTO remote_followup(followup_id,tenant_id,origin_game_instance_id,origin_region_id,origin_region_epoch,"
              + "target_game_instance_id,target_region_id,target_region_epoch,due_tick_id,effect_key,status,created_at,updated_at,claim_target_aggregate)"
              + " VALUES('retained-followup',7001,1,'origin',1,2,'target',1,4,'retained-remote-effect','PENDING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'actor')");
      dsl.execute(
          "INSERT INTO remote_followup_result(result_id,tenant_id,coordinator_id,followup_id,origin_region_id,origin_region_epoch,"
              + "target_region_id,target_region_epoch,outcome,observed_at,origin_game_instance_id,target_game_instance_id)"
              + " VALUES('retained-result',7001,'retained-coordinator','retained-followup','origin',1,'target',1,'APPLIED',CURRENT_TIMESTAMP,1,2)");
      dsl.execute(
          "INSERT INTO game_session_start_session_operator_attempt(target_namespace,control_plane_request_id,canonical_tenant_id,"
              + "owner_attempt_id,owner_mutation_id,claim_owner_id,owner_fence,post_authorization_execution_tuple,mutation_digest,"
              + "authorization_reference_fingerprint,lease_expires_at)"
              + " VALUES('test','retained-start',?,?,?,?,nextval('game_session_start_session_operator_owner_fence_seq'),?,?,?,clock_timestamp()+interval '1 hour')",
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          "controlled-retention-only".getBytes(StandardCharsets.UTF_8),
          "b".repeat(64),
          "arfp/v1/controlled/" + "c".repeat(64));
      dsl.execute(
          "INSERT INTO game_session_initial_gameplay_login_journal(request_id,caller_context_id,expected_attempt_fence) VALUES(?,?,1)",
          UUID.randomUUID(),
          UUID.randomUUID());
      dsl.execute(
          "INSERT INTO game_session_canonical_account_coverage_control(account_id,state,last_operation_fence)"
              + " VALUES(?,'NO_ACTIVE_ACCOUNT_WIDE_FLOW',0)",
          UUID.randomUUID());
      dsl.execute("INSERT INTO saga_instance(saga_name,state) VALUES('retained','PENDING')");
      dsl.execute(
          "INSERT INTO saga_step(instance_id,name,status) VALUES(1,'retained-step','PENDING')");
    }

    @Override
    public void close() {
      if (database != null) {
        database.close();
      } else {
        dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      }
    }
  }
}
