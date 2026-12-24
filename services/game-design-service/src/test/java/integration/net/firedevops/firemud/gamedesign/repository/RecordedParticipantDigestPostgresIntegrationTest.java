package integration.net.firedevops.firemud.gamedesign.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.TimeZone;
import net.firedevops.firemud.gamedesign.entity.RecordedParticipantDigest;
import net.firedevops.firemud.gamedesign.model.PublishParticipantKey;
import net.firedevops.firemud.gamedesign.model.PublishType;
import net.firedevops.firemud.gamedesign.repository.RecordedParticipantDigestRepository;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Isolated("Changes the JVM default time zone")
class RecordedParticipantDigestPostgresIntegrationTest {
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

  @ParameterizedTest
  @ValueSource(ints = {10, 11})
  void explicitTimestampsRoundTripAcrossDifferentJvmAndDatabaseZones(int day) throws Exception {
    String schema = "game_design_recorded_digest_" + day;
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

    TimeZone saved = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
    try (Connection connection = source.getConnection()) {
      connection.setSchema(schema);
      var dsl = DSL.using(connection, SQLDialect.POSTGRES);
      dsl.execute("SET TIME ZONE 'Asia/Tokyo'");
      assertThat(dsl.fetchSingle("SHOW TIME ZONE").get(0, String.class)).isEqualTo("Asia/Tokyo");
      var repository = new RecordedParticipantDigestRepository(dsl);

      // March 10 at 02:30 lies in the LA DST gap; March 11 is the ordinary control.
      LocalDateTime initial = LocalDateTime.of(2024, 3, day, 2, 30, 0, 123456000);
      LocalDateTime verified = initial.plusMinutes(10);
      RecordedParticipantDigest row = newDigest("explicit");
      row.setRecordedAt(initial);
      row.setLastVerifiedAt(verified);
      RecordedParticipantDigest inserted = repository.save(row);
      assertThat(inserted.getId()).isNotNull();
      assertTimes(inserted, initial, verified);
      assertTimes(read(repository, "explicit"), initial, verified);
      assertStoredTimes(connection, inserted.getId(), initial, verified);

      LocalDateTime later = initial.plusDays(1);
      inserted.setLastVerifiedPublishWorkflowId("verify-2");
      inserted.setLastVerifiedAt(later);
      RecordedParticipantDigest updated = repository.save(inserted);
      assertThat(updated.getId()).isEqualTo(inserted.getId());
      assertThat(updated.getRecordedFromPublishWorkflowId()).isEqualTo("record-1");
      assertThat(updated.getLastVerifiedPublishWorkflowId()).isEqualTo("verify-2");
      assertTimes(updated, initial, later);
      assertTimes(read(repository, "explicit"), initial, later);
      assertStoredTimes(connection, updated.getId(), initial, later);
    } finally {
      TimeZone.setDefault(saved);
    }
  }

  private static RecordedParticipantDigest newDigest(String commit) {
    RecordedParticipantDigest digest = new RecordedParticipantDigest();
    digest.setTenantId("tenant-1");
    digest.setPublishType(PublishType.FULL_VERSION);
    digest.setParticipantKey(PublishParticipantKey.GAME_DESIGN_CONTROL_PLANE);
    digest.setScopeValue("7");
    digest.setAppliedCommitId(commit);
    digest.setContentDigest("digest-1");
    digest.setDigestSchemaVersion(1);
    digest.setRecordedFromPublishWorkflowId("record-1");
    digest.setLastVerifiedPublishWorkflowId("record-1");
    return digest;
  }

  private static RecordedParticipantDigest read(
      RecordedParticipantDigestRepository repository, String commit) {
    return repository
        .findByTenantIdAndPublishTypeAndParticipantKeyAndAppliedCommitId(
            "tenant-1",
            PublishType.FULL_VERSION,
            PublishParticipantKey.GAME_DESIGN_CONTROL_PLANE,
            null,
            "7",
            commit)
        .orElseThrow();
  }

  private static void assertTimes(
      RecordedParticipantDigest row, LocalDateTime recorded, LocalDateTime verified) {
    assertThat(row.getRecordedAt()).isEqualTo(recorded);
    assertThat(row.getLastVerifiedAt()).isEqualTo(verified);
    assertThat(row.getContentDigest()).isEqualTo("digest-1");
    assertThat(row.getDigestSchemaVersion()).isEqualTo(1);
  }

  private static void assertStoredTimes(
      Connection connection, Long id, LocalDateTime recorded, LocalDateTime verified)
      throws Exception {
    try (var statement =
        connection.prepareStatement(
            "SELECT recorded_at, last_verified_at, content_digest, digest_schema_version FROM"
                + " publish_recorded_participant_digest WHERE id = ?")) {
      statement.setLong(1, id);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        assertThat(result.getObject(1, LocalDateTime.class)).isEqualTo(recorded);
        assertThat(result.getObject(2, LocalDateTime.class)).isEqualTo(verified);
        assertThat(result.getString(3)).isEqualTo("digest-1");
        assertThat(result.getInt(4)).isEqualTo(1);
        assertThat(result.next()).isFalse();
      }
    }
  }
}
