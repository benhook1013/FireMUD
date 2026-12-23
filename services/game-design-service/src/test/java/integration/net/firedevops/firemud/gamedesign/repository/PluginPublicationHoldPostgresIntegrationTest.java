package integration.net.firedevops.firemud.gamedesign.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.gamedesign.dto.PublishParticipantDigestDto;
import net.firedevops.firemud.gamedesign.dto.PublishedReleaseBundleDto;
import net.firedevops.firemud.gamedesign.entity.PublishedPluginVersion;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.repository.PluginVersionStatusEventRepository;
import net.firedevops.firemud.gamedesign.repository.PublishedPluginVersionRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.ParsedPluginBundle;
import net.firedevops.firemud.gamedesign.service.PluginBundleIntakeService;
import net.firedevops.firemud.gamedesign.service.PluginBundleStorageService;
import net.firedevops.firemud.gamedesign.service.PluginDistributionManifest;
import net.firedevops.firemud.gamedesign.service.PublishedArtifactDigest;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import net.firedevops.firemud.gamedesign.service.impl.VersionServiceImpl;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Real PostgreSQL serialization and state persistence; object export is controlled. */
class PluginPublicationHoldPostgresIntegrationTest {
  private static final String TENANT = "tenant-1";
  private static final String PLUGIN = "plugin-1";
  private static final String LIVE_ABILITY_DIGEST = "sha256:" + "b".repeat(64);
  private static final String REQUESTED_ABILITY_DIGEST = "sha256:" + "c".repeat(64);
  private static final String MANIFEST_HASH = "sha256:" + "a".repeat(64);
  private static final UUID CANONICAL_TENANT_ID = UUID.randomUUID();
  private static final UUID CANONICAL_VERSION_ID = UUID.randomUUID();
  private static final GameDesignPostgresIntegrationFixture postgres =
      new GameDesignPostgresIntegrationFixture();

  @BeforeAll
  static void startPostgres() {
    postgres.start();
  }

  @AfterAll
  static void stopPostgres() {
    postgres.stop();
  }

  @Test
  void competingFirstPublicationsSerializeAndSecondCannotExportOrSupersede() throws Exception {
    String schema = "plugin_hold_" + UUID.randomUUID().toString().replace("-", "");
    var ds = postgres.dataSource();
    ds.setSchema(schema);
    Flyway.configure()
        .dataSource(ds)
        .schemas(schema)
        .defaultSchema(schema)
        .table("flyway_schema_history_game_design_service")
        .placeholders(Map.of("serviceSchema", schema))
        .locations(
            "filesystem:"
                + java.nio.file.Path.of("src/main/resources/db/migration")
                    .toAbsolutePath()
                    .normalize())
        .load()
        .migrate();
    var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    DSLContext dsl = DSL.using(new TransactionAwareDataSourceProxy(ds), SQLDialect.POSTGRES);
    var repository = new PublishedPluginVersionRepository(dsl);
    var events = new PluginVersionStatusEventRepository(dsl);
    assertThrows(IllegalStateException.class, () -> repository.lockPublication(TENANT, PLUGIN));
    tx.executeWithoutResult(status -> {
      repository.save(uploaded("plugin-v1"));
      repository.save(uploaded("plugin-v2"));
    });

    var versions = mock(VersionRepository.class);
    var releases = mock(PublishedReleaseBundleService.class);
    var intake = mock(PluginBundleIntakeService.class);
    var storage = mock(PluginBundleStorageService.class);
    var version = new Version();
    version.setId(7L);
    version.setTenantId(TENANT);
    when(versions.findByTenantIdAndId(TENANT, 7L)).thenReturn(Optional.of(version));
    when(releases.getPublishedReleaseBundle(TENANT, 7L))
        .thenReturn(publishedReleaseBundle(TENANT, 7L, LIVE_ABILITY_DIGEST));
    when(storage.loadPluginBundle(TENANT, PLUGIN, "plugin-v1")).thenReturn(new byte[] {1});
    when(storage.loadPluginBundle(TENANT, PLUGIN, "plugin-v2")).thenReturn(new byte[] {2});
    when(intake.parseAndVerify(any()))
        .thenAnswer(call -> {
          byte[] bytes = call.getArgument(0);
          return new ParsedPluginBundle(
              PLUGIN,
              "plugin-v" + bytes[0],
              7L,
              LIVE_ABILITY_DIGEST,
              "bundle-1",
              1,
              "signer-1",
              List.of(),
              Map.of("plugin-manifest.json", bytes));
        });
    var firstBackend = new CompletableFuture<Integer>();
    var secondBackend = new CompletableFuture<Integer>();
    var releaseExport = new CountDownLatch(1);
    when(storage.exportPluginAssets(
            eq(TENANT), any(ParsedPluginBundle.class), eq("signer-1"), eq("bundle-1")))
        .thenAnswer(call -> {
          firstBackend.complete(backendPid(dsl));
          assertThat(releaseExport.await(30, TimeUnit.SECONDS)).isTrue();
          return new PluginDistributionManifest(MANIFEST_HASH, "manifest/path");
        });
    // Non-publication collaborators are unused by this exact owner path.
    var service =
        new VersionServiceImpl(
            versions,
            null,
            repository,
            events,
            null,
            null,
            null,
            null,
            null,
            releases,
            null,
            intake,
            storage,
            null,
            Optional.empty());
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first =
          executor.submit(() -> {
            try {
              return tx.execute(status -> publish(service, "plugin-v1"));
            } catch (RuntimeException failure) {
              // Report the real cause instead of a timeout when publication stops before export.
              firstBackend.completeExceptionally(failure);
              throw failure;
            }
          });
      int owner = firstBackend.get(10, TimeUnit.SECONDS);
      var second =
          executor.submit(() ->
              tx.execute(status -> {
                secondBackend.complete(backendPid(dsl));
                return publish(service, "plugin-v2");
              }));
      int contender = secondBackend.get(10, TimeUnit.SECONDS);
      awaitBlocked(dsl, owner, contender);
      releaseExport.countDown();
      assertThat(first.get(10, TimeUnit.SECONDS).publicationState())
          .isEqualTo(VersionLifecycleState.PUBLISHED);
      var failure = assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
      assertThat(failure.getCause())
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageStartingWith("PLUGIN_VERSION_IMMUTABLE:");
      var retained =
          repository
              .findByTenantIdAndPluginIdAndPluginVersionId(TENANT, PLUGIN, "plugin-v1")
              .orElseThrow();
      var refused =
          repository
              .findByTenantIdAndPluginIdAndPluginVersionId(TENANT, PLUGIN, "plugin-v2")
              .orElseThrow();
      assertThat(retained.getPublicationState()).isEqualTo(VersionLifecycleState.PUBLISHED);
      assertThat(retained.getDistributionManifestHash()).isEqualTo(MANIFEST_HASH);
      assertThat(refused.getPublicationState()).isEqualTo(VersionLifecycleState.SIGNATURE_VERIFIED);
      assertThat(refused.getDistributionManifestHash()).isEmpty();
      assertThat(dsl.fetchCount(DSL.table(DSL.name("plugin_version_status_events")))).isEqualTo(1);
      Instant changedAt = retained.getLastChangedAt().toInstant(ZoneOffset.UTC);
      assertThat(
              events.findEvents(
                  TENANT,
                  PLUGIN,
                  "plugin-v1",
                  null,
                  changedAt.minusSeconds(1),
                  changedAt.plusSeconds(1),
                  Pageable.unpaged()))
          .singleElement()
          .satisfies(event -> assertThat(event.getObservedAt()).isEqualTo(changedAt));
      verify(storage, times(1)).exportPluginAssets(any(), any(), any(), any());
      verify(storage, times(0)).loadPluginBundle(TENANT, PLUGIN, "plugin-v2");
    } finally {
      releaseExport.countDown();
      executor.shutdownNow();
    }
  }

  private static net.firedevops.firemud.gamedesign.dto.PublishedPluginVersionDto publish(
      VersionServiceImpl service, String id) {
    return service.publishPluginVersion(
        TENANT,
        PLUGIN,
        id,
        7L,
        LIVE_ABILITY_DIGEST,
        "bundle-1",
        1,
        "",
        "",
        "signer-1",
        false,
        "ALLOWED",
        "notes");
  }

  private static int backendPid(DSLContext dsl) {
    return dsl.fetchSingle("SELECT pg_backend_pid()").get(0, Integer.class);
  }

  private static void awaitBlocked(DSLContext dsl, int owner, int contender)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      if (Boolean.TRUE.equals(
          dsl.fetchSingle("SELECT ? = ANY(pg_blocking_pids(?))", owner, contender)
              .get(0, Boolean.class))) return;
      TimeUnit.MILLISECONDS.sleep(10);
    }
    throw new AssertionError("The replacement never waited for the first publication transaction");
  }

  private static PublishedPluginVersion uploaded(String id) {
    var entity = new PublishedPluginVersion();
    entity.setTenantId(TENANT);
    entity.setPluginId(PLUGIN);
    entity.setPluginVersionId(id);
    entity.setBaseVersionId(7L);
    entity.setPublicationState(VersionLifecycleState.SIGNATURE_VERIFIED);
    entity.setAbilitySchemaDigest(LIVE_ABILITY_DIGEST);
    entity.setBundleDigest("bundle-1");
    entity.setManifestSchemaVersion(1);
    entity.setDistributionManifestHash("");
    entity.setDistributionManifestPath("");
    entity.setSignerKeyId("signer-1");
    entity.setSignerRevoked(false);
    entity.setComponentPolicyDecision("UNSPECIFIED");
    entity.setNotes("notes");
    entity.setStatusReason("");
    entity.setLastChangedAt(LocalDateTime.now());
    return entity;
  }

  private PublishedReleaseBundleDto publishedReleaseBundle(
      String tenantId, long versionId, String gameLogicAbilityDigest) {
    return new PublishedReleaseBundleDto(
        1L,
        tenantId,
        versionId,
        7,
        "v1",
        "workflow-1",
        MANIFEST_HASH,
        List.of("manifest.json"),
        List.of(
            new PublishParticipantDigestDto(
                "AUTOMATION_SCRIPTING",
                String.valueOf(versionId),
                "version:" + versionId,
                REQUESTED_ABILITY_DIGEST,
                6,
                null,
                null),
            new PublishParticipantDigestDto(
                "GAME_LOGIC",
                String.valueOf(versionId),
                null,
                "version:" + versionId,
                "a".repeat(64),
                1,
                gameLogicAbilityDigest,
                null,
                null)),
        "genrev-1",
        false,
        null,
        LocalDateTime.parse("2026-04-26T10:00:00"),
        CANONICAL_TENANT_ID,
        CANONICAL_VERSION_ID,
        "opaque-release-reference-from-owner",
        1,
        List.of(
            new PublishedArtifactDigest(
                "manifest.json",
                "manifest",
                "artifacts/sha256/" + "b".repeat(64),
                "sha256:" + "b".repeat(64),
                "application/json",
                1)));
  }
}
