package net.firedevops.firemud.automationscripting.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.automationscripting.runtimecatalog.FixedDemoAutomationSqlCoverage;
import net.firedevops.firemud.automationscripting.runtimecatalog.FixedDemoAutomationSqlCoverage.Installation;
import net.firedevops.firemud.common.automation.AutomationRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.test.TestContainerImages;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class FixedDemoAutomationSqlCoveragePostgresIntegrationTest {
  private static final List<String> RELATIONS =
      List.of(
          "npc_memory",
          "npc_formations",
          "npc_formation_member",
          "faction_standing",
          "script_work_items",
          "plugin_runtime_states",
          "script_event_ingress_audit",
          "script_event_audit",
          "script_handoff_events",
          "script_dead_letter_replay_requests",
          "script_dead_letter_replay_results",
          "plugin_runtime_request_history",
          "plugin_runtime_events",
          "script_patch_pin_projections",
          "script_patch_instance_rollout_projections",
          "script_patch_instance_rollout_events",
          "automation_admission_states",
          "automation_admission_request_history",
          "scripts",
          "script_event_bindings",
          "script_schedule_definitions",
          "factions",
          "script_patch_readiness_projections",
          "script_patch_base_bindings",
          "saga_instance",
          "saga_step",
          "script_schedule_instances");

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void independentlyAuthenticatedServiceLoginObservesExactEmptyInstalledRoster() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      var request = request();

      assertThat(limited.coverage().observe(request))
          .isEqualTo(new FixedDemoAutomationSqlCoverage.Evidence(request, limited.installation()));
      assertThat(limited.installation().relationIds()).containsOnlyKeys(RELATIONS);
      assertThat(
              limited.sql().fetchSingle("SELECT session_user = current_user").get(0, Boolean.class))
          .isTrue();
      assertThat(limited.sql().fetchSingle("SELECT session_user").get(0, String.class))
          .isEqualTo(limited.installation().login());

      for (String statement :
          List.of(
              "INSERT INTO %s.npc_memory DEFAULT VALUES",
              "UPDATE %s.npc_memory SET value='write' WHERE false",
              "DELETE FROM %s.npc_memory WHERE false",
              "TRUNCATE %s.npc_memory")) {
        assertThatThrownBy(() -> limited.sql().execute(statement.formatted(db.schema())))
            .isInstanceOfSatisfying(
                DataAccessException.class,
                failure -> assertThat(failure.sqlState()).isEqualTo("42501"));
      }
    }
  }

  @Test
  void catalogReadbackKeepsSealedBytesUnderDifferentIdentifierQuoting() {
    try (var db = migratedFixture()) {
      db.dsl()
          .transaction(configuration -> {
            var tx = DSL.using(configuration);
            tx.execute("SET LOCAL quote_all_identifiers = on");
            var checked =
                tx.fetchSingle(
                    """
                    SELECT catalog_bytes, automation_runtime_family_catalog_bytes(catalog_epoch) AS reread
                    FROM automation_runtime_family_catalog_epoch
                    ORDER BY catalog_epoch DESC LIMIT 1
                    """);
            assertThat(checked.get("reread", byte[].class))
                .isEqualTo(checked.get("catalog_bytes", byte[].class));
          });
    }
  }

  @Test
  void componentOnUnobservedRelationRefusesEvenWhenRosterIsEmpty() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl()
          .execute(
              """
              INSERT INTO automation_runtime_family_classification (
                family_id, relation_name, component_name, family_role, state_class,
                fresh_disposition, retention_disposition, owner_consequence)
              VALUES ('automation_empty_selected_source_receipt.retained_at',
                      'automation_empty_selected_source_receipt', 'retained_at',
                      'PROVENANCE', 'NOT_PAYLOAD', 'RUNTIME_EVIDENCE_BLOCKING',
                      'UNRESOLVED_RETAINED', 'fixture blocking receipt component')
              """);
      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("uncovered blocking relation");
    }
  }

  @Test
  void populatedFirstInstalledRelationRefusesInTheSameLimitedSession() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl()
          .execute(
              "INSERT INTO npc_memory(tenant_id,npc_id,key,value) VALUES(7001,7,'memory','fixture')");

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("contains rows: npc_memory");
    }
  }

  @Test
  void populatedInstalledSourceRefusesInTheSameLimitedSession() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      // The last relation exercises the full traversal of payload, authority, source and Saga
      // tables.
      db.dsl()
          .execute(
              """
              INSERT INTO script_schedule_instances(
                tenant_id,game_instance_id,script_patch_version,script_id,event_type,
                schedule_definition_id,schedule_kind,cadence_value,cadence_unit,
                materialization_status,schedule_metadata_json,schedule_semantics_hash)
              VALUES('7001','fixed-demo','patch','script','onInterval','schedule','INTERVAL',
                     10,'TICK','PENDING_RUNTIME_PROGRESS','{}',?)
              """,
              "b".repeat(64));

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("contains rows: script_schedule_instances");
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"INSERT", "UPDATE", "DELETE", "TRUNCATE", "INSERT (value)", "UPDATE (value)"})
  void directTableAndColumnWritesRefuseEvenInReadOnlyTransaction(String privilege) {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl()
          .execute("GRANT " + privilege + " ON npc_memory TO " + limited.installation().login());

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("without direct writes for npc_memory");
    }
  }

  @Test
  void rowSecurityCannotMakeHiddenRowsLookEmpty() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl()
          .execute(
              "INSERT INTO npc_memory(tenant_id,npc_id,key,value) VALUES(7001,7,'memory','hidden')");
      db.dsl().execute("ALTER TABLE npc_memory ENABLE ROW LEVEL SECURITY");
      assertThat(db.count("npc_memory")).isEqualTo(1);
      assertThat(
              limited
                  .sql()
                  .fetchSingle("SELECT count(*) FROM " + db.schema() + ".npc_memory")
                  .get(0, Long.class))
          .isZero();

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("not wholly readable without direct writes for npc_memory");
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"SUPERUSER", "CREATEROLE", "BYPASSRLS"})
  void privilegedActualLoginRefuses(String privilege) {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl().execute("ALTER ROLE " + limited.installation().login() + " " + privilege);

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("session role or schema access is not read-only limited");
    }
  }

  @Test
  void membershipInInstalledRelationOwnerRefuses() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl().execute("GRANT " + postgres.getUsername() + " TO " + limited.installation().login());

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("session role or schema access is not read-only limited");
    }
  }

  @Test
  void schemaCreationPrivilegeRefuses() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl()
          .execute(
              "GRANT CREATE ON SCHEMA " + db.schema() + " TO " + limited.installation().login());

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("session role or schema access is not read-only limited");
    }
  }

  @Test
  void wrongSessionAndChangedInstalledRelationRefuse() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      assertThatThrownBy(() ->
              new FixedDemoAutomationSqlCoverage(db.dsl(), limited.installation())
                  .observe(request()))
          .hasMessageContaining("authenticated login identity differs");

      db.dsl().execute("ALTER TABLE npc_memory RENAME TO old_memory");
      db.dsl().execute("CREATE TABLE npc_memory (LIKE old_memory INCLUDING ALL)");
      db.dsl().execute("GRANT SELECT ON npc_memory TO " + limited.installation().login());
      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("relation identity differs for npc_memory");
    }
  }

  @Test
  void privilegedConnectionCannotSubstituteItsSessionAuthorization() throws Exception {
    try (var db = migratedFixture();
        var connection = db.source().getConnection()) {
      var limited = limitedLogin(db);
      var sql = DSL.using(connection, SQLDialect.POSTGRES);
      sql.execute("SET SESSION AUTHORIZATION " + limited.installation().login());
      assertThat(sql.fetchSingle("SELECT session_user = current_user").get(0, Boolean.class))
          .isTrue();

      assertThatThrownBy(() ->
              new FixedDemoAutomationSqlCoverage(sql, limited.installation()).observe(request()))
          .hasMessageContaining("authenticated login identity differs");
    }
  }

  private static Request request() {
    return new Request(UUID.randomUUID(), "test");
  }

  private static AutomationRuntimeFamilyCatalogPostgresIntegrationTest.Fixture migratedFixture() {
    return AutomationRuntimeFamilyCatalogPostgresIntegrationTest.fixture(
        postgres, null, AutomationRuntimeFamilyCatalogPostgresIntegrationTest.HISTORY);
  }

  private static LimitedLogin limitedLogin(
      AutomationRuntimeFamilyCatalogPostgresIntegrationTest.Fixture db) {
    String login = "limited_" + UUID.randomUUID().toString().replace("-", "");
    String password = UUID.randomUUID().toString();
    db.dsl().execute("CREATE ROLE " + login + " LOGIN PASSWORD '" + password + "'");
    db.dsl().execute("REVOKE TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
    db.dsl().execute("GRANT USAGE ON SCHEMA " + db.schema() + " TO " + login);
    db.dsl().execute("GRANT SELECT ON " + String.join(", ", RELATIONS) + " TO " + login);
    db.dsl().execute("GRANT SELECT ON automation_runtime_family_classification TO " + login);

    var installationIds =
        db.dsl()
            .fetchSingle(
                """
                SELECT d.oid::bigint,n.oid::bigint,n.nspowner::bigint,r.oid::bigint
                FROM pg_database d
                JOIN pg_namespace n ON n.nspname = ?
                JOIN pg_roles r ON r.rolname = ?
                WHERE d.datname = current_database()
                """,
                db.schema(),
                login);
    Map<String, Long> relationIds = new LinkedHashMap<>();
    for (String table : RELATIONS) {
      relationIds.put(
          table,
          db.dsl()
              .fetchSingle("SELECT to_regclass(?)::oid::bigint", db.schema() + "." + table)
              .get(0, Long.class));
    }
    var installation =
        new Installation(
            "test",
            postgres.getDatabaseName(),
            installationIds.get(0, Long.class),
            db.schema(),
            installationIds.get(1, Long.class),
            installationIds.get(2, Long.class),
            login,
            installationIds.get(3, Long.class),
            relationIds);
    var source = new DriverManagerDataSource(postgres.getJdbcUrl(), login, password);
    return new LimitedLogin(DSL.using(source, SQLDialect.POSTGRES), installation);
  }

  private record LimitedLogin(DSLContext sql, Installation installation) {
    FixedDemoAutomationSqlCoverage coverage() {
      return new FixedDemoAutomationSqlCoverage(sql, installation);
    }
  }
}
