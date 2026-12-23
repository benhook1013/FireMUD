package integration.net.firedevops.firemud.gamedesign.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.gamedesign.entity.PublishAttemptParticipantDigest;
import net.firedevops.firemud.gamedesign.model.PublishParticipantKey;
import net.firedevops.firemud.gamedesign.repository.PublishAttemptParticipantDigestRepository;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Real PostgreSQL timestamp-without-time-zone round trips with explicit supplied values. */
class PublishAttemptParticipantDigestRepositoryPostgresIntegrationTest {
  private static final GameDesignPostgresIntegrationFixture POSTGRES =
      new GameDesignPostgresIntegrationFixture();

  @BeforeAll
  static void startPostgres() {
    POSTGRES.start();
  }

  @AfterAll
  static void stopPostgres() {
    POSTGRES.stop();
  }

  @Test
  void preservesExplicitStoredTimestampOnInsertAndUpdate() throws Exception {
    String schema = "participant_observation_" + UUID.randomUUID().toString().replace("-", "");
    var source = POSTGRES.dataSource();
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .table("flyway_schema_history_game_design_service")
        .placeholders(Map.of("serviceSchema", schema))
        .locations(
            "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize())
        .load()
        .migrate();

    try (var connection = source.getConnection()) {
      connection.setSchema(schema);
      var dsl = DSL.using(connection, SQLDialect.POSTGRES);
      long attempt =
          dsl.fetchSingle(
                  """
                  INSERT INTO publish_attempt
                    (tenant_id,publish_workflow_id,publish_type,status,version_number)
                  VALUES ('test-tenant','timestamp-proof','FULL_VERSION','PENDING',1)
                  RETURNING id
                  """)
              .get(0, Long.class);
      var repository = new PublishAttemptParticipantDigestRepository(dsl);
      var digest = new PublishAttemptParticipantDigest();
      digest.setPublishAttemptId(attempt);
      digest.setParticipantKey(PublishParticipantKey.WORLD_MANAGEMENT);
      digest.setScopeValue("timestamp-proof");

      LocalDateTime explicit = LocalDateTime.of(2024, 3, 11, 12, 30, 0, 123_456_000);
      digest.setObservedAt(explicit);
      var stored = repository.save(digest);
      assertThat(stored.getObservedAt()).isEqualTo(explicit);
      assertThat(
              dsl.fetchSingle(
                      "SELECT to_char(observed_at,'YYYY-MM-DD HH24:MI:SS.US') "
                          + "FROM publish_attempt_participant_digest WHERE id = ?",
                      stored.getId())
                  .get(0, String.class))
          .isEqualTo("2024-03-11 12:30:00.123456");

      try (var statement =
          connection.prepareStatement(
              "SELECT observed_at FROM publish_attempt_participant_digest WHERE id = ?")) {
        statement.setLong(1, stored.getId());
        try (var rows = statement.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getObject(1, LocalDateTime.class)).isEqualTo(explicit);
        }
      }

      LocalDateTime changed = LocalDateTime.of(2024, 3, 12, 13, 45, 0, 654_321_000);
      stored.setObservedAt(changed);
      repository.save(stored);
      try (var statement =
          connection.prepareStatement(
              "SELECT observed_at FROM publish_attempt_participant_digest WHERE id = ?")) {
        statement.setLong(1, stored.getId());
        try (var rows = statement.executeQuery()) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getObject(1, LocalDateTime.class)).isEqualTo(changed);
        }
      }
    }
  }
}
