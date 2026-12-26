package integration.net.firedevops.firemud.gamedesign.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldReleaseAttestationEvidence;
import net.firedevops.firemud.common.world.WorldPublishedStartLocationEvidence;
import net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto;
import net.firedevops.firemud.gamedesign.service.impl.PublishedWorldSelectorFixtures;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

/** A selected release written straight to PostgreSQL is refused without its publication attempt. */
class PublishedWorldSelectorSchemaMigrationIntegrationTest {
  private static final String FLYWAY_TABLE = "flyway_schema_history_game_design_service";
  private static final int SELECTOR_SCHEMA_VERSION =
      AuthoredWorldReleaseAttestationEvidence.SELECTOR_SCHEMA_VERSION;
  private static final String MANIFEST_HASH = "sha256:" + "a".repeat(64);

  private final GameDesignPostgresIntegrationFixture postgres =
      new GameDesignPostgresIntegrationFixture();
  private final ObjectMapper objectMapper = new ObjectMapper();

  @BeforeEach
  void startPostgres() {
    postgres.start();
  }

  @AfterEach
  void stopPostgres() {
    postgres.stop();
  }

  @Test
  void aSchemaValidSelectedReleaseStillNeedsItsPublicationAttempt() throws Exception {
    String schema = newSchema("fresh");
    DriverManagerDataSource dataSource = dataSource(schema);
    migrate(dataSource, schema);
    JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    PersistedTarget target = persistTarget(jdbc, 1);
    WorldPublishedStartLocationEvidence targetEvidence = evidence(target);
    assertThatThrownBy(() ->
            insertRelease(
                jdbc, target, targetEvidence, selectedV2Participants(target, targetEvidence)))
        .rootCause()
        .isInstanceOf(PSQLException.class)
        .satisfies(cause -> assertThat(((PSQLException) cause).getSQLState()).isEqualTo("P0002"));
    assertThat(releaseCount(jdbc, target.versionId())).isEqualTo(0L);
  }

  private DriverManagerDataSource dataSource(String schema) {
    DriverManagerDataSource dataSource = postgres.dataSource();
    dataSource.setSchema(schema);
    return dataSource;
  }

  private String newSchema(String suffix) {
    return "selected_v2_" + suffix + "_" + UUID.randomUUID().toString().replace("-", "");
  }

  private void migrate(DriverManagerDataSource dataSource, String schema) {
    var configuration =
        Flyway.configure()
            .dataSource(dataSource)
            .schemas(schema)
            .defaultSchema(schema)
            .table(FLYWAY_TABLE)
            .placeholders(Map.of("serviceSchema", schema))
            .locations(
                "filesystem:"
                    + java.nio.file.Path.of("src/main/resources/db/migration")
                        .toAbsolutePath()
                        .normalize());
    configuration.load().migrate();
  }

  private PersistedTarget persistTarget(JdbcTemplate jdbc, int versionNumber) {
    String tenantKey = "selector-" + UUID.randomUUID().toString().substring(0, 8);
    Map<String, Object> game =
        jdbc.queryForMap(
            "INSERT INTO game (tenant_id, name, description) VALUES (?, ?, ?) "
                + "RETURNING id, canonical_tenant_id, tenant_identity_provenance_kind",
            tenantKey,
            "Selector schema test " + versionNumber,
            "Persisted source for selected release evidence");
    long gameId = ((Number) game.get("id")).longValue();
    UUID canonicalTenantId = (UUID) game.get("canonical_tenant_id");
    String provenanceKind = (String) game.get("tenant_identity_provenance_kind");
    UUID canonicalVersionId = UUID.randomUUID();
    long versionId =
        Objects.requireNonNull(
                jdbc.queryForObject(
                    "INSERT INTO version (tenant_id, version_number, canonical_version_id, "
                        + "canonical_tenant_id, identity_source_game_row_id, identity_source_game_tenant_key, "
                        + "identity_source_provenance_kind) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                    Long.class,
                    tenantKey,
                    versionNumber,
                    canonicalVersionId,
                    canonicalTenantId,
                    gameId,
                    tenantKey,
                    provenanceKind),
                "Expected inserted version row ID")
            .longValue();
    return new PersistedTarget(
        tenantKey,
        gameId,
        canonicalTenantId,
        canonicalVersionId,
        versionId,
        versionNumber,
        provenanceKind);
  }

  private WorldPublishedStartLocationEvidence evidence(PersistedTarget target) throws Exception {
    return PublishedWorldSelectorFixtures.evidence(target.proof());
  }

  private List<PublishParticipantDigestDto> selectedV2Participants(
      PersistedTarget target, WorldPublishedStartLocationEvidence evidence) {
    return PublishedWorldSelectorFixtures.participants(
        target.versionId(), evidence, SELECTOR_SCHEMA_VERSION);
  }

  private long insertRelease(
      JdbcTemplate jdbc,
      PersistedTarget target,
      WorldPublishedStartLocationEvidence evidence,
      List<PublishParticipantDigestDto> participants)
      throws Exception {
    String participantJson = objectMapper.writeValueAsString(participants);
    String evidenceJson = new String(evidence.canonicalBytes(), StandardCharsets.UTF_8);
    return Objects.requireNonNull(
            jdbc.queryForObject(
                "INSERT INTO published_release_bundle (tenant_id, version_id, version_number, "
                    + "attestation_schema_version, publish_workflow_id, manifest_hash, "
                    + "required_manifest_asset_keys_json, participant_digests_json, "
                    + "generation_config_revision, manifest_schema_version, artifact_digests_json, "
                    + "published_release_bundle_ref, canonical_tenant_id, canonical_version_id, "
                    + "world_published_start_location_evidence_json) "
                    + "VALUES (?, ?, ?, 'v2', ?, ?, '[]', ?, 'selector-generation-config', 1, '[]', ?, ?, ?, ?) "
                    + "RETURNING id",
                Long.class,
                target.tenantKey(),
                target.versionId(),
                target.versionNumber(),
                evidence.request().publishWorkflowId(),
                MANIFEST_HASH,
                participantJson,
                "selector-release-reference-" + target.versionNumber(),
                target.canonicalTenantId(),
                target.canonicalVersionId(),
                evidenceJson),
            "Expected inserted v2 release row ID")
        .longValue();
  }

  private long releaseCount(JdbcTemplate jdbc, long versionId) {
    return Objects.requireNonNull(
            jdbc.queryForObject(
                "SELECT count(*) FROM published_release_bundle WHERE version_id = ?",
                Long.class,
                versionId),
            "Expected release row count")
        .longValue();
  }

  private record PersistedTarget(
      String tenantKey,
      long gameId,
      UUID canonicalTenantId,
      UUID canonicalVersionId,
      long versionId,
      int versionNumber,
      String provenanceKind) {
    TargetProof proof() {
      return new TargetProof(
          canonicalTenantId,
          canonicalVersionId,
          versionId,
          tenantKey,
          gameId,
          tenantKey,
          provenanceKind);
    }
  }
}
