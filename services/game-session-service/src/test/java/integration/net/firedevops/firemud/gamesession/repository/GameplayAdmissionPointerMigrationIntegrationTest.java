package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerSnapshot;
import net.firedevops.firemud.gamesession.service.impl.DatabaseGameplayAdmissionPointerAuthorityService;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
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
class GameplayAdmissionPointerMigrationIntegrationTest {
  private static final String MIGRATION_LOCATION =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void pointerListsOrderMatchingSlugsByTenantWithoutChangingRows() {
    DriverManagerDataSource dataSource = isolatedDataSource();
    migrateToVersion(dataSource, "5");
    DSLContext dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    // Insert the matching selectors in descending tenant order, with world and realm controls.
    insertPointer(dsl, 1L, 20L, "demo", "live", 201L, true, true, "SHARED");
    insertPointer(dsl, 2L, 10L, "demo", "live", 101L, true, true, "SHARED");
    insertPointer(dsl, 3L, 20L, "alpha", "preview", 202L, false, false, "ISOLATED");
    insertPointer(dsl, 4L, 10L, "demo", "preview", 102L, true, false, "SHARED");
    migrateToVersion(dataSource, "8");
    var retainedRows = dsl.fetch("SELECT * FROM gameplay_admission_pointer ORDER BY id");
    var retainedHistory = dsl.fetch("SELECT * FROM flyway_schema_history ORDER BY installed_rank");
    // The current numeric reader requires the real mixed-representation schema, not V8 alone.
    migrateToVersion(dataSource, "27");
    assertThat(
            dsl.select(retainedRows.fields())
                .from("gameplay_admission_pointer")
                .orderBy(DSL.field("id"))
                .fetch())
        .isEqualTo(retainedRows);
    assertThat(dsl.fetch("SELECT * FROM flyway_schema_history ORDER BY installed_rank"))
        .containsAll(retainedHistory);
    assertThat(
            dsl.fetch("SELECT representation_version FROM gameplay_admission_pointer")
                .getValues(0, Integer.class))
        .containsOnly(1);
    DatabaseGameplayAdmissionPointerAuthorityService service =
        new DatabaseGameplayAdmissionPointerAuthorityService(
            new GameplayAdmissionPointerRepository(dsl),
            new GameplayAdmissionPointerEventRepository(dsl));
    var rowsBefore = dsl.fetch("SELECT * FROM gameplay_admission_pointer ORDER BY id");
    List<GameplayAdmissionPointerSnapshot> expected =
        List.of(
            service.findPointer(20L, "alpha", "preview").orElseThrow(),
            service.findPointer(10L, "demo", "live").orElseThrow(),
            service.findPointer(20L, "demo", "live").orElseThrow(),
            service.findPointer(10L, "demo", "preview").orElseThrow());

    assertThat(service.listPointers()).containsExactlyElementsOf(expected);
    assertThat(service.listPointers())
        .extracting(GameplayAdmissionPointerSnapshot::representationVersion)
        .containsOnly(1);
    assertThat(service.listPointersForTenants(List.of(20L, 10L)))
        .containsExactlyElementsOf(expected);
    assertThat(service.listPointersForTenants(List.of(10L, 20L)))
        .containsExactlyElementsOf(expected);
    assertThat(service.listPointersForTenants(List.of(10L)))
        .containsExactly(expected.get(1), expected.get(3));
    assertThat(dsl.fetch("SELECT * FROM gameplay_admission_pointer ORDER BY id"))
        .isEqualTo(rowsBefore);
  }

  @Test
  void v1074_1AddsTenantScopedAuditIndexAndPreservesRetainedEvents() {
    DriverManagerDataSource dataSource = isolatedDataSource();
    migrateCatalogToVersion(dataSource, "1074");
    DSLContext dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    dsl.execute(
        "INSERT INTO gameplay_admission_pointer_event ("
            + "id, world_slug, realm_slug, world_display_name, realm_display_name, tenant_id, "
            + "game_instance_id, pointer_version, visible, requires_character_selection, "
            + "state_scope, character_creation_policy, actor_principal, reason, "
            + "control_plane_request_id, occurred_at, public_production_realm) "
            + "VALUES "
            + "(8701, 'demo', 'live', 'Demo World', 'Live Realm', 101, 1001, 1, true, false, "
            + "'SHARED', 'ALLOW_NEW', 'migration-test', 'retained audit', 'index-test-8701', "
            + "CURRENT_TIMESTAMP, true), "
            + "(8702, 'demo', 'live', 'Demo World', 'Live Realm', 101, 1001, 2, true, false, "
            + "'SHARED', 'ALLOW_NEW', 'migration-test', 'retained audit', 'index-test-8702', "
            + "CURRENT_TIMESTAMP, true), "
            + "(8703, 'demo', 'live', 'Demo World', 'Live Realm', 102, 1002, 3, true, false, "
            + "'SHARED', 'ALLOW_NEW', 'migration-test', 'retained audit', 'index-test-8703', "
            + "CURRENT_TIMESTAMP, true), "
            + "(8704, 'alpha', 'preview', 'Alpha World', 'Preview Realm', 101, 1003, 4, true, "
            + "false, 'ISOLATED', 'ALLOW_NEW', 'migration-test', 'retained audit', "
            + "'index-test-8704', CURRENT_TIMESTAMP, false)");

    var retainedEvents =
        dsl.fetch(
            "SELECT event.xmin::text AS original_xmin, event.* "
                + "FROM gameplay_admission_pointer_event event "
                + "ORDER BY tenant_id, world_slug, realm_slug, id DESC");
    var catalogHistory =
        dsl.fetch(
            "SELECT catalog_epoch, catalog_digest FROM game_session_runtime_family_catalog_epoch "
                + "ORDER BY catalog_epoch");
    var canonicalUuidIndexesBefore =
        dsl.fetch(
            "SELECT indexname, indexdef FROM pg_indexes WHERE schemaname = current_schema() AND"
                + " indexname IN ('uq_gameplay_admission_pointer_event_canonical_realm_version',"
                + " 'uq_gameplay_admission_pointer_event_initial_realm_version') ORDER BY"
                + " indexname");
    assertThat(canonicalUuidIndexesBefore.map(record -> record.get("indexname", String.class)))
        .containsExactly(
            "uq_gameplay_admission_pointer_event_canonical_realm_version",
            "uq_gameplay_admission_pointer_event_initial_realm_version");

    Flyway flyway = migrateCatalogToVersion(dataSource, "1074.1");

    assertThat(
            dsl.fetch(
                "SELECT event.xmin::text AS original_xmin, event.* "
                    + "FROM gameplay_admission_pointer_event event "
                    + "ORDER BY tenant_id, world_slug, realm_slug, id DESC"))
        .isEqualTo(retainedEvents);
    assertThat(
            retainedEvents.getValues(retainedEvents.field("representation_version", Integer.class)))
        .containsOnly(1);
    assertThat(retainedEvents.getValues(retainedEvents.field("pointer_version", Long.class)))
        .containsExactly(4L, 2L, 1L, 3L);
    var index =
        dsl.fetchSingle(
            "SELECT pg_get_indexdef(indexrelid) AS indexdef, indisunique, indisvalid "
                + "FROM pg_index WHERE indexrelid = "
                + "'idx_gameplay_admission_pointer_event_tenant_world_realm_id'::regclass");
    assertThat(index.get("indexdef", String.class))
        .endsWith("USING btree (tenant_id, world_slug, realm_slug, id DESC)");
    assertThat(index.get("indisunique", Boolean.class)).isFalse();
    assertThat(index.get("indisvalid", Boolean.class)).isTrue();
    assertThat(
            dsl.fetch(
                "SELECT indexname, indexdef FROM pg_indexes WHERE schemaname = current_schema() AND"
                    + " indexname IN"
                    + " ('uq_gameplay_admission_pointer_event_canonical_realm_version',"
                    + " 'uq_gameplay_admission_pointer_event_initial_realm_version') ORDER BY"
                    + " indexname"))
        .isEqualTo(canonicalUuidIndexesBefore);
    var currentCatalogHistory =
        dsl.fetch(
            "SELECT catalog_epoch, catalog_digest FROM game_session_runtime_family_catalog_epoch "
                + "ORDER BY catalog_epoch");
    assertThat(currentCatalogHistory).hasSize(catalogHistory.size() + 1);
    assertThat(currentCatalogHistory.subList(0, catalogHistory.size())).isEqualTo(catalogHistory);
    assertThat(
            dsl.fetchSingle("SELECT gs_runtime_family_catalog_installed()").get(0, Boolean.class))
        .isTrue();
    assertThat(
            Arrays.stream(flyway.info().applied())
                .map(migration -> migration.getVersion().getVersion())
                .toList())
        .contains("1074", "1074.1");
  }

  private static DriverManagerDataSource isolatedDataSource() {
    String schemaName = "migration_test_" + UUID.randomUUID().toString().replace("-", "");
    DSL.using(dataSource(), SQLDialect.POSTGRES).execute("CREATE SCHEMA " + schemaName);

    DriverManagerDataSource isolated = dataSource();
    String separator = postgres.getJdbcUrl().contains("?") ? "&" : "?";
    isolated.setUrl(postgres.getJdbcUrl() + separator + "currentSchema=" + schemaName + ",public");
    return isolated;
  }

  private static Flyway migrateToVersion(DriverManagerDataSource dataSource, String version) {
    Flyway flyway =
        Flyway.configure()
            .dataSource(dataSource)
            .locations(MIGRATION_LOCATION)
            .target(MigrationVersion.fromVersion(version))
            .load();
    flyway.migrate();
    return flyway;
  }

  private static Flyway migrateCatalogToVersion(
      DriverManagerDataSource dataSource, String version) {
    String schema =
        DSL.using(dataSource, SQLDialect.POSTGRES)
            .fetchSingle("SELECT current_schema()")
            .get(0, String.class);
    String sagaLocation =
        "filesystem:"
            + Path.of("../common-saga/src/main/resources/db/migration/saga")
                .toAbsolutePath()
                .normalize();
    Flyway flyway =
        Flyway.configure()
            .dataSource(dataSource)
            .schemas(schema)
            .defaultSchema(schema)
            .table("flyway_schema_history_game_session_service")
            .locations(MIGRATION_LOCATION, sagaLocation)
            .placeholders(Map.of("serviceSchema", schema))
            .target(MigrationVersion.fromVersion(version))
            .load();
    flyway.migrate();
    return flyway;
  }

  private static void insertPointer(
      DSLContext dsl,
      long id,
      long tenantId,
      String worldSlug,
      String realmSlug,
      long gameInstanceId,
      boolean visible,
      boolean publicProduction,
      String stateScope) {
    dsl.execute(
        "INSERT INTO gameplay_admission_pointer ("
            + "id, world_slug, world_display_name, realm_slug, realm_display_name, tenant_id, "
            + "game_instance_id, pointer_version, visible, requires_character_selection, "
            + "state_scope, character_creation_policy, last_updated_by, last_update_reason, "
            + "public_production_realm) VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, false, ?, "
            + "'ALLOW_NEW', 'migration-test', 'migration fixture', ?)",
        id,
        worldSlug,
        worldSlug + " World",
        realmSlug,
        realmSlug + " Realm",
        tenantId,
        gameInstanceId,
        visible,
        stateScope,
        publicProduction);
  }

  private static DriverManagerDataSource dataSource() {
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName(postgres.getDriverClassName());
    dataSource.setUrl(postgres.getJdbcUrl());
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    return dataSource;
  }
}
