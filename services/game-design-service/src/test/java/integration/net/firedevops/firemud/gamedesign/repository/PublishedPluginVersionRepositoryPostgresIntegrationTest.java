package integration.net.firedevops.firemud.gamedesign.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import net.firedevops.firemud.gamedesign.entity.PluginVersionStatusEvent;
import net.firedevops.firemud.gamedesign.entity.PublishedPluginVersion;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.repository.PluginVersionStatusEventRepository;
import net.firedevops.firemud.gamedesign.repository.PublishedPluginVersionRepository;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

/** An upload relies on the row that a first save returns, not only on later reads. */
class PublishedPluginVersionRepositoryPostgresIntegrationTest {
  private static final String SCHEMA = "plugin_version_round_trip";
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
  void returnsAndReadsBackASavedVersionAndItsStatusEvent() throws Exception {
    var source = POSTGRES.dataSource();
    Flyway.configure()
        .dataSource(source)
        .schemas(SCHEMA)
        .defaultSchema(SCHEMA)
        .table("flyway_schema_history_game_design_service")
        .placeholders(Map.of("serviceSchema", SCHEMA))
        .locations(
            "filesystem:" + Path.of("src/main/resources/db/migration").toAbsolutePath().normalize())
        .load()
        .migrate();
    try (var connection = source.getConnection()) {
      connection.setSchema(SCHEMA);
      var dsl = DSL.using(connection, SQLDialect.POSTGRES);

      var versions = new PublishedPluginVersionRepository(dsl);
      var version = version();
      var savedVersion = versions.save(version);
      assertThat(savedVersion.getId()).isNotNull();
      assertThat(savedVersion).usingRecursiveComparison().ignoringFields("id").isEqualTo(version);
      assertThat(
              versions.findByTenantIdAndPluginIdAndPluginVersionId(
                  "tenant-1", "plugin-1", "plugin-v1"))
          .get()
          .usingRecursiveComparison()
          .isEqualTo(savedVersion);

      var events = new PluginVersionStatusEventRepository(dsl);
      var event = event();
      var savedEvent = events.save(event);
      assertThat(savedEvent.getId()).isNotNull();
      assertThat(savedEvent).usingRecursiveComparison().ignoringFields("id").isEqualTo(event);
      assertThat(
              events.findEvents(
                  "tenant-1", "plugin-1", "plugin-v1", null, null, null, Pageable.unpaged()))
          .singleElement()
          .usingRecursiveComparison()
          .isEqualTo(savedEvent);
    }
  }

  private static PublishedPluginVersion version() {
    var version = new PublishedPluginVersion();
    version.setTenantId("tenant-1");
    version.setPluginId("plugin-1");
    version.setPluginVersionId("plugin-v1");
    version.setBaseVersionId(7L);
    version.setPublicationState(VersionLifecycleState.SIGNATURE_VERIFIED);
    version.setAbilitySchemaDigest("sha256:" + "b".repeat(64));
    version.setBundleDigest("bundle-1");
    version.setManifestSchemaVersion(1);
    version.setDistributionManifestHash("");
    version.setDistributionManifestPath("");
    version.setSignerKeyId("signer-1");
    version.setSignerRevoked(false);
    version.setComponentPolicyDecision("UNSPECIFIED");
    version.setNotes("notes");
    version.setStatusReason("");
    version.setLastChangedAt(LocalDateTime.of(2024, 3, 11, 12, 30, 0, 123_456_000));
    return version;
  }

  private static PluginVersionStatusEvent event() {
    var event = new PluginVersionStatusEvent();
    event.setEventId("event-1");
    event.setTenantId("tenant-1");
    event.setPluginId("plugin-1");
    event.setPluginVersionId("plugin-v1");
    event.setPreviousPublicationState(VersionLifecycleState.SIGNATURE_VERIFIED);
    event.setNewPublicationState(VersionLifecycleState.PUBLISHED);
    event.setStatusReason("status_changed");
    event.setObservedAt(Instant.parse("2024-03-11T12:30:00.123456Z"));
    return event;
  }
}
