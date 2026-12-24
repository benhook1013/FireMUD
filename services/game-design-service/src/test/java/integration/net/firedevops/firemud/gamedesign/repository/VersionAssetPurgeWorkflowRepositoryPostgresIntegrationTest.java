package integration.net.firedevops.firemud.gamedesign.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.TimeZone;
import net.firedevops.firemud.gamedesign.entity.VersionAssetPurgeWorkflow;
import net.firedevops.firemud.gamedesign.model.VersionAssetPurgeWorkflowStatus;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPurgeWorkflowRepository;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class VersionAssetPurgeWorkflowRepositoryPostgresIntegrationTest {
  private static final String SCHEMA = "purge_workflow_timestamp";
  private static final GameDesignPostgresIntegrationFixture postgres =
      new GameDesignPostgresIntegrationFixture();

  @BeforeAll
  static void startPostgres() {
    postgres.start();
    Flyway.configure()
        .dataSource(postgres.dataSource())
        .schemas(SCHEMA)
        .defaultSchema(SCHEMA)
        .table("flyway_schema_history_game_design_service")
        .placeholders(Map.of("serviceSchema", SCHEMA))
        .locations(
            "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize())
        .target(MigrationVersion.fromVersion("12"))
        .load()
        .migrate();
  }

  @AfterAll
  static void stopPostgres() {
    postgres.stop();
  }

  @ParameterizedTest
  @ValueSource(ints = {10, 11})
  @ResourceLock(Resources.TIME_ZONE)
  void roundTripsSuppliedWallTimeAcrossJvmTimeZones(int day) throws SQLException {
    // March 10 at 02:30 lies in the LA DST gap; March 11 is the ordinary control.
    var requestedAt = LocalDateTime.of(2024, 3, day, 2, 30, 0, 123_456_000);
    String workflowId = "timestamp-purge-" + day;
    var updatedAt = requestedAt.plusMinutes(2);
    var completedAt = requestedAt.plusMinutes(5);

    TimeZone original = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
      var workflow = new VersionAssetPurgeWorkflow();
      workflow.setTenantId("timestamp-tenant");
      workflow.setVersionId(7L);
      workflow.setPurgeWorkflowId(workflowId);
      workflow.setWorkflowStatus(VersionAssetPurgeWorkflowStatus.IN_PROGRESS);
      workflow.setStartedFromStateEpoch(1L);
      workflow.setRequestedAt(requestedAt);
      workflow.setUpdatedAt(updatedAt);

      Long rowId;
      try (var connection = connection()) {
        var repository =
            new VersionAssetPurgeWorkflowRepository(DSL.using(connection, SQLDialect.POSTGRES));
        var inserted = repository.save(workflow);
        rowId = inserted.getId();
        assertThat(rowId).isPositive();
        assertTimes(inserted, requestedAt, updatedAt, null);
        assertDatabaseTimes(connection, rowId, requestedAt, updatedAt, null);
      }

      TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
      try (var connection = connection()) {
        var repository =
            new VersionAssetPurgeWorkflowRepository(DSL.using(connection, SQLDialect.POSTGRES));
        var reloaded = read(repository, workflowId);
        assertThat(reloaded.getId()).isEqualTo(rowId);
        assertTimes(reloaded, requestedAt, updatedAt, null);
        reloaded.setWorkflowStatus(VersionAssetPurgeWorkflowStatus.SUCCEEDED);
        reloaded.setUpdatedAt(completedAt);
        reloaded.setCompletedAt(completedAt);
        assertTimes(repository.save(reloaded), requestedAt, completedAt, completedAt);
        assertDatabaseTimes(connection, rowId, requestedAt, completedAt, completedAt);
      }

      TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
      try (var connection = connection()) {
        var repository =
            new VersionAssetPurgeWorkflowRepository(DSL.using(connection, SQLDialect.POSTGRES));
        var reloaded = read(repository, workflowId);
        assertThat(reloaded.getId()).isEqualTo(rowId);
        assertThat(reloaded.getWorkflowStatus())
            .isEqualTo(VersionAssetPurgeWorkflowStatus.SUCCEEDED);
        assertTimes(reloaded, requestedAt, completedAt, completedAt);
        assertDatabaseTimes(connection, rowId, requestedAt, completedAt, completedAt);
      }
    } finally {
      TimeZone.setDefault(original);
    }
  }

  private static Connection connection() throws SQLException {
    var connection = postgres.dataSource().getConnection();
    try {
      connection.setSchema(SCHEMA);
      try (var statement = connection.createStatement()) {
        statement.execute("SET TIME ZONE 'Pacific/Auckland'");
      }
      return connection;
    } catch (SQLException | RuntimeException failure) {
      connection.close();
      throw failure;
    }
  }

  private static VersionAssetPurgeWorkflow read(
      VersionAssetPurgeWorkflowRepository repository, String workflowId) {
    return repository
        .findByTenantIdAndVersionIdAndPurgeWorkflowId("timestamp-tenant", 7L, workflowId)
        .orElseThrow();
  }

  private static void assertTimes(
      VersionAssetPurgeWorkflow workflow,
      LocalDateTime requestedAt,
      LocalDateTime updatedAt,
      LocalDateTime completedAt) {
    assertThat(workflow.getRequestedAt()).isEqualTo(requestedAt);
    assertThat(workflow.getUpdatedAt()).isEqualTo(updatedAt);
    assertThat(workflow.getCompletedAt()).isEqualTo(completedAt);
  }

  private static void assertDatabaseTimes(
      Connection connection,
      long id,
      LocalDateTime requestedAt,
      LocalDateTime updatedAt,
      LocalDateTime completedAt)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(
            "SELECT requested_at, updated_at, completed_at FROM version_asset_purge_workflow WHERE id = ?")) {
      statement.setLong(1, id);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        assertThat(result.getObject(1, LocalDateTime.class)).isEqualTo(requestedAt);
        assertThat(result.getObject(2, LocalDateTime.class)).isEqualTo(updatedAt);
        assertThat(result.getObject(3, LocalDateTime.class)).isEqualTo(completedAt);
        assertThat(result.next()).isFalse();
      }
    }
  }
}
