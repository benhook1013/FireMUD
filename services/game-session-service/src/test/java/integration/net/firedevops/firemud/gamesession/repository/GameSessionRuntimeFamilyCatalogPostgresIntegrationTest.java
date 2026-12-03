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
      assertThat(catalog.catalogEpoch()).isEqualTo(21);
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
              "catalog-installation:1065.0.13",
              "catalog-installation:1065.0.14",
              "catalog-installation:1065.0.15",
              "catalog-installation:1065.0.17",
              "catalog-installation:1065.0.18",
              "catalog-installation:1065.0.19",
              "catalog-installation:1065.0.20",
              "catalog-installation:1065.0.21",
              "catalog-installation:1065.0.22",
              "catalog-installation:1065.0.23",
              "catalog-installation:1065.0.24",
              "catalog-installation:1065.0.25",
              "catalog-installation:1065.0.26")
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
                  || identity.contains(":1065.0.14:")
                  || identity.contains(":1065.0.15:")
                  || identity.contains(":1065.0.17:")
                  || identity.contains(":1065.0.18:")
                  || identity.contains(":1065.0.19:")
                  || identity.contains(":1065.0.20:")
                  || identity.contains(":1065.0.21:")
                  || identity.contains(":1065.0.22:")
                  || identity.contains(":1065.0.23:")
                  || identity.contains(":1065.0.24:")
                  || identity.contains(":1065.0.25:")
                  || identity.contains(":1065.0.26:"));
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
  void populatedV1056UpgradePreservesAllOriginalRowsHistorySequencesAndGuards() {
    try (Fixture f = fixture("1056")) {
      f.populatePredecessor();
      f.populatePrivateCatalogAllocation();
      Map<String, String> before = f.rows(f.tables());
      before.remove(f.history);
      for (String table :
          List.of(
              "game_instances",
              "game_manifest",
              "gameplay_command",
              "player_command_history",
              "resume_transcript_entry",
              "script_pin_operation",
              "tick_batch",
              "tick_effect",
              "remote_followup",
              "remote_followup_result",
              "game_session_start_session_operator_attempt",
              "game_session_initial_gameplay_login_journal",
              "saga_instance",
              "saga_step")) {
        assertThat(before.get(table)).as(table).isNotEqualTo("[]");
      }
      List<String> history = f.historyRows(false);
      List<String> sequences = f.sequencePositions();
      Map<String, String> guards = f.guards();
      Map<String, String> routines = f.routines();
      String sourceGuard = "game_session_initial_playtest_source_guard()";
      String originalSourceGuard = routines.remove(sourceGuard);
      assertThat(originalSourceGuard).isNotNull();
      Map<String, String> constraints = f.constraints();
      Map<String, String> indexes = f.indexes();
      migration(f.source, f.schema, f.history, "1059").migrate();
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.historyRows(true)).isEqualTo(history);
      assertThat(f.sequencePositions()).isEqualTo(sequences);
      assertThat(f.guards()).containsAllEntriesOf(guards);
      Map<String, String> installedRoutines = f.routines();
      assertThat(installedRoutines).containsAllEntriesOf(routines);
      assertThat(installedRoutines.get(sourceGuard))
          .isNotEqualTo(originalSourceGuard)
          .contains("target.public_production");
      assertThat(f.constraints()).containsAllEntriesOf(constraints);
      assertThat(f.indexes()).containsAllEntriesOf(indexes);
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(3);
      assertThat(f.owner().readExact(original.request())).isEqualTo(original);
      migration(f.source, f.schema, f.history, "1059").validate();

      String sourceGuardAtV1059 = f.routines().get(sourceGuard);
      Map<String, String> rowsBeforeV1060 = f.rows(f.tables());
      rowsBeforeV1060.remove(f.history);
      rowsBeforeV1060.remove(EPOCHS);
      rowsBeforeV1060.remove(CLASSIFICATIONS);
      Map<String, String> classificationsBeforeV1060 = f.classificationRows();
      List<String> epochsBeforeV1060 =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e WHERE catalog_epoch<=3 ORDER BY catalog_epoch")
              .getValues(0, String.class);
      List<String> snapshotsBeforeV1060 =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                      + SNAPSHOTS
                      + " s ORDER BY read_request_id")
              .getValues(0, String.class);
      List<String> historyBeforeV1060 = f.historyRows(false);
      byte[] evidenceBeforeV1060 = f.evidence(original.request());

      migration(f.source, f.schema, f.history, "1060").migrate();
      assertThat(f.rows(rowsBeforeV1060.keySet())).isEqualTo(rowsBeforeV1060);
      assertV1060Classifications(f, classificationsBeforeV1060);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=3 ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(epochsBeforeV1060);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                          + SNAPSHOTS
                          + " s ORDER BY read_request_id")
                  .getValues(0, String.class))
          .isEqualTo(snapshotsBeforeV1060);
      List<String> historyAfterV1060 = f.historyRows(false);
      assertThat(historyAfterV1060).hasSize(historyBeforeV1060.size() + 1);
      assertThat(historyAfterV1060.subList(0, historyBeforeV1060.size()))
          .isEqualTo(historyBeforeV1060);
      assertThat(
              f.dsl
                  .fetchSingle("SELECT count(*) FROM " + f.history + " WHERE version='1060'")
                  .get(0, Long.class))
          .isEqualTo(1L);
      var installedV1060 =
          f.dsl.fetchSingle(
              "SELECT type,script,success FROM " + f.history + " WHERE version='1060'");
      assertThat(installedV1060.get("type", String.class)).isEqualTo("SQL");
      assertThat(installedV1060.get("script", String.class))
          .isEqualTo("V1060__private_catalog_lifecycle_revisions.sql");
      assertThat(installedV1060.get("success", Boolean.class)).isTrue();
      assertThat(f.routines()).containsAllEntriesOf(routines);
      assertThat(f.routines().get(sourceGuard)).isEqualTo(sourceGuardAtV1059);
      assertThat(f.guards()).containsAllEntriesOf(guards);
      assertThat(f.constraints()).containsAllEntriesOf(constraints);
      assertThat(f.indexes()).containsAllEntriesOf(indexes);
      assertThat(f.sequencePositions()).containsAll(sequences);
      assertThat(f.tables())
          .contains(
              "game_session_private_catalog_revision_history",
              "game_session_current_private_catalog_revisions");
      assertInitialPrivateCatalogRevisionHeads(f);
      assertThat(
              f.dsl
                  .fetch("SELECT catalog_epoch FROM " + EPOCHS + " ORDER BY catalog_epoch")
                  .getValues(0, Long.class))
          .containsExactly(1L, 2L, 3L, 4L);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(catalog_epoch) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=4")
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(f.count(EPOCHS)).isEqualTo(4);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().capture(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.evidence(original.request())).isEqualTo(evidenceBeforeV1060);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(4);
      assertPrivateRevisionClassifications(current.catalog());
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(2);
      migration(f.source, f.schema, f.history, "1060").validate();
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.sequencePositions()).containsAll(sequences);
      // Original authority/replay/hold guards remain effective, not merely present by name.
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE game_session_start_session_operator_attempt SET owner_fence=owner_fence+1"))
          .hasMessageContaining("immutable");
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE game_session_start_session_operator_attempt SET lease_expires_at=lease_expires_at+interval '1 hour'"))
          .hasMessageContaining("immutable");
      assertThatThrownBy(
              () -> f.dsl.execute("DELETE FROM game_session_start_session_operator_attempt"))
          .hasMessageContaining("immutable");
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE game_session_initial_gameplay_login_journal SET expected_attempt_fence=2"))
          .hasMessageContaining("cannot be replaced or reopened");
      assertThatThrownBy(
              () -> f.dsl.execute("DELETE FROM game_session_initial_gameplay_login_journal"))
          .hasMessageContaining("retention is held");
      assertThatThrownBy(
              () -> f.dsl.execute("TRUNCATE game_session_initial_gameplay_login_journal CASCADE"))
          .hasMessageContaining("retention is held");
      assertThat(f.rows(before.keySet())).isEqualTo(before);
    }
  }

  @Test
  void genuineV1057ThroughV1060UpgradesRetainOldEvidenceBeforeSealingEpochFour() {
    try (Fixture f = fixture("1057")) {
      f.populatePredecessor();
      f.populatePrivateCatalogAllocation();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(1);
      Map<String, String> before = f.rows(f.tables());
      before.remove(f.history);
      before.remove(EPOCHS);
      String originalEpoch =
          f.dsl
              .fetchSingle(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e WHERE catalog_epoch=1")
              .get(0, String.class);
      String originalSnapshot =
          f.dsl
              .fetchSingle("SELECT to_jsonb(s)::text||':'||xmin::text FROM " + SNAPSHOTS + " s")
              .get(0, String.class);
      List<String> history = f.historyRows(false);
      List<String> sequences = f.sequencePositions();
      Map<String, String> guards = f.guards();
      Map<String, String> constraints = f.constraints();
      Map<String, String> indexes = f.indexes();

      migration(f.source, f.schema, f.history, "1058").migrate();
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch=1")
                  .get(0, String.class))
          .isEqualTo(originalEpoch);
      assertThat(
              f.dsl
                  .fetchSingle("SELECT to_jsonb(s)::text||':'||xmin::text FROM " + SNAPSHOTS + " s")
                  .get(0, String.class))
          .isEqualTo(originalSnapshot);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT script FROM " + f.history + " WHERE version='1058' AND success")
                  .get(0, String.class))
          .isEqualTo("V1058__game_session_catalog_view_options.sql");
      assertThat(f.sequencePositions()).isEqualTo(sequences);
      assertThat(f.guards()).isEqualTo(guards);
      assertThat(f.constraints()).isEqualTo(constraints);
      assertThat(f.indexes()).isEqualTo(indexes);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().capture(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThat(f.count(SNAPSHOTS)).isEqualTo(1);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(2);
      assertThat(current.catalog().digest()).isNotEqualTo(original.catalog().digest());
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(f.count(EPOCHS)).isEqualTo(2);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(2);
      migration(f.source, f.schema, f.history, "1058").validate();

      Map<String, String> rowsBeforeV1059 = f.rows(f.tables());
      rowsBeforeV1059.remove(f.history);
      rowsBeforeV1059.remove(EPOCHS);
      List<String> epochsBeforeV1059 =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e ORDER BY catalog_epoch")
              .getValues(0, String.class);
      List<String> snapshotsBeforeV1059 =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                      + SNAPSHOTS
                      + " s ORDER BY read_request_id")
              .getValues(0, String.class);
      List<String> historyBeforeV1059 = f.historyRows(false);
      byte[] originalEvidence = f.evidence(original.request());
      byte[] currentEvidence = f.evidence(current.request());

      migration(f.source, f.schema, f.history, "1059").migrate();
      assertThat(f.rows(rowsBeforeV1059.keySet())).isEqualTo(rowsBeforeV1059);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch IN (1,2) ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(epochsBeforeV1059);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                          + SNAPSHOTS
                          + " s ORDER BY read_request_id")
                  .getValues(0, String.class))
          .isEqualTo(snapshotsBeforeV1059);
      List<String> historyAfterV1059 = f.historyRows(false);
      assertThat(historyAfterV1059).hasSize(historyBeforeV1059.size() + 1);
      assertThat(historyAfterV1059.subList(0, historyBeforeV1059.size()))
          .isEqualTo(historyBeforeV1059);
      assertThat(
              f.dsl
                  .fetchSingle("SELECT count(*) FROM " + f.history + " WHERE version='1059'")
                  .get(0, Long.class))
          .isEqualTo(1L);
      var installedV1059 =
          f.dsl.fetchSingle(
              "SELECT type,script,success FROM " + f.history + " WHERE version='1059'");
      assertThat(installedV1059.get("type", String.class)).isEqualTo("SQL");
      assertThat(installedV1059.get("script", String.class))
          .isEqualTo("V1059__private_lifecycle_preparation_after_catalog_allocation.sql");
      assertThat(installedV1059.get("success", Boolean.class)).isTrue();
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(catalog_epoch) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=3")
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(f.count(EPOCHS)).isEqualTo(3);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(2);
      for (var old : List.of(original, current)) {
        assertThatThrownBy(() -> f.owner().readExact(old.request()))
            .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        assertThatThrownBy(() -> f.owner().capture(old.request()))
            .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      }
      assertThat(f.evidence(original.request())).isEqualTo(originalEvidence);
      assertThat(f.evidence(current.request())).isEqualTo(currentEvidence);

      var latest = f.owner().capture(request());
      assertThat(latest.catalog().catalogEpoch()).isEqualTo(3);
      assertThat(latest.catalog().digest()).isNotEqualTo(current.catalog().digest());
      assertThat(f.owner().readExact(latest.request())).isEqualTo(latest);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(3);
      migration(f.source, f.schema, f.history, "1059").validate();

      Map<String, String> rowsBeforeV1060 = f.rows(f.tables());
      rowsBeforeV1060.remove(f.history);
      rowsBeforeV1060.remove(EPOCHS);
      rowsBeforeV1060.remove(CLASSIFICATIONS);
      Map<String, String> classificationsBeforeV1060 = f.classificationRows();
      List<String> epochsBeforeV1060 =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e WHERE catalog_epoch<=3 ORDER BY catalog_epoch")
              .getValues(0, String.class);
      List<String> snapshotsBeforeV1060 =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                      + SNAPSHOTS
                      + " s ORDER BY read_request_id")
              .getValues(0, String.class);
      List<String> historyBeforeV1060 = f.historyRows(false);
      byte[] latestEvidence = f.evidence(latest.request());

      migration(f.source, f.schema, f.history, "1060").migrate();
      assertThat(f.rows(rowsBeforeV1060.keySet())).isEqualTo(rowsBeforeV1060);
      assertV1060Classifications(f, classificationsBeforeV1060);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=3 ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(epochsBeforeV1060);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                          + SNAPSHOTS
                          + " s ORDER BY read_request_id")
                  .getValues(0, String.class))
          .isEqualTo(snapshotsBeforeV1060);
      List<String> historyAfterV1060 = f.historyRows(false);
      assertThat(historyAfterV1060).hasSize(historyBeforeV1060.size() + 1);
      assertThat(historyAfterV1060.subList(0, historyBeforeV1060.size()))
          .isEqualTo(historyBeforeV1060);
      assertThat(
              f.dsl
                  .fetchSingle("SELECT count(*) FROM " + f.history + " WHERE version='1060'")
                  .get(0, Long.class))
          .isEqualTo(1L);
      var installedV1060 =
          f.dsl.fetchSingle(
              "SELECT type,script,success FROM " + f.history + " WHERE version='1060'");
      assertThat(installedV1060.get("type", String.class)).isEqualTo("SQL");
      assertThat(installedV1060.get("script", String.class))
          .isEqualTo("V1060__private_catalog_lifecycle_revisions.sql");
      assertThat(installedV1060.get("success", Boolean.class)).isTrue();
      assertThat(
              f.dsl
                  .fetch("SELECT catalog_epoch FROM " + EPOCHS + " ORDER BY catalog_epoch")
                  .getValues(0, Long.class))
          .containsExactly(1L, 2L, 3L, 4L);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(catalog_epoch) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=4")
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(f.count(EPOCHS)).isEqualTo(4);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(3);
      assertThat(f.tables())
          .contains(
              "game_session_private_catalog_revision_history",
              "game_session_current_private_catalog_revisions");
      assertInitialPrivateCatalogRevisionHeads(f);
      for (var old : List.of(original, current, latest)) {
        assertThatThrownBy(() -> f.owner().readExact(old.request()))
            .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        assertThatThrownBy(() -> f.owner().capture(old.request()))
            .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      }
      assertThat(f.evidence(latest.request())).isEqualTo(latestEvidence);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThat(f.evidence(current.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(current));
      var currentV1060 = f.owner().capture(request());
      assertThat(currentV1060.catalog().catalogEpoch()).isEqualTo(4);
      assertPrivateRevisionClassifications(currentV1060.catalog());
      assertThat(f.owner().readExact(currentV1060.request())).isEqualTo(currentV1060);
      assertThat(f.count(SNAPSHOTS)).isEqualTo(4);
      migration(f.source, f.schema, f.history, "1060").validate();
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
        assertThat(original.catalog().catalogEpoch()).isEqualTo(21);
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
  void unknownEmptyPredecessorRefusesMigrationAtomicallyWithoutHistoryRewrite() {
    try (Fixture f = fixture("1056")) {
      f.dsl.execute("CREATE TABLE unknown_runtime_family(id BIGINT PRIMARY KEY)");
      List<String> history = f.historyRows(false);
      assertThatThrownBy(() -> migration(f.source, f.schema, f.history, null).migrate())
          .hasMessageContaining("Unclassified or changed Game Session schema family");
      assertThat(
              f.dsl
                  .fetchSingle("SELECT to_regclass(?) IS NULL", f.schema + "." + EPOCHS)
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(f.historyRows(false)).isEqualTo(history);
      assertThat(f.count("unknown_runtime_family")).isZero();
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
              "1065.0.14",
              "1065.0.15",
              "1065.0.17",
              "1065.0.18",
              "1065.0.19",
              "1065.0.20",
              "1065.0.21",
              "1065.0.22",
              "1065.0.23",
              "1065.0.24",
              "1065.0.25",
              "1065.0.26")) {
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
      assertThat(f.owner().capture(request()).catalog().catalogEpoch()).isEqualTo(21);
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
      var independent = source(f.schema);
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
  void genuineV1060ToV1061UpgradeRetainsCensusRowsEpochsAndSnapshotsBeforeSealingEpochFive() {
    try (Fixture f = fixture("1060")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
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
      byte[] evidence = f.evidence(original.request());
      migration(f.source, f.schema, f.history, "1061").migrate();
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.classificationRows())
          .hasSize(classifications.size() + 1)
          .containsAllEntriesOf(classifications);
      assertThat(
              f.classificationRows().keySet().stream()
                  .filter(id -> !classifications.containsKey(id))
                  .toList())
          .containsExactly("game_session_private_fresh_runtime_allocations");
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=4 ORDER BY catalog_epoch")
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
      assertThat(f.count("game_session_private_fresh_runtime_allocations")).isZero();
      assertThat(f.count(EPOCHS)).isEqualTo(5);
      assertThat(f.evidence(original.request())).isEqualTo(evidence);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(5);
      assertPrivateRuntimeClassification(current.catalog());
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(5) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=5")
                  .get(0, Boolean.class))
          .isTrue();
      var installed =
          f.dsl.fetchSingle(
              "SELECT type,script,success FROM " + f.history + " WHERE version='1061'");
      assertThat(installed.get("type", String.class)).isEqualTo("SQL");
      assertThat(installed.get("script", String.class))
          .isEqualTo("V1061__private_fresh_runtime_identity_allocation.sql");
      assertThat(installed.get("success", Boolean.class)).isTrue();
    }
  }

  @Test
  void genuineV1061ToV1062UpgradeRetainsCensusRowsEpochsAndSnapshotsBeforeSealingEpochSix() {
    try (Fixture f = fixture("1061")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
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
      byte[] evidence = f.evidence(original.request());
      migration(f.source, f.schema, f.history, "1062").migrate();
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.classificationRows())
          .hasSize(classifications.size() + 1)
          .containsAllEntriesOf(classifications);
      assertThat(
              f.classificationRows().keySet().stream()
                  .filter(id -> !classifications.containsKey(id))
                  .toList())
          .containsExactly("game_session_private_preparation_protection");
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=5 ORDER BY catalog_epoch")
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
      assertThat(f.sequencePositions()).hasSize(sequences.size() + 1).containsAll(sequences);
      assertThat(f.guards()).containsAllEntriesOf(guards);
      assertThat(f.constraints()).containsAllEntriesOf(constraints);
      assertThat(f.indexes()).containsAllEntriesOf(indexes);
      assertThat(f.routines()).containsAllEntriesOf(routines);
      assertThat(f.count("game_session_private_preparation_protection")).isZero();
      assertThat(f.count(EPOCHS)).isEqualTo(6);
      assertThat(f.evidence(original.request())).isEqualTo(evidence);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(6);
      assertThat(current.catalog().families())
          .anyMatch(
              family -> family.familyId().equals("game_session_private_preparation_protection"));
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(6) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=6")
                  .get(0, Boolean.class))
          .isTrue();
      var installed =
          f.dsl.fetchSingle(
              "SELECT type,script,success FROM " + f.history + " WHERE version='1062'");
      assertThat(installed.get("type", String.class)).isEqualTo("SQL");
      assertThat(installed.get("script", String.class))
          .isEqualTo("V1062__private_preparation_source_protection.sql");
      assertThat(installed.get("success", Boolean.class)).isTrue();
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
      // The final-receipt guards gain the capacity digest and Human completion lower bound.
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
      assertThat(f.count("game_session_capacity_evidence_budget")).isZero();
      assertThat(f.count("game_session_capacity_evidence_charge")).isZero();
      assertThat(f.routines().get("require_running_runtime_for_lease_bound_binding_decision()"))
          .contains("completion.completed_running_row_version <= runtime.row_version");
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
  void genuineV1063ToV1065TransferFenceUpgradeRetainsOriginalRowsSnapshotsAndEpochs() {
    try (Fixture f = fixture("1063")) {
      f.populatePredecessor();
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(7);
      Map<String, String> before = f.rows(f.tables());
      before.remove(f.history);
      before.remove(EPOCHS);
      before.remove(CLASSIFICATIONS);
      var epochs =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e ORDER BY catalog_epoch")
              .getValues(0, String.class);
      var history = f.historyRows(false);
      var classifications = f.classificationRows();
      migration(f.source, f.schema, f.history, "1065").migrate();
      assertThat(f.rows(before.keySet())).isEqualTo(before);
      assertThat(f.classificationRows())
          .containsAllEntriesOf(classifications)
          .hasSize(classifications.size() + 3);
      assertThat(f.classificationRows().keySet())
          .containsExactlyInAnyOrderElementsOf(
              java.util.stream.Stream.concat(
                      classifications.keySet().stream(),
                      java.util.stream.Stream.of(
                          "game_session_region_owner_transfer",
                          "game_session_region_owner_transfer_item",
                          "game_session_region_transfer_history_budget"))
                  .toList());
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=7 ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(epochs);
      assertThat(f.historyRows(false)).hasSize(history.size() + 1);
      assertThat(f.historyRows(false).subList(0, history.size())).isEqualTo(history);
      assertThat(f.evidence(original.request()))
          .isEqualTo(GameSessionRuntimeFamilyCatalogCodec.evidenceBytes(original));
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(() -> f.owner().capture(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(8);
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(current.catalog().families())
          .anyMatch(family -> family.familyId().equals("game_session_region_owner_transfer"))
          .anyMatch(family -> family.familyId().equals("game_session_region_owner_transfer_item"));
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(8) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=8")
                  .get(0, Boolean.class))
          .isTrue();
      for (String table :
          List.of(
              "game_session_region_owner_transfer", "game_session_region_owner_transfer_item")) {
        assertThat(f.count(table)).isZero();
        assertThatThrownBy(() -> f.dsl.execute("TRUNCATE " + table + " CASCADE"))
            .isInstanceOf(org.jooq.exception.DataAccessException.class)
            .hasMessageContaining("Region owner transfer custody is retained");
      }
      // The parent guard alone rejects TRUNCATE: disable the item guard in a rolled-back
      // transaction so the item's error cannot satisfy the parent check.
      f.dsl.connection(connection -> {
        connection.setAutoCommit(false);
        try {
          var tx = org.jooq.impl.DSL.using(connection, org.jooq.SQLDialect.POSTGRES);
          tx.execute(
              "ALTER TABLE game_session_region_owner_transfer_item"
                  + " DISABLE TRIGGER gs_region_owner_transfer_item_no_truncate");
          assertThatThrownBy(
                  () -> tx.execute("TRUNCATE game_session_region_owner_transfer CASCADE"))
              .hasMessageContaining("Region owner transfer custody is retained");
        } finally {
          connection.rollback();
          connection.setAutoCommit(true);
        }
      });
      // CASCADE also fires the item guard, so check each table's own enabled BEFORE TRUNCATE guard.
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid"
                          + " JOIN pg_namespace n ON n.oid=c.relnamespace"
                          + " WHERE n.nspname=? AND t.tgenabled='O'"
                          + " AND t.tgtype::integer=34 AND (c.relname,t.tgname) IN ("
                          + "('game_session_region_owner_transfer','gs_region_owner_transfer_no_truncate'),"
                          + "('game_session_region_owner_transfer_item',"
                          + "'gs_region_owner_transfer_item_no_truncate'))",
                      f.schema)
                  .get(0, Integer.class))
          .isEqualTo(2);
      migration(f.source, f.schema, f.history, "1065").validate();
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
      assertCapacityTransferTriggerShapes(f);
    }
    try (Fixture current = fixture(null)) {
      assertThat(current.indexes())
          .hasEntrySatisfying(
              "gs_region_fence_dispatch_execution",
              sql ->
                  assertThat(sql)
                      .contains("UNIQUE", "(execution_digest)")
                      .endsWith("WHERE (fence_dispatch_id IS NOT NULL)"));
      assertThat(current.constraints())
          .containsEntry(
              "game_session_region_owner_transfer_item.gs_region_fence_receipt_dispatch_incarnation",
              expectedReceiptBinding(current) + ":true");
      assertCapacityTransferTriggerShapes(current);
    }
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
  void projectionRepairUpgradePreservesPopulatedCatalog() {
    try (Fixture f = fixture("1065")) {
      assertCapacityCatalogGuardUpgrade(
          f, "1065.0.13", 8, "V1065.0.13__repair_frozen_required_member_projection.sql", Map.of());
    }
  }

  @Test
  void capacitySendBoundaryUpgradePreservesAConstraintBackedCharge() {
    try (Fixture f = fixture("1065.0.15")) {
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
      var before =
          f.dsl.fetchSingle(
              "SELECT to_jsonb(c)::text, xmin::text FROM game_session_capacity_evidence_charge c"
                  + " WHERE admission_attempt_id=?",
              attempt);

      migration(f.source, f.schema, f.history, "1065.0.17").migrate();

      var after =
          f.dsl.fetchSingle(
              "SELECT (to_jsonb(c)-'account_send_state'-'account_send_evidence_expires_at'"
                  + " -'account_unsent_released_at')::text, xmin::text,"
                  + " account_send_state IS NULL AND account_send_evidence_expires_at IS NULL"
                  + " AND account_unsent_released_at IS NULL AS unclassified"
                  + " FROM game_session_capacity_evidence_charge c WHERE admission_attempt_id=?",
              attempt);
      assertThat(after.get(0, String.class)).isEqualTo(before.get(0, String.class));
      assertThat(after.get(1, String.class)).isEqualTo(before.get(1, String.class));
      assertThat(after.get("unclassified", Boolean.class)).isTrue();
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE game_session_capacity_evidence_charge SET account_send_state='RELEASED_UNSENT'"
                      + " WHERE admission_attempt_id=?",
                  attempt))
          .isInstanceOf(org.jooq.exception.DataAccessException.class);
    }
  }

  @Test
  void genuineV1065Point0Point15UpgradeRetainsCatalogAndSealsCapacitySendBoundary() {
    try (Fixture f = fixture("1065.0.14")) {
      f.populatePredecessor();
      var preparation = f.owner().capture(request());
      assertThat(preparation.catalog().catalogEpoch()).isEqualTo(10);
      assertThat(f.owner().readExact(preparation.request())).isEqualTo(preparation);

      byte[] preparationEvidence = f.evidence(preparation.request());

      var retainedRows = f.rows(f.tables());
      retainedRows.remove(f.history);
      retainedRows.remove(EPOCHS);
      var predecessorEpochRows =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e WHERE catalog_epoch<=10 ORDER BY catalog_epoch")
              .getValues(0, String.class);
      var successor = migration(f.source, f.schema, f.history, "1065.0.15");
      assertThat(successor.migrate().migrationsExecuted).isEqualTo(1);
      successor.validate();
      assertThat(f.rows(retainedRows.keySet())).isEqualTo(retainedRows);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=10 ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(predecessorEpochRows);
      assertThat(f.evidence(preparation.request())).isEqualTo(preparationEvidence);
      assertThatThrownBy(() -> f.owner().readExact(preparation.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var original = f.owner().capture(request());
      assertThat(original.catalog().catalogEpoch()).isEqualTo(11);
      var installedRoutines = f.routines();
      assertThat(installedRoutines.get("preserve_gs_region_fence_dispatch()"))
          .contains(
              "parent.incarnation_digest IS NULL",
              "parent.incarnation_digest IS DISTINCT FROM NEW.fence_dispatch_incarnation");
      assertThat(installedRoutines.get("require_gs_region_owner_transfer_custody()"))
          .contains(
              "t.new_owner_id=NEW.owner_instance_id",
              "t.new_owner_fence=NEW.executor_fence",
              "t.new_lease_correlation=NEW.lease_token_correlation",
              "t.verification_complete");
      // The SQL generator projects the installed schema and migration inventory.
      // Reconstruct each frontier while its matching generator is installed.
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(11) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=11")
                  .get(0, Boolean.class))
          .isTrue();
      var rowsBefore = f.rows(f.tables());
      rowsBefore.remove(f.history);
      rowsBefore.remove(EPOCHS);
      var classificationsBefore = f.classificationRows();
      var epochsBefore =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                      + EPOCHS
                      + " e ORDER BY catalog_epoch")
              .getValues(0, String.class);
      var snapshotsBefore =
          f.dsl
              .fetch(
                  "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                      + SNAPSHOTS
                      + " s ORDER BY read_request_id")
              .getValues(0, String.class);
      var historyBefore = f.historyRows(false);
      byte[] evidenceBefore = f.evidence(original.request());

      migration(f.source, f.schema, f.history, "1065.0.17").migrate();

      assertThat(f.rows(rowsBefore.keySet())).isEqualTo(rowsBefore);
      assertThat(f.classificationRows()).isEqualTo(classificationsBefore);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                          + EPOCHS
                          + " e WHERE catalog_epoch<=11 ORDER BY catalog_epoch")
                  .getValues(0, String.class))
          .isEqualTo(epochsBefore);
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT to_jsonb(s)::text||':'||xmin::text FROM "
                          + SNAPSHOTS
                          + " s ORDER BY read_request_id")
                  .getValues(0, String.class))
          .isEqualTo(snapshotsBefore);
      assertThat(f.historyRows(false)).hasSize(historyBefore.size() + 1);
      assertThat(f.historyRows(false).subList(0, historyBefore.size())).isEqualTo(historyBefore);
      var installed =
          f.dsl.fetchSingle(
              "SELECT count(*),min(type),min(script),bool_and(success) FROM "
                  + f.history
                  + " WHERE version='1065.0.17'");
      assertThat(installed.get(0, Long.class)).isEqualTo(1L);
      assertThat(installed.get(1, String.class)).isEqualTo("SQL");
      assertThat(installed.get(2, String.class))
          .isEqualTo("V1065.0.17__retain_capacity_send_boundary.sql");
      assertThat(installed.get(3, Boolean.class)).isTrue();
      assertThat(f.evidence(original.request())).isEqualTo(evidenceBefore);
      assertThatThrownBy(() -> f.owner().readExact(original.request()))
          .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);

      assertThat(
              f.constraints()
                  .get(
                      "game_session_capacity_evidence_budget.gs_capacity_evidence_budget_retained_limit_required"))
          .contains("maximum_retained_records IS NOT NULL");
      assertThat(f.indexes().get("gs_capacity_evidence_charge_unclaimed_expiry"))
          .contains("account_send_evidence_expires_at");
      var sendStateConstraint =
          f.constraints()
              .get("game_session_capacity_evidence_charge.gs_capacity_evidence_send_state");
      assertThat(sendStateConstraint)
          .contains("account_send_state IS NULL")
          .contains("UNCLAIMED")
          .contains("MAY_HAVE_SENT")
          .contains("RELEASED_UNSENT")
          .contains("account_unsent_released_at IS NOT NULL");
      assertThat(f.indexes().get("gs_capacity_evidence_charge_active"))
          .contains("account_denial_id IS NULL")
          .contains("account_send_state IS DISTINCT FROM 'RELEASED_UNSENT'");
      assertThat(f.routines().get("settle_gs_capacity_evidence_charge()"))
          .contains(
              "OLD.account_send_state='UNCLAIMED' AND NEW.account_send_state='RELEASED_UNSENT'")
          .contains("Execution custody prevents capacity evidence charge changes");

      var current = f.owner().capture(request());
      assertThat(current.catalog().catalogEpoch()).isEqualTo(12);
      assertThat(f.owner().readExact(current.request())).isEqualTo(current);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(12) FROM "
                          + EPOCHS
                          + " WHERE catalog_epoch=12")
                  .get(0, Boolean.class))
          .isTrue();
      migration(f.source, f.schema, f.history, "1065.0.17").validate();
    }
  }

  @Test
  void genuineV1065Point0Point17UpgradeRetainsCatalogAndSealsTransferReceiptCustody() {
    try (Fixture f = fixture("1065.0.17")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.18",
          12,
          "V1065.0.18__require_exact_region_transfer_receipt_custody.sql",
          Map.of(
              "guard_gs_region_owner_transfer_item()",
              List.of(
                  "a.allocation_version=NEW.allocation_version",
                  "NEW.incarnation_digest IS DISTINCT FROM parent.incarnation_digest",
                  "dispatched.fence_dispatch_incarnation IS DISTINCT FROM NEW.incarnation_digest"),
              "guard_gs_region_owner_transfer()",
              List.of(
                  "dispatched.fence_dispatch_incarnation IS DISTINCT FROM i.incarnation_digest"),
              "require_gs_region_owner_transfer_custody()",
              List.of("NEW.executor_fence <= OLD.executor_fence")));
    }
  }

  @Test
  void genuineV1065Point0Point18UpgradeRetainsCatalogAndSealsTransferNamespaceCustody() {
    try (Fixture f = fixture("1065.0.18")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.19",
          13,
          "V1065.0.19__bind_region_transfer_workload_namespace.sql",
          Map.of(
              "guard_gs_region_owner_transfer_item()",
              List.of("b.entity_workload_namespace=NEW.workload_namespace"),
              "guard_gs_region_owner_transfer()",
              List.of("i.workload_namespace IS DISTINCT FROM b.entity_workload_namespace")));
    }
  }

  @Test
  void typedDenialAndSendCustodyUpgradePreservesPopulatedCatalog() {
    try (Fixture f = fixture("1065.0.19")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.20",
          14,
          "V1065.0.20__combine_typed_capacity_denial_and_send_custody.sql",
          Map.of(
              "settle_gs_capacity_evidence_charge()",
              List.of(
                  "OLD.account_denial_id IS NOT NULL",
                  "NEW.account_denial_id IS NULL AND NEW.account_denial_kind IS NULL",
                  "NEW.account_denial_kind IN ('CAPACITY_QUOTA_EXCEEDED', 'CAPACITY_EVALUATION_EXPIRED')",
                  "NEW.account_send_state IS NOT DISTINCT FROM OLD.account_send_state",
                  "OLD.account_send_state IS NULL OR OLD.account_send_state='MAY_HAVE_SENT'",
                  "Execution custody prevents capacity evidence charge changes")));
    }
  }

  @Test
  void exactChargeRequestUpgradePreservesPopulatedCatalog() {
    try (Fixture f = fixture("1065.0.20")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.21",
          15,
          "V1065.0.21__bind_capacity_evidence_charge_request.sql",
          Map.of(
              "guard_gs_capacity_evidence_charge()",
              List.of("t.admission_request_id=NEW.request_id"),
              "settle_gs_capacity_evidence_charge()",
              List.of("t.admission_request_id=OLD.request_id")));
    }
  }

  @Test
  void capacitySendAndOwnerReplacementUpgradePreservesPopulatedCatalog() {
    try (Fixture f = fixture("1065.0.21")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.22",
          16,
          "V1065.0.22__serialize_capacity_send_and_owner_replacement.sql",
          Map.of(
              "settle_gs_capacity_evidence_charge()",
              List.of("t.status='PROVISIONAL'", "FOR SHARE", "statement_timestamp()"),
              "require_gs_region_owner_transfer_custody()",
              List.of(
                  "c.account_send_state IS NULL OR c.account_send_state='MAY_HAVE_SENT'",
                  "Region owner replacement requires an advancing executor fence",
                  "Unsettled Account send prevents region owner replacement"),
              "preserve_gs_region_dispatch_apply()",
              List.of("OR NEW.fence_readback IS NOT NULL"),
              "guard_gs_region_owner_transfer()",
              List.of("Region transfer completion requires READ COMMITTED", "FOR UPDATE")));
    }
  }

  @Test
  void finalSendExpiryUpgradePreservesPopulatedCatalogAndAvoidsPrechargeScan() {
    try (Fixture f = fixture("1065.0.22")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.23",
          17,
          "V1065.0.23__check_capacity_send_expiry_at_use.sql",
          Map.of(
              "guard_gs_capacity_evidence_charge()",
              List.of("t.admission_request_id=NEW.request_id", "FOR SHARE"),
              "settle_gs_capacity_evidence_charge()",
              List.of(
                  "FOR SHARE",
                  "checked_at := clock_timestamp()",
                  "IF OLD.account_send_evidence_expires_at <= checked_at THEN",
                  "NEW.account_unsent_released_at := checked_at"),
              "preserve_gs_region_dispatch_apply()",
              List.of(
                  "NEW.fence_apply_issuance_xid := pg_current_xact_id()",
                  "OLD.fence_apply_issuance_xid IS NULL",
                  "OLD.fence_apply_issuance_xid = pg_current_xact_id()"),
              "gs_region_has_unsettled_capacity_charge(p_tenant uuid, p_game uuid, p_region uuid)",
              List.of(
                  "c.account_send_state='RELEASED_UNSENT'",
                  "c.account_send_skipped_at IS NOT NULL"),
              "guard_gs_original_capacity_abort()",
              List.of(
                  "current_setting('transaction_isolation') <> 'read committed'",
                  "(c.account_send_state IS NULL OR c.account_send_state='MAY_HAVE_SENT')",
                  "Original capacity abort requires settlement of its possible send"),
              "require_gs_frozen_region_owner_transfer_insert()",
              List.of(
                  "FROM game_session_capacity_evidence_budget WHERE tenant_id=NEW.tenant_id FOR UPDATE",
                  "b.game_instance_id=NEW.game_instance_id AND b.region_id=NEW.region_id",
                  "c.account_send_evidence_expires_at <= statement_timestamp()",
                  "WHERE e.admission_attempt_id=c.admission_attempt_id",
                  "gs_region_has_unsettled_capacity_charge(NEW.tenant_id,NEW.game_instance_id,NEW.region_id)")));
      assertCapacityTransferTriggerShapes(f);
      var insertGuard = f.routines().get("guard_gs_capacity_evidence_charge()");
      assertThat(insertGuard).doesNotContain("game_session_original_new_capacity_execution");
      var sendGuard = f.routines().get("settle_gs_capacity_evidence_charge()");
      assertThat(sendGuard)
          .containsSubsequence(
              "require_gs_capacity_evidence_active_room(",
              "checked_at := clock_timestamp()",
              "IF OLD.account_send_evidence_expires_at <= checked_at THEN");
    }
  }

  @Test
  void fenceDispatchPreparationUpgradePreservesPopulatedCatalog() {
    try (Fixture f = fixture("1065.0.23")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.24",
          18,
          "V1065.0.24__require_region_fence_dispatch_preparation.sql",
          Map.of(
              "preserve_gs_region_dispatch_preparation()",
              List.of(
                  "OLD.fence_dispatch_id IS NULL AND NEW.fence_dispatch_id IS NOT NULL",
                  "NEW.fence_prepare_ids IS NULL OR cardinality(NEW.fence_prepare_ids) <> 0")));
    }
  }

  @Test
  void retainedCapacityChargeUpgradePreservesPopulatedCatalog() {
    try (Fixture f = fixture("1065.0.24")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.25",
          19,
          "V1065.0.25__qualify_retained_capacity_charge.sql",
          Map.of(
              "guard_gs_capacity_evidence_charge()",
              List.of("NEW.account_send_evidence_expires_at <= clock_timestamp()"),
              "guard_gs_original_capacity_abort()",
              List.of("c.account_send_state IS DISTINCT FROM 'RELEASED_UNSENT'")));
      assertCapacityTransferTriggerShapes(f);
    }
  }

  @Test
  void unpausedTransferPredecessorUpgradePreservesPopulatedCatalog() {
    try (Fixture f = fixture("1065.0.25")) {
      assertCapacityCatalogGuardUpgrade(
          f,
          "1065.0.26",
          20,
          "V1065.0.26__require_unpaused_region_transfer_predecessor.sql",
          Map.of(
              "require_gs_region_dispatch_active_predecessor()",
              List.of("AND NOT r.paused", "FOR SHARE OF r NOWAIT")));
    }
  }

  private static void assertCapacityCatalogGuardUpgrade(
      Fixture f,
      String target,
      long priorEpoch,
      String script,
      Map<String, List<String>> guardFragmentsByRoutine) {
    f.populatePredecessor();
    assertThat(f.count("game_instances")).isGreaterThan(0L);
    assertThat(f.count("gameplay_command")).isGreaterThan(0L);
    assertThat(f.count("saga_instance")).isGreaterThan(0L);
    var original = f.owner().capture(request());
    assertThat(original.catalog().catalogEpoch()).isEqualTo(priorEpoch);
    Map<String, String> before = f.rows(f.tables());
    before.remove(f.history);
    before.remove(EPOCHS);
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
    var routineIdentities = List.copyOf(routines.keySet());
    routines.remove("gs_runtime_family_catalog_installers()");
    guardFragmentsByRoutine.keySet().forEach(routines::remove);
    long addedRoutineCount =
        guardFragmentsByRoutine.keySet().stream()
            .filter(name -> !routineIdentities.contains(name))
            .count();
    byte[] evidence = f.evidence(original.request());
    String installerRows = "SELECT version,script FROM gs_runtime_family_catalog_installers()";
    var priorInstallers =
        f.dsl
            .fetch(installerRows)
            .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class));
    assertThat(priorInstallers).doesNotContainKey(target);

    migration(f.source, f.schema, f.history, target).migrate();

    assertThat(f.rows(before.keySet())).isEqualTo(before);
    assertThat(f.classificationRows()).isEqualTo(classifications);
    assertThat(
            f.dsl
                .fetch(
                    "SELECT to_jsonb(e)::text||':'||xmin::text FROM "
                        + EPOCHS
                        + " e WHERE catalog_epoch<=? ORDER BY catalog_epoch",
                    priorEpoch)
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
    var installed =
        f.dsl.fetchSingle(
            "SELECT type,script,success FROM " + f.history + " WHERE version=?", target);
    assertThat(installed.get("type", String.class)).isEqualTo("SQL");
    assertThat(installed.get("script", String.class)).isEqualTo(script);
    assertThat(installed.get("success", Boolean.class)).isTrue();
    assertThat(f.sequencePositions()).isEqualTo(sequences);
    var installedGuards = f.guards();
    if ("1065.0.23".equals(target)) {
      String abortTrigger =
          "game_session_canonical_binding_transition.gs_original_capacity_abort_guard";
      assertThat(installedGuards.keySet())
          .containsExactlyInAnyOrderElementsOf(
              java.util.stream.Stream.concat(
                      guards.keySet().stream(), java.util.stream.Stream.of(abortTrigger))
                  .toList());
      assertThat(installedGuards).containsAllEntriesOf(guards);
      String installedAbortDefinition = installedGuards.get(abortTrigger);
      assertThat(installedAbortDefinition)
          .contains(
              " AFTER UPDATE ON ",
              "WHEN (old.status::text = 'PROVISIONAL'::text"
                  + " AND new.status::text = 'ABORTED'::text"
                  + " AND old.original_new_candidate_digest IS NOT NULL)"
                  + " EXECUTE FUNCTION guard_gs_original_capacity_abort()");
      var installedAbortTrigger =
          f.dsl.fetchSingle(
              "SELECT t.tgtype::integer AS event_mask,t.tgenabled::text AS enabled,"
                  + "t.tgdeferrable,t.tginitdeferred FROM pg_trigger t"
                  + " JOIN pg_class c ON c.oid=t.tgrelid"
                  + " JOIN pg_namespace n ON n.oid=c.relnamespace"
                  + " WHERE n.nspname=? AND c.relname='game_session_canonical_binding_transition'"
                  + " AND t.tgname='gs_original_capacity_abort_guard' AND NOT t.tgisinternal",
              f.schema);
      assertThat(installedAbortTrigger.get("event_mask", Integer.class)).isEqualTo(17);
      assertThat(installedAbortTrigger.get("enabled", String.class)).isEqualTo("O");
      assertThat(installedAbortTrigger.get("tgdeferrable", Boolean.class)).isFalse();
      assertThat(installedAbortTrigger.get("tginitdeferred", Boolean.class)).isFalse();
    } else if ("1065.0.26".equals(target)) {
      String predecessorTrigger =
          "game_session_region_owner_transfer_item.gs_region_active_predecessor_guard";
      assertThat(installedGuards).hasSize(guards.size() + 1).containsAllEntriesOf(guards);
      assertThat(installedGuards.get(predecessorTrigger))
          .contains(
              " BEFORE UPDATE ON ",
              "new.fence_dispatch_id IS NOT NULL",
              "new.fence_prepare_ids IS DISTINCT FROM old.fence_prepare_ids",
              "new.fence_prepare_seal IS DISTINCT FROM old.fence_prepare_seal",
              "EXECUTE FUNCTION require_gs_region_dispatch_active_predecessor()")
          .containsPattern(
              "\\(?NOT old\\.fence_apply_issued\\)?\\s+AND\\s+new\\.fence_apply_issued")
          .endsWith(":O");
    } else {
      assertThat(installedGuards).isEqualTo(guards);
    }
    assertThat(f.constraints()).isEqualTo(constraints);
    assertThat(f.indexes()).isEqualTo(indexes);
    var installedRoutines = f.routines();
    assertThat(installedRoutines).containsAllEntriesOf(routines);
    assertThat(installedRoutines.keySet())
        .hasSize((int) (routineIdentities.size() + addedRoutineCount))
        .containsAll(routineIdentities)
        .containsAll(guardFragmentsByRoutine.keySet());
    assertThat(f.count(EPOCHS)).isEqualTo(priorEpoch + 1);
    assertThat(f.evidence(original.request())).isEqualTo(evidence);
    assertThatThrownBy(() -> f.owner().readExact(original.request()))
        .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);
    assertThatThrownBy(() -> f.owner().capture(original.request()))
        .isInstanceOf(GameSessionRuntimeFamilyCatalogRepository.CatalogConflictException.class);

    guardFragmentsByRoutine.forEach((routine, fragments) -> {
      String installedGuard = f.routines().get(routine);
      assertThat(installedGuard).isNotNull();
      fragments.forEach(fragment -> assertThat(installedGuard).contains(fragment));
    });
    var current = f.owner().capture(request());
    assertThat(current.catalog().catalogEpoch()).isEqualTo(priorEpoch + 1);
    assertThat(f.owner().readExact(current.request())).isEqualTo(current);
    assertThat(
            f.dsl
                .fetchSingle(
                    "SELECT catalog_bytes=gs_runtime_family_catalog_bytes(?) FROM "
                        + EPOCHS
                        + " WHERE catalog_epoch=?",
                    priorEpoch + 1,
                    priorEpoch + 1)
                .get(0, Boolean.class))
        .isTrue();
    assertThat(
            f.dsl
                .fetch(installerRows)
                .intoMap(row -> row.get(0, String.class), row -> row.get(1, String.class)))
        .containsAllEntriesOf(priorInstallers)
        .containsEntry(target, script)
        .hasSize(priorInstallers.size() + 1);
    assertThat(
            f.dsl.fetchSingle("SELECT gs_runtime_family_catalog_installed()").get(0, Boolean.class))
        .isTrue();
    var installationDigest =
        f.dsl
            .fetchSingle("SELECT 'sha256:'||encode(sha256(convert_to(?, 'UTF8')),'hex')", script)
            .get(0, String.class);
    assertThat(current.catalog().schemaFacts())
        .filteredOn(fact ->
            fact.kind() == FactKind.MIGRATION
                && fact.identity().equals("catalog-installation:" + target))
        .singleElement()
        .satisfies(fact -> assertThat(fact.definitionDigest()).isEqualTo(installationDigest));
    assertThat(current.catalog().schemaFacts())
        .noneMatch(fact ->
            fact.kind() == FactKind.MIGRATION && fact.identity().contains(":" + target + ":"));
    migration(f.source, f.schema, f.history, target).validate();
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
                    "SELECT count(*) FROM game_session_current_private_catalog_revisions head "
                        + "LEFT JOIN game_session_canonical_realm_catalog original USING (realm_id) "
                        + "WHERE original.realm_id IS NULL "
                        + "OR original.private_preparation_request_id IS NULL "
                        + "OR head.catalog_revision IS DISTINCT FROM 1 "
                        + "OR head.revision_request_id IS DISTINCT FROM original.creation_request_id "
                        + "OR head.preparation_request_id IS DISTINCT FROM original.private_preparation_request_id "
                        + "OR head.playtest_lifecycle_id IS DISTINCT FROM original.private_playtest_lifecycle_id")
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

  private static DriverManagerDataSource source(String schema) {
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    return source;
  }

  private static Fixture fixture(String target, String history) {
    String schema = "gs_catalog_" + UUID.randomUUID().toString().replace("-", "");
    var source = source(schema);
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    try {
      migration(source, schema, history, target).migrate();
      return new Fixture(schema, history, source, dsl, new DataSourceTransactionManager(source));
    } catch (RuntimeException failed) {
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      throw failed;
    }
  }

  private record Fixture(
      String schema,
      String history,
      DriverManagerDataSource source,
      DSLContext dsl,
      DataSourceTransactionManager manager)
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
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }
}
