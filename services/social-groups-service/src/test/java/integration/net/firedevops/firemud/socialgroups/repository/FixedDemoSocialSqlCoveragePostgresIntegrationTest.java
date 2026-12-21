package integration.net.firedevops.firemud.socialgroups.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.socialgroups.runtimecatalog.FixedDemoSocialSqlCoverage;
import net.firedevops.firemud.socialgroups.runtimecatalog.FixedDemoSocialSqlCoverage.Installation;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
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
class FixedDemoSocialSqlCoveragePostgresIntegrationTest {
  private static final List<String> RELATIONS =
      List.of(
          "guilds",
          "guild_members",
          "guild_alliances",
          "friend_links",
          "account_friend_links",
          "guild_storage_items",
          "chat_messages",
          "mail_messages",
          "saga_instance",
          "saga_step",
          "social_faction_standings",
          "social_factions");

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void independentlyAuthenticatedServiceLoginObservesExactEmptyInstalledRoster() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      var request = request();

      assertThat(limited.coverage().observe(request))
          .isEqualTo(new FixedDemoSocialSqlCoverage.Evidence(request, limited.installation()));
      assertThat(limited.installation().relationIds()).containsOnlyKeys(RELATIONS);
      assertThat(
              limited.sql().fetchSingle("SELECT session_user = current_user").get(0, Boolean.class))
          .isTrue();
      assertThat(limited.sql().fetchSingle("SELECT session_user").get(0, String.class))
          .isEqualTo(limited.installation().login());

      for (String statement :
          List.of(
              "INSERT INTO %s.guild_storage_items DEFAULT VALUES",
              "UPDATE %s.guild_storage_items SET item_name='write' WHERE false",
              "DELETE FROM %s.guild_storage_items WHERE false",
              "TRUNCATE %s.guild_storage_items")) {
        assertThatThrownBy(() -> limited.sql().execute(statement.formatted(db.schema())))
            .isInstanceOfSatisfying(
                DataAccessException.class,
                failure -> assertThat(failure.sqlState()).isEqualTo("42501"));
      }
    }
  }

  @Test
  void canonicalFactionAndStandingRowsRefuse() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      UUID tenant = UUID.randomUUID();
      UUID faction = UUID.randomUUID();
      db.dsl().execute("INSERT INTO social_factions VALUES (?, ?)", tenant, faction);
      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("contains rows: social_factions");
      db.dsl()
          .execute(
              "INSERT INTO social_faction_standings VALUES (?, ?, ?, ?, ?)",
              tenant,
              UUID.randomUUID(),
              UUID.randomUUID(),
              faction,
              10);

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("contains rows: social_faction_standings");
    }
  }

  @Test
  void legacyGuildValueRowsRefuse() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      insertLegacyGuildValue(db);

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("contains rows: guild_storage_items");
    }
  }

  @Test
  void legacyMailRowsRefuseEmptyRosterEvidence() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      Request request = request();
      assertThat(limited.coverage().observe(request))
          .isEqualTo(new FixedDemoSocialSqlCoverage.Evidence(request, limited.installation()));
      db.dsl()
          .execute(
              "INSERT INTO mail_messages (tenant_id, sender_account_id, recipient_account_id,"
                  + " subject, content) VALUES (1, ?, ?, 'fixture', 'fixture')",
              UUID.randomUUID(),
              UUID.randomUUID());
      assertThatThrownBy(() -> limited.coverage().observe(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("installed relation contains rows: mail_messages");
    }
  }

  @Test
  void wrongNamespaceAndMissingSelectRefuse() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      assertThatThrownBy(() -> limited.coverage().observe(new Request(UUID.randomUUID(), "other")))
          .hasMessageContaining("catalog request namespace differs");
      db.dsl()
          .execute("REVOKE SELECT ON guild_storage_items FROM " + limited.installation().login());
      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining(
              "not wholly readable without direct writes for guild_storage_items");
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "INSERT",
        "UPDATE",
        "DELETE",
        "TRUNCATE",
        "INSERT (item_name)",
        "UPDATE (item_name)"
      })
  void directTableAndColumnWritesRefuseEvenInReadOnlyTransaction(String privilege) {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      db.dsl()
          .execute(
              "GRANT "
                  + privilege
                  + " ON guild_storage_items TO "
                  + limited.installation().login());

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("without direct writes for guild_storage_items");
    }
  }

  @Test
  void rowSecurityCannotMakeHiddenRowsLookEmpty() {
    try (var db = migratedFixture()) {
      var limited = limitedLogin(db);
      insertLegacyGuildValue(db);
      db.dsl().execute("ALTER TABLE guild_storage_items ENABLE ROW LEVEL SECURITY");
      assertThat(
              db.dsl().fetchSingle("SELECT count(*) FROM guild_storage_items").get(0, Long.class))
          .isEqualTo(1L);
      assertThat(
              limited
                  .sql()
                  .fetchSingle("SELECT count(*) FROM " + db.schema() + ".guild_storage_items")
                  .get(0, Long.class))
          .isZero();

      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining(
              "not wholly readable without direct writes for guild_storage_items");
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
              new FixedDemoSocialSqlCoverage(db.dsl(), limited.installation()).observe(request()))
          .hasMessageContaining("authenticated login identity differs");

      db.dsl().execute("ALTER TABLE guild_storage_items RENAME TO old_memory");
      db.dsl().execute("CREATE TABLE guild_storage_items (LIKE old_memory INCLUDING ALL)");
      db.dsl().execute("GRANT SELECT ON guild_storage_items TO " + limited.installation().login());
      assertThatThrownBy(() -> limited.coverage().observe(request()))
          .hasMessageContaining("relation identity differs for guild_storage_items");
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

      assertThatThrownBy(
              () -> new FixedDemoSocialSqlCoverage(sql, limited.installation()).observe(request()))
          .hasMessageContaining("authenticated login identity differs");
    }
  }

  private static Request request() {
    return new Request(UUID.randomUUID(), "test");
  }

  private static void insertLegacyGuildValue(Fixture db) {
    db.dsl()
        .execute(
            "INSERT INTO guild_storage_items(tenant_id,guild_id,item_name,quantity) VALUES(7,9,'legacy',1)");
  }

  private static Fixture migratedFixture() {
    String schema = "social_coverage_" + UUID.randomUUID().toString().replace("-", "");
    var source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    var db = new Fixture(schema, source, DSL.using(source, SQLDialect.POSTGRES));
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.exists(root.resolve("settings.gradle.kts"))) {
      root = root.getParent();
    }
    if (root == null) throw new IllegalStateException("Unable to locate repository migrations");
    try {
      Flyway.configure()
          .dataSource(source)
          .schemas(schema)
          .defaultSchema(schema)
          .table("flyway_schema_history_social_groups_service")
          .locations(
              "filesystem:"
                  + root.resolve("services/social-groups-service/src/main/resources/db/migration"),
              "filesystem:"
                  + root.resolve("services/common-saga/src/main/resources/db/migration/saga"))
          .placeholders(Map.of("serviceSchema", schema))
          .load()
          .migrate();
      return db;
    } catch (RuntimeException failed) {
      db.close();
      throw failed;
    }
  }

  private static LimitedLogin limitedLogin(Fixture db) {
    String login = "limited_" + UUID.randomUUID().toString().replace("-", "");
    String password = UUID.randomUUID().toString();
    db.dsl().execute("CREATE ROLE " + login + " LOGIN PASSWORD '" + password + "'");
    db.dsl().execute("REVOKE TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
    db.dsl().execute("GRANT USAGE ON SCHEMA " + db.schema() + " TO " + login);
    db.dsl().execute("GRANT SELECT ON " + String.join(", ", RELATIONS) + " TO " + login);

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

  private record Fixture(String schema, DriverManagerDataSource source, DSLContext dsl)
      implements AutoCloseable {
    @Override
    public void close() {
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }

  private record LimitedLogin(DSLContext sql, Installation installation) {
    FixedDemoSocialSqlCoverage coverage() {
      return new FixedDemoSocialSqlCoverage(sql, installation);
    }
  }
}
