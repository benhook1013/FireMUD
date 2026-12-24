package net.firedevops.firemud.gamedesign.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.firedevops.firemud.common.authoring.DraftCommitBinding.TargetProof;
import net.firedevops.firemud.gamedesign.config.AssetStoreProperties;
import net.firedevops.firemud.gamedesign.draft.IsolatedAssetSourceOwnerSetup;
import net.firedevops.firemud.gamedesign.entity.Game;
import net.firedevops.firemud.gamedesign.entity.GameAsset;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.entity.VersionAssetArtifact;
import net.firedevops.firemud.gamedesign.repository.GameAssetRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetArtifactRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPublicationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionAssetPublicationRepository.ExportSnapshot;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.impl.AssetExportServiceImpl;
import net.firedevops.firemud.gamedesign.service.impl.VersionAssetArtifactServiceImpl;
import net.firedevops.firemud.gamedesign.service.impl.VersionAssetExportCandidateServiceImpl;
import net.firedevops.firemud.gamedesign.service.impl.VersionAssetPublicationServiceImpl;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import tools.jackson.databind.ObjectMapper;

/**
 * Composes the Flyway-backed owner rows and real publication services with the AWS SDK and a
 * run-owned MinIO provider. This proves the private PostgreSQL-to-object-store producer boundary;
 * it does not prove public delivery, creator authorization, release activation, or launch. The
 * existing isolated source fixture supplies reviewed ASSET_REFERENCE authority. The provider uses
 * the Compose MinIO image in a disposable container with a random loopback endpoint and
 * credentials.
 */
@Testcontainers(disabledWithoutDocker = true)
class VersionAssetPublicationMinioPostgresIntegrationTest {
  private static final String FLYWAY_TABLE = "flyway_schema_history_game_design_service";
  private static final String TENANT_ID = UUID.randomUUID().toString();
  private static final String PUBLIC_BASE_URL = "https://assets.example.invalid/assets";
  private static final String WORKFLOW_ID = "minio-postgres-composition-workflow";
  private static final int MINIO_PORT = 9000;

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  private S3Client s3Client;
  private String bucket;
  private GenericContainer<?> minio;

  @AfterEach
  void closeMinioResources() {
    try {
      if (s3Client != null) {
        s3Client.close();
      }
    } finally {
      if (minio != null) {
        minio.close();
      }
    }
  }

  @Test
  void failedDatabaseCandidateWriteRollsBackAllEvidenceAndEpoch() {
    CandidateFixture prepared = candidateTransactionFixture();
    Fixture fixture = prepared.fixture();
    Version version = prepared.version();
    Map<String, Object> before = candidateArtifactRow(fixture, version);
    fixture
        .dsl()
        .execute(
            "CREATE FUNCTION fail_candidate_update() RETURNS TRIGGER AS $$ BEGIN "
                + "RAISE EXCEPTION 'test candidate persistence failure'; END; $$ LANGUAGE plpgsql");
    fixture
        .dsl()
        .execute(
            "CREATE TRIGGER trg_fail_candidate_update AFTER UPDATE ON version_asset_artifact "
                + "FOR EACH ROW EXECUTE FUNCTION fail_candidate_update()");
    try {
      assertThatThrownBy(() ->
              fixture
                  .candidateService()
                  .recordExportCandidate(version.getTenantId(), 1, prepared.candidate()))
          .isInstanceOf(DataAccessException.class)
          .hasMessageContaining("test candidate persistence failure");
      Fixture readback = fixtureFromSchema(fixture.schema(), fixture.dataSource());
      // Compare every persisted column, including the frozen origin, and the row version.
      assertThat(candidateArtifactRow(readback, version)).isEqualTo(before);
      assertThatThrownBy(
              () -> readback.candidateService().readExportCandidate(version.getTenantId(), 1))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("ASSET_EXPORT_CANDIDATE_NOT_FOUND");
    } finally {
      fixture
          .dsl()
          .execute("DROP TRIGGER IF EXISTS trg_fail_candidate_update ON version_asset_artifact");
      fixture.dsl().execute("DROP FUNCTION IF EXISTS fail_candidate_update()");
    }
    assertThat(
            fixture
                .candidateService()
                .recordExportCandidate(version.getTenantId(), 1, prepared.candidate()))
        .isEqualTo(prepared.candidate());
  }

  @Test
  void concurrentExactCandidateRecordsCommitOneEpoch() throws Exception {
    CandidateFixture prepared = candidateTransactionFixture();
    Fixture fixture = prepared.fixture();
    Version version = prepared.version();
    Fixture firstOwner = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    Fixture secondOwner = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<FrozenAssetExportCandidate> first =
          executor.submit(() -> {
            ready.countDown();
            awaitCandidateStart(start);
            return firstOwner
                .candidateService()
                .recordExportCandidate(version.getTenantId(), 1, prepared.candidate());
          });
      Future<FrozenAssetExportCandidate> second =
          executor.submit(() -> {
            ready.countDown();
            awaitCandidateStart(start);
            return secondOwner
                .candidateService()
                .recordExportCandidate(version.getTenantId(), 1, prepared.candidate());
          });
      // Coordinate competing callers; this does not independently measure database lock waiting.
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(prepared.candidate());
      assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(prepared.candidate());
    } finally {
      start.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    Fixture committed = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    VersionAssetArtifact artifact =
        committed
            .artifactRepository()
            .findByTenantIdAndVersionId(version.getTenantId(), version.getId())
            .orElseThrow();
    assertThat(artifact.getArtifactState().name()).isEqualTo("STAGED");
    assertThat(artifact.getStateEpoch()).isEqualTo(2L);
    assertThat(artifact.getLastWorkflowId()).isEqualTo(WORKFLOW_ID + "-candidate-transaction");
    assertThat(committed.candidateService().readExportCandidate(version.getTenantId(), 1))
        .isEqualTo(prepared.candidate());
  }

  @Test
  void freshCandidateWriteCommitsEvenWhenTheCallerRollsBack() {
    CandidateFixture prepared = candidateTransactionFixture();
    Fixture fixture = prepared.fixture();
    Version version = prepared.version();
    assertThatThrownBy(
            () -> fixture.candidateService().readExportCandidate(version.getTenantId(), 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("ASSET_EXPORT_CANDIDATE_NOT_FOUND");

    fixture
        .transactionTemplate()
        .executeWithoutResult(status -> {
          assertThat(
                  fixture
                      .candidateService()
                      .recordExportCandidate(version.getTenantId(), 1, prepared.candidate()))
              .isEqualTo(prepared.candidate());
          status.setRollbackOnly();
        });
    Fixture afterRollback = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    assertThat(afterRollback.candidateService().readExportCandidate(version.getTenantId(), 1))
        .isEqualTo(prepared.candidate());
    VersionAssetArtifact artifact =
        afterRollback
            .artifactRepository()
            .findByTenantIdAndVersionId(version.getTenantId(), version.getId())
            .orElseThrow();
    assertThat(artifact.getArtifactState().name()).isEqualTo("STAGED");
    assertThat(artifact.getStateEpoch()).isEqualTo(2L);
    assertThat(artifact.getLastWorkflowId()).isEqualTo(WORKFLOW_ID + "-candidate-transaction");
  }

  @Test
  void candidateEpochOverflowWritesNothing() {
    CandidateFixture prepared = candidateTransactionFixture();
    Fixture fixture = prepared.fixture();
    Version version = prepared.version();
    fixture
        .dsl()
        .execute(
            "UPDATE version_asset_artifact SET state_epoch = ? WHERE tenant_id = ? AND version_id = ?",
            Long.MAX_VALUE,
            version.getTenantId(),
            version.getId());
    Map<String, Object> before = candidateArtifactRow(fixture, version);
    assertThatThrownBy(() ->
            fixture
                .candidateService()
                .recordExportCandidate(version.getTenantId(), 1, prepared.candidate()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("ASSET_EXPORT_CANDIDATE_CONFLICT")
        .hasCauseInstanceOf(ArithmeticException.class);
    Fixture readback = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    assertThat(candidateArtifactRow(readback, version)).isEqualTo(before);
    assertThatThrownBy(
            () -> readback.candidateService().readExportCandidate(version.getTenantId(), 1))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("ASSET_EXPORT_CANDIDATE_NOT_FOUND");
  }

  // Controlled source and manifest inputs exercise only the private PostgreSQL candidate owner;
  // these cases neither require MinIO nor establish production publication authorization.
  private CandidateFixture candidateTransactionFixture() {
    Fixture fixture = fixture();
    Game game = saveGame(fixture);
    Version version = saveVersion(fixture, game, 1);
    GameAsset asset =
        saveAsset(
            fixture,
            game.getTenantId(),
            "candidate-transaction.png",
            "image/png",
            bytes("candidate transaction source bytes"));
    commitAssetSource(fixture, version, asset);
    ExportSnapshot snapshot =
        fixture.publicationService().freezeOrReadSnapshot(game.getTenantId(), 1);
    stageArtifact(fixture, game, version, WORKFLOW_ID + "-candidate-transaction");
    List<PublishedArtifactDigest> digests =
        snapshot.items().stream()
            .map(source ->
                new PublishedArtifactDigest(
                    source.usageKey(),
                    "BINARY",
                    "artifacts/sha256/" + source.contentDigest().substring("sha256:".length()),
                    source.contentDigest(),
                    source.contentType(),
                    1))
            .toList();
    assertThat(digests).hasSize(1);
    FrozenAssetExportCandidate candidate =
        new FrozenAssetExportCandidate(
            new ExportedAssetManifest(
                "sha256:" + sha256Hex(bytes("controlled candidate transaction manifest")),
                1,
                digests.stream().map(PublishedArtifactDigest::usageKey).toList(),
                digests),
            PUBLIC_BASE_URL);
    assertThat(
            fixture
                .artifactRepository()
                .findByTenantIdAndVersionId(game.getTenantId(), version.getId())
                .orElseThrow()
                .getStateEpoch())
        .isEqualTo(1L);
    return new CandidateFixture(fixture, version, candidate);
  }

  private Map<String, Object> candidateArtifactRow(Fixture fixture, Version version) {
    return fixture
        .dsl()
        .fetchSingle(
            "SELECT row_to_json(a)::text AS evidence, a.xmin::text AS row_version "
                + "FROM version_asset_artifact a WHERE tenant_id = ? AND version_id = ?",
            version.getTenantId(),
            version.getId())
        .intoMap();
  }

  private static void awaitCandidateStart(CountDownLatch start) {
    try {
      if (!start.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Concurrent candidate test start signal timed out");
      }
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Concurrent candidate test was interrupted", exception);
    }
  }

  private record CandidateFixture(
      Fixture fixture, Version version, FrozenAssetExportCandidate candidate) {}

  @Test
  void composesPostgresSnapshotAndCandidateWithMinioBeforeWriteAndRetriesAfterLostAcknowledgement()
      throws IOException {
    String accessKey = UUID.randomUUID().toString();
    String secretKey = UUID.randomUUID().toString();
    minio =
        new GenericContainer<>(composeMinioImage())
            .withCommand("server", "/data")
            .withEnv("MINIO_ROOT_USER", accessKey)
            .withEnv("MINIO_ROOT_PASSWORD", secretKey)
            .withExposedPorts(MINIO_PORT)
            .withCreateContainerCmdModifier(command ->
                Objects.requireNonNull(command.getHostConfig())
                    .withPortBindings(
                        new PortBinding(
                            Ports.Binding.bindIp("127.0.0.1"), ExposedPort.tcp(MINIO_PORT))))
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(MINIO_PORT));
    minio.start();
    String endpoint = "http://" + minio.getHost() + ":" + minio.getMappedPort(MINIO_PORT);
    s3Client = newS3Client(endpoint, accessKey, secretKey);
    String ownedBucket = "firemud-asset-pg-" + UUID.randomUUID().toString().replace("-", "");
    s3Client.createBucket(CreateBucketRequest.builder().bucket(ownedBucket).build());
    bucket = ownedBucket;

    Fixture fixture = fixture();
    Game game = saveGame(fixture);
    Version version = saveVersion(fixture, game, 1);
    byte[] publishedBytes = bytes("Flyway-backed mapped asset bytes");
    GameAsset asset =
        saveAsset(
            fixture, game.getTenantId(), "composition-proof-logo.png", "image/png", publishedBytes);
    commitAssetSource(fixture, version, asset);
    stageArtifact(fixture, game, version, WORKFLOW_ID);

    String publishedKey = "artifacts/sha256/" + sha256Hex(publishedBytes);
    AtomicBoolean losePutAcknowledgement = new AtomicBoolean(true);
    AtomicBoolean loseFirstReadback = new AtomicBoolean(true);
    AtomicReference<FrozenAssetExportCandidate> candidateBeforePut = new AtomicReference<>();
    AtomicReference<String> artifactXminBeforePut = new AtomicReference<>();
    S3Client interruptedClient =
        observingClient(
            s3Client,
            request -> {
              assertThat(request.bucket()).isEqualTo(bucket);
              assertPersistedSnapshotAndCandidate(
                  fixture.schema(),
                  fixture.dataSource(),
                  game.getTenantId(),
                  version.getId(),
                  asset.getId(),
                  "composition-proof-logo.png",
                  publishedBytes,
                  "image/png",
                  publishedKey,
                  candidateBeforePut,
                  artifactXminBeforePut);
            },
            publishedKey,
            losePutAcknowledgement,
            loseFirstReadback);

    AssetExportServiceImpl interruptedExporter =
        newExporter(fixture, interruptedClient, bucket, endpoint);
    assertThatThrownBy(() -> interruptedExporter.exportAssets(game.getTenantId(), 1))
        .isInstanceOf(AssetExportOutcomePendingException.class)
        .hasMessageContaining("exact object readback is unavailable");
    assertThat(losePutAcknowledgement.get()).isFalse();
    assertThat(loseFirstReadback.get()).isFalse();

    assertStoredObject(publishedKey, publishedBytes, "image/png");
    assertThat(candidateBeforePut.get()).isNotNull();
    assertThat(artifactXminBeforePut.get()).isNotBlank();

    Fixture reconstructed = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    ExportedAssetManifest retry =
        newExporter(reconstructed, s3Client, bucket, endpoint).exportAssets(game.getTenantId(), 1);
    assertThat(retry).isEqualTo(candidateBeforePut.get().manifest());
    assertThat(candidateBeforePut.get().publicBaseUrl()).isEqualTo(PUBLIC_BASE_URL);
    assertStoredObject(publishedKey, publishedBytes, "image/png");
    String manifestKey = "manifests/sha256/" + retry.manifestHash().substring("sha256:".length());
    byte[] storedManifest = readObject(manifestKey, "application/json").asByteArray();
    assertThat(sha256Hex(storedManifest))
        .isEqualTo(retry.manifestHash().substring("sha256:".length()));
    assertThat(new String(storedManifest, StandardCharsets.UTF_8))
        .contains("composition-proof-logo.png");

    Fixture afterRetry = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    assertThat(afterRetry.candidateService().readExportCandidate(game.getTenantId(), 1))
        .isEqualTo(candidateBeforePut.get());
    ExportSnapshot retriedSnapshot =
        afterRetry.publicationService().readFrozenSnapshot(game.getTenantId(), 1);
    assertThat(retriedSnapshot.versionId()).isEqualTo(version.getId());
    assertThat(retriedSnapshot.items()).hasSize(1);
    assertThat(
            afterRetry
                .publicationService()
                .readFrozenAssetBytes(game.getTenantId(), 1, retriedSnapshot.items().getFirst()))
        .isEqualTo(publishedBytes);
    assertThat(retriedSnapshot.items().get(0).contentDigest())
        .isEqualTo("sha256:" + sha256Hex(publishedBytes));
    assertThat(artifactXmin(afterRetry.dsl(), game.getTenantId(), version.getId()))
        .isEqualTo(artifactXminBeforePut.get());
    VersionAssetArtifact retainedCandidate =
        afterRetry
            .artifactRepository()
            .findByTenantIdAndVersionId(game.getTenantId(), version.getId())
            .orElseThrow();
    assertThat(retainedCandidate.getStateEpoch()).isEqualTo(2L);
    assertThat(retainedCandidate.getManifestHash()).isEqualTo(retry.manifestHash());
    assertThat(
            afterRetry
                .versionRepository()
                .findByTenantIdAndVersionNumber(game.getTenantId(), 1)
                .orElseThrow()
                .getVersionState()
                .name())
        .isEqualTo("DRAFT");

    byte[] conflictingBytes = bytes("pre-existing conflicting object");
    byte[] requestedConflictBytes = bytes("requested immutable conflict bytes");
    String conflictKey = "artifacts/sha256/" + sha256Hex(requestedConflictBytes);
    s3Client.putObject(
        PutObjectRequest.builder()
            .bucket(bucket)
            .key(conflictKey)
            .contentType("application/octet-stream")
            .build(),
        RequestBody.fromBytes(conflictingBytes));

    Version conflictVersion = saveVersion(fixture, game, 2);
    GameAsset conflictAsset =
        saveAsset(
            fixture,
            game.getTenantId(),
            "immutable-conflict.png",
            "image/png",
            requestedConflictBytes);
    commitAssetSource(fixture, conflictVersion, conflictAsset);
    stageArtifact(fixture, game, conflictVersion, WORKFLOW_ID + "-conflict");

    Fixture conflictReadback = fixtureFromSchema(fixture.schema(), fixture.dataSource());
    S3Client conflictObservingClient =
        observingClient(
            s3Client,
            request -> {
              assertThat(request.bucket()).isEqualTo(bucket);
              assertPersistedSnapshotAndCandidate(
                  fixture.schema(),
                  fixture.dataSource(),
                  game.getTenantId(),
                  conflictVersion.getId(),
                  conflictAsset.getId(),
                  "immutable-conflict.png",
                  requestedConflictBytes,
                  "image/png",
                  conflictKey,
                  new AtomicReference<>(),
                  new AtomicReference<>());
            },
            null,
            new AtomicBoolean(false),
            new AtomicBoolean(false));
    assertThatThrownBy(() ->
            newExporter(conflictReadback, conflictObservingClient, bucket, endpoint)
                .exportAssets(game.getTenantId(), 2))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageStartingWith("IMMUTABLE_OBJECT_CONFLICT");
    assertStoredObject(conflictKey, conflictingBytes, "application/octet-stream");
  }

  private void assertPersistedSnapshotAndCandidate(
      String schema,
      DriverManagerDataSource dataSource,
      String tenantId,
      long versionId,
      long assetId,
      String expectedUsageKey,
      byte[] sourceBytes,
      String contentType,
      String expectedArtifactKey,
      AtomicReference<FrozenAssetExportCandidate> capturedCandidate,
      AtomicReference<String> capturedArtifactXmin) {
    Fixture independentlyReconstructed = fixtureFromSchema(schema, dataSource);
    Version version =
        independentlyReconstructed
            .versionRepository()
            .findByTenantIdAndId(tenantId, versionId)
            .orElseThrow();
    ExportSnapshot snapshot =
        independentlyReconstructed
            .publicationService()
            .readFrozenSnapshot(tenantId, version.getVersionNumber());
    assertThat(snapshot.versionId()).isEqualTo(versionId);
    assertThat(snapshot.canonicalTenantId()).isEqualTo(version.getCanonicalTenantId());
    assertThat(snapshot.canonicalVersionId()).isEqualTo(version.getCanonicalVersionId());
    assertThat(snapshot.items()).hasSize(1);
    assertThat(snapshot.items().get(0).assetId()).isEqualTo(assetId);
    assertThat(
            independentlyReconstructed
                .publicationService()
                .readFrozenAssetBytes(
                    tenantId, version.getVersionNumber(), snapshot.items().getFirst()))
        .isEqualTo(sourceBytes);
    assertThat(snapshot.items().get(0).contentType()).isEqualTo(contentType);
    assertThat(snapshot.items().get(0).contentDigest())
        .isEqualTo("sha256:" + sha256Hex(sourceBytes));

    var header =
        independentlyReconstructed
            .dsl()
            .fetchOne(
                "SELECT item_count, captured_version_state_epoch FROM version_asset_export_snapshot "
                    + "WHERE tenant_id = ? AND version_id = ?",
                tenantId,
                versionId);
    assertThat(header).isNotNull();
    assertThat(header.get("item_count", Integer.class)).isEqualTo(1);
    assertThat(header.get("captured_version_state_epoch", Long.class)).isEqualTo(1L);
    assertThat(snapshot.items().getFirst().usageKey()).isEqualTo(expectedUsageKey);
    assertThat(version.getIdentitySourceGameTenantKey()).isEqualTo(tenantId);
    assertThat(version.getIdentitySourceProvenanceKind()).isEqualTo("NEW_GAME_ROW");

    FrozenAssetExportCandidate frozen =
        independentlyReconstructed
            .candidateService()
            .readExportCandidate(tenantId, version.getVersionNumber());
    assertThat(frozen.publicBaseUrl()).isEqualTo(PUBLIC_BASE_URL);
    ExportedAssetManifest candidate = frozen.manifest();
    assertThat(candidate.manifestSchemaVersion()).isEqualTo(1);
    assertThat(candidate.artifactDigests()).hasSize(1);
    PublishedArtifactDigest digest = candidate.artifactDigests().get(0);
    assertThat(digest.usageKey()).isEqualTo(snapshot.items().get(0).usageKey());
    assertThat(digest.immutableObjectKey()).isEqualTo(expectedArtifactKey);
    assertThat(digest.contentDigest()).isEqualTo("sha256:" + sha256Hex(sourceBytes));
    assertThat(digest.contentType()).isEqualTo(contentType);
    assertThat(candidate.manifestHash()).matches("sha256:[0-9a-f]{64}");

    VersionAssetArtifact storedArtifact =
        independentlyReconstructed
            .artifactRepository()
            .findByTenantIdAndVersionId(tenantId, versionId)
            .orElseThrow();
    assertThat(storedArtifact.getArtifactState().name()).isEqualTo("STAGED");
    assertThat(storedArtifact.getStateEpoch()).isEqualTo(2L);
    assertThat(storedArtifact.getManifestHash()).isEqualTo(candidate.manifestHash());
    assertThat(storedArtifact.getManifestSchemaVersion()).isEqualTo(1);
    assertThat(storedArtifact.getArtifactDigestsJson())
        .contains(expectedArtifactKey, digest.contentDigest());
    assertThat(storedArtifact.getPublishedObjectProofsJson())
        .contains(expectedArtifactKey, "manifests/sha256/", candidate.manifestHash());
    assertThat(storedArtifact.getCandidateSnapshotVersionId()).isEqualTo(versionId);
    assertThat(storedArtifact.getExportedManifestAssetKeysJson()).contains(expectedUsageKey);
    String rowXmin = artifactXmin(independentlyReconstructed.dsl(), tenantId, versionId);
    if (capturedCandidate != null) {
      capturedCandidate.compareAndSet(null, frozen);
    }
    if (capturedArtifactXmin != null) {
      capturedArtifactXmin.compareAndSet(null, rowXmin);
    }
  }

  private Fixture fixture() {
    String schema = "gd_minio_pg_" + UUID.randomUUID().toString().replace("-", "");
    DriverManagerDataSource dataSource = dataSource(schema);
    migrate(dataSource, schema);
    return fixtureFromSchema(schema, dataSource);
  }

  private Fixture fixtureFromSchema(String schema, DriverManagerDataSource dataSource) {
    DSLContext dsl =
        DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    PlatformTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);
    TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
    transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    GameRepository gameRepository = new GameRepository(dsl);
    GameAssetRepository gameAssetRepository = new GameAssetRepository(dsl);
    VersionRepository versionRepository = new VersionRepository(dsl);
    VersionAssetPublicationRepository publicationRepository =
        new VersionAssetPublicationRepository(dsl);
    VersionAssetPublicationServiceImpl publicationService =
        new VersionAssetPublicationServiceImpl(transactionManager, publicationRepository);
    VersionAssetArtifactRepository artifactRepository = new VersionAssetArtifactRepository(dsl);
    VersionAssetExportCandidateServiceImpl candidateService =
        new VersionAssetExportCandidateServiceImpl(
            versionRepository,
            gameRepository,
            new net.firedevops.firemud.gamedesign.repository.PublishAttemptRepository(dsl),
            artifactRepository,
            publicationRepository,
            transactionManager,
            new ObjectMapper());
    return new Fixture(
        schema,
        dataSource,
        dsl,
        transactionManager,
        transactionTemplate,
        gameRepository,
        gameAssetRepository,
        versionRepository,
        publicationService,
        artifactRepository,
        candidateService);
  }

  private DriverManagerDataSource dataSource(String schema) {
    DriverManagerDataSource dataSource = new DriverManagerDataSource();
    dataSource.setUrl(postgres.getJdbcUrl());
    dataSource.setUsername(postgres.getUsername());
    dataSource.setPassword(postgres.getPassword());
    dataSource.setSchema(schema);
    return dataSource;
  }

  private void migrate(DriverManagerDataSource dataSource, String schema) {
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
                    .normalize())
        .load()
        .migrate();
  }

  private Game saveGame(Fixture fixture) {
    Game game = new Game();
    game.setTenantId(TENANT_ID);
    game.setName("PostgreSQL MinIO composition owner");
    game.setDescription("Canonical Game Design source row");
    return fixture.transactionTemplate().execute(status -> fixture.gameRepository().save(game));
  }

  private Version saveVersion(Fixture fixture, Game game, int versionNumber) {
    Version version = new Version();
    version.setTenantId(game.getTenantId());
    version.setVersionNumber(versionNumber);
    version.setNotes("PostgreSQL MinIO composition fixture");
    return fixture
        .transactionTemplate()
        .execute(status -> fixture.versionRepository().save(version));
  }

  private GameAsset saveAsset(
      Fixture fixture, String tenantId, String fileName, String contentType, byte[] data) {
    GameAsset asset = new GameAsset();
    asset.setTenantId(tenantId);
    asset.setFileName(fileName);
    asset.setContentType(contentType);
    asset.setData(data);
    return fixture
        .transactionTemplate()
        .execute(status -> fixture.gameAssetRepository().save(asset));
  }

  private void commitAssetSource(Fixture fixture, Version version, GameAsset asset) {
    fixture
        .transactionTemplate()
        .executeWithoutResult(status ->
            IsolatedAssetSourceOwnerSetup.upsert(
                fixture.dsl(),
                new TargetProof(
                    version.getCanonicalTenantId(),
                    version.getCanonicalVersionId(),
                    version.getId(),
                    version.getTenantId(),
                    version.getIdentitySourceGameRowId(),
                    version.getIdentitySourceGameTenantKey(),
                    version.getIdentitySourceProvenanceKind()),
                asset.getId(),
                asset.getFileName()));
  }

  private void stageArtifact(Fixture fixture, Game game, Version version, String workflowId) {
    VersionAssetArtifactServiceImpl stageService =
        new VersionAssetArtifactServiceImpl(
            fixture.artifactRepository(),
            null,
            fixture.versionRepository(),
            null,
            null,
            null,
            null,
            null,
            new ObjectMapper());
    fixture
        .transactionTemplate()
        .execute(status ->
            stageService.stageExport(
                game.getTenantId(), version.getId(), version.getVersionNumber(), workflowId));
  }

  private AssetExportServiceImpl newExporter(
      Fixture fixture, S3Client client, String bucket, String endpoint) {
    AssetStoreProperties properties = new AssetStoreProperties();
    properties.setEndpoint(endpoint);
    properties.setPublicBaseUrl(PUBLIC_BASE_URL);
    properties.setBucket(bucket);
    properties.setRegion("us-east-1");
    return new AssetExportServiceImpl(
        fixture.publicationService(), fixture.candidateService(), client, properties);
  }

  private S3Client newS3Client(String endpoint, String accessKey, String secretKey) {
    return S3Client.builder()
        .endpointOverride(URI.create(endpoint))
        .credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
        .region(Region.US_EAST_1)
        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
        .build();
  }

  private S3Client observingClient(
      S3Client delegate,
      Consumer<PutObjectRequest> beforePut,
      String loseAcknowledgementKey,
      AtomicBoolean losePutAcknowledgement,
      AtomicBoolean loseFirstReadback) {
    S3Client observer = Mockito.mock(S3Client.class, AdditionalAnswers.delegatesTo(delegate));
    doAnswer(
            invocation -> {
              PutObjectRequest request = invocation.getArgument(0, PutObjectRequest.class);
              beforePut.accept(request);
              var response =
                  delegate.putObject(request, invocation.getArgument(1, RequestBody.class));
              if (request.key().equals(loseAcknowledgementKey)
                  && losePutAcknowledgement.compareAndSet(true, false)) {
                throw SdkClientException.builder()
                    .message("simulated lost SDK acknowledgement after successful MinIO PUT")
                    .build();
              }
              return response;
            })
        .when(observer)
        .putObject(any(PutObjectRequest.class), any(RequestBody.class));
    doAnswer(
            invocation -> {
              GetObjectRequest request = invocation.getArgument(0, GetObjectRequest.class);
              if (request.key().equals(loseAcknowledgementKey)
                  && loseFirstReadback.compareAndSet(true, false)) {
                throw SdkClientException.builder()
                    .message("simulated unavailable readback after lost MinIO PUT acknowledgement")
                    .build();
              }
              return delegate.getObject(request);
            })
        .when(observer)
        .getObject(any(GetObjectRequest.class));
    return observer;
  }

  private ResponseBytes<GetObjectResponse> readObject(String key, String contentType) {
    ResponseBytes<GetObjectResponse> response =
        s3Client.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build());
    assertThat(response.response().contentType()).isEqualTo(contentType);
    assertThat(response.response().contentLength()).isEqualTo((long) response.asByteArray().length);
    return response;
  }

  private void assertStoredObject(String key, byte[] expectedBytes, String expectedContentType) {
    ResponseBytes<GetObjectResponse> response = readObject(key, expectedContentType);
    assertThat(response.asByteArray()).isEqualTo(expectedBytes);
    assertThat(sha256Hex(response.asByteArray())).isEqualTo(sha256Hex(expectedBytes));
  }

  private String artifactXmin(DSLContext dsl, String tenantId, long versionId) {
    var artifactRow =
        dsl.fetchOne(
            "SELECT xmin::text AS xmin FROM version_asset_artifact "
                + "WHERE tenant_id = ? AND version_id = ?",
            tenantId,
            versionId);
    if (artifactRow == null) {
      throw new IllegalStateException("Expected persisted Version asset artifact xmin row");
    }
    return artifactRow.get("xmin", String.class);
  }

  private static DockerImageName composeMinioImage() throws IOException {
    FileSystemResource compose =
        new FileSystemResource(System.getProperty("firemud.asset-proof.compose-file"));
    Object image =
        new YamlPropertySourceLoader()
            .load("asset-proof-compose", compose)
            .getFirst()
            .getProperty("services.minio.image");
    if (!(image instanceof String reference)
        || !reference.matches("ghcr\\.io/benhook1013/minio-server@sha256:[0-9a-f]{64}")) {
      throw new IllegalStateException(
          "Asset proof requires the trusted digest-pinned Compose MinIO image");
    }
    return DockerImageName.parse(reference);
  }

  private static byte[] bytes(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static String sha256Hex(byte[] value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 unavailable", exception);
    }
  }

  private record Fixture(
      String schema,
      DriverManagerDataSource dataSource,
      DSLContext dsl,
      PlatformTransactionManager transactionManager,
      TransactionTemplate transactionTemplate,
      GameRepository gameRepository,
      GameAssetRepository gameAssetRepository,
      VersionRepository versionRepository,
      VersionAssetPublicationServiceImpl publicationService,
      VersionAssetArtifactRepository artifactRepository,
      VersionAssetExportCandidateServiceImpl candidateService) {}
}
