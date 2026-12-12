package net.firedevops.firemud.automationscripting.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AutomationEmptySelectedSourceIntakePostgresIntegrationTest {
  private static final String MIGRATION_LOCATION =
      "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize();

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private String schema;
  private DSLContext dsl;

  @BeforeAll
  void migrateWithRetainedLegacyAuthoredRows() {
    schema = "automation_empty_source_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = dataSource(schema);
    Flyway.configure()
        .dataSource(dataSource)
        .locations(MIGRATION_LOCATION, "classpath:db/migration/saga")
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(Map.of("serviceSchema", schema))
        .target("1002")
        .load()
        .migrate();

    DSLContext upgradeDsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    upgradeDsl.execute(
        "INSERT INTO scripts (tenant_id, name, version, definition, base_version_id) "
            + "VALUES (101, 'retained-script', 'legacy-patch', '{}', 201)");
    upgradeDsl.execute(
        "INSERT INTO script_event_bindings (tenant_id, script_patch_version, event_type, "
            + "event_schema_version, script_id, target_scope_type, target_scope_id, base_version_id) "
            + "VALUES (102, 'legacy-patch', 'legacy-event', 'v1', 'retained-script', "
            + "'TENANT', 'legacy', 202)");
    upgradeDsl.execute(
        "INSERT INTO script_patch_base_bindings (tenant_id, script_patch_version, base_version_id) "
            + "VALUES ('103', 'legacy-patch', 203)");

    upgradeDsl.execute(
        "INSERT INTO script_work_items (tenant_id, game_instance_id, region_id, region_epoch, entity_id, script_id, event_type, event_schema_version, script_patch_version, script_event_id, source_service, trigger_mode, failure_generation, next_eligible_at) VALUES ('retained-tenant', 'retained-instance', 'region', 1, 'entity', 'script', 'event', 'v1', 'retained-patch', 'retained-event', 'test-only', 'EXTERNAL', 7, NULL)");
    upgradeDsl.execute(
        "INSERT INTO saga_instance (saga_name, state) VALUES ('retained-automation-source', 'PENDING')");
    upgradeDsl.execute(
        "INSERT INTO saga_step (instance_id, name, status) SELECT id, 'retained-step', 'PENDING' FROM saga_instance WHERE saga_name = 'retained-automation-source'");
    var parentRows = retainedParentRows(upgradeDsl);
    var parentHistory = migrationHistory(upgradeDsl);
    assertThat(
            upgradeDsl
                .fetch(
                    "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank")
                .getValues(0, String.class))
        .containsExactly("1", "2", "3", "3.1", "3.2", "4", "1000", "1001", "1002");

    Flyway.configure()
        .dataSource(dataSource)
        .locations(MIGRATION_LOCATION, "classpath:db/migration/saga")
        .schemas(schema)
        .defaultSchema(schema)
        .placeholders(Map.of("serviceSchema", schema))
        .load()
        .migrate();
    dsl = DSL.using(dataSource, SQLDialect.POSTGRES);
    assertThat(retainedParentRows(dsl)).isEqualTo(parentRows);
    assertThat(migrationHistory(dsl).subList(0, parentHistory.size()))
        .containsExactlyElementsOf(parentHistory);
    assertThat(
            dsl.fetchSingle(
                    "SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1")
                .get(0, String.class))
        .isEqualTo("1005");
  }

  /** Synthetic retained SQL state only; no genuine script or runtime admission authority. */
  private static Map<String, List<String>> retainedParentRows(DSLContext source) {
    Map<String, List<String>> rows = new java.util.LinkedHashMap<>();
    for (String table :
        List.of(
            "scripts",
            "script_event_bindings",
            "script_patch_base_bindings",
            "script_work_items",
            "saga_instance",
            "saga_step")) {
      rows.put(
          table,
          source
              .fetch(
                  "SELECT jsonb_build_object('row', to_jsonb(t), 'xmin', t.xmin::TEXT)::TEXT FROM "
                      + table
                      + " t ORDER BY to_jsonb(t)::TEXT")
              .getValues(0, String.class));
    }
    return rows;
  }

  private static List<String> migrationHistory(DSLContext source) {
    return source
        .fetch(
            "SELECT to_jsonb(t)::TEXT || ':' || t.xmin::TEXT FROM flyway_schema_history t ORDER BY installed_rank")
        .getValues(0, String.class);
  }

  @AfterAll
  void dropIsolatedSchema() {
    if (schema != null) {
      String checkedSchema = schema.replaceAll("[^a-zA-Z0-9_]", "");
      DSL.using(dataSource(null), SQLDialect.POSTGRES)
          .execute("DROP SCHEMA IF EXISTS \"" + checkedSchema + "\" CASCADE");
      schema = null;
    }
  }

  @Test
  void securityDefinerFunctionsUseTheExactInstalledSchemaInTheirFixedSearchPath() {
    assertThat(
            dsl.fetchSingle(
                    "SELECT COUNT(*) FROM pg_proc AS p "
                        + "JOIN pg_namespace AS n ON n.oid = p.pronamespace "
                        + "WHERE n.nspname = ? "
                        + "AND p.proname IN ("
                        + "'automation_require_source_numeric_key_unreserved', "
                        + "'automation_guard_authored_source_row', "
                        + "'automation_reject_authored_source_truncate', "
                        + "'automation_reject_empty_source_intake_mutation') "
                        + "AND p.prosecdef "
                        + "AND p.proconfig @> ARRAY[format('search_path=pg_catalog, %I', ?)]",
                    schema, schema)
                .get(0, Integer.class))
        .isEqualTo(4);
  }

  @Test
  void repeatableReadWritersFailWhenReservationRequiresReadCommittedIsolation()
      throws SQLException {
    try (Connection staleRowWriter = repeatableReadSnapshot()) {
      commitCanonicalEmptySourceFixture(9301L, 9302L);
      try {
        assertThatThrownBy(() ->
                execute(
                    staleRowWriter,
                    "INSERT INTO scripts (tenant_id, name, version, definition) "
                        + "VALUES (9301, 'stale-snapshot-script', 'v1', '{}')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining(
                "Automation authored-source row writes require READ COMMITTED isolation");
      } finally {
        staleRowWriter.rollback();
      }
    }

    try (Connection staleTruncator = repeatableReadSnapshot()) {
      commitCanonicalEmptySourceFixture(9401L, 9402L);
      try {
        assertThatThrownBy(() -> execute(staleTruncator, "TRUNCATE TABLE scripts"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining(
                "Automation authored-source TRUNCATE requires READ COMMITTED isolation");
      } finally {
        staleTruncator.rollback();
      }
    }
  }

  private Connection repeatableReadSnapshot() throws SQLException {
    Connection connection = dataSource(schema).getConnection();
    connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
    connection.setAutoCommit(false);
    try (Statement statement = connection.createStatement()) {
      statement
          .executeQuery("SELECT COUNT(*) FROM automation_empty_source_numeric_key_reservation")
          .close();
    }
    return connection;
  }

  private void commitCanonicalEmptySourceFixture(long tenantKey, long versionKey)
      throws SQLException {
    // Synthetic SQL-only rows exercise the database fence; they do not authenticate Account or
    // World producers and are not proof of the physical owner path.
    try (Connection founder = dataSource(schema).getConnection()) {
      founder.setAutoCommit(false);
      try (PreparedStatement reservation =
          founder.prepareStatement(
              "INSERT INTO automation_empty_source_numeric_key_reservation "
                  + "(key_kind, numeric_key, claim_kind) VALUES "
                  + "('TENANT', ?, 'CANONICAL_EMPTY_SOURCE'), "
                  + "('VERSION', ?, 'CANONICAL_EMPTY_SOURCE')")) {
        reservation.setLong(1, tenantKey);
        reservation.setLong(2, versionKey);
        reservation.executeUpdate();
      }

      UUID operationId = UUID.randomUUID();
      UUID fenceId = UUID.randomUUID();
      UUID intakeRequestId = UUID.randomUUID();
      UUID canonicalTenantId = UUID.randomUUID();
      UUID canonicalVersionId = UUID.randomUUID();
      UUID selectedCommitId = UUID.randomUUID();
      UUID sourceRevisionId = UUID.randomUUID();
      String digest = "sha256:" + "c".repeat(64);
      try (var association =
          founder.prepareStatement(
              "INSERT INTO automation_empty_selected_source_association "
                  + "(target_namespace, operation_id, fence_id, intake_request_id, "
                  + "canonical_tenant_id, canonical_version_id, selected_commit_id, "
                  + "source_revision_id, source_revision_order, local_tenant_key, "
                  + "local_tenant_key_kind, local_tenant_key_claim_kind, local_version_key, "
                  + "local_version_key_kind, local_version_key_claim_kind, request_digest, "
                  + "authorization_binding_digest, receipt_digest, associated_at) "
                  + "VALUES ('example', ?, ?, ?, ?, ?, ?, ?, '1', ?, 'TENANT', "
                  + "'CANONICAL_EMPTY_SOURCE', ?, 'VERSION', 'CANONICAL_EMPTY_SOURCE', "
                  + "?, ?, ?, CURRENT_TIMESTAMP)")) {
        association.setObject(1, operationId);
        association.setObject(2, fenceId);
        association.setObject(3, intakeRequestId);
        association.setObject(4, canonicalTenantId);
        association.setObject(5, canonicalVersionId);
        association.setObject(6, selectedCommitId);
        association.setObject(7, sourceRevisionId);
        association.setLong(8, tenantKey);
        association.setLong(9, versionKey);
        association.setString(10, digest);
        association.setString(11, digest);
        association.setString(12, digest);
        association.executeUpdate();
      }
      try (var receipt =
          founder.prepareStatement(
              "INSERT INTO automation_empty_selected_source_receipt "
                  + "(target_namespace, intake_request_id, request_digest, receipt_digest, "
                  + "receipt_bytes, retained_at) VALUES ('example', ?, ?, ?, decode('01', 'hex'), "
                  + "CURRENT_TIMESTAMP)")) {
        receipt.setObject(1, intakeRequestId);
        receipt.setString(2, digest);
        receipt.setString(3, digest);
        receipt.executeUpdate();
      }
      founder.commit();
    }
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private DriverManagerDataSource dataSource(String schemaName) {
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setDriverClassName(postgres.getDriverClassName());
    String baseUrl = postgres.getJdbcUrl();
    dataSource.setUrl(
        schemaName == null
            ? baseUrl
            : baseUrl + (baseUrl.contains("?") ? "&" : "?") + "currentSchema=" + schemaName);
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    return dataSource;
  }
}
