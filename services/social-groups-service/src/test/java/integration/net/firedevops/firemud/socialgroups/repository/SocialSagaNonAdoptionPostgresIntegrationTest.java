package integration.net.firedevops.firemud.socialgroups.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.ContractGap;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.Evidence;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.FactKind;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.FreshDisposition;
import net.firedevops.firemud.common.social.SocialRuntimeFamilyCatalog.Request;
import net.firedevops.firemud.socialgroups.runtimecatalog.SocialRuntimeFamilyCatalogRepository;
import net.firedevops.firemud.socialgroups.runtimecatalog.SocialRuntimeFamilyCatalogRepository.CatalogConflictException;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Physical PostgreSQL proof for Social's explicit Saga non-adoption boundary. */
@Testcontainers(disabledWithoutDocker = false)
@SuppressWarnings("resource")
class SocialSagaNonAdoptionPostgresIntegrationTest {
  private static final String HISTORY = "flyway_schema_history_social_saga_non_adopter";
  private static final String BASELINE_SCRIPT = "B1007__social_non_adopter_baseline.sql";
  private static final String NAMESPACE = "test";

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void freshInstallUsesNativeBaselineAndDoesNotCreateSagaTablesOrAdopterGap() throws Exception {
    try (Fixture f = fixture()) {
      Flyway flyway = flyway(f.source, f.schema, HISTORY, null);
      flyway.migrate();
      flyway.validate();

      assertBaselineMarker(f.dsl, f.schema, HISTORY);
      assertThat(f.exists("saga_instance")).isFalse();
      assertThat(f.exists("saga_step")).isFalse();
      assertThat(
              f.dsl.fetchSingle(
                  "SELECT catalog_epoch FROM "
                      + f.qualified("social_runtime_family_catalog_epoch")))
          .extracting(record -> record.get(0, Long.class))
          .isEqualTo(1L);

      Evidence evidence = f.owner().read(request());
      assertThat(evidence.catalog().families())
          .noneMatch(family ->
              family.relation().equals("saga_instance") || family.relation().equals("saga_step"));
      assertThat(evidence.catalog().unimplementedContracts())
          .doesNotContain(ContractGap.SOCIAL_SAGA_ADOPTER_CLASSIFICATION);
      assertThat(evidence.catalog().schemaFacts())
          .anySatisfy(fact -> {
            assertThat(fact.kind()).isEqualTo(FactKind.MIGRATION);
            assertThat(fact.identity()).isEqualTo("catalog-installation:1007");
          });
      assertThat(
              f.dsl.fetchSingle(
                  "SELECT type FROM "
                      + f.qualified(HISTORY)
                      + " WHERE version='1007' AND script=? AND success",
                  BASELINE_SCRIPT))
          .extracting(record -> record.get(0, String.class))
          .isEqualTo("SQL_BASELINE");
      assertThat(f.owner().readExact(evidence.request())).isEqualTo(evidence);

      List<String> history = f.migrationHistory();
      withRestoredFixture(
          f,
          restored -> {
            assertThat(restored.migrationHistory()).isEqualTo(history);
            assertThat(restored.exists("saga_instance")).isFalse();
            assertThat(restored.exists("saga_step")).isFalse();
            assertThat(restored.owner().readExact(evidence.request())).isEqualTo(evidence);
          });
      f.dsl.execute("UPDATE " + f.qualified(HISTORY) + " SET success = false WHERE version='1007'");
      assertThatThrownBy(() -> f.owner().readExact(evidence.request()))
          .isInstanceOf(CatalogConflictException.class)
          .hasMessageContaining("No durable Social catalog epoch");
    }
  }

  @Test
  void retainedVersionedInstallKeepsSagaWorkHistoryAndCatalogReceiptAcrossUpgrade()
      throws Exception {
    try (Fixture f = fixture()) {
      Flyway versioned = flyway(f.source, f.schema, HISTORY, "1006");
      versioned.migrate();
      assertThat(f.exists("saga_instance")).isTrue();
      assertThat(f.exists("saga_step")).isTrue();

      long sagaId =
          f.dsl
              .fetchSingle(
                  "INSERT INTO "
                      + f.qualified("saga_instance")
                      + " (saga_name,state) VALUES ('social-retained-fixture','IN_PROGRESS') RETURNING id")
              .get(0, Long.class);
      long stepId =
          f.dsl
              .fetchSingle(
                  "INSERT INTO "
                      + f.qualified("saga_step")
                      + " (instance_id,name,status,attempt) VALUES (?, 'guild-membership', 'STARTED', 1) RETURNING id",
                  sagaId)
              .get(0, Long.class);
      List<String> historyBefore = f.migrationHistory();
      Evidence retainedReceipt = f.owner().read(request());
      assertThat(retainedReceipt.catalog().families())
          .anySatisfy(family -> {
            assertThat(family.relation()).isEqualTo("saga_instance");
            assertThat(family.freshDisposition())
                .isEqualTo(FreshDisposition.SAGA_ADOPTER_UNRESOLVED);
          });
      assertThat(retainedReceipt.catalog().unimplementedContracts())
          .contains(ContractGap.SOCIAL_SAGA_ADOPTER_CLASSIFICATION);

      Flyway latest = flyway(f.source, f.schema, HISTORY, null);
      latest.migrate();
      latest.validate();

      assertThat(f.migrationHistory()).isEqualTo(historyBefore);
      assertThat(f.count("saga_instance")).isEqualTo(1);
      assertThat(f.count("saga_step")).isEqualTo(1);
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT state FROM " + f.qualified("saga_instance") + " WHERE id=?", sagaId)
                  .get(0, String.class))
          .isEqualTo("IN_PROGRESS");
      assertThat(
              f.dsl
                  .fetchSingle(
                      "SELECT status FROM " + f.qualified("saga_step") + " WHERE id=?", stepId)
                  .get(0, String.class))
          .isEqualTo("STARTED");
      assertThat(f.owner().readExact(retainedReceipt.request())).isEqualTo(retainedReceipt);
      assertThat(f.owner().read(retainedReceipt.request())).isEqualTo(retainedReceipt);
    }
  }

  @Test
  void retainedRestoreRecoversExactCatalogOnlyForTheFourKnownCheckDefinitions() throws Exception {
    try (Fixture f = fixture()) {
      flyway(f.source, f.schema, HISTORY, "1006").migrate();
      long sagaId =
          f.dsl
              .fetchSingle(
                  "INSERT INTO "
                      + f.qualified("saga_instance")
                      + " (saga_name,state) VALUES ('social-restore-fixture','IN_PROGRESS') RETURNING id")
              .get(0, Long.class);
      long stepId =
          f.dsl
              .fetchSingle(
                  "INSERT INTO "
                      + f.qualified("saga_step")
                      + " (instance_id,name,status,attempt) VALUES (?, 'restore-step', 'STARTED', 2) RETURNING id",
                  sagaId)
              .get(0, Long.class);
      Evidence receipt = f.owner().read(request());
      List<String> histories = f.migrationHistory();
      byte[] sealedEpoch = f.catalogEpochBytes();
      byte[] sealedReceipt = f.catalogSnapshotBytes();

      String repair =
          Files.readString(
              repositoryRoot()
                  .resolve(
                      "services/social-groups-service/src/main/resources/db/social-retained-recovery/"
                          + "restore-v1006-catalog-checks.sql"));
      withRestoredFixture(
          f,
          restored -> {
            assertThat(restored.migrationHistory()).isEqualTo(histories);
            assertThat(
                    restored
                        .dsl
                        .fetchSingle(
                            "SELECT state FROM "
                                + restored.qualified("saga_instance")
                                + " WHERE id=?",
                            sagaId)
                        .get(0, String.class))
                .isEqualTo("IN_PROGRESS");
            assertThat(
                    restored
                        .dsl
                        .fetchSingle(
                            "SELECT status FROM " + restored.qualified("saga_step") + " WHERE id=?",
                            stepId)
                        .get(0, String.class))
                .isEqualTo("STARTED");
            assertThat(restored.catalogEpochBytes()).isEqualTo(sealedEpoch);
            assertThat(restored.catalogSnapshotBytes()).isEqualTo(sealedReceipt);
            assertThatThrownBy(() -> restored.owner().readExact(receipt.request()))
                .isInstanceOf(CatalogConflictException.class)
                .hasMessageContaining("schema/classification drift");
            String sagaTable = restored.qualified("saga_instance");
            restored.dsl.execute(
                "ALTER TABLE "
                    + sagaTable
                    + " ADD CONSTRAINT unrelated_restore_change CHECK (id > 0)");
            assertThatThrownBy(() -> restored.dsl.execute(repair))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("drift exceeds the four qualified CHECK definitions");
            assertThatThrownBy(() -> restored.owner().readExact(receipt.request()))
                .isInstanceOf(CatalogConflictException.class)
                .hasMessageContaining("schema/classification drift");
            restored.dsl.execute(
                "ALTER TABLE " + sagaTable + " DROP CONSTRAINT unrelated_restore_change");

            restored.dsl.execute(repair);
            flyway(restored.source, restored.schema, HISTORY, null).validate();
            assertThat(restored.migrationHistory()).isEqualTo(histories);
            assertThat(restored.catalogEpochBytes()).isEqualTo(sealedEpoch);
            assertThat(restored.catalogSnapshotBytes()).isEqualTo(sealedReceipt);
            assertThat(restored.owner().readExact(receipt.request())).isEqualTo(receipt);
            assertThat(restored.owner().read(receipt.request())).isEqualTo(receipt);

            restored.dsl.execute(repair);
            assertThat(restored.owner().readExact(receipt.request())).isEqualTo(receipt);
          });
    }
  }

  private static void withRestoredFixture(Fixture original, Consumer<Fixture> assertions)
      throws Exception {
    String database = "social_restore_" + UUID.randomUUID().toString().replace("-", "");
    String dump = "/tmp/social-saga-" + UUID.randomUUID() + ".sql";
    String user = "--username=" + postgres.getUsername();
    try {
      assertExecSuccess(
          postgres.execInContainer(
              "pg_dump",
              user,
              "--format=plain",
              "--schema=" + original.schema,
              "--file=" + dump,
              postgres.getDatabaseName()));
      assertExecSuccess(postgres.execInContainer("createdb", user, database));
      assertExecSuccess(
          postgres.execInContainer(
              "psql",
              user,
              "--no-psqlrc",
              "--set=ON_ERROR_STOP=1",
              "--dbname=" + database,
              "--file=" + dump));
      DriverManagerDataSource source = dataSource(urlForDatabase(database), original.schema);
      DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
      flyway(source, original.schema, HISTORY, null).validate();
      assertions.accept(new Fixture(original.schema, source, dsl));
    } finally {
      postgres.execInContainer("rm", "-f", dump);
      postgres.execInContainer("dropdb", user, "--if-exists", database);
    }
  }

  private static void assertBaselineMarker(DSLContext dsl, String schema, String history) {
    assertThat(
            dsl.fetchSingle(
                "SELECT version,type,script,success FROM "
                    + schema
                    + "."
                    + history
                    + " WHERE version='1007'"))
        .satisfies(row -> {
          assertThat(row.get("type", String.class)).isEqualTo("SQL_BASELINE");
          assertThat(row.get("script", String.class)).isEqualTo(BASELINE_SCRIPT);
          assertThat(row.get("success", Boolean.class)).isTrue();
        });
  }

  private static void assertExecSuccess(ExecResult result) {
    assertThat(result.getExitCode())
        .withFailMessage("PostgreSQL dump/restore command failed: %s", result.getStderr())
        .isZero();
  }

  private static Request request() {
    return new Request(UUID.randomUUID(), NAMESPACE);
  }

  private static Fixture fixture() {
    String schema = "social_non_adopter_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource source = dataSource(postgres.getJdbcUrl(), schema);
    DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(source), SQLDialect.POSTGRES);
    return new Fixture(schema, source, dsl);
  }

  private static DriverManagerDataSource dataSource(String url, String schema) {
    DriverManagerDataSource source =
        new DriverManagerDataSource(url, postgres.getUsername(), postgres.getPassword());
    source.setSchema(schema);
    return source;
  }

  private static Flyway flyway(
      DriverManagerDataSource source, String schema, String history, String target) {
    Path root = repositoryRoot();
    Path socialMigrations = root.resolve("services/social-groups-service/src/main/resources/db");
    String versions = "filesystem:" + socialMigrations.resolve("migration");
    String sharedSaga =
        "filesystem:" + root.resolve("services/common-saga/src/main/resources/db/migration/saga");
    var configuration =
        Flyway.configure()
            .dataSource(source)
            .schemas(schema)
            .defaultSchema(schema)
            .table(history)
            .placeholders(Map.of("serviceSchema", schema));
    if (target == null) {
      configuration.locations(
          versions, sharedSaga, "filesystem:" + socialMigrations.resolve("social-fresh-baseline"));
    } else {
      // Seed a retained database with the original migration locations.
      configuration.locations(versions, sharedSaga).target(target);
    }
    return configuration.load();
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null) {
      if (Files.exists(current.resolve("settings.gradle.kts"))) return current;
      current = current.getParent();
    }
    throw new IllegalStateException("Unable to locate repository filesystem migrations");
  }

  private static String urlForDatabase(String database) {
    String url = postgres.getJdbcUrl();
    return url.substring(0, url.lastIndexOf('/') + 1) + database;
  }

  private static final class Fixture implements AutoCloseable {
    private final String schema;
    private final DriverManagerDataSource source;
    private final DSLContext dsl;

    private byte[] catalogEpochBytes() {
      return dsl.fetchSingle(
              "SELECT catalog_bytes FROM "
                  + qualified("social_runtime_family_catalog_epoch")
                  + " ORDER BY catalog_epoch DESC LIMIT 1")
          .get(0, byte[].class);
    }

    private byte[] catalogSnapshotBytes() {
      return dsl.fetchSingle(
              "SELECT evidence_bytes FROM " + qualified("social_runtime_family_catalog_snapshot"))
          .get(0, byte[].class);
    }

    private Fixture(String schema, DriverManagerDataSource source, DSLContext dsl) {
      this.schema = schema;
      this.source = source;
      this.dsl = dsl;
    }

    private SocialRuntimeFamilyCatalogRepository owner() {
      return new SocialRuntimeFamilyCatalogRepository(
          dsl, new DataSourceTransactionManager(source), schema, NAMESPACE);
    }

    private String qualified(String table) {
      return schema + "." + table;
    }

    private boolean exists(String table) {
      return dsl.fetchSingle("SELECT to_regclass(?) IS NOT NULL", qualified(table))
          .get(0, Boolean.class);
    }

    private long count(String table) {
      return dsl.fetchSingle("SELECT count(*) FROM " + qualified(table)).get(0, Long.class);
    }

    private List<String> migrationHistory() {
      return dsl.fetch(
              "SELECT row_to_json(h)::text FROM "
                  + qualified(HISTORY)
                  + " h ORDER BY installed_rank")
          .getValues(0, String.class);
    }

    @Override
    public void close() {
      dsl.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }
}
