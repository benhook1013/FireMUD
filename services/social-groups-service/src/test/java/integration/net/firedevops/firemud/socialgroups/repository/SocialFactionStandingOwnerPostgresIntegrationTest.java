package integration.net.firedevops.firemud.socialgroups.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.ContractGap;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.FreshDisposition;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.Role;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.TargetOwner;
import net.firedevops.firemud.socialgroups.runtimecatalog.SocialRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class SocialFactionStandingOwnerPostgresIntegrationTest {
  private static final String INSERT_STANDING =
      "INSERT INTO social_faction_standings"
          + " (tenant_id, playable_state_namespace_id, character_id, faction_id, reputation)"
          + " VALUES (?, ?, ?, ?, ?)";
  private static final String INITIALIZE_STANDING =
      INSERT_STANDING
          + " ON CONFLICT (tenant_id, playable_state_namespace_id, character_id, faction_id) DO NOTHING";
  private static final String READ_STANDING =
      "SELECT reputation FROM social_faction_standings"
          + " WHERE tenant_id=? AND playable_state_namespace_id=? AND character_id=? AND faction_id=?";

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private String schema;
  private DriverManagerDataSource source;
  private DSLContext dsl;

  @BeforeEach
  void prepareSocialSchema() {
    schema = "social_standing_" + UUID.randomUUID().toString().replace("-", "");
    source =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
  }

  private Flyway flyway(String target) {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.exists(root.resolve("settings.gradle.kts"))) {
      root = root.getParent();
    }
    if (root == null) throw new IllegalStateException("Unable to locate repository migrations");
    var configuration =
        Flyway.configure()
            .dataSource(source)
            .schemas(schema)
            .defaultSchema(schema)
            .table("flyway_schema_history_social_groups_service")
            .locations(
                "filesystem:"
                    + root.resolve(
                        "services/social-groups-service/src/main/resources/db/migration"),
                "filesystem:"
                    + root.resolve("services/common-saga/src/main/resources/db/migration/saga"))
            .placeholders(Map.of("serviceSchema", schema));
    if (target != null) configuration.target(target);
    return configuration.load();
  }

  @AfterEach
  void dropSocialSchema() {
    dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
  }

  @Test
  void concurrentInitializationPreservesOneStandingAndTheWinnerValue() throws Exception {
    flyway(null).migrate();
    UUID tenant = UUID.randomUUID();
    UUID namespace = UUID.randomUUID();
    UUID character = UUID.randomUUID();
    UUID faction = UUID.randomUUID();
    insertFaction(tenant, faction);

    try (var workers = Executors.newSingleThreadExecutor();
        Connection first = source.getConnection();
        Connection second = source.getConnection()) {
      DSLContext winner = DSL.using(first, SQLDialect.POSTGRES);
      DSLContext contender = DSL.using(second, SQLDialect.POSTGRES);
      int holderPid = winner.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      int waitingPid = contender.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
      contender.execute("SET statement_timeout = '20s'");
      first.setAutoCommit(false);
      try {
        assertThat(winner.execute(INITIALIZE_STANDING, tenant, namespace, character, faction, 11))
            .isEqualTo(1);
        var secondInsert =
            workers.submit(() ->
                contender.execute(INITIALIZE_STANDING, tenant, namespace, character, faction, 22));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        boolean blocked = false;
        while (System.nanoTime() < deadline && !secondInsert.isDone()) {
          blocked =
              dsl.fetchSingle("SELECT ? = ANY(pg_blocking_pids(?))", holderPid, waitingPid)
                  .get(0, Boolean.class);
          if (blocked) break;
          Thread.sleep(20);
        }
        assertThat(blocked).as("the second initialization waits on the first transaction").isTrue();

        first.commit();
        assertThat(secondInsert.get(15, TimeUnit.SECONDS)).isZero();
      } finally {
        first.rollback();
      }
    }
    assertThat(standing(tenant, namespace, character, faction)).isEqualTo(11);
    assertThat(dsl.fetchCount(DSL.table("social_faction_standings"))).isEqualTo(1);
  }

  @Test
  void standingIdentitySeparatesTenantsNamespacesCharactersAndFactions() {
    flyway(null).migrate();
    UUID tenant = UUID.randomUUID();
    UUID otherTenant = UUID.randomUUID();
    UUID namespace = UUID.randomUUID();
    UUID otherNamespace = UUID.randomUUID();
    UUID character = UUID.randomUUID();
    UUID otherCharacter = UUID.randomUUID();
    UUID faction = UUID.randomUUID();
    UUID otherFaction = UUID.randomUUID();

    insertFaction(tenant, faction);
    assertThatThrownBy(
            () -> dsl.execute(INSERT_STANDING, otherTenant, namespace, character, faction, 11))
        .isInstanceOfSatisfying(
            DataAccessException.class,
            failure -> assertThat(failure.sqlState()).isEqualTo("23503"));
    insertFaction(otherTenant, faction);
    insertFaction(tenant, otherFaction);

    dsl.execute(INSERT_STANDING, tenant, namespace, character, faction, 11);
    dsl.execute(INSERT_STANDING, otherTenant, namespace, character, faction, 22);
    dsl.execute(INSERT_STANDING, tenant, otherNamespace, character, faction, 33);
    dsl.execute(INSERT_STANDING, tenant, namespace, otherCharacter, faction, 44);
    dsl.execute(INSERT_STANDING, tenant, namespace, character, otherFaction, 55);

    assertThat(standing(tenant, namespace, character, faction)).isEqualTo(11);
    assertThat(standing(otherTenant, namespace, character, faction)).isEqualTo(22);
    assertThat(standing(tenant, otherNamespace, character, faction)).isEqualTo(33);
    assertThat(standing(tenant, namespace, otherCharacter, faction)).isEqualTo(44);
    assertThat(standing(tenant, namespace, character, otherFaction)).isEqualTo(55);
    assertThat(standing(otherTenant, otherNamespace, character, faction)).isNull();
    assertThatThrownBy(() -> dsl.execute(INSERT_STANDING, tenant, null, character, faction, 66))
        .isInstanceOfSatisfying(
            DataAccessException.class,
            failure -> assertThat(failure.sqlState()).isEqualTo("23502"));
  }

  @Test
  void storageUpgradeRetainsEarlierEpochsHistoryAndSnapshotAndSealsNewFamilies() {
    flyway("1006").migrate();
    var owner =
        new SocialRuntimeFamilyCatalogRepository(
            dsl, new DataSourceTransactionManager(source), schema, "test");
    Request oldRequest = new Request(UUID.randomUUID(), "test");
    var oldEvidence = owner.read(oldRequest);
    assertThat(oldEvidence.catalog().catalogEpoch()).isEqualTo(3);

    String epochsQuery =
        "SELECT to_jsonb(epoch)::text FROM social_runtime_family_catalog_epoch epoch"
            + " WHERE catalog_epoch <= 3 ORDER BY catalog_epoch";
    String historyQuery =
        "SELECT to_jsonb(history)::text FROM flyway_schema_history_social_groups_service history"
            + " WHERE version IS DISTINCT FROM '1007' ORDER BY installed_rank";
    String snapshotQuery =
        "SELECT to_jsonb(snapshot)::text FROM social_runtime_family_catalog_snapshot snapshot"
            + " WHERE read_request_id=?";
    List<String> previousEpochs = dsl.fetch(epochsQuery).getValues(0, String.class);
    List<String> history = dsl.fetch(historyQuery).getValues(0, String.class);
    String snapshot =
        dsl.fetchSingle(snapshotQuery, oldRequest.readRequestId()).get(0, String.class);

    Flyway current = flyway(null);
    current.migrate();
    current.validate();
    var evidence = owner.read(new Request(UUID.randomUUID(), "test"));
    assertThat(owner.readExact(evidence.request())).isEqualTo(evidence);
    assertThat(evidence.catalog().catalogEpoch()).isEqualTo(4);
    for (String table : List.of("social_factions", "social_faction_standings")) {
      assertThat(evidence.catalog().families())
          .anySatisfy(family -> {
            assertThat(family.familyId()).isEqualTo(table);
            assertThat(family.role()).isEqualTo(Role.SOCIAL_FACTION_STATE);
            assertThat(family.freshDisposition())
                .isEqualTo(FreshDisposition.SOCIAL_FACTION_STORAGE_ADOPTION_UNPROVEN);
            assertThat(family.targetOwner()).isEqualTo(TargetOwner.SOCIAL_GROUPS_SERVICE);
          });
      assertThat(dsl.fetchCount(DSL.table(table))).isZero();
    }
    assertThat(evidence.catalog().unimplementedContracts())
        .contains(ContractGap.SOCIAL_PLAYER_STANDING_OWNER);
    assertThatThrownBy(() -> owner.readExact(oldRequest))
        .isInstanceOf(SocialRuntimeFamilyCatalogRepository.CatalogConflictException.class);
    assertThatThrownBy(() -> owner.read(oldRequest))
        .isInstanceOf(SocialRuntimeFamilyCatalogRepository.CatalogConflictException.class);
    assertThat(dsl.fetch(epochsQuery).getValues(0, String.class)).isEqualTo(previousEpochs);
    assertThat(dsl.fetch(historyQuery).getValues(0, String.class)).isEqualTo(history);
    assertThat(dsl.fetchSingle(snapshotQuery, oldRequest.readRequestId()).get(0, String.class))
        .isEqualTo(snapshot);
  }

  @Test
  void storageUpgradeRefusesStalePreviousSealWithoutChangingRetainedEvidence() {
    flyway("1006").migrate();
    var owner =
        new SocialRuntimeFamilyCatalogRepository(
            dsl, new DataSourceTransactionManager(source), schema, "test");
    var request = new Request(UUID.randomUUID(), "test");
    assertThat(owner.read(request).catalog().catalogEpoch()).isEqualTo(3);
    String epochsSql =
        "SELECT to_jsonb(e)::text FROM social_runtime_family_catalog_epoch e ORDER BY catalog_epoch";
    String snapshotSql =
        "SELECT to_jsonb(s)::text FROM social_runtime_family_catalog_snapshot s"
            + " WHERE read_request_id=?";
    var epochs = dsl.fetch(epochsSql).getValues(0, String.class);
    String snapshot = dsl.fetchSingle(snapshotSql, request.readRequestId()).get(0, String.class);
    dsl.execute("ALTER TABLE chat_messages ADD COLUMN isolated_seal_drift_fixture TEXT");

    assertThatThrownBy(() -> flyway("1007").migrate())
        .hasStackTraceContaining("Exact previous Social catalog epoch required");
    assertThat(dsl.fetchSingle("SELECT to_regclass('social_factions')::text").get(0, String.class))
        .isNull();
    assertThat(
            dsl.fetchSingle("SELECT to_regclass('social_faction_standings')::text")
                .get(0, String.class))
        .isNull();
    assertThat(dsl.fetch(epochsSql).getValues(0, String.class)).isEqualTo(epochs);
    assertThat(dsl.fetchSingle(snapshotSql, request.readRequestId()).get(0, String.class))
        .isEqualTo(snapshot);
  }

  private void insertFaction(UUID tenant, UUID faction) {
    assertThat(
            dsl.execute(
                "INSERT INTO social_factions (tenant_id, faction_id) VALUES (?, ?)",
                tenant,
                faction))
        .isEqualTo(1);
  }

  private Integer standing(UUID tenant, UUID namespace, UUID character, UUID faction) {
    return dsl.fetchOptional(READ_STANDING, tenant, namespace, character, faction)
        .map(row -> row.get(0, Integer.class))
        .orElse(null);
  }
}
