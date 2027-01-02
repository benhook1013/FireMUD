package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import integration.net.firedevops.firemud.gamesession.repository.CanonicalHumanPublicationOwnerTestFixtures;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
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
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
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
  void loginCleanupUpgradeStartsANewHoldForExistingReceiptsAndKeepsReservationFences() {
    try (Fixture f = fixture("1092")) {
      UUID request = UUID.randomUUID();
      UUID caller = UUID.randomUUID();
      String journal = "game_session_initial_gameplay_login_journal";
      f.dsl.execute(
          "INSERT INTO "
              + journal
              + " (request_id, caller_context_id, expected_attempt_fence)"
              + " VALUES (?, ?, 1), (gen_random_uuid(), gen_random_uuid(), 1)",
          request,
          caller);
      f.dsl.execute(
          "UPDATE "
              + journal
              + " SET abandoned=true, abandoned_at=now()-interval '60 days',"
              + " retirement_request_bytes='x', disposal_operation_id=gen_random_uuid(),"
              + " disposal_disposition='RETIRED',disposal_proof_kind='PHYSICAL_TOKEN_DENIAL'"
              + " WHERE request_id=?",
          request);
      migration(f.source, f.schema, f.history, "1093").migrate();
      assertThat(f.count("game_session_login_attempt_fence")).isZero();
      assertThat(
              f.dsl
                  .fetchSingle("SELECT count(*) FROM " + journal + " WHERE finished_at IS NULL")
                  .get(0, Long.class))
          .isOne();
      assertThat(
              f.dsl
                  .fetchSingle("SELECT deleted_count FROM gs_sweep_finished_logins(NULL,NULL)")
                  .get(0, Long.class))
          .isZero();
      assertThatThrownBy(
              () -> f.dsl.execute("DELETE FROM " + journal + " WHERE request_id=?", request))
          .isInstanceOf(org.jooq.exception.DataAccessException.class);
      assertThat(f.count(journal)).isEqualTo(2);
    }
  }

  @Test
  void admittedCleanupClaimsBoundBothServersAndRecoverAfterACrash() throws Exception {
    try (Fixture f = fixture(null)) {
      AdmittedTeardownSweepPostgresProof.run(f.source);
    }
  }

  @Test
  void currentCombinedChainSealsEveryEmptyTableActualRenamesComponentsAndExplicitBlockingGaps() {
    try (Fixture f = fixture(null)) {
      Map<String, String> before = f.rows(f.tables());
      var evidence = f.owner().capture(request());
      var catalog = evidence.catalog();
      assertThat(catalog.catalogEpoch()).isEqualTo(36);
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
              "game_session_movement_root",
              "game_session_canonical_movement_batch",
              "game_session_pickup_barrier",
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
              "game_session_account_fence_final_observation",
              "game_instances.script_patch_version",
              "gameplay_command.declared_effects_json",
              "gameplay_command.original_move_transition_id",
              "gameplay_command.original_move_final_session_sha256",
              "game_session_canonical_binding_transition.admission_request_id",
              "game_session_canonical_realm_catalog.private_preparation_request_id",
              "game_session_private_catalog_revision_history",
              "game_session_current_private_catalog_revisions",
              "game_session_original_new_admitted_logout_intent",
              "game_session_admitted_teardown_retry")) {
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
              "catalog-installation:1065.0.13",
              "catalog-installation:1065.1",
              "catalog-installation:1065.2",
              "catalog-installation:1066",
              "catalog-installation:1066.1",
              "catalog-installation:1067",
              "catalog-installation:1070",
              "catalog-installation:1071",
              "catalog-installation:1071.1",
              "catalog-installation:1071.2",
              "catalog-installation:1071.3",
              "catalog-installation:1072",
              "catalog-installation:1073",
              "catalog-installation:1074",
              "catalog-installation:1074.1",
              "catalog-installation:1075",
              "catalog-installation:1076",
              "catalog-installation:1077",
              "catalog-installation:1078",
              "catalog-installation:1090",
              "catalog-installation:1091",
              "catalog-installation:1092",
              "catalog-installation:1093",
              "catalog-installation:1094",
              "catalog-installation:1095",
              "catalog-installation:1096",
              "catalog-installation:1097",
              "catalog-installation:1098")
          .noneMatch(identity ->
              identity.contains(":1057:")
                  || identity.contains(":1058:")
                  || identity.contains(":1059:")
                  || identity.contains(":1060:")
                  || identity.contains(":1061:")
                  || identity.contains(":1062:")
                  || identity.contains(":1063:")
                  || identity.contains(":1065:")
                  || identity.contains(":1065.0.13:")
                  || identity.contains(":1065.1:")
                  || identity.contains(":1065.2:")
                  || identity.contains(":1066:")
                  || identity.contains(":1066.1:")
                  || identity.contains(":1067:")
                  || identity.contains(":1070:")
                  || identity.contains(":1071:")
                  || identity.contains(":1071.1:")
                  || identity.contains(":1071.2:")
                  || identity.contains(":1071.3:")
                  || identity.contains(":1072:")
                  || identity.contains(":1073:")
                  || identity.contains(":1074:")
                  || identity.contains(":1074.1:")
                  || identity.contains(":1075:")
                  || identity.contains(":1076:")
                  || identity.contains(":1077:")
                  || identity.contains(":1078:")
                  || identity.contains(":1090:")
                  || identity.contains(":1091:")
                  || identity.contains(":1092:")
                  || identity.contains(":1093:")
                  || identity.contains(":1094:")
                  || identity.contains(":1095:")
                  || identity.contains(":1096:")
                  || identity.contains(":1097:")
                  || identity.contains(":1098:"));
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
              "tick_effect",
              "game_session_movement_root",
              "game_session_canonical_movement_batch",
              "game_session_pickup_barrier")) {
        assertThat(f.count(table)).as(table).isZero();
      }
    }
  }

  @Test
  void entityDispatchSurvivesOuterRollbackAndResumesInOrderAtDatabasePrecision() {
    try (Fixture f = fixture(null)) {
      f.dsl.execute(
          """
          INSERT INTO tick_effect(effect_id,tick_batch_id,command_id,effect_type,target_aggregate,status,staged_at,effect_key,completed_at)
          SELECT id,'dispatch-batch',id,'GAMEPLAY_COMMAND','actor','DRAINED',timestamp '2000-01-01',id,timestamp '2000-01-01'
          FROM (VALUES ('first'),('second'),('third')) AS ids(id) ORDER BY id
          """);
      var repository = new TickEffectRepository(f.dsl, f.manager);
      var before = repository.findUnfinishedByTickBatchId("dispatch-batch");
      var effect = before.get(1);
      var dispatchedAt =
          new TransactionTemplate(f.manager)
              .execute(status -> {
                var stamp = repository.beginEntityDispatch(effect);
                status.setRollbackOnly();
                return stamp;
              });

      var resumed = repository.findUnfinishedByTickBatchId("dispatch-batch");
      assertThat(resumed)
          .extracting(row -> row.getEffectId())
          .containsExactly("first", "second", "third");
      var original = resumed.get(1);
      assertThat(original.entityDispatched()).isTrue();
      assertThat(original.getCompletedAt())
          .isEqualTo(dispatchedAt)
          .isAfter(effect.getCompletedAt());
      assertThat(dispatchedAt).isEqualTo(dispatchedAt.truncatedTo(ChronoUnit.MICROS));
      assertThatThrownBy(() -> repository.beginEntityDispatch(effect))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> repository.saveAll(List.of(effect)))
          .isInstanceOf(IllegalStateException.class);
      repository.finishEntityDispatch(original, "APPLIED", Instant.now(), null, null);
      assertThat(repository.findUnfinishedByTickBatchId("dispatch-batch"))
          .extracting(row -> row.getEffectId())
          .containsExactly("first", "third");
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
            "CREATE MATERIALIZED VIEW catalog_probe_materialized AS SELECT id,description FROM"
                + " game_manifest WITH NO DATA");
        migration(f.source, f.schema, f.history, null).migrate();
        var original = f.owner().capture(request());
        assertThat(original.catalog().catalogEpoch()).isEqualTo(36);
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
            "CREATE OR REPLACE FUNCTION guard_initial_gameplay_login_journal() RETURNS TRIGGER"
                + " LANGUAGE plpgsql AS $$ BEGIN RETURN NEW; END; $$")) {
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
              + " VALUES(10000,'1099','controlled later"
              + " migration','SQL','V1099__probe.sql',1,current_user,0,true)");
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
    }
    try (Fixture f = fixture(null)) {
      for (String version :
          List.of(
              "1057",
              "1058",
              "1059",
              "1060",
              "1061",
              "1062",
              "1063",
              "1065",
              "1065.0.13",
              "1065.1",
              "1065.2",
              "1066",
              "1066.1",
              "1067",
              "1070",
              "1071",
              "1071.1",
              "1071.2",
              "1071.3",
              "1072",
              "1073",
              "1074",
              "1074.1",
              "1075",
              "1076",
              "1077",
              "1078",
              "1090",
              "1091",
              "1092",
              "1093",
              "1094",
              "1095",
              "1096",
              "1097",
              "1098")) {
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
                  + ") SELECT"
                  + " 10000,version,description,type,script,checksum,installed_by,execution_time,success"
                  + " FROM "
                  + f.history
                  + " WHERE version=?",
              version);
          assertOwnInstallationHistoryUnqualified(f);
        } finally {
          f.dsl.execute("DELETE FROM " + f.history + " WHERE installed_rank=10000");
        }
      }
      assertThat(f.owner().capture(request()).catalog().catalogEpoch()).isEqualTo(36);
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
                      + " SELECT"
                      + " ?,target_namespace,request_bytes,request_digest,?,catalog_epoch,catalog_digest,evidence_bytes,evidence_digest"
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
                      + " SELECT"
                      + " ?,target_namespace,request_bytes,request_digest,?,catalog_epoch,'sha256:'||repeat('0',64),evidence_bytes,evidence_digest"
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
  void
      genuineV1062ToV1063CapacityUpgradeRetainsCensusRowsEpochsAndSnapshotsBeforeSealingEpochSeven() {
    try (Fixture f = fixture("1062")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(6);
      Map<String, String> before = f.rows(f.tables());
      before.remove(f.history);
      before.remove(EPOCHS);
      before.remove(CLASSIFICATIONS);
      var classifications = f.classificationRows();
      var epochs =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e ORDER BY catalog_epoch")
              .getValues(0, String.class);
      var snapshots =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                      + SNAPSHOTS
                      + " s ORDER BY read_request_id")
              .getValues(0, String.class);
      var history = f.historyRows(false);
      var sequences = f.sequencePositions();
      var guards = f.guards();
      var constraints = f.constraints();
      var indexes = f.indexes();
      var routines = f.routines();
      routines.remove("gs_runtime_family_catalog_installed()");
      routines.remove("gs_runtime_family_catalog_bytes(p_epoch bigint)");
      // Only the existing final-receipt allowlists gain the capacity execution digest.
      routines.remove("require_running_runtime_for_lease_bound_binding_decision()");
      routines.remove("reject_unowned_lease_bound_binding_release()");
      byte[] evidence = f.evidence(original.request());
      migration(f.source, f.schema, f.history, "1063").migrate();
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.classificationRows())
          .hasSize(classifications.size() + 4)
          .containsAllEntriesOf(classifications);
      assertThat(
              f.classificationRows().keySet().stream()
                  .filter(id -> !classifications.containsKey(id))
                  .toList())
          .containsExactlyInAnyOrder(
              "game_session_original_new_capacity_execution",
              "game_session_canonical_binding_transition.original_new_capacity_execution_digest",
              "game_session_capacity_evidence_budget",
              "game_session_capacity_evidence_charge");
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=6 ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(epochs);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                          + SNAPSHOTS
                          + " s ORDER BY read_request_id")
                  .getValues(0, String.class))
          .isEqualTo(snapshots);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      assertThat(f.sequencePositions()).isEqualTo(sequences);
      assertThat(f.guards()).containsAllEntriesOf(guards);
      assertThat(f.constraints()).containsAllEntriesOf(constraints);
      assertThat(f.indexes()).containsAllEntriesOf(indexes);
      assertThat(f.routines()).containsAllEntriesOf(routines);
      assertThat(f.count("game_session_original_new_capacity_execution")).isZero();
      assertThat(f.count(EPOCHS)).isEqualTo(7);
      assertThat(f.evidence(original.request())).isEqualTo(evidence);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().capture(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(7);
      assertThat(current.catalog().families())
          .anyMatch(
              family -> family.familyId().equals("game_session_original_new_capacity_execution"))
          .anyMatch(family ->
              family
                  .familyId()
                  .equals(
                      "game_session_canonical_binding_transition.original_new_capacity_execution_digest"));
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(7) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=7")
                  .get(0, Boolean.class))
          .isTrue();
      var installed =
          f.dsl.fetchSingle(
              "SELECT type,script,success FROM " + f.history + " WHERE version='1063'");
      assertThat(installed.get("type", String.class)).isEqualTo("SQL");
      assertThat(installed.get("script", String.class))
          .isEqualTo("V1063__original_new_tenant_capacity_execution.sql");
      assertThat(installed.get("success", Boolean.class)).isTrue();
      migration(f.source, f.schema, f.history, "1063").validate();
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
                + " t.tgenabled::text AS enabled,t.tgdeferrable,t.tginitdeferred, t.tgattr::text AS"
                + " update_columns, 'sha256:'||encode(sha256(convert_to(jsonb_build_array("
                + " pg_get_triggerdef(t.oid,true),t.tgenabled,t.tgtype,t.tgdeferrable,t.tginitdeferred"
                + " )::text,'UTF8')),'hex') AS digest FROM pg_trigger t JOIN pg_class c ON"
                + " c.oid=t.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=?"
                + " AND NOT t.tgisinternal",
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
                      "SELECT status FROM game_session_canonical_binding_transition WHERE"
                          + " transition_id=?",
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
                          "UPDATE game_session_capacity_evidence_charge SET"
                              + " account_send_state='RELEASED_UNSENT',"
                              + " account_send_evidence_expires_at=clock_timestamp(),"
                              + " account_unsent_released_at=clock_timestamp() WHERE"
                              + " admission_attempt_id=?",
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
            "UPDATE game_session_canonical_binding_transition SET original_new_candidate_bytes=?,"
                + " original_new_candidate_digest='sha256:'||encode(sha256(?),'hex'),"
                + " original_new_candidate_state='DISPATCH_POSSIBLE' WHERE candidate_binding_ref=?"
                + " RETURNING transition_id,admission_request_id,original_new_candidate_digest",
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

  @Test
  void retainedCapacityDispatchCannotAcquireHistoricalOriginDuringCustodyUpgrade() {
    try (Fixture f = fixture("1065")) {
      var origin = f.populateCapacityDispatchPredecessor(true);
      migration(f.source, f.schema, f.history, "1065.0.13").migrate();
      String execution = "game_session_original_new_capacity_execution";
      var before = f.rows(List.of(execution));
      assertThat(f.count(execution)).isOne();
      assertThat(f.count("game_session_capacity_evidence_charge")).isOne();

      migration(f.source, f.schema, f.history, "1065.1").migrate();

      assertThat(f.rows(List.of(execution))).isEqualTo(before);
      assertThat(f.count("game_session_original_new_capacity_origin")).isZero();
      assertThatThrownBy(() -> f.tryBackfillCapacityOrigin(origin))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure)
                    .hasMessageContaining(
                        "Historical execution cannot acquire fabricated pre-Account origin");
              });
      assertThat(f.count("game_session_original_new_capacity_origin")).isZero();
      assertThat(f.rows(List.of(execution))).isEqualTo(before);
    }
  }

  @Test
  void compactOriginCustodyInstallPreservesPriorCatalogAndSealsEmptyOwnerFamilies() {
    try (Fixture f = fixture("1065.0.13")) {
      f.populatePredecessor();
      var populated = List.of("game_instances", "gameplay_command", "saga_instance");
      for (String table : populated) {
        assertThat(f.count(table)).as(table).isPositive();
      }
      var prior = f.owner().capture(request());
      assertThat(prior.catalog().catalogEpoch()).isEqualTo(9);
      var rows = f.rows(populated);
      var history = f.historyRows(false);
      var epochNine =
          f.dsl.fetchSingle(
              "SELECT catalog_bytes,catalog_digest,xmin::text FROM "
                  + EPOCHS
                  + " WHERE catalog_epoch=9");
      byte[] priorEvidence = f.evidence(prior.request());

      migration(f.source, f.schema, f.history, "1065.1").migrate();

      assertThat(f.rows(populated)).isEqualTo(rows);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      var retainedEpoch =
          f.dsl.fetchSingle(
              "SELECT catalog_bytes,catalog_digest,xmin::text FROM "
                  + EPOCHS
                  + " WHERE catalog_epoch=9");
      byte[] originalBytes = epochNine.get(0, byte[].class);
      byte[] retainedBytes = retainedEpoch.get(0, byte[].class);
      assertThat(java.util.Arrays.equals(retainedBytes, originalBytes))
          .as(
              "epoch 9 catalog bytes remain identical (original length %d, retained length %d)",
              originalBytes == null ? -1 : originalBytes.length,
              retainedBytes == null ? -1 : retainedBytes.length)
          .isTrue();
      assertThat(retainedEpoch.get(1)).as("epoch 9 catalog digest").isEqualTo(epochNine.get(1));
      assertThat(retainedEpoch.get(2)).as("epoch 9 row xmin").isEqualTo(epochNine.get(2));
      assertThat(f.evidence(prior.request())).isEqualTo(priorEvidence);

      var current = f.owner().capture(request());
      var catalog = current.catalog();
      assertThat(catalog.catalogEpoch()).isEqualTo(10);
      assertThat(catalog.schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1065.1"));
      String origin = "game_session_original_new_capacity_origin";
      String transfer = "game_session_capacity_origin_transfer_item";
      for (String family : List.of(origin, transfer)) {
        assertThat(f.count(family)).isZero();
        assertThat(catalog.families())
            .filteredOn(value -> value.familyId().equals(family))
            .singleElement()
            .satisfies(value -> {
              assertThat(value.role()).isEqualTo(Role.CONTROL);
              assertThat(value.freshDisposition()).isEqualTo(FreshDisposition.CONTROL_ONLY);
            });
        assertSealedGuardMetadata(
            f,
            catalog,
            "reject_gs_region_owner_transfer_truncate()",
            family
                + (family.equals(origin)
                    ? ".gs_capacity_origin_no_truncate"
                    : ".gs_origin_transfer_item_no_truncate"),
            "BEFORE TRUNCATE",
            List.of("Region owner transfer custody is retained"));
      }
      assertSealedGuardMetadata(
          f,
          catalog,
          "guard_gs_capacity_origin_custody()",
          origin + ".gs_capacity_origin_guard",
          "BEFORE INSERT",
          List.of(
              "e.admission_attempt_id=NEW.admission_attempt_id OR"
                  + " e.transition_id=NEW.transition_id",
              "Historical execution cannot acquire fabricated pre-Account origin"));
      assertThat(f.guards().get(origin + ".gs_capacity_origin_guard")).contains("UPDATE", "DELETE");
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      migration(f.source, f.schema, f.history, "1065.1").validate();
    }
  }

  @Test
  void admittedLogoutUpgradeRetainsPriorCatalogAndSealsTheNewIntentFamily() {
    try (Fixture f = fixture("1065.2")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(11);
      var before = f.rows(f.tables());
      before.remove(f.history);
      before.remove(CLASSIFICATIONS);
      before.remove(EPOCHS);
      var history = f.historyRows(false);
      var classifications = f.classificationRows();
      String priorEpochs =
          "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
              + EPOCHS
              + " e WHERE catalog_epoch<=11 ORDER BY catalog_epoch";
      var epochs = f.dsl.fetch(priorEpochs).getValues(0, String.class);

      migration(f.source, f.schema, f.history, "1066").migrate();

      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      assertThat(f.classificationRows())
          .containsAllEntriesOf(classifications)
          .hasSize(classifications.size() + 1);
      assertThat(f.dsl.fetch(priorEpochs).getValues(0, String.class)).isEqualTo(epochs);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);

      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(12);
      assertThat(current.catalog().families())
          .anyMatch(
              item -> item.familyId().equals("game_session_original_new_admitted_logout_intent"));
      assertThat(f.count("game_session_original_new_admitted_logout_intent")).isZero();
      assertThat(current.catalog().schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1066"));
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      migration(f.source, f.schema, f.history, "1066").validate();
    }
  }

  @Test
  void transferredOriginUpgradeDoesNotInventIssuingFenceForCountedHistoricalObservation() {
    try (Fixture f = fixture("1066")) {
      var origin = f.populateCapacityDispatchPredecessor(false);
      f.seedHistoricalOriginObservation(origin);
      String origins = "game_session_original_new_capacity_origin";
      UUID attempt = origin.request().admissionAttemptId();
      String image = "SELECT to_jsonb(o)::text FROM " + origins + " o WHERE admission_attempt_id=?";
      String before = f.dsl.fetchSingle(image, attempt).get(0, String.class);
      assertThat(f.count(origins)).isOne();

      migration(f.source, f.schema, f.history, "1066.1").migrate();

      var retained =
          f.dsl.fetchSingle(
              "SELECT (to_jsonb(o)-'last_observation_custody_fence')::text,"
                  + " recovery_observations,last_observation_custody_fence"
                  + " FROM "
                  + origins
                  + " o WHERE admission_attempt_id=?",
              attempt);
      assertThat(retained.get(0, String.class)).isEqualTo(before);
      assertThat(retained.get("recovery_observations", Integer.class)).isOne();
      assertThat(retained.get("last_observation_custody_fence", Long.class)).isNull();
      // This is the durable SQL issuing-fence guard, not a claim that a live receiver issued a
      // permit.
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE "
                      + origins
                      + " SET last_observation_custody_fence=custody_owner_fence"
                      + " WHERE admission_attempt_id=?",
                  attempt))
          .isInstanceOfSatisfying(
              org.jooq.exception.DataAccessException.class,
              failure -> {
                assertThat(failure.sqlState()).isEqualTo("23514");
                assertThat(failure)
                    .hasMessageContaining(
                        "An origin observation fence must bind its counted permit to current"
                            + " custody");
              });
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT last_observation_custody_fence FROM "
                          + origins
                          + " WHERE admission_attempt_id=?",
                      attempt)
                  .get(0, Long.class))
          .isNull();
      assertThat(
              f.dsl.execute(
                  "UPDATE "
                      + origins
                      + " SET recovery_observations=2,"
                      + " last_observation_deadline=recovery_deadline,"
                      + " last_observation_custody_fence=custody_owner_fence"
                      + " WHERE admission_attempt_id=?",
                  attempt))
          .isOne();
      var next =
          f.dsl.fetchSingle(
              "SELECT recovery_observations,last_observation_custody_fence,custody_owner_fence"
                  + " FROM "
                  + origins
                  + " WHERE admission_attempt_id=?",
              attempt);
      assertThat(next.get(0, Integer.class)).isEqualTo(2);
      assertThat(next.get(1, Long.class)).isEqualTo(next.get(2, Long.class));
    }
  }

  @Test
  void transferredOriginRecoveryUpgradeRetainsPopulatedCatalogAndSealsIssuingFence() {
    try (Fixture f = fixture("1066")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(12);
      var before = f.rows(f.tables());
      before.remove(f.history);
      before.remove(EPOCHS);
      var history = f.historyRows(false);
      String priorEpochs =
          "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
              + EPOCHS
              + " e WHERE catalog_epoch<=12 ORDER BY catalog_epoch";
      var epochs = f.dsl.fetch(priorEpochs).getValues(0, String.class);

      migration(f.source, f.schema, f.history, "1066.1").migrate();

      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      assertThat(f.dsl.fetch(priorEpochs).getValues(0, String.class)).isEqualTo(epochs);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);

      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(13);
      assertThat(current.catalog().schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.COLUMN
                  && fact.identity()
                      .equals(
                          "game_session_original_new_capacity_origin.last_observation_custody_fence"));
      assertThat(current.catalog().schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1066.1"));
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      migration(f.source, f.schema, f.history, "1066.1").validate();
    }
  }

  @Test
  void ordinaryStopUpgradeFrom1066Point1SealsAndPreservesPriorEvidence() {
    try (Fixture f = fixture("1066.1")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(13);
      var before = f.rows(f.tables());
      before.remove(f.history);
      before.remove(EPOCHS);
      before.put("game_instances", f.gameInstanceRowsWithoutStopColumns());
      var history = f.historyRows(false);

      migration(f.source, f.schema, f.history, "1067").migrate();

      var after = f.rows(before.keySet());
      after.put("game_instances", f.gameInstanceRowsWithoutStopColumns());
      assertThat(after).isEqualTo(before);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.count("game_instances")).isPositive();
      assertThat(
              f.dsl.fetchCount(
                  org.jooq.impl.DSL.table("game_instances"),
                  org.jooq.impl.DSL.condition(
                      "stop_request_id IS NOT NULL OR stop_expected_active_epoch IS NOT NULL")))
          .isZero();

      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(14);
      assertThat(current.catalog().schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.COLUMN
                  && fact.identity().equals("game_instances.stop_request_id"))
          .anyMatch(fact ->
              fact.kind() == FactKind.COLUMN
                  && fact.identity().equals("game_instances.stop_expected_active_epoch"))
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1067"));
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      migration(f.source, f.schema, f.history, "1067").validate();
    }
  }

  @Test
  void runOwnedFixtureAdmissionUpgradeRetainsPopulatedCatalogAndClassifiesCompletion() {
    try (Fixture f = fixture("1066.1")) {
      f.populatePredecessor();
      String retainedInstances = f.rows(List.of("game_instances")).get("game_instances");

      migration(f.source, f.schema, f.history, "1067").migrate();

      assertThat(
              f.dsl
                  .fetchSingle(
                      """
                      SELECT jsonb_agg(retained ORDER BY retained::text)::text
                      FROM (
                          SELECT to_jsonb(instance)-'stop_request_id'-'stop_expected_active_epoch' AS retained
                          FROM game_instances instance
                      ) retained_rows
                      """)
                  .get(0, String.class))
          .isEqualTo(retainedInstances);
      assertThat(
              f.dsl.fetchCount(
                  f.dsl
                      .selectFrom("game_instances")
                      .where(
                          "stop_request_id IS NOT NULL OR stop_expected_active_epoch IS NOT NULL")))
          .isZero();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(14);
      var before = f.rows(f.tables());
      before.remove(f.history);
      before.remove(CLASSIFICATIONS);
      before.remove(EPOCHS);
      before.remove("game_session_canonical_initial_admission_attempt");
      var history = f.historyRows(false);
      var classifications = f.classificationRows();
      String priorEpochs =
          "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
              + EPOCHS
              + " e WHERE catalog_epoch<=14 ORDER BY catalog_epoch";
      var epochs = f.dsl.fetch(priorEpochs).getValues(0, String.class);

      migration(f.source, f.schema, f.history, "1070").migrate();

      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      assertThat(f.classificationRows())
          .containsAllEntriesOf(classifications)
          .hasSize(classifications.size() + 1);
      assertThat(f.dsl.fetch(priorEpochs).getValues(0, String.class)).isEqualTo(epochs);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);

      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(15);
      assertThat(current.catalog().families())
          .filteredOn(
              item -> item.familyId().equals("game_session_run_owned_fixture_runtime_completion"))
          .singleElement()
          .satisfies(item -> {
            assertThat(item.role()).isEqualTo(Role.PROVENANCE);
            assertThat(item.stateClass()).isEqualTo(StateClass.NOT_PAYLOAD);
            assertThat(item.freshDisposition()).isEqualTo(FreshDisposition.PROVENANCE_ONLY);
            assertThat(item.retentionDisposition())
                .isEqualTo(RetentionDisposition.OWNER_POLICY_RETAINED);
          });
      assertThat(f.count("game_session_run_owned_fixture_runtime_completion")).isZero();
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      migration(f.source, f.schema, f.history, "1070").validate();
    }
  }

  @Test
  void regionalHealthMigrationPreservesAnAlreadySealedBatch() {
    try (Fixture f = fixture("1097")) {
      f.dsl.execute(
          """
          INSERT INTO gs_command_region
            (tenant_id,game_instance_id,region_id,region_epoch,executor_fence,owner_server,
             lease_token_correlation,owner_count,tick_interval_ms,state)
          VALUES (gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),1,'fence','fixture',
                  repeat('a',64),1,250,'ACTIVE')
          """);
      f.dsl.execute(
          """
          INSERT INTO gs_command_batch
            (tenant_id,game_instance_id,region_id,region_epoch,tick_id,batch_id,executor_fence,
             owner_count,member_count,world_count,sealed_at)
          SELECT tenant_id,game_instance_id,region_id,region_epoch,0,gen_random_uuid(),
                 executor_fence,owner_count,1,0,statement_timestamp()
          FROM gs_command_region
          """);
      f.dsl.execute(
          "UPDATE gs_command_region SET open_batch_id=(SELECT batch_id FROM gs_command_batch)");
      var region = f.rows(List.of("gs_command_region"));
      var batch =
          f.dsl
              .fetchSingle("SELECT to_jsonb(b)::text FROM gs_command_batch b")
              .get(0, String.class);
      var previous = f.owner().capture(request());
      var result = migration(f.source, f.schema, f.history, "1098").migrate();
      assertThat(result.migrationsExecuted).isOne();
      assertThat(f.rows(List.of("gs_command_region"))).isEqualTo(region);
      assertThat(
              f.dsl
                  .fetchSingle(
                      """
                      SELECT (to_jsonb(b)-'health_plan'-'health_allocation'-'health_receipt')::text
                      FROM gs_command_batch b
                      """)
                  .get(0, String.class))
          .isEqualTo(batch);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT ROW(health_plan,health_allocation,health_receipt) IS NULL FROM gs_command_batch")
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(f.owner().capture(request()).catalog().catalogEpoch())
          .isEqualTo(previous.catalog().catalogEpoch() + 1);
    }
  }

  @Test
  void movementPlacementUpgradeRetainsOldEvidenceAndSealsTheNewRegionBridgeShape() {
    try (Fixture f = fixture("1075")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(24);
      var retained = f.rows(List.of(SNAPSHOTS, CLASSIFICATIONS));
      String priorEpochs =
          "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
              + EPOCHS
              + " e WHERE catalog_epoch<=24 ORDER BY catalog_epoch";
      var epochs = f.dsl.fetch(priorEpochs).getValues(0, String.class);
      var history = f.historyRows(false);

      var result = migration(f.source, f.schema, f.history, "1076").migrate();

      assertThat(result.migrationsExecuted).isOne();
      assertThat(f.historyRows(false))
          .hasSize(history.size() + 1)
          .startsWith(history.toArray(String[]::new));
      assertThat(f.rows(retained.keySet())).isEqualTo(retained);
      assertThat(f.dsl.fetch(priorEpochs).getValues(0, String.class)).isEqualTo(epochs);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().capture(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));

      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(25);
      assertThat(current.catalog().schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.COLUMN
                  && fact.identity()
                      .equals(
                          "game_session_canonical_binding_region_bridge_obligation.movement_placement_request"))
          .anyMatch(fact ->
              fact.kind() == FactKind.TRIGGER
                  && fact.identity()
                      .equals(
                          "game_session_canonical_binding_region_bridge_obligation.gs_movement_placement_request_retained"));
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      migration(f.source, f.schema, f.history, "1076").validate();
    }
  }

  @Test
  void remoteResultReceiptGuardRetainsTheInstalledRowsAndCatalogDispositions() {
    try (Fixture f = fixture("1071.1")) {
      f.dsl.execute(
          """
          INSERT INTO remote_followup_result (
              tenant_id, result_id, coordinator_id, followup_id, origin_game_instance_id,
              origin_region_id, origin_region_epoch, target_game_instance_id, target_region_id,
              target_region_epoch, outcome, observed_at
          ) VALUES (1, 'retained-result', 'coordinator', 'followup', 7, 'origin', 3,
              9, 'target', 4, 'REMOTE_APPLIED', '2026-06-25T12:00:00Z')
          """);
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(17);
      var retained = f.rows(List.of("remote_followup_result"));
      var dispositions = f.classificationRows();

      migration(f.source, f.schema, f.history, "1071.2").migrate();

      assertThat(f.rows(retained.keySet())).isEqualTo(retained);
      assertThat(f.classificationRows()).isEqualTo(dispositions);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(18);
      assertThat(current.catalog().schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.TRIGGER
                  && fact.identity()
                      .equals("remote_followup_result.gs_remote_followup_result_immutable"));
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      migration(f.source, f.schema, f.history, "1071.2").validate();
    }
  }

  @Test
  void historicalFinalObservationUpgradePreservesPopulatedV1065Point1AndSealsCurrentCatalog() {
    try (Fixture f = fixture("1065.1")) {
      f.populatePredecessor();
      assertThat(f.count("gameplay_command")).isPositive();
      assertThat(f.count("game_session_canonical_account_coverage_control")).isPositive();
      assertThat(f.count("saga_instance")).isPositive();
      String observationFamily = "game_session_account_fence_final_observation";
      assertThat(f.tables()).doesNotContain(observationFamily);
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(10);
      assertThat(f.owner().readExact(original.request())).isEqualTo(original);

      Map<String, String> predecessorRows = f.rows(f.tables());
      predecessorRows.remove(f.history);
      predecessorRows.remove(EPOCHS);
      predecessorRows.remove(CLASSIFICATIONS);
      var classifications = f.classificationRows();
      var history = f.historyRows(false);
      byte[] snapshot = f.evidence(original.request());
      var predecessorEpochs =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e ORDER BY catalog_epoch")
              .getValues(0, String.class);

      migration(f.source, f.schema, f.history, "1065.2").migrate();

      assertThat(f.rows(predecessorRows.keySet())).isEqualTo(predecessorRows);
      assertThat(f.classificationRows())
          .containsAllEntriesOf(classifications)
          .containsKey(observationFamily)
          .hasSize(classifications.size() + 1);
      var installedHistory = f.historyRows(false);
      assertThat(installedHistory).hasSize(history.size() + 1);
      assertThat(installedHistory.subList(0, history.size())).isEqualTo(history);
      var installed =
          f.dsl.fetchSingle(
              "SELECT type,script,success FROM " + f.history + " WHERE version='1065.2'");
      assertThat(installed.get("type", String.class)).isEqualTo("SQL");
      assertThat(installed.get("script", String.class))
          .isEqualTo("V1065.2__account_fence_historical_final_observation.sql");
      assertThat(installed.get("success", Boolean.class)).isTrue();
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=10 ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(predecessorEpochs);
      assertThat(f.evidence(original.request())).isEqualTo(snapshot);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.count(observationFamily)).isZero();

      assertThat(f.count(EPOCHS)).isEqualTo(predecessorEpochs.size() + 1L);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(11);
      assertThat(current.catalog().families())
          .anySatisfy(family -> {
            assertThat(family.familyId()).isEqualTo(observationFamily);
            assertThat(family.role()).isEqualTo(Role.CONTROL);
            assertThat(family.retentionDisposition())
                .isEqualTo(RetentionDisposition.OWNER_POLICY_RETAINED);
          });
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(catalog_epoch) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=11")
                  .get(0, Boolean.class))
          .isTrue();
      migration(f.source, f.schema, f.history, "1065.2").validate();
    }
  }

  // ADR 0185 keeps the actual compact V1065 baseline. Read back the same
  // contracts here without pretending that its branch-only installers exist.
  @Test
  void compactCapacityBaselineSealsFrozenInsertInitialDispatchAndTransferGuards() {
    try (Fixture f = fixture("1065")) {
      var catalog = f.owner().capture(request()).catalog();
      assertThat(catalog.catalogEpoch()).isEqualTo(8);
      assertThat(catalog.schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1065"));
      assertSealedGuardMetadata(
          f,
          catalog,
          "require_gs_frozen_region_owner_transfer_insert()",
          "game_session_region_owner_transfer.gs_region_owner_transfer_frozen_insert",
          "BEFORE INSERT",
          List.of(
              "NEW.state IS DISTINCT FROM 'FROZEN'",
              "NEW.incarnation_digest IS NOT NULL",
              "NEW.verification_round IS NOT NULL",
              "NEW.verification_cursor IS DISTINCT FROM -1",
              "NEW.verification_complete IS DISTINCT FROM false",
              "NEW.new_owner_id IS NOT NULL",
              "NEW.new_owner_fence IS NOT NULL",
              "NEW.new_lease_correlation IS NOT NULL",
              "Region transfer must start as a clean frozen intent"));
      assertSealedGuardMetadata(
          f,
          catalog,
          "require_gs_initial_capacity_execution_dispatch()",
          "game_session_original_new_capacity_execution.gs_capacity_execution_initial_dispatch",
          "BEFORE INSERT",
          List.of(
              "NEW.status IN ('AUTHORIZED','COMMITTED','CLOSED')",
              "NEW.terminal_readback IS NOT NULL",
              "Original NEW capacity execution cannot start with an authorization or terminal"
                  + " proof"));
      Map<String, List<String>> retainedTransferContracts =
          Map.of(
              "reject_gs_capacity_close_after_final_receipt()",
              List.of(
                  "OLD.status='AUTHORIZED' AND NEW.status='CLOSED'",
                  "t.original_new_capacity_execution_digest=OLD.execution_digest",
                  "Original NEW execution cannot close after retained final receipt"),
              "guard_gs_original_new_capacity_receipt()",
              List.of(
                  "SET status=e.status",
                  "e.request_id=NEW.admission_request_id",
                  "e.admission_id=NEW.transition_id",
                  "exact authorized capacity execution"),
              "fence_gs_capacity_dispatch_during_transfer()",
              List.of(
                  "transaction_isolation",
                  "Region dispatch requires READ COMMITTED owner fencing",
                  "FOR UPDATE",
                  "Region dispatch is frozen for normal owner transfer"),
              "require_gs_frozen_region_owner_transfer_insert()",
              List.of(
                  "Region transfer freeze requires READ COMMITTED owner fencing",
                  "FOR UPDATE",
                  "current_owner.owner_instance_id IS DISTINCT FROM NEW.old_owner_id",
                  "Region transfer freeze requires the exact current owner"),
              "guard_gs_region_owner_transfer_item()",
              List.of(
                  "FOR UPDATE",
                  "UPDATE game_session_region_owner_transfer SET state=state",
                  "FOR SHARE OF e",
                  "e.status IN ('INSTALL_DISPATCHED','AUTHORIZED')",
                  "Transfer item differs from unresolved original region execution"),
              "guard_gs_region_owner_transfer()",
              List.of(
                  "NEW.state='COMPLETED' AND OLD.state='FROZEN'",
                  "NEW.verification_complete IS DISTINCT FROM true",
                  "i.before_payload_digest IS NULL",
                  "i.after_payload_digest IS NULL",
                  "i.verified_round IS DISTINCT FROM NEW.verification_round",
                  "Captured region transfer item lacks its full exact current receipt"));
      retainedTransferContracts.forEach((routine, fragments) -> {
        String definition = f.routines().get(routine);
        assertThat(definition).as(routine).isNotNull();
        assertThat(definition).contains(fragments.toArray(String[]::new));
      });
      assertSealedGuardMetadata(
          f,
          catalog,
          "reject_gs_capacity_close_after_final_receipt()",
          "game_session_original_new_capacity_execution.gs_capacity_close_after_final_receipt",
          "BEFORE UPDATE",
          retainedTransferContracts.get("reject_gs_capacity_close_after_final_receipt()"));
      assertThat(
              f.guards()
                  .get(
                      "game_session_original_new_capacity_execution.gs_capacity_close_after_final_receipt"))
          .doesNotContain(" WHEN (");
    }
  }

  private static void assertSealedGuardMetadata(
      Fixture fixture,
      GameSessionRuntimeFamilyCatalog catalog,
      String routine,
      String trigger,
      String event,
      List<String> fragments) {
    assertThat(fixture.routines().get(routine))
        .isNotNull()
        .contains(fragments.toArray(String[]::new));
    assertThat(fixture.guards().get(trigger))
        .isNotNull()
        .contains(event, "EXECUTE FUNCTION", routine.substring(0, routine.indexOf('(')))
        .endsWith(":O");
    assertThat(catalog.schemaFacts())
        .filteredOn(fact -> fact.kind() == FactKind.TRIGGER && fact.identity().equals(trigger))
        .hasSize(1);
  }

  @Test
  void compactCapacityUpgradeRetainsOrdinaryRowsAndPriorCatalogSeal() {
    try (Fixture f = fixture("1065")) {
      f.populatePredecessor();
      var populated = List.of("game_instances", "gameplay_command", "saga_instance");
      for (String table : populated) {
        assertThat(f.count(table)).as(table).isPositive();
      }
      var prior = f.owner().capture(request());
      assertThat(prior.catalog().catalogEpoch()).isEqualTo(8);
      var rows = f.rows(populated);
      var history = f.historyRows(false);
      var epochEight =
          f.dsl.fetchSingle(
              "SELECT catalog_bytes,catalog_digest,xmin::text FROM "
                  + EPOCHS
                  + " WHERE catalog_epoch=8");
      byte[] priorEvidence = f.evidence(prior.request());

      migration(f.source, f.schema, f.history, "1065.0.13").migrate();

      assertThat(f.rows(populated)).isEqualTo(rows);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      var retainedEpoch =
          f.dsl.fetchSingle(
              "SELECT catalog_bytes,catalog_digest,xmin::text FROM "
                  + EPOCHS
                  + " WHERE catalog_epoch=8");
      byte[] originalBytes = epochEight.get(0, byte[].class);
      byte[] retainedBytes = retainedEpoch.get(0, byte[].class);
      assertThat(java.util.Arrays.equals(retainedBytes, originalBytes))
          .as(
              "epoch 8 catalog bytes remain identical (original length %d, retained length %d)",
              originalBytes == null ? -1 : originalBytes.length,
              retainedBytes == null ? -1 : retainedBytes.length)
          .isTrue();
      assertThat(retainedEpoch.get(1, String.class)).isEqualTo(epochEight.get(1, String.class));
      assertThat(retainedEpoch.get(2, String.class)).isEqualTo(epochEight.get(2, String.class));
      assertThat(f.evidence(prior.request())).isEqualTo(priorEvidence);
      var installed = f.owner().capture(request());
      assertThat(installed.catalog().catalogEpoch()).isEqualTo(9);
      assertThat(installed.catalog().schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1065.0.13"));
      assertThat(f.owner().readExact(installed.request())).isEqualTo(installed);
    }
  }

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

  private static void assertV1060Classifications(
      Fixture fixture, Map<String, String> classificationsBeforeV1060) {
    Map<String, String> classificationsAfterV1060 = fixture.classificationRows();
    assertThat(classificationsAfterV1060)
        .hasSize(classificationsBeforeV1060.size() + 2)
        .containsAllEntriesOf(classificationsBeforeV1060);
    assertThat(
            classificationsAfterV1060.keySet().stream()
                .filter(familyId -> !classificationsBeforeV1060.containsKey(familyId))
                .toList())
        .containsExactlyInAnyOrder(
            "game_session_private_catalog_revision_history",
            "game_session_current_private_catalog_revisions");
  }

  private static void assertInitialPrivateCatalogRevisionHeads(Fixture fixture) {
    long originalPrivateAllocations =
        fixture
            .dsl
            .fetchSingle(
                "SELECT count(*) FROM game_session_canonical_realm_catalog "
                    + "WHERE private_preparation_request_id IS NOT NULL")
            .get(0, Long.class);
    assertThat(originalPrivateAllocations).isPositive();
    assertThat(fixture.count("game_session_private_catalog_revision_history")).isZero();
    assertThat(fixture.count("game_session_current_private_catalog_revisions"))
        .isEqualTo(originalPrivateAllocations);
    assertThat(
            fixture
                .dsl
                .fetchSingle(
                    "SELECT count(*) FROM game_session_current_private_catalog_revisions head LEFT"
                        + " JOIN game_session_canonical_realm_catalog original USING (realm_id)"
                        + " WHERE original.realm_id IS NULL OR"
                        + " original.private_preparation_request_id IS NULL OR"
                        + " head.catalog_revision IS DISTINCT FROM 1 OR head.revision_request_id IS"
                        + " DISTINCT FROM original.creation_request_id OR"
                        + " head.preparation_request_id IS DISTINCT FROM"
                        + " original.private_preparation_request_id OR head.playtest_lifecycle_id"
                        + " IS DISTINCT FROM original.private_playtest_lifecycle_id")
                .get(0, Long.class))
        .isZero();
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
                    "SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY"
                        + " to_jsonb(t)::text),'[]'::jsonb)::text FROM "
                        + table
                        + " t")
                .get(0, String.class));
      }
      return result;
    }

    String gameInstanceRowsWithoutStopColumns() {
      return dsl.fetchSingle(
              """
              SELECT coalesce(jsonb_agg(row_image ORDER BY row_image::text), '[]'::jsonb)::text
              FROM (
                SELECT to_jsonb(t) - 'stop_request_id' - 'stop_expected_active_epoch' AS row_image
                FROM game_instances t
              ) retained
              """)
          .get(0, String.class);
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
                      ? " WHERE version IS DISTINCT FROM '1057' AND version IS DISTINCT FROM '1058'"
                          + " AND version IS DISTINCT FROM '1059' AND version IS DISTINCT FROM"
                          + " '1060' AND version IS DISTINCT FROM '1061' AND version IS DISTINCT"
                          + " FROM '1062' AND version IS DISTINCT FROM '1063'"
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
              "SELECT"
                  + " c.relname||'.'||t.tgname,pg_get_triggerdef(t.oid,true)||':'||t.tgenabled::TEXT"
                  + " FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid JOIN pg_namespace n ON"
                  + " n.oid=c.relnamespace WHERE n.nspname=? AND NOT t.tgisinternal ORDER BY"
                  + " c.relname,t.tgname",
              schema)
          .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    }

    Map<String, String> constraints() {
      return dsl.fetch(
              "SELECT"
                  + " c.relname||'.'||k.conname,pg_get_constraintdef(k.oid,true)||':'||k.convalidated"
                  + " FROM pg_constraint k JOIN pg_class c ON c.oid=k.conrelid JOIN pg_namespace n"
                  + " ON n.oid=c.relnamespace WHERE n.nspname=? ORDER BY c.relname,k.conname",
              schema)
          .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    }

    Map<String, String> routines() {
      return dsl.fetch(
              "SELECT"
                  + " p.proname||'('||pg_get_function_identity_arguments(p.oid)||')',pg_get_functiondef(p.oid)"
                  + " FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname=?"
                  + " AND p.prokind IN ('f','p') ORDER BY 1",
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
              + " VALUES('game_manifest.description','game_manifest','description','SOURCE','UNRESOLVED','UNSUPPORTED_SOURCE_BLOCKING','UNRESOLVED_RETAINED','Controlled"
              + " component revision; legacy source still blocks FRESH.')");
    }

    void installEpoch(long epoch) {
      dsl.execute(
          "INSERT INTO "
              + EPOCHS
              + "(catalog_epoch,catalog_bytes,catalog_digest) SELECT"
              + " ?,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (SELECT"
              + " gs_runtime_family_catalog_bytes(?) AS bytes) revision",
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

    CanonicalGameplayCapacityOrigin populateCapacityDispatchPredecessor(boolean retainExecution) {
      // Controlled source rows for the real PostgreSQL insert guards. No Redis ACK, Account
      // commitment, or owner admission is claimed by this storage fixture.
      var target =
          CanonicalGameplayBindingRuntimeTestFixtures.seedRunningLaunch(
                  source, UUID.randomUUID(), "test")
              .playableTarget();
      var binding =
          new CanonicalGameplayBindingIdentity(
              UUID.randomUUID(),
              target.canonicalTenantId(),
              target.playableStateNamespaceId(),
              UUID.randomUUID(),
              target.playableStateScope(),
              target.canonicalGameInstanceId(),
              target.gameInstanceId(),
              UUID.randomUUID().toString(),
              UUID.randomUUID(),
              BigInteger.ONE,
              GameSessionAccountDelegationProfile.ISSUER,
              BigInteger.ONE,
              BigInteger.ONE,
              BigInteger.ONE,
              BigInteger.ONE);
      UUID transitionId = UUID.randomUUID();
      UUID indexFence = UUID.randomUUID();
      UUID issuerReservation = UUID.randomUUID();
      UUID issuerReservationFence = UUID.randomUUID();
      UUID requestId = UUID.randomUUID();
      var ref = binding.bindingRef();
      var candidate =
          new CanonicalGameplayOriginalNewCandidate(
              transitionId,
              CanonicalGameplayIssuerTestFixtures.controlledLeaseEvidence(
                  binding,
                  BigInteger.ONE,
                  target,
                  new CanonicalGameplayIssuerTestFixtures.ControlledLeaseEvidenceIdentity(
                      binding.issuerId(),
                      requestId,
                      UUID.randomUUID(),
                      UUID.randomUUID(),
                      UUID.randomUUID(),
                      UUID.randomUUID())),
              binding,
              target,
              new CanonicalGameplayOriginalNewCandidate.TransitionSource(
                  transitionId,
                  ref,
                  BigInteger.ONE,
                  issuerReservation,
                  issuerReservationFence,
                  indexFence),
              new CanonicalGameplayOriginalNewCandidate.ReservationSource(
                  issuerReservation,
                  ref,
                  BigInteger.ONE,
                  transitionId,
                  BigInteger.ZERO,
                  issuerReservationFence,
                  UUID.randomUUID(),
                  BigInteger.ONE,
                  BigInteger.ONE,
                  BigInteger.ONE));
      byte[] candidateBytes = candidate.canonicalBytes();
      assertThat(CanonicalGameplayOriginalNewCandidate.parseCanonical(candidateBytes))
          .isEqualTo(candidate);
      String candidateDigest = "sha256:" + OriginalNewCapacityExecution.sha256(candidateBytes);
      dsl.execute(
          """
          INSERT INTO game_session_canonical_gameplay_binding_inventory
              (binding_ref,account_id,tenant_id,playable_state_namespace_id,character_id,
               playable_state_scope,game_instance_id,runtime_game_instance_id,session_id,
               binding_generation,region_id,region_epoch,issuer_id,issuer_auth_generation,
               issuer_index_layout_version,issuer_index_partition_count,issuer_index_partition_capacity,
               issuer_partition_id,account_index_fence,issuer_reservation_id,transition_id,lifecycle,
               account_index_state,issuer_index_state,inventory_revision)
          VALUES (?,?,?,?,?,'SHARED',?,?,?,1,?,1,?,1,1,1,1,0,?,?,?,
                  'CANDIDATE_PREPARED','REPAIR_REQUIRED','REPAIR_REQUIRED',1)
          """,
          ref.bytes(),
          binding.accountId(),
          binding.tenantId(),
          binding.playableStateNamespaceId(),
          binding.characterId(),
          binding.gameInstanceId(),
          binding.runtimeGameInstanceId(),
          binding.sessionId(),
          binding.regionId(),
          binding.issuerId(),
          indexFence,
          issuerReservation,
          transitionId);
      dsl.execute(
          """
          INSERT INTO game_session_canonical_binding_transition
              (transition_id,tenant_id,playable_state_namespace_id,character_id,candidate_binding_ref,
               candidate_binding_generation,candidate_account_index_fence,issuer_reservation_id,
               status,inventory_revision)
          VALUES (?,?,?,?,?,1,?,?,'PREPARED',1)
          """,
          transitionId,
          binding.tenantId(),
          binding.playableStateNamespaceId(),
          binding.characterId(),
          ref.bytes(),
          indexFence,
          issuerReservation);
      dsl.execute(
          """
          INSERT INTO game_session_canonical_issuer_partition_reservation
              (reservation_id,binding_ref,account_id,tenant_id,game_instance_id,
               runtime_game_instance_id,session_id,binding_generation,transition_id,issuer_id,
               issuer_auth_generation,playable_state_namespace_id,character_id,playable_state_scope,
               region_id,region_epoch,partition_id,issuer_index_layout_version,
               issuer_index_partition_count,issuer_index_partition_capacity,lifecycle,reservation_fence,
               issuer_coverage_operation_id,issuer_coverage_operation_fence,coverage_fence,
               inventory_snapshot_revision,inventory_revision)
          SELECT issuer_reservation_id,binding_ref,account_id,tenant_id,game_instance_id,
                 runtime_game_instance_id,session_id,binding_generation,transition_id,issuer_id,
                 issuer_auth_generation,playable_state_namespace_id,character_id,playable_state_scope,
                 region_id,region_epoch,issuer_partition_id,issuer_index_layout_version,
                 issuer_index_partition_count,issuer_index_partition_capacity,'RESERVED',?,?,1,1,1,1
          FROM game_session_canonical_gameplay_binding_inventory WHERE binding_ref=?
          """,
          issuerReservationFence,
          candidate.reservation().issuerCoverageOperationId(),
          ref.bytes());
      CanonicalGameplayBindingRuntimeTestFixtures.markProvisional(
          dsl, target, ref.bytes(), requestId);
      assertThat(
              dsl.execute(
                  "UPDATE game_session_canonical_gameplay_binding_inventory"
                      + " SET lifecycle = 'PROVISIONAL' WHERE binding_ref = ? AND transition_id = ?"
                      + " AND lifecycle = 'CANDIDATE_PREPARED' AND inventory_revision = 1",
                  ref.bytes(),
                  transitionId))
          .isOne();
      dsl.execute(
          """
          UPDATE game_session_canonical_binding_transition
          SET original_new_candidate_bytes=?,original_new_candidate_digest=?,
              original_new_candidate_state='DISPATCH_POSSIBLE'
          WHERE transition_id=?
          """,
          candidateBytes,
          candidateDigest,
          transitionId);
      dsl.execute(
          """
          INSERT INTO game_session_canonical_binding_region_bridge_obligation
              (transition_id,binding_ref,binding_generation,account_id,tenant_id,game_instance_id,
               runtime_game_instance_id,session_id,region_id,region_epoch,status,inventory_revision)
          SELECT transition_id,binding_ref,binding_generation,account_id,tenant_id,game_instance_id,
                 runtime_game_instance_id,session_id,region_id,region_epoch,'REQUIRED',inventory_revision
          FROM game_session_canonical_gameplay_binding_inventory WHERE binding_ref=?
          """,
          ref.bytes());
      String owner = "retained-capacity-owner";
      String hash = "a".repeat(64);
      long ownerFence =
          dsl.fetchSingle(
                  """
                  INSERT INTO game_session_region_runtime_status
                      (tenant_id,game_instance_id,canonical_region_id,region_id,tenant_region_tag,
                       lifecycle_epoch,lifecycle_row_version,lifecycle_request_bytes,capture_id,
                       graph_sha256,preparation_input_digest,region_epoch,executor_fence,
                       lease_token_correlation,owner_service,owner_instance_id,paused,
                       last_committed_tick_id,updated_at)
                  VALUES (?,?,?,?,?,1,0,?,?,?,?,1,nextval('game_session_region_executor_fence_seq'),
                          ?,'game-session-service',?,false,-1,CURRENT_TIMESTAMP)
                  RETURNING executor_fence
                  """,
                  binding.tenantId(),
                  binding.gameInstanceId(),
                  UUID.randomUUID(),
                  binding.regionId(),
                  CanonicalGameplayRegionRedisKeys.tenantRegionTag(
                      binding.tenantId(), binding.gameInstanceId(), binding.regionId()),
                  "controlled-region-source".getBytes(StandardCharsets.UTF_8),
                  UUID.randomUUID(),
                  hash,
                  "sha256:" + hash,
                  hash,
                  owner)
              .get(0, Long.class);
      var tag =
          new CanonicalGameplayTenantGameplayTagRepository(dsl, target.targetNamespace(), 1)
              .assignmentForTransition(transitionId)
              .tenantGameplayTag();
      var player =
          new TenantCapacityAdmission.PlayerContext(
              binding.accountId(),
              binding.tenantId(),
              binding.playableStateNamespaceId(),
              binding.gameInstanceId(),
              binding.characterId(),
              UUID.fromString(binding.sessionId()),
              target.realmId(),
              requestId,
              binding.playableStateScope());
      var now = Instant.now().truncatedTo(ChronoUnit.MICROS);
      var capacityRequest =
          CapacityAdmissionTestFixture.playerRequestFor(
              player,
              transitionId,
              UUID.randomUUID(),
              target.targetNamespace(),
              Map.ofEntries(
                  Map.entry("targetClass", "PUBLIC_PRODUCTION"),
                  Map.entry("characterCreationPolicy", target.characterCreationPolicy()),
                  Map.entry("targetNamespace", target.targetNamespace()),
                  Map.entry("tenantId", binding.tenantId().toString()),
                  Map.entry("tenantSlug", target.tenantSlug()),
                  Map.entry("worldSlug", target.worldSlug()),
                  Map.entry("realmId", target.realmId().toString()),
                  Map.entry("realmSlug", target.realmSlug()),
                  Map.entry(
                      "playableStateNamespaceId", binding.playableStateNamespaceId().toString()),
                  Map.entry("playableStateScope", binding.playableStateScope()),
                  Map.entry("gameInstanceId", binding.gameInstanceId().toString()),
                  Map.entry("canonicalVersionId", target.canonicalVersionId().toString()),
                  Map.entry("catalogRevision", Long.toString(target.catalogRevision())),
                  Map.entry("pointerVersion", Long.toString(target.pointerVersion())),
                  Map.entry("activeWorldEpoch", Long.toString(target.activeWorldEpoch())),
                  Map.entry("evaluatedAt", now.minusSeconds(1).toString()),
                  Map.entry("connectScopeExpiresAt", now.plusSeconds(120).toString())),
              now);
      var origin =
          new CanonicalGameplayCapacityOrigin(capacityRequest, candidate, tag, owner, ownerFence);
      if (!retainExecution) return origin;
      assertThat(
              dsl.execute(
                  "INSERT INTO game_session_capacity_evidence_budget"
                      + " (tenant_id,maximum_records,maximum_binding_bytes,maximum_retained_records)"
                      + " VALUES (?,1,1048576,3)",
                  binding.tenantId()))
          .isOne();
      assertThat(
              dsl.execute(
                  "INSERT INTO game_session_capacity_evidence_charge"
                      + " (admission_attempt_id,tenant_id,request_id,admission_id,capacity_rearm_fence,"
                      + " mutation_digest,candidate_digest,selected_owner_id,selected_owner_fence)"
                      + " VALUES (?,?,?,?,?,?,?,?,?)",
                  capacityRequest.admissionAttemptId(),
                  binding.tenantId(),
                  requestId,
                  transitionId,
                  capacityRequest.capacityRearmFence(),
                  capacityRequest.mutationDigest(),
                  candidateDigest,
                  owner,
                  ownerFence))
          .isOne();
      var reservation =
          new TenantCapacityAdmission.Result(
              capacityRequest.identity(),
              capacityRequest.admissionAttemptId(),
              capacityRequest.capacityRearmFence(),
              capacityRequest.mutationDigest(),
              UUID.randomUUID(),
              1,
              capacityRequest.evidence().expiresAt(),
              TenantCapacityAdmission.State.RESERVED,
              capacityRequest.evidence().snapshotIdentity(),
              capacityRequest.evidence().evaluationIdentity());
      var execution =
          new OriginalNewCapacityExecution(
              capacityRequest, reservation, transitionId, candidateDigest, owner, ownerFence);
      assertThat(
              dsl.execute(
                  """
                  INSERT INTO game_session_original_new_capacity_execution
                      (tenant_id,request_id,admission_id,admission_attempt_id,transition_id,
                       capacity_rearm_fence,reservation_id,reservation_fence,mutation_digest,
                       execution_digest,canonical_execution,selected_owner_id,selected_owner_fence,
                       tenant_gameplay_tag,status)
                  VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,'INSTALL_DISPATCHED')
                  """,
                  binding.tenantId(),
                  requestId,
                  transitionId,
                  capacityRequest.admissionAttemptId(),
                  transitionId,
                  capacityRequest.capacityRearmFence(),
                  reservation.reservationId(),
                  reservation.reservationFence(),
                  capacityRequest.mutationDigest(),
                  execution.digest(),
                  execution.canonicalBytes(),
                  owner,
                  ownerFence,
                  tag))
          .isOne();
      return origin;
    }

    void seedHistoricalOriginObservation(CanonicalGameplayCapacityOrigin origin) {
      // A controlled predecessor storage row: no physical marker or Account result is asserted.
      var request = origin.request();
      var binding = origin.candidate().bindingIdentity();
      assertThat(
              dsl.execute(
                  """
                  INSERT INTO game_session_original_new_capacity_origin
                      (tenant_id,request_id,admission_id,admission_attempt_id,capacity_rearm_fence,
                       transition_id,game_instance_id,region_id,mutation_digest,canonical_request,
                       canonical_candidate,canonical_origin,origin_digest,candidate_digest,tenant_gameplay_tag,
                       selected_owner_id,selected_owner_fence,custody_owner_id,custody_owner_fence,
                       recovery_deadline,recovery_max_observations,state)
                  VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP + interval '1 minute',2,'OPEN')
                  """,
                  request.identity().tenantId(),
                  request.identity().requestId(),
                  request.identity().admissionId(),
                  request.admissionAttemptId(),
                  request.capacityRearmFence(),
                  origin.transitionId(),
                  binding.gameInstanceId(),
                  binding.regionId(),
                  request.mutationDigest(),
                  CapacityAdmissionDigest.preimage(request),
                  origin.candidate().canonicalBytes(),
                  origin.canonicalBytes(),
                  origin.digest(),
                  origin.candidateDigest(),
                  origin.tenantGameplayTag(),
                  origin.selectedOwnerId(),
                  origin.selectedOwnerFence(),
                  origin.selectedOwnerId(),
                  origin.selectedOwnerFence()))
          .isOne();
      assertThat(
              dsl.execute(
                  "UPDATE game_session_original_new_capacity_origin"
                      + " SET recovery_observations=1,last_observation_deadline=recovery_deadline"
                      + " WHERE admission_attempt_id=?",
                  request.admissionAttemptId()))
          .isOne();
    }

    void tryBackfillCapacityOrigin(CanonicalGameplayCapacityOrigin origin) {
      dsl.execute(
          """
          INSERT INTO game_session_original_new_capacity_origin
              (tenant_id,request_id,admission_id,admission_attempt_id,capacity_rearm_fence,
               transition_id,game_instance_id,region_id,mutation_digest,canonical_request,
               canonical_candidate,canonical_origin,origin_digest,candidate_digest,tenant_gameplay_tag,
               selected_owner_id,selected_owner_fence,custody_owner_id,custody_owner_fence,
               recovery_deadline,recovery_max_observations,state)
          SELECT e.tenant_id,e.request_id,e.admission_id,e.admission_attempt_id,e.capacity_rearm_fence,
                 e.transition_id,b.game_instance_id,b.region_id,e.mutation_digest,?,
                 t.original_new_candidate_bytes,?,?,t.original_new_candidate_digest,e.tenant_gameplay_tag,
                 e.selected_owner_id,e.selected_owner_fence,e.selected_owner_id,e.selected_owner_fence,
                 CURRENT_TIMESTAMP + interval '1 minute',1,'OPEN'
          FROM game_session_original_new_capacity_execution e
          JOIN game_session_canonical_binding_transition t ON t.transition_id=e.transition_id
          JOIN game_session_canonical_binding_region_bridge_obligation b ON b.transition_id=e.transition_id
          WHERE e.admission_attempt_id=?
          """,
          CapacityAdmissionDigest.preimage(origin.request()),
          origin.canonicalBytes(),
          origin.digest(),
          origin.request().admissionAttemptId());
    }

    void populatePredecessor() {
      // SQL fixture values preserve existing bytes; none is passed off as a live authority
      // producer.
      dsl.execute(
          "INSERT INTO game_instances(tenant_id,runtime_version,owner_account_id,status)"
              + " VALUES(7001,'legacy',9,'STOPPED')");
      dsl.execute(
          "INSERT INTO game_manifest(version_id,description) VALUES('unqualified-legacy','retain"
              + " unresolved lineage')");
      dsl.execute(
          "INSERT INTO feature_flag(tenant_id,name,enabled)"
              + " VALUES(7001,'retained-override',false)");
      dsl.execute(
          "INSERT INTO"
              + " gameplay_command(command_id,tenant_id,game_instance_id,session_id,account_id,character_id,command_name,"
              + "sanitized_command_text,requires_solo_tick,execution_outcome,gameplay_result,accepted_at,command_text,declared_effects_json)"
              + " VALUES('retained-command',7001,1,3,9,7,'LOOK','LOOK',false,'ACCEPTED','PENDING',CURRENT_TIMESTAMP,'LOOK','[]')");
      dsl.execute(
          "INSERT INTO"
              + " player_command_history(tenant_id,game_instance_id,character_id,command_text,accepted_at)"
              + " VALUES(7001,1,7,'LOOK',CURRENT_TIMESTAMP)");
      dsl.execute(
          "INSERT INTO"
              + " resume_transcript_entry(tenant_id,game_instance_id,character_id,protocol_text,line_count,byte_size,appended_at)"
              + " VALUES(7001,1,7,'retained',1,8,CURRENT_TIMESTAMP)");
      dsl.execute(
          "INSERT INTO"
              + " script_pin_operation(tenant_id,game_instance_id,control_plane_request_id,operation_kind,"
              + "target_script_patch_version,expected_pin_kind,actor_principal,reason,mutation_digest,outcome,resulting_script_patch_version,resulting_script_pin_epoch)"
              + " VALUES(7001,1,'retained-pin','SET','patch','EXPECT_UNPINNED','controlled','retained',?,'COMMITTED','patch',1)",
          "a".repeat(64));
      dsl.execute(
          "INSERT INTO"
              + " tick_batch(tick_batch_id,tenant_id,game_instance_id,region_epoch,executor_fence,batch_source,status,"
              + "requires_solo_tick,command_count,staged_at,selected_work_manifest_json)"
              + " VALUES('retained-batch',7001,1,1,'retained-fence','PLAYER','STAGED',false,1,CURRENT_TIMESTAMP,'{}')");
      dsl.execute(
          "INSERT INTO"
              + " tick_effect(effect_id,tick_batch_id,command_id,effect_type,target_aggregate,status,staged_at,effect_key)"
              + " VALUES('retained-effect','retained-batch','retained-command','MOVE','actor','STAGED',CURRENT_TIMESTAMP,'retained-effect-key')");
      dsl.execute(
          "INSERT INTO"
              + " remote_followup(followup_id,tenant_id,origin_game_instance_id,origin_region_id,origin_region_epoch,"
              + "target_game_instance_id,target_region_id,target_region_epoch,due_tick_id,effect_key,status,created_at,updated_at,claim_target_aggregate)"
              + " VALUES('retained-followup',7001,1,'origin',1,2,'target',1,4,'retained-remote-effect','PENDING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'actor')");
      dsl.execute(
          "INSERT INTO"
              + " remote_followup_result(result_id,tenant_id,coordinator_id,followup_id,origin_region_id,origin_region_epoch,"
              + "target_region_id,target_region_epoch,outcome,observed_at,origin_game_instance_id,target_game_instance_id)"
              + " VALUES('retained-result',7001,'retained-coordinator','retained-followup','origin',1,'target',1,'APPLIED',CURRENT_TIMESTAMP,1,2)");
      dsl.execute(
          "INSERT INTO"
              + " game_session_start_session_operator_attempt(target_namespace,control_plane_request_id,canonical_tenant_id,"
              + "owner_attempt_id,owner_mutation_id,claim_owner_id,owner_fence,post_authorization_execution_tuple,mutation_digest,"
              + "authorization_reference_fingerprint,lease_expires_at)"
              + " VALUES('test','retained-start',?,?,?,?,nextval('game_session_start_session_operator_owner_fence_seq'),?,?,?,clock_timestamp()+interval"
              + " '1 hour')",
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          UUID.randomUUID(),
          "controlled-retention-only".getBytes(StandardCharsets.UTF_8),
          "b".repeat(64),
          "arfp/v1/controlled/" + "c".repeat(64));
      dsl.execute(
          "INSERT INTO"
              + " game_session_initial_gameplay_login_journal(request_id,caller_context_id,expected_attempt_fence)"
              + " VALUES(?,?,1)",
          UUID.randomUUID(),
          UUID.randomUUID());
      dsl.execute(
          "INSERT INTO"
              + " game_session_canonical_account_coverage_control(account_id,state,last_operation_fence)"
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
