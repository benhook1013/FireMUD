package net.firedevops.firemud.entitymanagement.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Evidence;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.FactKind;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.FreshDisposition;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.Role;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalog.StateClass;
import net.firedevops.firemud.common.entity.EntityRuntimeFamilyCatalogCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.entitymanagement.runtimecatalog.EntityRuntimeFamilyCatalogReadGrpcService;
import net.firedevops.firemud.entitymanagement.runtimecatalog.FixedDemoEntitySqlCoverage.Installation;
import net.firedevops.firemud.entitymanagement.v1.ReadEntityRuntimeFamilyCatalogResponse;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Real Entity/Saga migrations and PostgreSQL census. Controlled SQL identities and RPC context are
 * not genuine upstream custody/PKI, FRESH materialization or cross-owner completeness proof.
 * Repository reconstruction proves durable readback, not operating-system process-death recovery.
 */
@Testcontainers(disabledWithoutDocker = false)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
@SuppressWarnings("resource")
class EntityRuntimeFamilyCatalogPostgresIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private static final String HISTORY = "flyway_schema_history_entity_management_service";

  @Test
  void actualCombinedMigrationsYieldExactCompleteCensusIncludingOwnInfrastructure() {
    try (var f = fixture(null, HISTORY)) {
      var catalog = f.owner().read(request()).catalog();
      assertThat(catalog.catalogEpoch()).isEqualTo(11);
      assertThat(
              catalog.schemaFacts().stream()
                  .filter(fact -> fact.kind() == FactKind.TABLE)
                  .map(EntityRuntimeFamilyCatalog.SchemaFact::identity)
                  .toList())
          .hasSize(74)
          .containsExactlyInAnyOrderElementsOf(
              f.dsl
                  .fetch(
                      "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname=? AND c.relkind IN ('r','p','f')",
                      f.schema)
                  .getValues(0, String.class));
      assertThat(catalog.families().stream().filter(family -> family.component().isEmpty()).count())
          .isEqualTo(74);
      var roster = new HashMap<String, Long>();
      for (var row :
          f.dsl.fetch(
              """
              SELECT r.relation_name, c.oid::bigint AS relation_id
              FROM {0} r JOIN pg_namespace n ON n.nspname={1}
              JOIN pg_class c ON c.relnamespace=n.oid AND c.relname=r.relation_name
              WHERE r.component_name='' AND r.family_role IN ('RUNTIME_PAYLOAD','MIXED','ALLOCATOR','PROJECTION')
              """,
              DSL.name(f.schema, "entity_runtime_family_classification"), DSL.val(f.schema))) {
        roster.put(row.get("relation_name", String.class), row.get("relation_id", Long.class));
      }
      var installation =
          new Installation("dev", "entity_fixture", 1, f.schema, 2, 3, "observer", 4, roster);
      assertThat(installation.relationIds())
          .hasSize(18)
          .containsKeys(
              "entity_item",
              "entity_room_population",
              "entity_region_health_state",
              "entity_player_fact");
      assertFamily(
          catalog,
          "entity_region_health_state",
          Role.RUNTIME_PAYLOAD,
          StateClass.CONDITIONAL_S1_S2,
          FreshDisposition.BLOCKING_NAMESPACE_REMAP);
      assertFamily(
          catalog,
          "entity_item",
          Role.RUNTIME_PAYLOAD,
          StateClass.CONDITIONAL_HOLDER,
          FreshDisposition.BLOCKING_HOLDER_CLOSURE);
      assertFamily(
          catalog,
          "entity_item_change",
          Role.AUDIT,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.AUDIT_ONLY);
      assertFamily(
          catalog,
          "saga_instance",
          Role.CONTROL,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.CONTROL_ONLY);
      assertFamily(
          catalog,
          "saga_step",
          Role.CONTROL,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.CONTROL_ONLY);
      assertFamily(
          catalog, HISTORY, Role.HISTORY, StateClass.NOT_PAYLOAD, FreshDisposition.HISTORY_ONLY);
      assertFamily(
          catalog,
          "entity_runtime_family_catalog_snapshot",
          Role.CATALOG,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.CATALOG_ONLY);
      assertThat(catalog.schemaFacts())
          .anyMatch(fact -> fact.kind() == FactKind.ROUTINE)
          .anyMatch(fact -> fact.kind() == FactKind.COLUMN)
          .anyMatch(fact ->
              fact.kind() == FactKind.SEQUENCE
                  && fact.identity().equals("entity_runtime_entity_id_sequence"))
          .anyMatch(fact -> fact.kind() == FactKind.MIGRATION && fact.identity().contains("1004"))
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1025"));
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT catalog_bytes=entity_runtime_family_catalog_bytes(catalog_epoch) FROM entity_runtime_family_catalog_epoch ORDER BY catalog_epoch DESC LIMIT 1")
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(
              f.dsl
                  .fetch(
                      "SELECT version FROM "
                          + HISTORY
                          + " WHERE version IS NOT NULL ORDER BY installed_rank")
                  .getValues(0, String.class))
          .containsExactly(
              "1", "1000", "1001", "1002", "1003", "1004", "1005", "1006", "1007", "1008", "1009",
              "1010", "1011", "1012", "1014", "1015", "1016", "1017", "1018", "1019", "1020",
              "1021", "1022", "1023", "1024", "1025", "1026", "1027", "1028", "1029", "1030",
              "1031", "1032", "1033", "1034", "1035");
    }
  }

  @Test
  void laterAssignmentMigrationsSealNewEpochsAndPreserveRetainedEpochs() {
    try (var f = fixture("1026", HISTORY)) {
      var original = f.owner().read(request()).catalog();
      assertThat(original.catalogEpoch()).isEqualTo(2);
      var retained = f.rows("entity_runtime_family_catalog_epoch");

      migration(f.source(), f.schema(), HISTORY, "1028").load().migrate();

      assertThat(f.rows("entity_runtime_family_catalog_epoch")).containsAll(retained).hasSize(4);
      var current = f.owner().read(request()).catalog();
      assertThat(current.catalogEpoch()).isEqualTo(4);
      assertThat(current.digest()).isNotEqualTo(original.digest());
      assertThat(current.schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1028"));
    }
  }

  @Test
  void requestDigestMigrationSealsNewEpochAndKeepsOldEvidence() {
    try (var f = fixture("1028", HISTORY)) {
      var read = request();
      var original = f.owner().read(read).catalog();
      assertThat(original.catalogEpoch()).isEqualTo(4);
      var epochs = f.rows("entity_runtime_family_catalog_epoch");
      var snapshots = f.rows("entity_runtime_family_catalog_snapshot");

      migration(f.source(), f.schema(), HISTORY, "1029").load().migrate();

      assertThat(f.rows("entity_runtime_family_catalog_epoch")).containsAll(epochs).hasSize(5);
      assertThat(f.rows("entity_runtime_family_catalog_snapshot")).isEqualTo(snapshots);
      assertThatThrownBy(() -> f.owner().readExact(read))
          .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var current = f.owner().read(request()).catalog();
      assertThat(current.catalogEpoch()).isEqualTo(original.catalogEpoch() + 1);
      assertThat(current.schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1029"));
    }
  }

  @Test
  void populationMigrationKeepsExistingSetupAndSealsItsProjection() {
    try (var f = fixture("1031", HISTORY)) {
      f.dsl.execute(
          "INSERT INTO entity_item_setup VALUES (gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),sha256('setup'))");
      var setups = f.rows("entity_item_setup");
      var epochs = f.rows("entity_runtime_family_catalog_epoch");
      migration(f.source(), f.schema(), HISTORY, "1032").load().migrate();
      assertThat(f.rows("entity_item_setup")).isEqualTo(setups);
      assertThat(f.rows("entity_runtime_family_catalog_epoch")).containsAll(epochs).hasSize(8);
      assertFamily(
          f.owner().read(request()).catalog(),
          "entity_room_population",
          Role.PROJECTION,
          StateClass.S3,
          FreshDisposition.PROJECTION_S3_RETAIN_LINEAGE);
    }
  }

  @Test
  void regionalHealthMigrationRetainsItemSetupAndPriorCatalogEvidence() {
    try (var f = fixture("1033", HISTORY)) {
      f.dsl.execute(
          "INSERT INTO entity_item_setup VALUES (gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),sha256('setup'))");
      var setups = f.rows("entity_item_setup");
      var previous = f.owner().read(request());
      var epochs = f.rows("entity_runtime_family_catalog_epoch");
      var snapshots = f.rows("entity_runtime_family_catalog_snapshot");
      var result = migration(f.source(), f.schema(), HISTORY, "1034").load().migrate();
      assertThat(result.migrationsExecuted).isOne();
      assertThat(f.rows("entity_item_setup")).isEqualTo(setups);
      assertThat(f.rows("entity_runtime_family_catalog_epoch")).containsAll(epochs).hasSize(10);
      assertThat(f.rows("entity_runtime_family_catalog_snapshot")).isEqualTo(snapshots);
      var installed = f.owner().read(request()).catalog();
      assertThat(installed.catalogEpoch()).isEqualTo(previous.catalog().catalogEpoch() + 1);
      assertFamily(
          installed,
          "entity_region_health_state",
          Role.RUNTIME_PAYLOAD,
          StateClass.CONDITIONAL_S1_S2,
          FreshDisposition.BLOCKING_NAMESPACE_REMAP);
    }
  }

  @Test
  void playerFactMigrationPreservesHealthAndConvertsPortableInspectionText() {
    try (var f = fixture("1034", HISTORY)) {
      f.dsl.execute(
          """
          INSERT INTO entity_region_health_state VALUES
          (gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),
           gen_random_uuid(),0,3,5,1)
          """);
      f.dsl.execute(
          """
          INSERT INTO entity_item_kind (tenant_id,kind_id,game_version_id,name,plural,words,
              stacks,can_carry,holds,examine_description)
          VALUES (gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),'lamp','lamps',
              ARRAY['lamp'],false,true,0,'A green lamp.')
          """);
      var health = f.rows("entity_region_health_state");
      var epochs = f.rows("entity_runtime_family_catalog_epoch");
      var execution = migration(f.source(), f.schema(), HISTORY, null).load().migrate();
      assertThat(execution.migrationsExecuted).isOne();
      assertThat(f.rows("entity_region_health_state")).isEqualTo(health);
      assertThat(f.rows("entity_runtime_family_catalog_epoch")).containsAll(epochs).hasSize(11);
      assertThat(
              f.dsl
                  .fetchSingle("SELECT examine_lines->0->>'say' FROM entity_item_kind")
                  .get(0, String.class))
          .isEqualTo("A green lamp.");
      assertFamily(
          f.owner().read(request()).catalog(),
          "entity_player_fact",
          Role.RUNTIME_PAYLOAD,
          StateClass.S1,
          FreshDisposition.PROVISIONAL_NAMESPACE);
    }
  }

  @Test
  void regionalItemsPreserveExistingEffectsAndCatalogEvidence() {
    try (var f = fixture("1030", HISTORY)) {
      var old = f.owner().read(request()).catalog();
      f.dsl.execute(
          "INSERT INTO entity_mutation_effects (tenant_id,effect_id,operation_name,status,response_payload,request_digest) VALUES (1,'effect-1','DropItemToRoom','APPLIED',decode('0102','hex'),repeat('a',64))");
      var effects = f.rows("entity_mutation_effects");
      var snapshots = f.rows("entity_runtime_family_catalog_snapshot");
      var epochs = f.rows("entity_runtime_family_catalog_epoch");
      migration(f.source(), f.schema(), HISTORY, "1031").load().migrate();
      assertThat(f.rows("entity_mutation_effects")).isEqualTo(effects);
      assertThat(f.rows("entity_runtime_family_catalog_snapshot")).isEqualTo(snapshots);
      assertThat(f.rows("entity_runtime_family_catalog_epoch")).containsAll(epochs).hasSize(7);
      var catalog = f.owner().read(request()).catalog();
      assertThat(catalog.catalogEpoch()).isEqualTo(old.catalogEpoch() + 1);
      assertThat(catalog.schemaFacts())
          .anyMatch(fact ->
              fact.kind() == FactKind.MIGRATION
                  && fact.identity().equals("catalog-installation:1031"));
    }
  }

  @Test
  void requestDigestMigrationRefusesUnboundEffectsWithoutDiscardingThem() {
    try (var f = fixture("1028", HISTORY)) {
      f.dsl.execute(
          "INSERT INTO entity_mutation_effects (tenant_id, effect_id, operation_name, status, response_payload)"
              + " VALUES (1, 'effect-1', 'DropItemToRoom', 'APPLIED', decode('0102', 'hex'))");
      var before = f.rows("entity_mutation_effects");
      assertThatThrownBy(() -> migration(f.source(), f.schema(), HISTORY, null).load().migrate())
          .isInstanceOf(org.flywaydb.core.api.FlywayException.class)
          .hasStackTraceContaining("request_digest");
      assertThat(f.rows("entity_mutation_effects")).isEqualTo(before);
      assertThat(f.owner().read(request()).catalog().catalogEpoch()).isEqualTo(4);
    }
  }

  @Test
  void conditionalAndMixedFamiliesAreExplicitBlockingFactsEvenWithZeroRows() {
    try (var f = fixture(null, HISTORY)) {
      var catalog = f.owner().read(request()).catalog();
      for (String name : List.of("actor_resource_states", "actor_active_conditions")) {
        assertFamily(
            catalog,
            name,
            Role.RUNTIME_PAYLOAD,
            StateClass.CONDITIONAL_S1_S2,
            FreshDisposition.BLOCKING_NAMESPACE_REMAP);
        assertThat(f.count(name)).isZero();
      }
      for (String name : List.of("item_instances", "container_instances", "item_stacks"))
        assertFamily(
            catalog,
            name,
            Role.RUNTIME_PAYLOAD,
            StateClass.CONDITIONAL_HOLDER,
            FreshDisposition.BLOCKING_HOLDER_CLOSURE);
      assertFamily(
          catalog, "npcs", Role.MIXED, StateClass.UNRESOLVED, FreshDisposition.BLOCKING_MIXED_NPC);
      assertFamily(
          catalog,
          "npcs.last_defeated_at",
          Role.MIXED,
          StateClass.UNRESOLVED,
          FreshDisposition.BLOCKING_MIXED_NPC);
      assertFamily(
          catalog,
          "npcs.behavior",
          Role.SOURCE,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.AUTHORED_SOURCE_ONLY);
      assertFamily(
          catalog,
          "item_visible_ref_counters",
          Role.ALLOCATOR,
          StateClass.UNRESOLVED,
          FreshDisposition.BLOCKING_ALLOCATOR_CLASS);
      assertFamily(
          catalog,
          "inventory",
          Role.RUNTIME_PAYLOAD,
          StateClass.S2,
          FreshDisposition.TEMPLATE_MAPPING_REQUIRED);
      assertFamily(
          catalog,
          "character_equipment",
          Role.RUNTIME_PAYLOAD,
          StateClass.S2,
          FreshDisposition.TEMPLATE_MAPPING_REQUIRED);
      assertFamily(
          catalog,
          "characters",
          Role.RUNTIME_PAYLOAD,
          StateClass.S1,
          FreshDisposition.PROVISIONAL_NAMESPACE);
      assertFamily(
          catalog,
          "characters.body_layout_key",
          Role.RUNTIME_PAYLOAD,
          StateClass.S2,
          FreshDisposition.TEMPLATE_MAPPING_REQUIRED);
      assertFamily(
          catalog,
          "character_friend",
          Role.RUNTIME_PAYLOAD,
          StateClass.S1,
          FreshDisposition.PROVISIONAL_NAMESPACE);
      assertFamily(
          catalog,
          "room_ground_inventory",
          Role.RUNTIME_PAYLOAD,
          StateClass.S3,
          FreshDisposition.GROUND_ONLY_S3);
      for (String name :
          List.of(
              "entity_preseeded_actor_runtime_projections",
              "entity_player_created_runtime_projections"))
        assertFamily(
            catalog,
            name,
            Role.PROJECTION,
            StateClass.S3,
            FreshDisposition.PROJECTION_S3_RETAIN_LINEAGE);
      assertFamily(
          catalog,
          "entity_mutation_effects",
          Role.REPLAY,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.REPLAY_ONLY);
      assertFamily(
          catalog,
          "entity_character_create_operations",
          Role.CREATION,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.CREATE_ONLY);
      assertFamily(
          catalog,
          "entity_preseeded_actor_assignment_operations",
          Role.ASSIGNMENT,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.ASSIGNMENT_ONLY);
      assertFamily(
          catalog,
          "entity_empty_source_archetype_roots",
          Role.SOURCE,
          StateClass.NOT_PAYLOAD,
          FreshDisposition.SELECTED_EMPTY_SOURCE_ONLY);
      assertThat(catalog.families())
          .noneMatch(family ->
              family.familyId().equals("entity_tick_state")
                  || family.familyId().equals("character"));
    }
  }

  @Test
  void configuredHistoryNamesBindActualHistoryWithoutHardcodedFallback() {
    for (String history :
        List.of("flyway_schema_history", "flyway_schema_history_public", "custom_entity_history")) {
      try (var f = fixture(null, history)) {
        var original = f.owner().read(request());
        assertFamily(
            original.catalog(),
            history,
            Role.HISTORY,
            StateClass.NOT_PAYLOAD,
            FreshDisposition.HISTORY_ONLY);
        assertThat(f.owner().readExact(original.request())).isEqualTo(original);
        assertThat(
                f.dsl
                    .fetchSingle("SELECT to_regclass(?) IS NULL", f.schema + "." + HISTORY)
                    .get(0, Boolean.class))
            .isTrue();
      }
    }
  }

  @Test
  void exactReplayRestartIndependentReadbackAndChangedRequestConflict() {
    try (var f = fixture(null, HISTORY)) {
      var read = request();
      var original = f.owner().read(read);
      assertThat(f.owner().read(read)).isEqualTo(original);
      assertThat(f.owner().readExact(read)).isEqualTo(original);
      assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(1);
      var other = f.owner().read(request());
      assertThat(other.snapshotId()).isNotEqualTo(original.snapshotId());
      assertThat(other.catalog().exactBytes()).isEqualTo(original.catalog().exactBytes());
      var otherOwner =
          new EntityRuntimeFamilyCatalogRepository(f.dsl, f.manager, f.schema, "other");
      assertThatThrownBy(() -> otherOwner.read(new Request(read.readRequestId(), "other")))
          .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(2);
      assertThatThrownBy(() -> f.owner().readExact(request()))
          .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      assertThatThrownBy(
              () -> new TransactionTemplate(f.manager).execute(status -> f.owner().read(request())))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("independent");
    }
  }

  @Test
  void actualConcurrentIdenticalRequestsConvergeOnOneCommittedSnapshot() throws Exception {
    try (var f = fixture(null, HISTORY);
        var workers = Executors.newFixedThreadPool(2)) {
      var read = request();
      var first = workers.submit(() -> f.owner().read(read));
      var second = workers.submit(() -> f.owner().read(read));
      assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(second.get(30, TimeUnit.SECONDS));
      assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(1);
    }
  }

  @Test
  void unknownEmptyTableRefusesInitialInstallAtomicallyAndInvalidatesExistingSeal() {
    try (var f = fixture("1024", HISTORY)) {
      var history = f.rows(HISTORY);
      f.dsl.execute("CREATE TABLE unknown_runtime_family(id BIGINT PRIMARY KEY)");
      assertThatThrownBy(() -> migration(f.source, f.schema, HISTORY, null).load().migrate())
          .hasMessageContaining("Unclassified or changed");
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT to_regclass(?) IS NULL",
                      f.schema + ".entity_runtime_family_catalog_epoch")
                  .get(0, Boolean.class))
          .isTrue();
      assertThat(f.rows(HISTORY)).isEqualTo(history);
    }
    try (var f = fixture(null, HISTORY)) {
      var read = request();
      f.owner().read(read);
      f.dsl.execute("CREATE TABLE unknown_runtime_family(id BIGINT PRIMARY KEY)");
      assertThatThrownBy(() -> f.owner().readExact(read))
          .hasMessageContaining("Unclassified or changed");
      assertThatThrownBy(() -> f.owner().read(request()))
          .hasMessageContaining("Unclassified or changed");
      assertThat(f.count("unknown_runtime_family")).isZero();
      assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(1);
    }
  }

  @Test
  void columnRoutineConstraintAndSequenceDefinitionDriftCannotResample() {
    for (String change :
        List.of(
            "ALTER TABLE npcs ADD COLUMN future_state TEXT",
            "ALTER TABLE npcs RENAME COLUMN last_defeated_at TO defeated_later",
            "ALTER TABLE npcs ALTER COLUMN behavior TYPE VARCHAR(120)",
            "ALTER TABLE npcs ADD CONSTRAINT catalog_probe CHECK(id>0)",
            "CREATE FUNCTION future_writer() RETURNS INTEGER LANGUAGE SQL AS 'SELECT 1'",
            "ALTER SEQUENCE entity_runtime_entity_id_sequence INCREMENT BY 2")) {
      try (var f = fixture(null, HISTORY)) {
        var read = request();
        var original = f.owner().read(read);
        var retained =
            f.dsl
                .fetchSingle(
                    "SELECT evidence_bytes FROM entity_runtime_family_catalog_snapshot WHERE read_request_id=?",
                    read.readRequestId())
                .get(0, byte[].class);
        f.dsl.execute(change);
        boolean classifiedColumnRemoved =
            change.startsWith("ALTER TABLE npcs RENAME COLUMN last_defeated_at");
        Class<? extends RuntimeException> expectedType =
            classifiedColumnRemoved
                ? DataAccessException.class
                : EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class;
        String expectedMessage =
            classifiedColumnRemoved
                ? "Unclassified or changed"
                : "Entity schema/classification drift invalidates its epoch";
        assertThatThrownBy(() -> f.owner().readExact(read))
            .isInstanceOf(expectedType)
            .hasMessageContaining(expectedMessage);
        assertThatThrownBy(() -> f.owner().read(request()))
            .isInstanceOf(expectedType)
            .hasMessageContaining(expectedMessage);
        assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(1);
        assertThat(
                f.dsl
                    .fetchSingle(
                        "SELECT evidence_bytes FROM entity_runtime_family_catalog_snapshot WHERE read_request_id=?",
                        read.readRequestId())
                    .get(0, byte[].class))
            .isEqualTo(retained)
            .isEqualTo(EntityRuntimeFamilyCatalogCodec.evidenceBytes(original));
      }
    }
  }

  @Test
  void missingTableClassificationAndMigrationChangesInvalidateWithoutRewritingEvidence() {
    for (String change :
        List.of(
            "DROP TABLE npcs",
            "ALTER TABLE npcs RENAME TO renamed_npcs",
            "INSERT INTO entity_runtime_family_classification VALUES ('npcs.version_id_extra','npcs','version_id_extra','SOURCE','NOT_PAYLOAD','AUTHORED_SOURCE_ONLY')")) {
      try (var f = fixture(null, HISTORY)) {
        var read = request();
        var original = f.owner().read(read);
        f.dsl.execute(change);
        assertThatThrownBy(() -> f.owner().readExact(read))
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("Unclassified or changed");
        assertThatThrownBy(() -> f.owner().read(request()))
            .isInstanceOf(DataAccessException.class)
            .hasMessageContaining("Unclassified or changed");
        assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(1);
        assertThat(
                f.dsl
                    .fetchSingle(
                        "SELECT evidence_bytes FROM entity_runtime_family_catalog_snapshot WHERE read_request_id=?",
                        read.readRequestId())
                    .get(0, byte[].class))
            .isEqualTo(EntityRuntimeFamilyCatalogCodec.evidenceBytes(original));
      }
    }
    for (String change :
        List.of(
            "UPDATE " + HISTORY + " SET checksum=checksum+1 WHERE version='1'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1025'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1026'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1027'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1028'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1029'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1030'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1031'",
            "UPDATE " + HISTORY + " SET success=false WHERE version='1032'",
            "UPDATE " + HISTORY + " SET script='other.sql' WHERE version='1029'",
            "UPDATE " + HISTORY + " SET script='other.sql' WHERE version='1031'",
            "UPDATE " + HISTORY + " SET script='other.sql' WHERE version='1032'",
            "UPDATE " + HISTORY + " SET script='other.sql' WHERE version='1026'",
            "UPDATE " + HISTORY + " SET script='other.sql' WHERE version='1025'")) {
      try (var f = fixture(null, HISTORY)) {
        var read = request();
        var original = f.owner().read(read);
        f.dsl.execute(change);
        String expectedMessage =
            change.contains("version='1025'")
                    || change.contains("version='1026'")
                    || change.contains("version='1027'")
                    || change.contains("version='1028'")
                    || change.contains("version='1029'")
                    || change.contains("version='1030'")
                    || change.contains("version='1031'")
                    || change.contains("version='1032'")
                ? "No durable Entity catalog epoch"
                : "Entity schema/classification drift invalidates its epoch";
        assertThatThrownBy(() -> f.owner().readExact(read))
            .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class)
            .hasMessage(expectedMessage);
        assertThatThrownBy(() -> f.owner().read(request()))
            .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class)
            .hasMessage(expectedMessage);
        assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(1);
        assertThat(
                f.dsl
                    .fetchSingle(
                        "SELECT evidence_bytes FROM entity_runtime_family_catalog_snapshot WHERE read_request_id=?",
                        read.readRequestId())
                    .get(0, byte[].class))
            .isEqualTo(EntityRuntimeFamilyCatalogCodec.evidenceBytes(original));
      }
    }
  }

  @Test
  void validNewClassificationRequiresExplicitNewOwnerEpochAndInvalidatesOldRequest() {
    try (var f = fixture(null, HISTORY)) {
      var read = request();
      var original = f.owner().read(read);
      f.dsl.execute(
          "INSERT INTO entity_runtime_family_classification VALUES ('items.name','items','name','SOURCE','NOT_PAYLOAD','AUTHORED_SOURCE_ONLY')");
      assertThatThrownBy(() -> f.owner().readExact(read))
          .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      f.dsl.execute(
          "INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)"
              + " SELECT 12,bytes,'sha256:'||encode(sha256(bytes),'hex') FROM (SELECT entity_runtime_family_catalog_bytes(12) AS bytes) revised");
      assertThatThrownBy(() -> f.owner().read(read))
          .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
      var revised = f.owner().read(request());
      assertThat(revised.catalog().catalogEpoch()).isEqualTo(12);
      assertThat(revised.catalog().digest()).isNotEqualTo(original.catalog().digest());
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT evidence_bytes FROM entity_runtime_family_catalog_snapshot WHERE read_request_id=?",
                      read.readRequestId())
                  .get(0, byte[].class))
          .isEqualTo(EntityRuntimeFamilyCatalogCodec.evidenceBytes(original));
    }
  }

  @Test
  void viewAuthorizationAndMaterializedOptionsInvalidateTheSealWithoutResampling() {
    for (String alteration :
        List.of(
            "ALTER VIEW catalog_view SET (security_invoker=true)",
            "ALTER VIEW catalog_view SET (security_barrier=true)",
            "ALTER MATERIALIZED VIEW catalog_materialized SET (fillfactor=70)")) {
      try (var f = fixture("1024", HISTORY)) {
        f.dsl.execute("CREATE VIEW catalog_view AS SELECT id FROM characters");
        f.dsl.execute(
            "CREATE MATERIALIZED VIEW catalog_materialized AS SELECT id FROM characters WITH NO DATA");
        migration(f.source, f.schema, HISTORY, null).load().migrate();
        var read = request();
        var original = f.owner().read(read);
        var retained = f.rows("entity_runtime_family_catalog_snapshot");
        f.dsl.execute(alteration);
        assertThatThrownBy(() -> f.owner().readExact(read))
            .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        assertThatThrownBy(() -> f.owner().read(read))
            .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        assertThatThrownBy(() -> f.owner().read(request()))
            .isInstanceOf(EntityRuntimeFamilyCatalogRepository.CatalogConflictException.class);
        assertThat(f.rows("entity_runtime_family_catalog_snapshot")).isEqualTo(retained);
        assertThat(
                f.dsl
                    .fetchSingle(
                        "SELECT evidence_bytes FROM entity_runtime_family_catalog_snapshot WHERE read_request_id=?",
                        read.readRequestId())
                    .get(0, byte[].class))
            .isEqualTo(EntityRuntimeFamilyCatalogCodec.evidenceBytes(original));
      }
    }
  }

  @Test
  void directSqlPoisonFramesRefuseWithoutConsumingRequestIdentity() {
    try (var f = fixture(null, HISTORY)) {
      var original = f.owner().read(request());
      for (String vector :
          List.of(
              "request-arbitrary",
              "evidence-arbitrary",
              "request-id",
              "namespace",
              "row-namespace",
              "request-magic",
              "request-trailing",
              "request-truncated",
              "evidence-request",
              "snapshot",
              "catalog-digest",
              "catalog-bytes",
              "evidence-magic",
              "evidence-trailing",
              "evidence-truncated")) {
        Request read = request();
        UUID snapshot = UUID.randomUUID();
        var proposal = new Evidence(read, snapshot, original.catalog());
        byte[] requestBytes = EntityRuntimeFamilyCatalogCodec.requestBytes(read);
        byte[] evidenceBytes = EntityRuntimeFamilyCatalogCodec.evidenceBytes(proposal);
        String namespace = read.targetNamespace();
        switch (vector) {
          case "request-id" ->
              requestBytes = EntityRuntimeFamilyCatalogCodec.requestBytes(request());
          case "namespace" ->
              requestBytes =
                  EntityRuntimeFamilyCatalogCodec.requestBytes(
                      new Request(read.readRequestId(), "other"));
          case "row-namespace" -> namespace = "other";
          case "request-arbitrary" ->
              requestBytes = "arbitrary".getBytes(StandardCharsets.US_ASCII);
          case "evidence-arbitrary" ->
              evidenceBytes = "arbitrary".getBytes(StandardCharsets.US_ASCII);
          case "request-magic" -> requestBytes[0] ^= 1;
          case "request-trailing" ->
              requestBytes = java.util.Arrays.copyOf(requestBytes, requestBytes.length + 1);
          case "request-truncated" ->
              requestBytes = java.util.Arrays.copyOf(requestBytes, requestBytes.length - 1);
          case "evidence-request" ->
              evidenceBytes =
                  EntityRuntimeFamilyCatalogCodec.evidenceBytes(
                      new Evidence(request(), snapshot, original.catalog()));
          case "snapshot" ->
              evidenceBytes =
                  EntityRuntimeFamilyCatalogCodec.evidenceBytes(
                      new Evidence(read, UUID.randomUUID(), original.catalog()));
          case "catalog-digest" ->
              evidenceBytes[Integer.BYTES * 3 + requestBytes.length + Long.BYTES * 2] ^= 1;
          case "catalog-bytes" -> evidenceBytes[evidenceBytes.length - 1] ^= 1;
          case "evidence-magic" -> evidenceBytes[0] ^= 1;
          case "evidence-trailing" ->
              evidenceBytes = java.util.Arrays.copyOf(evidenceBytes, evidenceBytes.length + 1);
          case "evidence-truncated" ->
              evidenceBytes = java.util.Arrays.copyOf(evidenceBytes, evidenceBytes.length - 1);
          default -> throw new AssertionError("Unknown poison vector: " + vector);
        }
        byte[] insertedRequest = requestBytes;
        byte[] insertedEvidence = evidenceBytes;
        String insertedNamespace = namespace;
        long before = f.count("entity_runtime_family_catalog_snapshot");
        assertThatThrownBy(() ->
                f.dsl.execute(
                    "INSERT INTO entity_runtime_family_catalog_snapshot(read_request_id,target_namespace,request_bytes,request_digest,snapshot_id,catalog_epoch,catalog_digest,evidence_bytes,evidence_digest) VALUES (?,?,?,?,?,?,?,?,?)",
                    read.readRequestId(),
                    insertedNamespace,
                    insertedRequest,
                    EntityRuntimeFamilyCatalog.sha256(insertedRequest),
                    snapshot,
                    original.catalog().catalogEpoch(),
                    original.catalog().digest(),
                    insertedEvidence,
                    EntityRuntimeFamilyCatalog.sha256(insertedEvidence)))
            .as(vector)
            .hasMessageContaining("complete exact request and evidence");
        assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(before);
        var committed = f.owner().read(read);
        assertThat(f.count("entity_runtime_family_catalog_snapshot")).isEqualTo(before + 1);
        assertThat(f.owner().readExact(read)).isEqualTo(committed);
        assertThat(f.owner().read(read)).isEqualTo(committed);
        assertThat(f.owner().readExact(original.request())).isEqualTo(original);
      }
    }
  }

  @Test
  void metadataEpochAndSnapshotsRemainImmutableAndWrongSealCannotBeInserted() {
    try (var f = fixture(null, HISTORY)) {
      f.owner().read(request());
      for (String table :
          List.of(
              "entity_runtime_family_classification",
              "entity_runtime_family_catalog_epoch",
              "entity_runtime_family_catalog_snapshot")) {
        assertThatThrownBy(() -> f.dsl.execute("DELETE FROM " + table))
            .hasMessageContaining("immutable");
        assertThatThrownBy(() -> f.dsl.execute("TRUNCATE " + table + " CASCADE"))
            .hasMessageContaining("immutable");
      }
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "UPDATE entity_runtime_family_classification SET state_class='S3' WHERE family_id='item_instances'"))
          .hasMessageContaining("immutable");
      assertThatThrownBy(() ->
              f.dsl.execute(
                  "INSERT INTO entity_runtime_family_catalog_epoch(catalog_epoch,catalog_bytes,catalog_digest)"
                      + " SELECT 12,catalog_bytes,catalog_digest FROM entity_runtime_family_catalog_epoch WHERE catalog_epoch=11"))
          .hasMessageContaining("exact classified installed schema");
    }
  }

  @Test
  void actualHandlerReturnsCommittedExactEvidenceWithoutCreatingActorsOrRuntime() {
    try (var f = fixture(null, HISTORY)) {
      var read = request();
      var collector = new Collector();
      var service = new EntityRuntimeFamilyCatalogReadGrpcService(f.owner(), "test");
      var peer =
          GrpcPeerIdentity.parseUri("spiffe://firemud/ns/test/sa/game-session-service")
              .orElseThrow();
      Context.current()
          .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
          .run(() ->
              service.readEntityRuntimeFamilyCatalog(
                  EntityRuntimeFamilyCatalogCodec.toRequest(read), collector));
      assertThat(collector.error).isNull();
      assertThat(collector.completed).isTrue();
      assertThat(EntityRuntimeFamilyCatalogCodec.fromResponse(read, collector.value))
          .isEqualTo(f.owner().readExact(read));
      for (String table :
          List.of(
              "characters",
              "actor_resource_states",
              "actor_active_conditions",
              "entity_character_create_operations",
              "entity_preseeded_actor_runtime_projections",
              "entity_player_created_runtime_projections")) assertThat(f.count(table)).isZero();
    }
  }

  private static void assertFamily(
      EntityRuntimeFamilyCatalog catalog,
      String name,
      Role role,
      StateClass state,
      FreshDisposition disposition) {
    assertThat(catalog.families())
        .anySatisfy(family -> {
          assertThat(family.familyId()).isEqualTo(name);
          assertThat(family.role()).isEqualTo(role);
          assertThat(family.stateClass()).isEqualTo(state);
          assertThat(family.freshDisposition()).isEqualTo(disposition);
        });
  }

  private static Request request() {
    return new Request(UUID.randomUUID(), "test");
  }

  private static FluentConfiguration migration(
      DriverManagerDataSource source, String schema, String history, String target) {
    var config =
        Flyway.configure()
            .dataSource(source)
            .schemas(schema)
            .defaultSchema(schema)
            .table(history)
            .locations(
                "filesystem:"
                    + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize(),
                "classpath:db/migration/saga")
            .placeholders(Map.of("serviceSchema", schema));
    config
        .getConfigurationExtension(PostgreSQLConfigurationExtension.class)
        .setTransactionalLock(false);
    if (target != null) config.target(target);
    return config;
  }

  private static Fixture fixture(String target, String history) {
    String schema = "entity_catalog_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    var dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    try {
      migration(source, schema, history, target).load().migrate();
      return new Fixture(schema, source, dsl, new DataSourceTransactionManager(source));
    } catch (RuntimeException failed) {
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
      throw failed;
    }
  }

  private record Fixture(
      String schema,
      DriverManagerDataSource source,
      DSLContext dsl,
      DataSourceTransactionManager manager)
      implements AutoCloseable {
    EntityRuntimeFamilyCatalogRepository owner() {
      return new EntityRuntimeFamilyCatalogRepository(dsl, manager, schema, "test");
    }

    long count(String table) {
      return dsl.fetchSingle("SELECT count(*) FROM " + table).get(0, Long.class);
    }

    List<String> rows(String table) {
      return dsl.fetch(
              "SELECT to_jsonb(t)::text||':'||xmin::text AS value FROM "
                  + table
                  + " t ORDER BY value")
          .getValues(0, String.class);
    }

    @Override
    public void close() {
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }

  private static final class Collector
      implements StreamObserver<ReadEntityRuntimeFamilyCatalogResponse> {
    private ReadEntityRuntimeFamilyCatalogResponse value;
    private Status.Code error;
    private boolean completed;

    @Override
    public void onNext(ReadEntityRuntimeFamilyCatalogResponse next) {
      value = next;
    }

    @Override
    public void onError(Throwable failure) {
      error = Status.fromThrowable(failure).getCode();
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
