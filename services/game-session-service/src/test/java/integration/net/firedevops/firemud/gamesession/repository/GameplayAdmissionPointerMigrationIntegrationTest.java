package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.gamesession.service.GameplayAdmissionPointerSnapshot;
import net.firedevops.firemud.gamesession.service.impl.DatabaseGameplayAdmissionPointerAuthorityService;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.jooq.DSLContext;
import org.jooq.Record;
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
  private static final long RETAINED_BOOTSTRAP_TENANT_ID = 2942L;
  private static final String LEGACY_BOOTSTRAP_ACTOR = "system/bootstrap";
  private static final String LEGACY_BOOTSTRAP_REASON = "Initial gameplay pointer bootstrap";
  private static final String MIGRATION_ACTOR = "system/migration";
  private static final String MIGRATION_REASON =
      "Repair duplicate public production in retained bootstrap catalog";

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
    assertThat(service.listPointersForTenants(List.of(20L, 10L)))
        .containsExactlyElementsOf(expected);
    assertThat(service.listPointersForTenants(List.of(10L, 20L)))
        .containsExactlyElementsOf(expected);
    assertThat(service.listPointersForTenants(List.of(10L)))
        .containsExactly(expected.get(1), expected.get(3));
    assertThat(dsl.fetch("SELECT * FROM gameplay_admission_pointer ORDER BY id"))
        .isEqualTo(rowsBefore);
  }

  private static void assertBootstrapPairNotRepaired(LegacyBootstrapFixture fixture) {
    assertBootstrapPairNotRepaired(fixture, 0L);
  }

  private static void assertBootstrapPairNotRepaired(
      LegacyBootstrapFixture fixture, long expectedMigrationRequestEventCount) {
    migrateToVersion(fixture.dataSource(), "8");
    Record demo = pointerRecordForTenant(fixture.dsl(), RETAINED_BOOTSTRAP_TENANT_ID, "demo");
    Record sandbox = pointerRecordForTenant(fixture.dsl(), RETAINED_BOOTSTRAP_TENANT_ID, "sandbox");
    assertThat(demo.get("public_production_realm", Boolean.class)).isTrue();
    assertThat(demo.get("pointer_version", Long.class)).isEqualTo(1L);
    assertThat(demo.get("catalog_revision", Long.class)).isEqualTo(1L);
    assertThat(sandbox.get("public_production_realm", Boolean.class)).isTrue();
    assertThat(sandbox.get("pointer_version", Long.class)).isEqualTo(1L);
    assertThat(sandbox.get("catalog_revision", Long.class)).isEqualTo(1L);
    assertThat(
            fetchTypedValue(
                fixture.dsl(),
                "SELECT COUNT(*) FROM gameplay_admission_pointer_event "
                    + "WHERE control_plane_request_id = ?",
                Long.class,
                migrationRequestId(RETAINED_BOOTSTRAP_TENANT_ID)))
        .isEqualTo(expectedMigrationRequestEventCount);
    assertThat(
            fetchTypedValue(
                fixture.dsl(),
                "SELECT COUNT(*) FROM gameplay_admission_pointer_event "
                    + "WHERE control_plane_request_id = ? AND actor_principal = ?",
                Long.class,
                migrationRequestId(RETAINED_BOOTSTRAP_TENANT_ID),
                MIGRATION_ACTOR))
        .isEqualTo(0L);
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

  private static String migrationRequestId(long tenantId) {
    return "migration:V8:repair-legacy-bootstrap-public-realm:" + tenantId;
  }

  private static <T> T fetchTypedValue(
      DSLContext dsl, String query, Class<T> type, Object... bindings) {
    Record row = dsl.fetchOne(query, bindings);
    return row == null ? null : row.get(0, type);
  }

  private static Record pointerRecordForTenant(DSLContext dsl, long tenantId, String worldSlug) {
    Record pointer =
        dsl.fetchOne(
            "SELECT * FROM gameplay_admission_pointer "
                + "WHERE tenant_id = ? AND world_slug = ? AND realm_slug = 'production'",
            tenantId,
            worldSlug);
    if (pointer == null) {
      throw new IllegalStateException(
          "Expected bootstrap pointer row to exist: tenant=" + tenantId + ", world=" + worldSlug);
    }
    return pointer;
  }

  private record LegacyBootstrapFixture(DriverManagerDataSource dataSource, DSLContext dsl) {}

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
