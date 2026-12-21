package integration.net.firedevops.firemud.gamedesign.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.GameDesignServiceApplication;
import net.firedevops.firemud.gamedesign.dto.ResolvedLaunchDescriptorDto;
import net.firedevops.firemud.gamedesign.entity.Game;
import net.firedevops.firemud.gamedesign.entity.GameTemplate;
import net.firedevops.firemud.gamedesign.entity.LaunchDescriptor;
import net.firedevops.firemud.gamedesign.entity.PublishedReleaseBundle;
import net.firedevops.firemud.gamedesign.entity.Version;
import net.firedevops.firemud.gamedesign.model.TemplateReferencePhase;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTemplateLaunchConfigView;
import net.firedevops.firemud.gamedesign.repository.GameTemplateRepository;
import net.firedevops.firemud.gamedesign.repository.LaunchDescriptorRepository;
import net.firedevops.firemud.gamedesign.repository.PublishedReleaseBundleRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.LaunchDescriptorService;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import net.firedevops.firemud.gamedesign.service.TemplateRemapSetService;
import net.firedevops.firemud.gamedesign.service.impl.LaunchDescriptorServiceImpl;
import net.firedevops.firemud.test.NoGrpcServerTestConfiguration;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = GameDesignServiceApplication.class,
    properties = {
      "spring.profiles.active=test",
      "spring.config.import=file:src/main/resources/application.yml",
      "firemud.auth.jwt-secret=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "firemud.grpc.plaintext=true",
      "firemud.grpc.workload-namespace=launch-descriptor-test",
      "spring.grpc.server.port=0",
      "asset.store.endpoint=http://localhost:9000",
      "asset.store.bucket=test-bucket",
      "asset.store.region=us-east-1",
      "asset.store.access-key=test-access-key",
      "asset.store.secret-key=test-secret-key"
    })
@Import(NoGrpcServerTestConfiguration.class)
class LaunchDescriptorServiceIntegrationTest {
  private static final String NAMESPACE = "launch-descriptor-test";
  private static final String FLYWAY_TABLE = "flyway_schema_history_game_design_service";
  private static final org.jooq.Table<?> LAUNCH_DESCRIPTOR =
      DSL.table(DSL.name("launch_descriptor"));
  private static final org.jooq.Field<Long> LAUNCH_ROW_ID = DSL.field(DSL.name("id"), Long.class);
  private static final org.jooq.Field<String> LAUNCH_NAMESPACE =
      DSL.field(DSL.name("target_namespace"), String.class);
  private static final org.jooq.Field<UUID> LAUNCH_CANONICAL_TENANT =
      DSL.field(DSL.name("canonical_tenant_id"), UUID.class);
  private static final org.jooq.Field<String> LAUNCH_REQUEST_ID =
      DSL.field(DSL.name("control_plane_request_id"), String.class);

  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) {
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "game_design_service");
  }

  @Autowired private LaunchDescriptorService launchDescriptorService;
  @Autowired private LaunchDescriptorServiceImpl legacyLaunchDescriptorService;
  @Autowired private GameRepository gameRepository;
  @Autowired private GameAuthoredWorldSourceRepository authoredWorldSourceRepository;
  @Autowired private GameTemplateRepository gameTemplateRepository;
  @Autowired private VersionRepository versionRepository;
  @Autowired private PublishedReleaseBundleRepository publishedReleaseBundleRepository;
  @Autowired private PublishedReleaseBundleService publishedReleaseBundleService;
  @Autowired private LaunchDescriptorRepository launchDescriptorRepository;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private DSLContext dsl;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private ConfigurableEnvironment environment;

  @Test
  void legacyNumericResolveFailsClosedWithoutPersistingDescriptor() throws Exception {
    assertThat(environment.getRequiredProperty("spring.application.name"))
        .isEqualTo("game-design-service");
    var applicationNameOrigin =
        environment.getPropertySources().stream()
            .filter(source -> source.containsProperty("spring.application.name"))
            .map(source ->
                org.springframework.boot.origin.OriginLookup.getOrigin(
                    source, "spring.application.name"))
            .filter(java.util.Objects::nonNull)
            .findFirst()
            .orElseThrow(
                () -> new AssertionError("spring.application.name has no config data origin"));
    while (applicationNameOrigin
        instanceof org.springframework.boot.origin.PropertySourceOrigin wrapper) {
      applicationNameOrigin =
          java.util.Objects.requireNonNull(
              wrapper.getOrigin(), "spring.application.name origin wrapper has no concrete parent");
    }
    assertThat(applicationNameOrigin)
        .as("origin for spring.application.name: %s", applicationNameOrigin)
        .isInstanceOf(org.springframework.boot.origin.TextResourceOrigin.class);
    Path actualApplicationConfig =
        java.util.Objects.requireNonNull(
                ((org.springframework.boot.origin.TextResourceOrigin) applicationNameOrigin)
                    .getResource())
            .getFile()
            .toPath()
            .toRealPath();
    Path expectedApplicationConfig = Path.of("src/main/resources/application.yml").toRealPath();
    assertThat(actualApplicationConfig)
        .withFailMessage(
            "spring.application.name came from %s, expected GDS config %s",
            actualApplicationConfig, expectedApplicationConfig)
        .isEqualTo(expectedApplicationConfig);

    assertThatThrownBy(() ->
            legacyLaunchDescriptorService.resolveLaunchDescriptor(
                "1", 9L, "integration-cp-unbound", null, null, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "AUTHORED_WORLD_LAUNCH_BINDING_REQUIRED: canonical authored-world source binding is"
                + " required to resolve a launch descriptor");

    assertThat(launchDescriptorRepository.findByPrivateRequest("1", "integration-cp-unbound"))
        .isEmpty();
  }

  @Test
  void resolvesPersistedSourceAndReplaysOriginalDescriptorAfterDefaultsAndVersionChange() {
    Fixture fixture = fixture("cp-persisted");

    ResolvedLaunchDescriptorDto original =
        launchDescriptorService.resolveLaunchDescriptor(fixture.request());
    String generationConfigRevision = fixture.bundle().getGenerationConfigRevision();
    assertThat(generationConfigRevision.length()).isGreaterThan(128);
    assertThat(original.generationConfigRevision()).isEqualTo(generationConfigRevision);
    assertThat(original.gameTemplateId()).isEqualTo(fixture.template().getId());
    assertThat(original.versionId()).isEqualTo(fixture.version().getId());
    assertThat(original.versionStateEpoch()).isEqualTo(1L);
    assertThat(original.canonicalTenantId()).isEqualTo(fixture.canonicalTenantId().toString());
    assertThat(original.publishedReleaseBundleRef())
        .isEqualTo(fixture.bundle().getPublishedReleaseBundleRef());
    assertThat(
            publishedReleaseBundleRepository
                .findByTenantIdAndVersionId(
                    fixture.privateSourceTenantKey(), fixture.version().getId())
                .orElseThrow()
                .getPublishedReleaseBundleRef())
        .isEqualTo(original.publishedReleaseBundleRef());
    assertThat(original.authoredWorldBinding()).isNotNull();
    assertThat(original.authoredWorldBinding().authoredWorldSourceOperationId())
        .isEqualTo(fixture.source().operationId());
    assertThat(original.authoredWorldBinding().authoredWorldSourceEvidenceDigest())
        .isEqualTo(fixture.source().evidenceDigest());
    assertThat(original.canonicalTenantId()).isNotEqualTo(fixture.privateSourceTenantKey());

    Version newDraft = new Version();
    newDraft.setTenantId(fixture.privateSourceTenantKey());
    newDraft.setVersionNumber(2);
    newDraft.setVersionState(VersionLifecycleState.DRAFT);
    newDraft.setVersionStateEpoch(1L);
    newDraft.setNotes("new mutable template default");
    newDraft.setUpdatedAt(LocalDateTime.now());
    newDraft = versionRepository.save(newDraft);
    fixture.template().setDefaultRuntimeFlagsJson("{\"changed\":true}");
    gameTemplateRepository.save(fixture.template());
    fixture.template().setDefaultVersionId(newDraft.getId());
    assertThatThrownBy(() -> gameTemplateRepository.save(fixture.template()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasStackTraceContaining(
            "unqualified template cannot be reassigned into managed source target");
    GameTemplate retainedTemplate =
        gameTemplateRepository
            .findByTenantIdAndId(fixture.privateSourceTenantKey(), fixture.template().getId())
            .orElseThrow();
    assertThat(retainedTemplate.getDefaultVersionId()).isEqualTo(fixture.version().getId());
    assertThat(retainedTemplate.getDefaultRuntimeFlagsJson()).isEqualTo("{\"changed\":true}");
    fixture.template().setDefaultVersionId(fixture.version().getId());
    fixture.version().setVersionState(VersionLifecycleState.RETIRED);
    fixture.version().setVersionStateEpoch(2L);
    versionRepository.save(fixture.version());

    ResolvedLaunchDescriptorDto retry =
        launchDescriptorService.resolveLaunchDescriptor(fixture.request());

    assertThat(retry).isEqualTo(original);
    assertThat(retry.versionId()).isEqualTo(fixture.version().getId());
    LaunchDescriptor persisted =
        launchDescriptorRepository
            .findBoundByRequest(
                NAMESPACE, fixture.canonicalTenantId(), fixture.controlPlaneRequestId())
            .orElseThrow();
    assertThat(persisted.getLaunchDescriptorId()).isEqualTo(original.launchDescriptorId());
    assertThat(persisted.getRequestDigest())
        .isEqualTo(original.authoredWorldBinding().requestDigest());
    assertThat(persisted.getResultDigest())
        .isEqualTo(original.authoredWorldBinding().resultDigest());
    assertThat(persisted.getPublishedReleaseBundleRef())
        .isEqualTo(original.publishedReleaseBundleRef());
    assertThat(persisted.getGenerationConfigRevision()).isEqualTo(generationConfigRevision);
    assertDescriptorSourceTuple(persisted, fixture.source());
    assertThat(
            dsl.fetchCount(
                LAUNCH_DESCRIPTOR,
                LAUNCH_NAMESPACE
                    .eq(NAMESPACE)
                    .and(LAUNCH_CANONICAL_TENANT.eq(fixture.canonicalTenantId()))
                    .and(LAUNCH_REQUEST_ID.eq(fixture.controlPlaneRequestId()))))
        .isEqualTo(1);

    ResolvedLaunchDescriptorDto readback =
        launchDescriptorService.getLaunchDescriptor(
            UUID.randomUUID(),
            fixture.canonicalTenantId(),
            fixture.source().worldSlug(),
            fixture.controlPlaneRequestId(),
            original.authoredWorldBinding().requestDigest(),
            original.authoredWorldBinding().resultDigest());
    assertThat(readback).isEqualTo(original);
  }

  @Test
  void concurrentExactRetriesPersistOneOriginalDescriptor() throws Exception {
    Fixture fixture = fixture("cp-concurrent");
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<ResolvedLaunchDescriptorDto> first =
          executor.submit(() -> resolveAfterLatch(fixture, ready, start));
      Future<ResolvedLaunchDescriptorDto> second =
          executor.submit(() -> resolveAfterLatch(fixture, ready, start));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();

      ResolvedLaunchDescriptorDto firstResult = first.get(20, TimeUnit.SECONDS);
      ResolvedLaunchDescriptorDto secondResult = second.get(20, TimeUnit.SECONDS);

      assertThat(secondResult).isEqualTo(firstResult);
      assertThat(
              dsl.fetchCount(
                  LAUNCH_DESCRIPTOR,
                  LAUNCH_NAMESPACE
                      .eq(NAMESPACE)
                      .and(LAUNCH_CANONICAL_TENANT.eq(fixture.canonicalTenantId()))
                      .and(LAUNCH_REQUEST_ID.eq(fixture.controlPlaneRequestId()))))
          .isEqualTo(1);
      LaunchDescriptor persisted =
          launchDescriptorRepository
              .findBoundByRequest(
                  NAMESPACE, fixture.canonicalTenantId(), fixture.controlPlaneRequestId())
              .orElseThrow();
      assertThat(persisted.getLaunchDescriptorId()).isEqualTo(firstResult.launchDescriptorId());
      assertThat(persisted.getResultDigest())
          .isEqualTo(firstResult.authoredWorldBinding().resultDigest());
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void deterministicFailureIsFrozenAcrossDependencyChangeAndConcurrentExactRetries()
      throws Exception {
    Fixture fixture = fixture("cp-frozen-phase");
    fixture.template().setTemplateReferencePhase(TemplateReferencePhase.LEGACY);
    gameTemplateRepository.save(fixture.template());

    assertThatThrownBy(() -> launchDescriptorService.resolveLaunchDescriptor(fixture.request()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "TEMPLATE_REFERENCE_PHASE_NOT_ENFORCED: template reference phase is not enforced");

    LaunchDescriptor failed =
        launchDescriptorRepository
            .findBoundByRequest(
                NAMESPACE, fixture.canonicalTenantId(), fixture.controlPlaneRequestId())
            .orElseThrow();
    assertThat(failed.getOutcomeStatus()).isEqualTo(LaunchDescriptor.OUTCOME_FAILED);
    assertThat(failed.getFailureCode()).isEqualTo("TEMPLATE_REFERENCE_PHASE_NOT_ENFORCED");
    assertThat(failed.getFailureMessage())
        .isEqualTo(
            "TEMPLATE_REFERENCE_PHASE_NOT_ENFORCED: template reference phase is not enforced");
    assertThat(failed.getRequestDigest()).isEqualTo(fixture.request().requestDigest());
    assertThat(failed.getOriginalRequestJson()).isNotBlank();
    assertThat(failed.getSourceEvidenceJson()).isNotBlank();
    assertDescriptorSourceTuple(failed, fixture.source());
    assertThat(failed.getLaunchDescriptorId()).isNull();
    assertThat(failed.getGameTemplateId()).isNull();
    assertThat(failed.getVersionId()).isNull();
    assertThat(failed.getReleaseBundleId()).isNull();
    assertThat(failed.getResultDigest()).isNull();
    assertFailedShapeRejected(failed, "cp-frozen-null-schema", true);
    assertFailedShapeRejected(failed, "cp-frozen-null-failure-code", false);
    assertThat(
            dsl.fetchCount(
                LAUNCH_DESCRIPTOR,
                LAUNCH_NAMESPACE
                    .eq(NAMESPACE)
                    .and(LAUNCH_CANONICAL_TENANT.eq(fixture.canonicalTenantId()))
                    .and(LAUNCH_REQUEST_ID.eq(fixture.controlPlaneRequestId()))))
        .isEqualTo(1);

    fixture.template().setTemplateReferencePhase(TemplateReferencePhase.ENFORCED);
    gameTemplateRepository.save(fixture.template());

    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<String> first = executor.submit(() -> resolveFailureAfterLatch(fixture, ready, start));
      Future<String> second =
          executor.submit(() -> resolveFailureAfterLatch(fixture, ready, start));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(failed.getFailureMessage());
      assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(failed.getFailureMessage());
    } finally {
      start.countDown();
      executor.shutdownNow();
    }

    assertThatThrownBy(() ->
            launchDescriptorService.resolveLaunchDescriptor(
                fixture.requestWithPatch("different-patch")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("control-plane request identity was reused with changed input");

    ResolvedLaunchDescriptorDto freshAttempt =
        launchDescriptorService.resolveLaunchDescriptor(fixture.request("cp-frozen-phase-fresh"));
    assertThat(freshAttempt.versionId()).isEqualTo(fixture.version().getId());
    assertThat(
            launchDescriptorRepository
                .findBoundByRequest(NAMESPACE, fixture.canonicalTenantId(), "cp-frozen-phase-fresh")
                .orElseThrow()
                .getOutcomeStatus())
        .isEqualTo(LaunchDescriptor.OUTCOME_SUCCESS);
  }

  @Test
  void corruptFailureReadbackRollsBackTheOutcomeInsert() {
    Fixture fixture = fixture("cp-corrupt-failure-readback");
    fixture.template().setTemplateReferencePhase(TemplateReferencePhase.LEGACY);
    gameTemplateRepository.save(fixture.template());
    LaunchDescriptorRepository corruptingRepository =
        new LaunchDescriptorRepository(dsl) {
          @Override
          public LaunchDescriptor insertImmutable(LaunchDescriptor descriptor) {
            LaunchDescriptor persisted = super.insertImmutable(descriptor);
            persisted.setFailureCode("UNRECOGNIZED_FAILURE");
            return persisted;
          }
        };
    LaunchDescriptorServiceImpl corruptingService =
        new LaunchDescriptorServiceImpl(
            gameTemplateRepository,
            corruptingRepository,
            versionRepository,
            Mockito.mock(PublishedReleaseBundleService.class),
            Mockito.mock(TemplateRemapSetService.class),
            authoredWorldSourceRepository,
            new ObjectMapper());
    ReflectionTestUtils.setField(corruptingService, "workloadNamespace", NAMESPACE);
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);

    assertThatThrownBy(() ->
            transaction.execute(
                status -> corruptingService.resolveLaunchDescriptor(fixture.request())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("stored failure is not the exact immutable request outcome");

    assertThat(
            launchDescriptorRepository.findBoundByRequest(
                NAMESPACE, fixture.canonicalTenantId(), fixture.controlPlaneRequestId()))
        .isEmpty();
  }

  @Test
  void concurrentSuccessAndFailureCandidatesPersistOnlyTheFirstOutcome() throws Exception {
    Fixture fixture = fixture("cp-mixed-candidates");
    CountDownLatch lockArrivals = new CountDownLatch(2);
    CountDownLatch viewReached = new CountDownLatch(1);
    CountDownLatch continueResolution = new CountDownLatch(1);
    LaunchDescriptorRepository serializedRepository =
        new LaunchDescriptorRepository(dsl) {
          @Override
          public void lockBoundRequest(String targetNamespace, UUID tenantId, String requestId) {
            lockArrivals.countDown();
            super.lockBoundRequest(targetNamespace, tenantId, requestId);
          }
        };
    LaunchDescriptorServiceImpl failureCandidate =
        candidateForPhase(
            fixture,
            serializedRepository,
            TemplateReferencePhase.LEGACY,
            viewReached,
            continueResolution);
    LaunchDescriptorServiceImpl successCandidate =
        candidateForPhase(
            fixture,
            serializedRepository,
            TemplateReferencePhase.ENFORCED,
            viewReached,
            continueResolution);
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<String> first =
          executor.submit(
              () -> resolveCandidateInOwnerTransaction(failureCandidate, fixture, ready, start));
      Future<String> second =
          executor.submit(
              () -> resolveCandidateInOwnerTransaction(successCandidate, fixture, ready, start));
      assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      assertThat(viewReached.await(10, TimeUnit.SECONDS)).isTrue();
      assertThat(lockArrivals.await(10, TimeUnit.SECONDS)).isTrue();
      continueResolution.countDown();

      String firstResult = first.get(20, TimeUnit.SECONDS);
      String secondResult = second.get(20, TimeUnit.SECONDS);
      assertThat(secondResult).isEqualTo(firstResult);
      LaunchDescriptor stored =
          launchDescriptorRepository
              .findBoundByRequest(
                  NAMESPACE, fixture.canonicalTenantId(), fixture.controlPlaneRequestId())
              .orElseThrow();
      assertThat(stored.getOutcomeStatus())
          .isEqualTo(
              firstResult.startsWith("FAILED:")
                  ? LaunchDescriptor.OUTCOME_FAILED
                  : LaunchDescriptor.OUTCOME_SUCCESS);
      assertThat(
              dsl.fetchCount(
                  LAUNCH_DESCRIPTOR,
                  LAUNCH_NAMESPACE
                      .eq(NAMESPACE)
                      .and(LAUNCH_CANONICAL_TENANT.eq(fixture.canonicalTenantId()))
                      .and(LAUNCH_REQUEST_ID.eq(fixture.controlPlaneRequestId()))))
          .isEqualTo(1);
    } finally {
      continueResolution.countDown();
      start.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void rolledBackDescriptorInsertLeavesNoCanonicalOrPrivateRequestClaim() {
    Fixture fixture = fixture("cp-rollback");
    AuthoredWorldLaunchDescriptorEvidence evidence = evidence(fixture, "ld-rollback-candidate");
    LaunchDescriptor candidate = entity(evidence, fixture);
    candidate.setOutcomeStatus(LaunchDescriptor.OUTCOME_SUCCESS);
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);

    assertThatThrownBy(() ->
            transaction.execute(status -> {
              launchDescriptorRepository.insertImmutable(candidate);
              throw new IllegalStateException("force owner transaction rollback");
            }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("force owner transaction rollback");

    assertThat(
            launchDescriptorRepository.findBoundByRequest(
                NAMESPACE, fixture.canonicalTenantId(), fixture.controlPlaneRequestId()))
        .isEmpty();
    assertThat(
            launchDescriptorRepository.findByPrivateRequest(
                fixture.privateSourceTenantKey(), fixture.controlPlaneRequestId()))
        .isEmpty();
    ResolvedLaunchDescriptorDto committed =
        launchDescriptorService.resolveLaunchDescriptor(fixture.request());
    assertThat(committed.authoredWorldBinding().requestDigest())
        .isEqualTo(evidence.requestDigest());
  }

  private Fixture fixture(String controlPlaneRequestId) {
    String privateTenantKey = privateTenantKey();
    Game sourceGame = new Game();
    sourceGame.setTenantId(privateTenantKey);
    sourceGame.setName("Launch Source " + UUID.randomUUID());
    sourceGame.setDescription("Persisted fresh Game Design tenant source");
    Game persistedGame =
        new TransactionTemplate(transactionManager)
            .execute(status -> gameRepository.save(sourceGame));
    assertThat(persistedGame).isNotNull();

    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    AuthoredWorldSourceEvidence source =
        new TransactionTemplate(transactionManager)
            .execute(status ->
                authoredWorldSourceRepository.register(
                    NAMESPACE,
                    UUID.randomUUID(),
                    persistedGame.getCanonicalTenantId(),
                    "tenant-" + suffix,
                    "world-" + suffix,
                    "Launch World 🐉"));
    assertThat(source).isNotNull();

    Version version = new Version();
    version.setTenantId(privateTenantKey);
    version.setVersionNumber(1);
    version.setVersionState(VersionLifecycleState.PUBLISHED);
    version.setVersionStateEpoch(1L);
    version.setNotes("synthetic release storage proof fixture");
    version.setUpdatedAt(LocalDateTime.now());
    version = versionRepository.save(version);

    GameTemplate template = new GameTemplate();
    template.setTenantId(privateTenantKey);
    template.setName("Launch Template " + suffix);
    template.setDescription("Persisted descriptor resolution fixture");
    template.setConfig("{}");
    template.setDefaultVersionId(version.getId());
    template.setDefaultRuntimeFlagsJson("{}");
    template.setTemplateReferencePhase(TemplateReferencePhase.ENFORCED);
    template = gameTemplateRepository.save(template);

    // This row exercises descriptor storage and resolution only; it is not live publication proof.
    PublishedReleaseBundle bundle = new PublishedReleaseBundle();
    bundle.setTenantId(privateTenantKey);
    bundle.setVersionId(version.getId());
    bundle.setVersionNumber(1);
    bundle.setAttestationSchemaVersion("v1");
    bundle.setPublishWorkflowId("synthetic-storage-proof-" + suffix);
    bundle.setManifestHash("sha256:" + "e".repeat(64));
    bundle.setGenerationConfigRevision("gen-rev:" + suffix + ":" + "g".repeat(180));
    bundle.setRequiredManifestAssetKeysJson("[]");
    bundle.setParticipantDigestsJson("[]");
    bundle.setScriptOnly(false);
    bundle = publishedReleaseBundleRepository.save(bundle);

    return new Fixture(
        controlPlaneRequestId,
        persistedGame.getCanonicalTenantId(),
        privateTenantKey,
        source,
        version,
        template,
        bundle);
  }

  private void assertFailedShapeRejected(
      LaunchDescriptor failed, String controlPlaneRequestId, boolean nullSchemaVersion) {
    assertThatThrownBy(() ->
            dsl.execute(
                """
                INSERT INTO launch_descriptor (
                    tenant_id,
                    control_plane_request_id,
                    request_hash,
                    descriptor_schema_version,
                    target_namespace,
                    canonical_tenant_id,
                    world_slug,
                    authored_world_source_operation_id,
                    authored_world_source_evidence_digest,
                    request_digest,
                    original_request_json,
                    source_evidence_json,
                    outcome_status,
                    failure_code,
                    failure_message)
                VALUES (?, ?, ?, CAST(? AS SMALLINT), ?, CAST(? AS UUID), ?,
                        CAST(? AS UUID), ?, ?, ?, ?, 'FAILED', CAST(? AS VARCHAR(64)), ?)
                """,
                failed.getTenantId(),
                controlPlaneRequestId,
                failed.getRequestHash(),
                nullSchemaVersion ? null : failed.getDescriptorSchemaVersion(),
                failed.getTargetNamespace(),
                failed.getCanonicalTenantId(),
                failed.getWorldSlug(),
                failed.getAuthoredWorldSourceOperationId(),
                failed.getAuthoredWorldSourceEvidenceDigest(),
                failed.getRequestDigest(),
                failed.getOriginalRequestJson(),
                failed.getSourceEvidenceJson(),
                nullSchemaVersion ? failed.getFailureCode() : null,
                failed.getFailureMessage()))
        .isInstanceOf(DataIntegrityViolationException.class)
        .hasStackTraceContaining("ck_launch_descriptor_authored_binding_complete");
  }

  private ResolvedLaunchDescriptorDto resolveAfterLatch(
      Fixture fixture, CountDownLatch ready, CountDownLatch start) {
    ready.countDown();
    await(start);
    return launchDescriptorService.resolveLaunchDescriptor(fixture.request());
  }

  private String resolveFailureAfterLatch(
      Fixture fixture, CountDownLatch ready, CountDownLatch start) {
    ready.countDown();
    await(start);
    try {
      launchDescriptorService.resolveLaunchDescriptor(fixture.request());
      return "unexpected success";
    } catch (IllegalArgumentException exception) {
      return exception.getMessage();
    }
  }

  private String resolveCandidateInOwnerTransaction(
      LaunchDescriptorServiceImpl service,
      Fixture fixture,
      CountDownLatch ready,
      CountDownLatch start) {
    ready.countDown();
    await(start);
    return new TransactionTemplate(transactionManager)
        .execute(status -> {
          try {
            return "SUCCESS:"
                + service
                    .resolveLaunchDescriptor(fixture.request())
                    .authoredWorldBinding()
                    .resultDigest();
          } catch (IllegalArgumentException exception) {
            return "FAILED:" + exception.getMessage();
          }
        });
  }

  private LaunchDescriptorServiceImpl candidateForPhase(
      Fixture fixture,
      LaunchDescriptorRepository repository,
      TemplateReferencePhase phase,
      CountDownLatch viewReached,
      CountDownLatch continueResolution) {
    GameTemplateRepository templateRepository = Mockito.mock(GameTemplateRepository.class);
    GameTemplateLaunchConfigView view = Mockito.mock(GameTemplateLaunchConfigView.class);
    Mockito.when(view.getId()).thenReturn(fixture.template().getId());
    Mockito.when(view.getTenantId()).thenReturn(fixture.privateSourceTenantKey());
    Mockito.when(view.getDefaultVersionId()).thenReturn(fixture.version().getId());
    Mockito.when(view.getDefaultRuntimeFlagsJson()).thenReturn("{}");
    Mockito.when(view.getTemplateReferencePhase())
        .thenAnswer(invocation -> {
          viewReached.countDown();
          await(continueResolution);
          return phase;
        });
    Mockito.when(
            templateRepository.findLaunchConfigByTenantIdAndId(
                fixture.privateSourceTenantKey(), fixture.template().getId()))
        .thenReturn(java.util.Optional.of(view));
    LaunchDescriptorServiceImpl service =
        new LaunchDescriptorServiceImpl(
            templateRepository,
            repository,
            versionRepository,
            publishedReleaseBundleService,
            Mockito.mock(TemplateRemapSetService.class),
            authoredWorldSourceRepository,
            new ObjectMapper());
    ReflectionTestUtils.setField(service, "workloadNamespace", NAMESPACE);
    return service;
  }

  private void await(CountDownLatch latch) {
    try {
      if (!latch.await(10, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting for descriptor retry race");
      }
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "Interrupted while waiting for descriptor retry race", exception);
    }
  }

  private AuthoredWorldLaunchDescriptorEvidence evidence(Fixture fixture, String descriptorId) {
    return AuthoredWorldLaunchDescriptorEvidence.create(
        fixture.request(),
        descriptorId,
        fixture.version().getId(),
        false,
        null,
        "{}",
        fixture.bundle().getGenerationConfigRevision(),
        fixture.version().getVersionStateEpoch(),
        fixture.bundle().getId(),
        "release-bundle:"
            + fixture.canonicalTenantId()
            + ":"
            + fixture.version().getId()
            + ":"
            + fixture.bundle().getId(),
        false,
        null);
  }

  private LaunchDescriptor entity(AuthoredWorldLaunchDescriptorEvidence evidence, Fixture fixture) {
    LaunchDescriptor descriptor = new LaunchDescriptor();
    descriptor.setLaunchDescriptorId(evidence.launchDescriptorId());
    descriptor.setTenantId(fixture.privateSourceTenantKey());
    descriptor.setGameTemplateId(evidence.gameTemplateId());
    descriptor.setControlPlaneRequestId(evidence.controlPlaneRequestId());
    descriptor.setRequestHash(evidence.requestDigest());
    descriptor.setVersionId(evidence.versionId());
    descriptor.setScriptPatchVersion(evidence.scriptPatchVersion());
    descriptor.setRuntimeFlagsJson(evidence.runtimeFlagsJson());
    descriptor.setGenerationConfigRevision(evidence.generationConfigRevision());
    descriptor.setVersionStateEpoch(evidence.versionStateEpoch());
    descriptor.setReleaseBundleId(evidence.releaseBundleId());
    descriptor.setPublishedReleaseBundleRef(evidence.publishedReleaseBundleRef());
    descriptor.setRemapSetId(evidence.remapSetId());
    descriptor.setDescriptorSchemaVersion(evidence.schemaVersion());
    descriptor.setTargetNamespace(evidence.targetNamespace());
    descriptor.setCanonicalTenantId(evidence.canonicalTenantId().toString());
    descriptor.setAuthoredWorldSourceTenantSlug(fixture.source().tenantSlug());
    descriptor.setWorldSlug(evidence.worldSlug());
    descriptor.setAuthoredWorldSourceOperationId(
        evidence.authoredWorldSourceOperationId().toString());
    descriptor.setAuthoredWorldSourceGameRowId(fixture.source().sourceGameRowId());
    descriptor.setAuthoredWorldSourceGameTenantKey(fixture.source().sourceGameTenantKey());
    descriptor.setAuthoredWorldSourceProvenanceKind(fixture.source().provenanceKind());
    descriptor.setAuthoredWorldSourceEvidenceDigest(evidence.authoredWorldSourceEvidenceDigest());
    descriptor.setRequestDigest(evidence.requestDigest());
    descriptor.setResultDigest(evidence.resultDigest());
    descriptor.setOriginalRequestJson(json(evidence.request()));
    descriptor.setSourceEvidenceJson(json(fixture.source()));
    return descriptor;
  }

  private String json(Object value) {
    try {
      return new ObjectMapper().writeValueAsString(value);
    } catch (Exception exception) {
      throw new IllegalStateException("Test evidence serialization failed", exception);
    }
  }

  /** Seeds the immutable source/binding shape written before V41 added automatic delivery. */
  private void migrate(DriverManagerDataSource dataSource, String schema, MigrationVersion target) {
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
    if (target != null) {
      configuration.target(target);
    }
    configuration.load().migrate();
  }

  // Compare every column that existed before the migration, including xmin. New columns
  // remain separate facts and are never interpreted as manufactured historical authority.
  private String privateTenantKey() {
    return "src-" + UUID.randomUUID().toString().replace("-", "");
  }

  private void assertDescriptorSourceTuple(
      LaunchDescriptor descriptor, AuthoredWorldSourceEvidence source) {
    assertThat(descriptor.getTargetNamespace()).isEqualTo(source.targetNamespace());
    assertThat(descriptor.getCanonicalTenantId()).isEqualTo(source.canonicalTenantId().toString());
    assertThat(descriptor.getAuthoredWorldSourceTenantSlug()).isEqualTo(source.tenantSlug());
    assertThat(descriptor.getWorldSlug()).isEqualTo(source.worldSlug());
    assertThat(descriptor.getAuthoredWorldSourceOperationId())
        .isEqualTo(source.operationId().toString());
    assertThat(descriptor.getAuthoredWorldSourceGameRowId()).isEqualTo(source.sourceGameRowId());
    assertThat(descriptor.getAuthoredWorldSourceGameTenantKey())
        .isEqualTo(source.sourceGameTenantKey());
    assertThat(descriptor.getAuthoredWorldSourceProvenanceKind())
        .isEqualTo(source.provenanceKind());
    assertThat(descriptor.getAuthoredWorldSourceEvidenceDigest())
        .isEqualTo(source.evidenceDigest());
  }

  private record Fixture(
      String controlPlaneRequestId,
      UUID canonicalTenantId,
      String privateSourceTenantKey,
      AuthoredWorldSourceEvidence source,
      Version version,
      GameTemplate template,
      PublishedReleaseBundle bundle) {
    AuthoredWorldLaunchDescriptorEvidence.Request request() {
      return request(controlPlaneRequestId);
    }

    AuthoredWorldLaunchDescriptorEvidence.Request request(String requestId) {
      return new AuthoredWorldLaunchDescriptorEvidence.Request(
          NAMESPACE,
          requestId,
          canonicalTenantId,
          source.worldSlug(),
          source.operationId(),
          source.evidenceDigest(),
          template.getId(),
          false,
          null,
          false,
          null,
          false,
          null,
          false,
          null);
    }

    AuthoredWorldLaunchDescriptorEvidence.Request requestWithPatch(String patch) {
      return new AuthoredWorldLaunchDescriptorEvidence.Request(
          NAMESPACE,
          controlPlaneRequestId,
          canonicalTenantId,
          source.worldSlug(),
          source.operationId(),
          source.evidenceDigest(),
          template.getId(),
          true,
          patch,
          false,
          null,
          false,
          null,
          false,
          null);
    }
  }

  private String sha256(String repeatedCharacter) {
    return "sha256:" + repeatedCharacter.repeat(64);
  }

  private record AuthoredWorldSourceFixture(
      String targetNamespace,
      UUID canonicalTenantId,
      String tenantSlug,
      String worldSlug,
      UUID operationId,
      Long sourceGameRowId,
      String sourceGameTenantKey,
      String provenanceKind,
      String evidenceDigest) {}
}
