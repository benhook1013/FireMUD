package net.firedevops.firemud.entitymanagement.runtimecatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import javax.sql.DataSource;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class InstalledFixedDemoEntityObserverPostgresIntegrationTest {
  private static final String SESSION =
      "SELECT pg_backend_pid() || ' ' || current_user || ' ' || current_schema()";

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Test
  void readsShareOneSessionAndABrokenSessionFailsInsteadOfAnswering() throws SQLException {
    var owner =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    execute(owner, "CREATE ROLE entity_reader LOGIN PASSWORD 'reader-only'");
    execute(owner, "CREATE SCHEMA entity_reads");
    execute(owner, "GRANT USAGE ON SCHEMA entity_reads TO entity_reader");

    try (var reads =
        InstalledFixedDemoEntityObserver.readPool(
            postgres.getJdbcUrl(), "entity_reader", "reader-only", "entity_reads")) {
      String first = read(reads, SESSION);
      assertThat(first).endsWith(" entity_reader entity_reads");
      assertThat(read(reads, SESSION)).isEqualTo(first);

      execute(owner, "ALTER ROLE entity_reader NOLOGIN");
      execute(
          owner,
          "SELECT pg_terminate_backend(pid, 5000) FROM pg_stat_activity"
              + " WHERE usename = 'entity_reader'");
      assertThatThrownBy(() -> read(reads, SESSION)).isInstanceOf(SQLException.class);
      assertThatThrownBy(() -> read(reads, SESSION)).isInstanceOf(SQLException.class);

      execute(owner, "ALTER ROLE entity_reader LOGIN");
      assertThat(read(reads, SESSION)).endsWith(" entity_reader entity_reads").isNotEqualTo(first);
    }
  }

  private static void execute(DataSource source, String sql) throws SQLException {
    try (var connection = source.getConnection();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static String read(DataSource source, String sql) throws SQLException {
    try (var connection = source.getConnection();
        var statement = connection.createStatement();
        var row = statement.executeQuery(sql)) {
      assertThat(row.next()).isTrue();
      return row.getString(1);
    }
  }
}
