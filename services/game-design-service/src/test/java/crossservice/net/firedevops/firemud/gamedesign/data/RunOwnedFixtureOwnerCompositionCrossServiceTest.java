package crossservice.net.firedevops.firemud.gamedesign.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.accountservice.client.GameDesignFreshTenantIdentityClient;
import net.firedevops.firemud.accountservice.data.RunOwnedFixtureDemoTenantEnrollmentDriver;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountCapacityRefusalBudgetRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantAuthorityEventRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantEntitlementOutboxRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.FreshTenantIdentityEnrollmentService;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.ResolvedGrpcTlsMaterial;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceDigest;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.gamedesign.GameDesignServiceApplication;
import net.firedevops.firemud.gamedesign.data.ChunkedText;
import net.firedevops.firemud.gamedesign.data.RunOwnedFixtureOwnerReadAuthorization;
import net.firedevops.firemud.gamedesign.data.TestDataSeederIntegrationSupport;
import net.firedevops.firemud.gamedesign.service.impl.RunOwnedFixtureAuthoredWorldSourceReadGrpcService;
import net.firedevops.firemud.gamedesign.service.impl.RunOwnedFixtureAuthoredWorldVersionStateGrpcService;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldVersionStateServiceGrpc;
import net.firedevops.firemud.gamesession.data.RunOwnedCanonicalLaunchPreparationOwner;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalInstanceLaunchRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalRealmCatalogRepository;
import net.firedevops.firemud.gamesession.service.impl.GameSessionControlPlaneGrpcService;
import net.firedevops.firemud.test.NoGrpcServerTestConfiguration;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidence;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider;
import net.firedevops.firemud.worldmanagement.data.RunOwnedWorldFixedPresetResources;
import net.firedevops.firemud.worldmanagement.service.impl.WorldLifecycleCommandServiceImpl;
import net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociationRepository;
import net.firedevops.firemud.worldmanagement.tenant.WorldRuntimeInstallationRegistry;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
    classes = GameDesignServiceApplication.class,
    properties = {
      "spring.profiles.active=test",
      "spring.config.import=file:src/main/resources/application.yml",
      "firemud.smoke.seed-demo-runtime.enabled=true",
      "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=false",
      "spring.flyway.clean-disabled=false",
      "firemud.auth.jwt-secret=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      "firemud.grpc.plaintext=true",
      "firemud.grpc.workload-namespace=dev",
      "spring.grpc.server.port=0",
      "asset.store.endpoint=http://localhost:9000",
      "asset.store.bucket=test-bucket",
      "asset.store.region=us-east-1",
      "asset.store.access-key=test-access-key",
      "asset.store.secret-key=test-secret-key"
    })
@Import(NoGrpcServerTestConfiguration.class)
class RunOwnedFixtureOwnerCompositionCrossServiceTest extends TestDataSeederIntegrationSupport {
  private static final String PREPARE_RUN_OWNED_FIXTURE = "prepareRunOwnedFixture";

  @Container
  static PostgreSQLContainer<?> composedGameSessionPostgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static PostgreSQLContainer<?> composedWorldPostgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void accountEnrollmentValidatesImmutableFixtureRefusalLimit(
      boolean mismatchedLimit, @TempDir Path work) throws Exception {
    var fixture = prepareFixture(work);
    configureSeeder(fixture);
    seeder.run(new DefaultApplicationArguments(new String[] {}));
    var capability =
        net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec
            .parseCapability(Files.readAllBytes(fixture.capabilityPath()));
    var receipt =
        net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec
            .parseSourceReceipt(Files.readAllBytes(fixture.receiptPath()), capability);
    var tenant = receipt.creationEvidence().canonicalTenantId();

    var designLeaf =
        issueFixedReadLeaf(
            fixture,
            "account-enrollment-design",
            "spiffe://firemud/ns/dev/sa/game-design-service",
            true);
    var accountLeaf =
        issueFixedReadLeaf(
            fixture,
            "account-enrollment-client",
            "spiffe://firemud/ns/dev/sa/account-service",
            false);
    var channels = new CopyOnWriteArrayList<ManagedChannel>();
    var rpc =
        net.firedevops.firemud.gamedesign.v1.TenantIdentityServiceGrpc
            .getResolveFreshTenantCreationMethod();
    Server server =
        fixedProductionServer(
            fixture,
            designLeaf,
            Set.of(rpc.getFullMethodName()),
            new net.firedevops.firemud.gamedesign.service.impl.TenantIdentityGrpcService(
                creationRepository, NAMESPACE));
    try (var accountPostgres = new PostgreSQLContainer<>(TestContainerImages.postgres());
        var client =
            fixtureIdentityClient(
                fixture, accountLeaf.certificate(), accountLeaf.privateKey(), server, channels)) {
      accountPostgres.start();
      var account = composedOwnerDatabase(accountPostgres, "account-service", "account_service");
      client.init();
      var dsl = account.dsl();
      var identity = new FreshTenantIdentityAssociationRepository(dsl, NAMESPACE);
      var generations = new AccountAuthorityGenerationRepository(dsl);
      var outbox = new AccountTenantEntitlementOutboxRepository(dsl);
      var tenantEvents =
          new AccountTenantAuthorityEventRepository(
              dsl, new AccountAuthorityOutboxRepository(dsl), outbox, identity, generations);
      var demos =
          new AccountDemoTenantEntitlementRepository(
              dsl, identity, generations, outbox, tenantEvents);
      var tx =
          new org.springframework.transaction.support.TransactionTemplate(account.transactions());
      tx.setPropagationBehavior(
          org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
      tx.setIsolationLevel(
          org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
      var enrollment = new FreshTenantIdentityEnrollmentService(client, identity, generations, tx);
      if (mismatchedLimit) {
        // Retain the same legitimate fixture birth and a different immutable owner limit, but
        // no demo entitlement; this isolates budget validation from capacity-birth validation.
        enrollment.enrollAndInitialize(
            receipt.creationEvidence().creationRequestId(),
            receipt.creationEvidence().requestDigest(),
            creation -> {
              dsl.execute(
                  "INSERT INTO account_run_owned_fixture_capacity_birth"
                      + " (tenant_uuid, fixture_operation_id, run_id, compose_project,"
                      + " creation_evidence_digest, fixture_policy_evidence_digest)"
                      + " VALUES (?, ?, ?, ?, ?, ?)",
                  tenant,
                  creation.creationRequestId(),
                  fixture.runId(),
                  fixture.composeProjectName(),
                  creation.evidenceDigest(),
                  receipt.fixturePolicySeal().evidenceDigest());
              new AccountCapacityRefusalBudgetRepository(dsl).provision(tenant, 127);
            });
      }
      var retainedBudget =
          mismatchedLimit
              ? dsl.fetchSingle(
                      "SELECT *, xmin::text AS row_version FROM account_capacity_origin_refusal_budget"
                          + " WHERE tenant_uuid = ?",
                      tenant)
                  .intoMap()
              : null;
      for (int attempt = 0; attempt < 2; attempt++) {
        var driver =
            new RunOwnedFixtureDemoTenantEnrollmentDriver(
                enrollment,
                demos,
                dsl,
                true,
                fixture.capabilityPath(),
                fixture.receiptPath(),
                fixture.runId(),
                fixture.composeProjectName());
        driver.enrollWhenReady();
        assertThat(driver.enrolled())
            .as("Account enrollment pass %s", attempt + 1)
            .isEqualTo(!mismatchedLimit);
        var retainedIdentity = tx.execute(status -> identity.read(tenant));
        assertThat(retainedIdentity).contains(receipt.creationEvidence());
        assertThat(
                dsl.fetch(
                    "SELECT fixture_operation_id, run_id, compose_project, creation_evidence_digest,"
                        + " fixture_policy_evidence_digest FROM account_run_owned_fixture_capacity_birth"
                        + " WHERE tenant_uuid = ?",
                    tenant))
            .singleElement()
            .satisfies(row -> {
              assertThat(row.get("fixture_operation_id", UUID.class))
                  .isEqualTo(receipt.creationEvidence().creationRequestId());
              assertThat(row.get("run_id", String.class)).isEqualTo(fixture.runId());
              assertThat(row.get("compose_project", String.class))
                  .isEqualTo(fixture.composeProjectName());
              assertThat(row.get("creation_evidence_digest", String.class))
                  .isEqualTo(receipt.creationEvidence().evidenceDigest());
              assertThat(row.get("fixture_policy_evidence_digest", String.class))
                  .isEqualTo(receipt.fixturePolicySeal().evidenceDigest());
            });
        assertThat(
                dsl.fetch(
                    "SELECT creation_evidence_digest FROM account_tenant_capacity_usage"
                        + " WHERE tenant_uuid = ? AND fixture_birth_tenant_uuid = ?"
                        + " AND owner_service = 'game-session-service'",
                    tenant,
                    tenant))
            .singleElement()
            .satisfies(row ->
                assertThat(row.get(0, String.class))
                    .isEqualTo(receipt.creationEvidence().evidenceDigest()));
        assertThat(
                dsl.fetch(
                    "SELECT maximum_refusals FROM account_capacity_origin_refusal_budget"
                        + " WHERE tenant_uuid = ?",
                    tenant))
            .singleElement()
            .satisfies(row ->
                assertThat(row.get(0, Integer.class)).isEqualTo(mismatchedLimit ? 127 : 128));
        assertThat(dsl.fetchCount(org.jooq.impl.DSL.table("account_demo_tenant_entitlements")))
            .isEqualTo(mismatchedLimit ? 0 : 1);
        assertThat(
                dsl.fetchCount(
                    org.jooq.impl.DSL.table("account_demo_tenant_entitlement_operations")))
            .isEqualTo(mismatchedLimit ? 0 : 1);
        assertThat(
                dsl.fetchCount(org.jooq.impl.DSL.table("account_tenant_entitlement_outbox_events")))
            .isEqualTo(mismatchedLimit ? 0 : 1);
        if (mismatchedLimit) {
          assertThat(
                  dsl.fetchSingle(
                          "SELECT *, xmin::text AS row_version FROM account_capacity_origin_refusal_budget"
                              + " WHERE tenant_uuid = ?",
                          tenant)
                      .intoMap())
              .isEqualTo(retainedBudget);
        }
        assertThat(dsl.fetchCount(org.jooq.impl.DSL.table("account_tenant_capacity_reservations")))
            .isZero();
      }
    } finally {
      channels.forEach(ManagedChannel::shutdownNow);
      server.shutdownNow();
    }
  }

  @Test
  void actualProducerAndCanonicalOwnersComposeOverMutualTlsOwnerReads(@TempDir Path testDirectory)
      throws Exception {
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

    Map<String, java.util.function.Supplier<Object>> postgresProperties = new LinkedHashMap<>();
    PostgresBackedServiceTestSupport.registerPostgresService(
        postgresProperties::put, postgres, "game_design_service");
    String expectedFlywayLocations =
        postgresProperties.get("spring.flyway.locations").get().toString();
    assertThat(
            java.util.Arrays.stream(flyway.getConfiguration().getLocations())
                .map(org.flywaydb.core.api.Location::getDescriptor)
                .toList())
        .containsExactlyInAnyOrder(expectedFlywayLocations.split(","));

    Fixture fixture = prepareFixture(testDirectory);
    configureSeeder(fixture);
    seeder.run(new DefaultApplicationArguments(new String[] {}));
    byte[] originalReceipt = Files.readAllBytes(fixture.receiptPath());
    var capability =
        net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec
            .parseCapability(Files.readAllBytes(fixture.capabilityPath()));
    var receipt =
        net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec
            .parseSourceReceipt(originalReceipt, capability);
    var gsDatabase =
        composedOwnerDatabase(composedGameSessionPostgres, "game-session-service", "composed_gs");
    var worldDatabase =
        composedOwnerDatabase(composedWorldPostgres, "world-management-service", "composed_world");
    assertThat(
            worldDatabase
                .dsl()
                .fetchSingle(
                    "SELECT count(*) AS count FROM flyway_schema_history "
                        + "WHERE success AND type='SQL' AND version IS NOT NULL")
                .get("count", Long.class))
        .isEqualTo(worldDatabase.versionedSqlMigrationCount());
    assertThat(
            worldDatabase
                .dsl()
                .fetch(
                    "SELECT version FROM flyway_schema_history WHERE success "
                        + "AND version IN ('1009', '1009.1', '1010') ORDER BY installed_rank")
                .getValues("version", String.class))
        .containsExactly("1009", "1009.1", "1010");
    // Consume unused real allocator values to exercise unequal private Version/instance numbers.
    // Numeric values can naturally coincide across services; authority comes from typed owner
    // bindings.
    worldDatabase
        .dsl()
        .fetchSingle(
            "SELECT nextval(pg_get_serial_sequence('world_authored_version_identity', 'local_version_key'))");
    worldDatabase
        .dsl()
        .fetchSingle("SELECT nextval('world_canonical_private_game_instance_key_seq')");
    worldDatabase.dsl().fetchSingle("SELECT nextval('world_instance_id_seq')");
    var catalog =
        new GameSessionCanonicalRealmCatalogRepository(
            gsDatabase.dsl(), gsDatabase.transactions(), NAMESPACE);
    var launchOwner =
        new GameSessionCanonicalInstanceLaunchRepository(
            gsDatabase.dsl(), gsDatabase.transactions(), NAMESPACE, catalog);
    var beanFactory = new org.springframework.beans.factory.support.StaticListableBeanFactory();
    beanFactory.addBean("actualLaunchOwner", launchOwner);
    var gsTls =
        fixedReadTls(
            fixture,
            fixture.gameSessionCertificatePath(),
            fixture.gameSessionCertificatePath().resolveSibling("game-session.key"));
    var worldTls =
        fixedReadTls(
            fixture,
            fixture.worldManagementCertificatePath(),
            fixture.worldManagementCertificatePath().resolveSibling("world-management.key"));
    var preparationOwner =
        new RunOwnedCanonicalLaunchPreparationOwner(
            true,
            fixture.capabilityPath().toString(),
            fixture.receiptPath().toString(),
            fixture.runId(),
            fixture.composeProjectName(),
            gsTls,
            beanFactory.getBeanProvider(GameSessionCanonicalInstanceLaunchRepository.class),
            NAMESPACE);
    // The explicit production owner verifies real producer files and original mounted pins,
    // creates the canonical STARTING allocation, and independently reads it back. No test-only GS
    // carrier or scheduled coordinator path is used.
    var startingOwnerEvidence = preparationOwner.prepareFixedVerifiedFixtureLaunch();
    var gsEvidence = startingOwnerEvidence.launchEvidence();
    var starting = startingOwnerEvidence.launch();
    assertThat(launchOwner.readVerifiedFixtureLaunch(gsEvidence)).isEqualTo(starting);
    assertThat(starting.catalog().association().sourceEvidence())
        .isEqualTo(receipt.creationEvidence());
    assertThat(starting.catalog().snapshot().sourceIntakeReceipt().source())
        .isEqualTo(receipt.sourceEvidence());
    assertThat(starting.status())
        .isEqualTo(
            net.firedevops.firemud.common.gamesession
                .CanonicalGameInstanceLaunchAssociationReadEvidence.CurrentGameInstanceStatus
                .STARTING);
    assertThat(starting.rowVersion()).isZero();
    var controlledInstallation = registerControlledInstallation(worldDatabase, testDirectory);
    var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    var gsHandler = org.mockito.Mockito.spy(actualGsFixtureReadHandler(registry));
    gsHandler.configureRunOwnedFixtureLaunchAssociationReadBoundary(
        preparationOwner, true, NAMESPACE);
    var gdsLeaf =
        issueFixedReadLeaf(
            fixture,
            "composed-game-design-server",
            "spiffe://firemud/ns/dev/sa/game-design-service",
            true);
    var channels = new CopyOnWriteArrayList<ManagedChannel>();
    var factory = composedChannelFactory(channels);
    var servers = new java.util.ArrayList<Server>();
    net.firedevops.firemud.worldmanagement.client.GameDesignClient remoteDesign = null;
    RunOwnedCanonicalWorldLaunchEvidenceProvider provider = null;
    WorldLifecycleCommandServiceImpl commands = null;
    var fixedOwnerContext = actualFixedReadContext(fixture);
    try {
      Server gdsServer =
          fixedProductionServer(
              fixture,
              gdsLeaf,
              Set.of(
                  "gamedesign.v1.GameDesignService/GetLaunchDescriptor",
                  AuthoredWorldSourceReadServiceGrpc.getResolveAuthoredWorldSourceMethod()
                      .getFullMethodName(),
                  AuthoredWorldVersionStateServiceGrpc.getGetAuthoredWorldVersionStateMethod()
                      .getFullMethodName()),
              gameDesignGrpcService,
              fixedOwnerContext.getBean(RunOwnedFixtureAuthoredWorldSourceReadGrpcService.class),
              fixedOwnerContext.getBean(RunOwnedFixtureAuthoredWorldVersionStateGrpcService.class));
      servers.add(gdsServer);
      Server gsServer =
          fixedProductionServer(
              fixture,
              new FixedReadLeaf(
                  fixture.gameSessionCertificatePath(),
                  fixture.gameSessionCertificatePath().resolveSibling("game-session.key")),
              Set.of(
                  net.firedevops.firemud.gamesession.v1.GameSessionControlPlaneServiceGrpc
                      .getGetRunOwnedFixtureLaunchAssociationMethod()
                      .getFullMethodName()),
              gsHandler);
      servers.add(gsServer);
      var endpoints = new ServiceEndpointsProperties();
      endpoints.setGameDesignService("127.0.0.1:" + gdsServer.getPort());
      endpoints.setGameSessionService("127.0.0.1:" + gsServer.getPort());
      remoteDesign =
          new net.firedevops.firemud.worldmanagement.client.GameDesignClient(
              endpoints,
              worldTls,
              factory,
              net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer.noop());
      ReflectionTestUtils.invokeMethod(remoteDesign, "init");
      provider =
          new RunOwnedCanonicalWorldLaunchEvidenceProvider(
              true,
              fixture.capabilityPath().toString(),
              fixture.receiptPath().toString(),
              fixture.runId(),
              fixture.composeProjectName(),
              worldTls,
              remoteDesign,
              endpoints,
              factory,
              NAMESPACE);
      var entityClient =
          org.mockito.Mockito.mock(
              net.firedevops.firemud.worldmanagement.client.EntityManagementClient.class);
      commands =
          actualWorldFixtureCommands(
              worldDatabase,
              provider,
              remoteDesign,
              entityClient,
              endpoints,
              worldTls,
              factory,
              registry);
      var initialProvider = provider;
      var initialCommands = commands;
      var bundle = receipt.launchReadEvidence().publishedReleaseBundle();
      var originalGdsRows = fixedReadOwnerRows();
      var originalGsRows = allComposedOwnerRows(gsDatabase.dsl());
      RunOwnedCanonicalWorldLaunchEvidence worldEvidence =
          withControlledGameSessionPeer(fixture, provider::requireAuthenticatedEvidence);
      var request = exactPreparedWorldRequest(worldEvidence);
      // Freeze through the actual owner before capturing the no-allocation baseline. These
      // controlled installation inputs establish no genuine external installation authority.
      var emptyWorldRows =
          controlledInstallation.withLaunchOwners(
              starting.gameInstanceUuid(), () -> allComposedOwnerRows(worldDatabase.dsl()));
      org.mockito.Mockito.clearInvocations(authoredWorldSourceRepository);
      var changedSource = changedPreparedSourceEvidence(receipt.sourceEvidence());
      org.mockito.Mockito.doReturn(java.util.Optional.of(changedSource))
          .when(authoredWorldSourceRepository)
          .read(any(UUID.class), any(UUID.class), any(String.class), any(String.class));
      org.assertj.core.api.Assertions.assertThatThrownBy(() ->
              withControlledGameSessionPeer(
                  fixture,
                  () ->
                      controlledInstallation.withLaunchOwners(
                          starting.gameInstanceUuid(),
                          () ->
                              ReflectionTestUtils.invokeMethod(
                                  initialCommands,
                                  PREPARE_RUN_OWNED_FIXTURE,
                                  request,
                                  worldEvidence))))
          .isInstanceOf(RuntimeException.class);
      assertThat(allComposedOwnerRows(worldDatabase.dsl())).isEqualTo(emptyWorldRows);
      org.mockito.Mockito.verify(authoredWorldSourceRepository)
          .read(any(UUID.class), any(UUID.class), any(String.class), any(String.class));
      org.mockito.Mockito.doCallRealMethod()
          .when(authoredWorldSourceRepository)
          .read(any(UUID.class), any(UUID.class), any(String.class), any(String.class));
      var prepared =
          withControlledGameSessionPeer(
              fixture,
              () ->
                  controlledInstallation.withLaunchOwners(
                      starting.gameInstanceUuid(),
                      () ->
                          (net.firedevops.firemud.worldmanagement.dto
                                  .WorldInstanceLifecycleSnapshotDto)
                              ReflectionTestUtils.invokeMethod(
                                  initialCommands,
                                  PREPARE_RUN_OWNED_FIXTURE,
                                  request,
                                  worldEvidence)));
      assertThat(prepared).isNotNull();
      assertThat(prepared.status()).isEqualTo("PREPARING");
      assertThat(prepared.lifecycleEpoch()).isEqualTo(1L);
      assertThat(prepared.tenantId()).isEqualTo(request.tenantId());
      assertThat(prepared.gameInstanceId()).isEqualTo(request.gameInstanceId());
      assertThat(prepared.versionId()).isEqualTo(request.versionId());
      var association =
          independentlyReadWorldFixture(worldDatabase.dsl(), starting.gameInstanceUuid());
      var privateKeys = association.worldPrivateKeys();
      // Tenant numbers may coincide; typed World owner receipts establish independent authority.
      assertThat(privateKeys.tenantId())
          .isEqualTo(association.runOwnedFixture().sourceIntakeReceipt().localTenantKey());
      assertThat(association.runOwnedFixture().sourceIntakeReceipt().source())
          .isEqualTo(receipt.sourceEvidence());
      assertThat(association.runOwnedFixture().sourceIntakeReceipt().sourceOperationId())
          .isEqualTo(receipt.sourceEvidence().operationId());
      assertThat(association.versionIdentity().sourceIntakeReceipt())
          .isEqualTo(association.runOwnedFixture().sourceIntakeReceipt());
      assertThat(association.versionIdentity().versionStateEvidence().sourceEvidence())
          .isEqualTo(receipt.sourceEvidence());
      assertThat(association.versionIdentity().versionStateEvidence().canonicalVersionId())
          .isEqualTo(UUID.fromString(bundle.getCanonicalVersionId()));
      assertThat(privateKeys.versionId())
          .isEqualTo(association.versionIdentity().localVersionKey());
      assertThat(association.identity().canonicalGameInstanceId())
          .isEqualTo(starting.gameInstanceUuid());
      assertThat(association.runOwnedFixture().gameSessionTenantId())
          .isEqualTo(starting.catalog().association().gameSessionTenantId());
      assertThat(association.runOwnedFixture().gameSessionGameInstanceId())
          .isEqualTo(starting.gameInstanceId());
      assertThat(privateKeys.gameInstanceId()).isNotEqualTo(starting.gameInstanceId());
      assertThat(privateKeys.versionId()).isNotEqualTo(bundle.getVersionId());
      var stored =
          new net.firedevops.firemud.worldmanagement.repository.WorldInstanceRepository(
                  worldDatabase.dsl())
              .findById(association.worldInstanceId())
              .orElseThrow();
      assertThat(stored.getStatus()).isEqualTo("PREPARING");
      assertThat(stored.getTenantId()).isEqualTo(privateKeys.tenantId());
      assertThat(stored.getGameInstanceId()).isEqualTo(privateKeys.gameInstanceId());
      assertThat(stored.getVersionId()).isEqualTo(privateKeys.versionId());
      assertThat(stored.getLifecycleEpoch()).isEqualTo(1L);
      assertThat(stored.getRowVersion()).isZero();
      var materialized =
          RunOwnedWorldFixedPresetResources.readCommitted(
              worldDatabase.dsl(),
              association,
              association.runOwnedFixture().sourceIntakeReceipt(),
              association.versionIdentity());
      assertThat(materialized.regionCount()).isEqualTo(1);
      assertThat(materialized.zoneCount()).isEqualTo(1);
      assertThat(materialized.roomCount()).isEqualTo(2);
      assertThat(materialized.exitCount()).isEqualTo(2);
      assertThat(materialized.presetContentDigest())
          .isEqualTo(
              RunOwnedWorldFixedPresetResources.plan(
                      association,
                      association.runOwnedFixture().sourceIntakeReceipt(),
                      association.versionIdentity())
                  .expectedContentDigest());
      assertThat(worldDatabase.dsl().fetchCount(DSL.table("world_authored_topology_identity")))
          .isEqualTo(6);
      var definition = RunOwnedWorldFixedPresetResources.definition();
      var expectedTemplateIds = new java.util.ArrayList<UUID>();
      expectedTemplateIds.add(definition.region().templateId());
      expectedTemplateIds.add(definition.zone().templateId());
      definition.rooms().forEach(room -> expectedTemplateIds.add(room.templateId()));
      definition.exits().forEach(exit -> expectedTemplateIds.add(exit.templateId()));
      assertThat(
              worldDatabase
                  .dsl()
                  .fetch("SELECT template_id FROM world_authored_topology_identity")
                  .getValues("template_id", UUID.class))
          .containsExactlyInAnyOrderElementsOf(expectedTemplateIds);
      assertThat(
              worldDatabase.dsl().fetchCount(DSL.table("region_instance"))
                  + worldDatabase.dsl().fetchCount(DSL.table("zone_instance"))
                  + worldDatabase.dsl().fetchCount(DSL.table("room_instance"))
                  + worldDatabase.dsl().fetchCount(DSL.table("room_instance_exit")))
          .isEqualTo(6);
      assertThat(worldDatabase.dsl().fetchCount(DSL.table("world_instance"))).isOne();
      assertThat(worldDatabase.dsl().fetchCount(DSL.table("initial_admission_bind_hold"))).isZero();
      assertThat(worldDatabase.dsl().fetchCount(DSL.table("world_canonical_player_admission_hold")))
          .isZero();
      assertThat(
              worldDatabase
                  .dsl()
                  .fetchCount(DSL.table("world_canonical_instance_activation_operation")))
          .isZero();
      assertThat(worldDatabase.dsl().fetchCount(DSL.table("world_entity_spawn_binding"))).isZero();
      assertThat(
              worldDatabase
                  .dsl()
                  .fetchSingle(
                      "SELECT count(*) AS count FROM room_instance_exit outward JOIN room_instance_exit inward "
                          + "ON outward.from_room_instance_record_id=inward.to_room_instance_record_id "
                          + "AND outward.to_room_instance_record_id=inward.from_room_instance_record_id "
                          + "WHERE outward.direction='NORTH' AND inward.direction='SOUTH'")
                  .get("count", Long.class))
          .isOne();
      var worldRows = allComposedOwnerRows(worldDatabase.dsl());
      assertThat(
              withControlledGameSessionPeer(
                  fixture,
                  () ->
                      (net.firedevops.firemud.worldmanagement.dto.WorldInstanceLifecycleSnapshotDto)
                          ReflectionTestUtils.invokeMethod(
                              initialCommands,
                              PREPARE_RUN_OWNED_FIXTURE,
                              request,
                              initialProvider.requireAuthenticatedEvidence())))
          .isEqualTo(prepared);
      var reread = independentlyReadWorldFixture(worldDatabase.dsl(), starting.gameInstanceUuid());
      assertThat(
              RunOwnedWorldFixedPresetResources.readCommitted(
                  worldDatabase.dsl(),
                  reread,
                  reread.runOwnedFixture().sourceIntakeReceipt(),
                  reread.versionIdentity()))
          .isEqualTo(materialized);
      assertThat(allComposedOwnerRows(worldDatabase.dsl())).isEqualTo(worldRows);
      assertThat(allComposedOwnerRows(gsDatabase.dsl())).isEqualTo(originalGsRows);
      assertThat(fixedReadOwnerRows()).isEqualTo(originalGdsRows);
      assertThat(Files.readAllBytes(fixture.receiptPath())).containsExactly(originalReceipt);
      // A caller-selected GS allocation mismatch is refused by the actual canonical owner before
      // any additional materialization.
      var mismatchedRequest =
          new net.firedevops.firemud.worldmanagement.dto.PreparedWorldInstanceRequest(
              request.tenantId(),
              starting.gameInstanceId() + 1,
              request.gameTemplateId(),
              request.controlPlaneRequestId(),
              request.launchDescriptorId(),
              request.versionId(),
              request.scriptPatchVersion(),
              request.runtimeFlagsJson(),
              request.generationConfigRevision(),
              request.releaseBundleId(),
              request.publishedReleaseBundleRef(),
              request.versionStateEpoch(),
              request.remapSetId());
      org.assertj.core.api.Assertions.assertThatThrownBy(() ->
              withControlledGameSessionPeer(
                  fixture,
                  () ->
                      controlledInstallation.withLaunchOwners(
                          starting.gameInstanceUuid(),
                          () ->
                              ReflectionTestUtils.invokeMethod(
                                  initialCommands,
                                  PREPARE_RUN_OWNED_FIXTURE,
                                  mismatchedRequest,
                                  worldEvidence))))
          .isInstanceOf(IllegalArgumentException.class);
      assertThat(allComposedOwnerRows(worldDatabase.dsl())).isEqualTo(worldRows);
      org.mockito.Mockito.verifyNoInteractions(entityClient);
      // Reconstruct actual World owners and all remote readers, retaining the original allocation.
      ReflectionTestUtils.invokeMethod(commands, "closeRunOwnedWorldFixtureOwners");
      provider.closeGameSessionFixtureClient();
      remoteDesign.close();
      remoteDesign =
          new net.firedevops.firemud.worldmanagement.client.GameDesignClient(
              endpoints,
              worldTls,
              factory,
              net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer.noop());
      ReflectionTestUtils.invokeMethod(remoteDesign, "init");
      provider =
          new RunOwnedCanonicalWorldLaunchEvidenceProvider(
              true,
              fixture.capabilityPath().toString(),
              fixture.receiptPath().toString(),
              fixture.runId(),
              fixture.composeProjectName(),
              worldTls,
              remoteDesign,
              endpoints,
              factory,
              NAMESPACE);
      commands =
          actualWorldFixtureCommands(
              worldDatabase,
              provider,
              remoteDesign,
              entityClient,
              endpoints,
              worldTls,
              factory,
              registry);
      var replayProvider = provider;
      var replayCommands = commands;
      var replayEvidence =
          withControlledGameSessionPeer(fixture, provider::requireAuthenticatedEvidence);
      assertThat(
              withControlledGameSessionPeer(
                  fixture,
                  () ->
                      controlledInstallation.withLaunchOwners(
                          starting.gameInstanceUuid(),
                          () ->
                              (net.firedevops.firemud.worldmanagement.dto
                                      .WorldInstanceLifecycleSnapshotDto)
                                  ReflectionTestUtils.invokeMethod(
                                      replayCommands,
                                      PREPARE_RUN_OWNED_FIXTURE,
                                      request,
                                      replayEvidence))))
          .isEqualTo(prepared);
      assertThat(allComposedOwnerRows(worldDatabase.dsl())).isEqualTo(worldRows);
      var reads =
          org.mockito.ArgumentCaptor.forClass(
              net.firedevops.firemud.gamesession.v1.GetRunOwnedFixtureLaunchAssociationRequest
                  .class);
      org.mockito.Mockito.verify(gsHandler, org.mockito.Mockito.atLeast(2))
          .getRunOwnedFixtureLaunchAssociation(reads.capture(), any());
      assertThat(reads.getAllValues())
          .extracting(value -> value.getReadRequestId())
          .doesNotHaveDuplicates();
      // This is a controlled caller-context check, not a registered World RPC. A different leaf
      // claiming the Game Session identity is rejected before any upstream owner read.
      org.mockito.Mockito.clearInvocations(
          gsHandler, launchDescriptorService, fixtureReadback, fixturePolicy);
      var otherGsLeaf =
          issueFixedReadLeaf(fixture, "different-game-session-client", SESSION_URI_SAN, false);
      var wrongSessionCertificate = readCertificate(otherGsLeaf.certificate());
      org.assertj.core.api.Assertions.assertThatThrownBy(() ->
              withControlledPeer(
                  wrongSessionCertificate, replayProvider::requireAuthenticatedEvidence))
          .isInstanceOf(
              RunOwnedCanonicalWorldLaunchEvidenceProvider
                  .InvalidRunOwnedCanonicalWorldLaunchEvidenceException.class);
      org.mockito.Mockito.verifyNoInteractions(
          gsHandler, launchDescriptorService, fixtureReadback, fixturePolicy, entityClient);
      assertThat(allComposedOwnerRows(worldDatabase.dsl())).isEqualTo(worldRows);
      assertThat(allComposedOwnerRows(gsDatabase.dsl())).isEqualTo(originalGsRows);
      assertThat(fixedReadOwnerRows()).isEqualTo(originalGdsRows);
      assertThat(Files.readAllBytes(fixture.receiptPath())).containsExactly(originalReceipt);
    } finally {
      try {
        try {
          if (commands != null)
            ReflectionTestUtils.invokeMethod(commands, "closeRunOwnedWorldFixtureOwners");
        } finally {
          try {
            if (provider != null) provider.closeGameSessionFixtureClient();
          } finally {
            if (remoteDesign != null) remoteDesign.close();
          }
        }
      } finally {
        for (Server server : servers) server.shutdownNow();
        for (ManagedChannel channel : channels) channel.shutdownNow();
        try {
          for (ManagedChannel channel : channels)
            assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
          for (Server server : servers)
            assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        } finally {
          fixedOwnerContext.close();
          registry.close();
        }
      }
    }
  }

  private WorldRuntimeInstallationRegistry registerControlledInstallation(
      ComposedOwnerDatabase database, Path testDirectory) throws Exception {
    Path root = Path.of("").toAbsolutePath();
    while (root != null && !Files.exists(root.resolve("settings.gradle.kts"))) {
      root = root.getParent();
    }
    if (root == null) throw new IllegalStateException("Repository fixture root unavailable");
    Path inputs = root.resolve("dev-tools/deploy/fixtures/runtime-installation");
    Path directory = Files.createDirectory(testDirectory.resolve("controlled-installation"));
    Path rendered = directory.resolve("rendered.yaml");
    Path declarations = directory.resolve("declarations.json");
    Path candidate = directory.resolve("candidate.json");
    // Reuse the complete producer interoperability render, including its sidecar and init
    // container. Only its controlled namespace/identity metadata changes for this composition.
    Files.writeString(
        rendered,
        Files.readString(inputs.resolve("rendered.yaml"), StandardCharsets.UTF_8)
            .replace("namespace: firemud", "namespace: " + NAMESPACE),
        StandardCharsets.UTF_8);
    var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
    var declaration =
        (tools.jackson.databind.node.ObjectNode)
            mapper.readTree(Files.readAllBytes(inputs.resolve("declarations.json")));
    declaration.put("namespace", NAMESPACE);
    declaration.put("environment", "local-dev");
    declaration.put("generation", "controlled-run-owned-owner-composition");
    declaration.put("clusterUid", "controlled-cluster");
    declaration.put("namespaceUid", "controlled-namespace");
    ((tools.jackson.databind.node.ObjectNode) declaration.get("executor"))
        .put("identity", "controlled-run-owned-owner-composition/v1");
    for (var member : declaration.get("members")) {
      ((tools.jackson.databind.node.ObjectNode) member).put("workloadNamespace", NAMESPACE);
    }
    Files.write(declarations, mapper.writeValueAsBytes(declaration));
    Path producerLog = directory.resolve("producer.log");
    Process producer =
        new ProcessBuilder(
                "python3",
                root.resolve("dev-tools/deploy/runtime-installation-inventory.py").toString(),
                "--rendered-manifest",
                rendered.toString(),
                "--declarations",
                declarations.toString(),
                "--output",
                candidate.toString())
            .directory(root.toFile())
            .redirectErrorStream(true)
            .redirectOutput(producerLog.toFile())
            .start();
    try {
      assertThat(producer.waitFor(30, TimeUnit.SECONDS))
          .as("controlled installation candidate producer completed")
          .isTrue();
      assertThat(producer.exitValue()).withFailMessage(Files.readString(producerLog)).isZero();
    } finally {
      if (producer.isAlive()) {
        producer.destroyForcibly();
        assertThat(producer.waitFor(5, TimeUnit.SECONDS)).isTrue();
      }
    }
    byte[] exact = Files.readAllBytes(candidate);
    String schema = database.dsl().fetchSingle("SELECT current_schema()").get(0, String.class);
    // This immutable in-memory hold is controlled test authority only. Candidate production and
    // SQL readback do not qualify completed installation, protected delivery, custody or FRESH.
    var installation =
        new WorldRuntimeInstallationRegistry(
            database.dsl(),
            database.transactions(),
            schema,
            NAMESPACE,
            () ->
                new WorldRuntimeInstallationRegistry.HeldInstallation() {
                  private boolean closed;

                  @Override
                  public byte[] exactArtifactBytes() {
                    return exact.clone();
                  }

                  @Override
                  public void requireCurrent() {
                    if (closed)
                      throw new IllegalStateException("Controlled installation hold is closed");
                  }

                  @Override
                  public void close() {
                    closed = true;
                  }
                });
    installation.register();
    assertThat(installation.current().artifact().exactBytes()).containsExactly(exact);
    return installation;
  }

  private GameSessionControlPlaneGrpcService actualGsFixtureReadHandler(
      io.micrometer.core.instrument.MeterRegistry registry) throws Exception {
    // Its public production constructor has package-private legacy parameter types. No fixture
    // positive response or owner is mocked; only these unrelated, unused dependencies are doubles.
    var constructor = GameSessionControlPlaneGrpcService.class.getConstructors()[0];
    var parameters = constructor.getParameterTypes();
    Object[] arguments = new Object[parameters.length];
    for (int index = 0; index < parameters.length; index++) {
      arguments[index] =
          parameters[index].isInstance(registry)
              ? registry
              : org.mockito.Mockito.mock(parameters[index]);
    }
    return (GameSessionControlPlaneGrpcService) constructor.newInstance(arguments);
  }

  private org.springframework.context.annotation.AnnotationConfigApplicationContext
      actualFixedReadContext(Fixture fixture) {
    var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
    context
        .getEnvironment()
        .getPropertySources()
        .addFirst(
            new org.springframework.core.env.MapPropertySource(
                "actualImmutableFixture",
                Map.ofEntries(
                    Map.entry("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", "true"),
                    Map.entry("firemud.grpc.workload-namespace", NAMESPACE),
                    Map.entry("FIREMUD_SMOKE_RUN_ID", fixture.runId()),
                    Map.entry("FIREMUD_SMOKE_COMPOSE_PROJECT_NAME", fixture.composeProjectName()),
                    Map.entry(
                        "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH",
                        fixture.capabilityPath().toString()),
                    Map.entry(
                        "FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH",
                        fixture.receiptPath().toString()),
                    Map.entry(
                        "FIREMUD_SMOKE_GAME_SESSION_LEAF_CERT_PATH",
                        fixture.gameSessionCertificatePath().toString()),
                    Map.entry(
                        "FIREMUD_SMOKE_WORLD_MANAGEMENT_LEAF_CERT_PATH",
                        fixture.worldManagementCertificatePath().toString()),
                    Map.entry("firemud.grpc.ca-cert", fixture.caCertificatePath().toString()))));
    context.getBeanFactory().registerSingleton("committedLaunchReadback", fixtureReadback);
    context.getBeanFactory().registerSingleton("preexistingPolicyOwner", fixturePolicy);
    context.getBeanFactory().registerSingleton("actualSourceOwner", authoredWorldSourceRepository);
    context.getBeanFactory().registerSingleton("actualTransactions", transactionManager);
    context.register(
        RunOwnedFixtureOwnerReadAuthorization.class,
        RunOwnedFixtureAuthoredWorldSourceReadGrpcService.class,
        RunOwnedFixtureAuthoredWorldVersionStateGrpcService.class);
    try {
      context.refresh();
      assertThat(context.getBean(RunOwnedFixtureOwnerReadAuthorization.class)).isNotNull();
      return context;
    } catch (RuntimeException | Error failure) {
      context.close();
      throw failure;
    }
  }

  private GameDesignFreshTenantIdentityClient fixtureIdentityClient(
      Fixture fixture,
      Path certificate,
      Path key,
      Server server,
      java.util.List<ManagedChannel> channels) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameDesignService("127.0.0.1:" + server.getPort());
    return new GameDesignFreshTenantIdentityClient(
        endpoints,
        fixedReadTls(fixture, certificate, key),
        composedChannelFactory(channels),
        NAMESPACE);
  }

  private CommonGrpcClientProperties fixedReadTls(Fixture fixture, Path certificate, Path key) {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain(certificate.toString());
    tls.setPrivateKey(key.toString());
    tls.setCaCert(fixture.caCertificatePath().toString());
    return tls;
  }

  private <T> T withControlledGameSessionPeer(
      Fixture fixture, java.util.concurrent.Callable<T> work) throws Exception {
    return withControlledPeer(readCertificate(fixture.gameSessionCertificatePath()), work);
  }

  private <T> T withControlledPeer(
      X509Certificate certificate, java.util.concurrent.Callable<T> work) throws Exception {
    var peer = GrpcPeerIdentity.fromCertificate(certificate).orElseThrow();
    var peerCertificate = GrpcPeerCertificateEvidence.fromCertificate(certificate).orElseThrow();
    return Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, peerCertificate)
        .call(work);
  }

  private X509Certificate readCertificate(Path path) throws Exception {
    try (var input = Files.newInputStream(path)) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
    }
  }

  private net.firedevops.firemud.worldmanagement.dto.PreparedWorldInstanceRequest
      exactPreparedWorldRequest(RunOwnedCanonicalWorldLaunchEvidence evidence) {
    var descriptor = evidence.launchDescriptor();
    var association = evidence.gameSessionAssociation();
    return new net.firedevops.firemud.worldmanagement.dto.PreparedWorldInstanceRequest(
        association.gameSessionTenantId(),
        association.gameInstanceId(),
        descriptor.gameTemplateId(),
        evidence.capability().operationId(),
        descriptor.launchDescriptorId(),
        descriptor.versionId(),
        descriptor.scriptPatchVersionPresent() ? descriptor.scriptPatchVersion() : null,
        descriptor.runtimeFlagsJson(),
        descriptor.generationConfigRevision(),
        descriptor.releaseBundleId(),
        descriptor.publishedReleaseBundleRef(),
        descriptor.versionStateEpoch(),
        descriptor.remapSetIdPresent() ? descriptor.remapSetId() : null);
  }

  private AuthoredWorldSourceEvidence changedPreparedSourceEvidence(
      AuthoredWorldSourceEvidence original) {
    String changedDisplayName = original.worldDisplayName() + " changed";
    long changedSourceRowId =
        original.sourceGameRowId() == Long.MAX_VALUE ? 1L : original.sourceGameRowId() + 1L;
    String requestDigest =
        AuthoredWorldSourceDigest.requestDigest(
            original.targetNamespace(),
            original.registrationRequestId(),
            original.canonicalTenantId(),
            original.tenantSlug(),
            original.worldSlug(),
            changedDisplayName);
    String evidenceDigest =
        AuthoredWorldSourceDigest.evidenceDigest(
            original.targetNamespace(),
            original.registrationRequestId(),
            original.operationId(),
            requestDigest,
            original.canonicalTenantId(),
            original.tenantSlug(),
            original.worldSlug(),
            changedDisplayName,
            changedSourceRowId,
            original.sourceGameTenantKey(),
            original.provenanceKind());
    return new AuthoredWorldSourceEvidence(
        original.schemaVersion(),
        original.targetNamespace(),
        original.registrationRequestId(),
        original.operationId(),
        requestDigest,
        original.canonicalTenantId(),
        original.tenantSlug(),
        original.worldSlug(),
        changedDisplayName,
        changedSourceRowId,
        original.sourceGameTenantKey(),
        original.provenanceKind(),
        evidenceDigest);
  }

  private ComposedOwnerDatabase composedOwnerDatabase(
      PostgreSQLContainer<?> container, String service, String schema) {
    var dataSource =
        new DriverManagerDataSource(
            container.getJdbcUrl(), container.getUsername(), container.getPassword());
    dataSource.setDriverClassName("org.postgresql.Driver");
    dataSource.setSchema(schema);
    Flyway ownerFlyway =
        Flyway.configure()
            .dataSource(dataSource)
            .schemas(schema)
            .defaultSchema(schema)
            .placeholders(Map.of("serviceSchema", schema))
            .locations(
                "filesystem:"
                    + Path.of("..", service, "src/main/resources/db/migration")
                        .toAbsolutePath()
                        .normalize(),
                "filesystem:"
                    + Path.of("../common-saga/src/main/resources/db/migration/saga")
                        .toAbsolutePath()
                        .normalize())
            .load();
    ownerFlyway.migrate();
    long versionedSqlMigrationCount =
        java.util.Arrays.stream(ownerFlyway.info().all())
            .filter(migration -> migration.getVersion() != null)
            .filter(migration -> "SQL".equals(migration.getType().name()))
            .count();
    return new ComposedOwnerDatabase(
        DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES),
        new DataSourceTransactionManager(dataSource),
        versionedSqlMigrationCount);
  }

  private record ComposedOwnerDatabase(
      DSLContext dsl, PlatformTransactionManager transactions, long versionedSqlMigrationCount) {}

  private static GrpcChannelFactory composedChannelFactory(
      java.util.List<ManagedChannel> channels) {
    return new GrpcChannelFactory() {
      @Override
      public ManagedChannel buildChannel(
          String target,
          int port,
          CommonGrpcClientProperties properties,
          boolean keepAlive,
          ResolvedGrpcTlsMaterial material)
          throws javax.net.ssl.SSLException {
        ManagedChannel channel = super.buildChannel(target, port, properties, keepAlive, material);
        channels.add(channel);
        return channel;
      }
    };
  }

  private Server fixedProductionServer(
      Fixture fixture, FixedReadLeaf leaf, Set<String> methods, io.grpc.BindableService... handlers)
      throws Exception {
    var builder =
        NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
            .sslContext(
                GrpcSslContexts.configure(
                        SslContextBuilder.forServer(
                            leaf.certificate().toFile(), leaf.privateKey().toFile()))
                    .trustManager(fixture.caCertificatePath().toFile())
                    .clientAuth(ClientAuth.REQUIRE)
                    .build());
    var auth =
        new AuthTokenInterceptor(
            new JwtUtil("testsecretkeytestsecretkeytest1234", 60_000L), methods);
    for (var handler : handlers)
      builder.addService(
          ServerInterceptors.intercept(handler, new GrpcPeerIdentityInterceptor(), auth));
    return builder.build().start();
  }

  private WorldLifecycleCommandServiceImpl actualWorldFixtureCommands(
      ComposedOwnerDatabase database,
      RunOwnedCanonicalWorldLaunchEvidenceProvider provider,
      net.firedevops.firemud.worldmanagement.client.GameDesignClient design,
      net.firedevops.firemud.worldmanagement.client.EntityManagementClient entities,
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory factory,
      io.micrometer.core.instrument.MeterRegistry registry) {
    var commands =
        new WorldLifecycleCommandServiceImpl(
            new net.firedevops.firemud.worldmanagement.repository.WorldInstanceRepository(
                database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.RegionInstanceRepository(
                database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.ZoneRepository(database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.ZoneInstanceRepository(
                database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.RoomRepository(database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.RoomExitRepository(
                database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.RoomInstanceRepository(
                database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.RoomInstanceExitRepository(
                database.dsl()),
            new net.firedevops.firemud.worldmanagement.repository.WorldEventRepository(
                database.dsl()),
            new net.firedevops.firemud.worldmanagement.config.WorldProperties(),
            design,
            entities,
            registry,
            database.transactions(),
            null,
            provider,
            database.dsl(),
            endpoints,
            tls,
            factory,
            NAMESPACE);
    ReflectionTestUtils.invokeMethod(commands, "initMetrics");
    return commands;
  }

  private net.firedevops.firemud.worldmanagement.tenant.WorldCanonicalInstanceAssociation
      independentlyReadWorldFixture(DSLContext world, UUID canonicalInstance) {
    return new WorldCanonicalInstanceAssociationRepository(
            world,
            new net.firedevops.firemud.worldmanagement.tenant.WorldCompleteLaunchBindingRepository(
                world),
            new net.firedevops.firemud.worldmanagement.tenant.WorldAuthoredSourceIntakeRepository(
                world),
            new net.firedevops.firemud.worldmanagement.tenant
                .WorldAuthoredVersionIdentityRepository(world))
        .readOwnerAssociation(canonicalInstance)
        .orElseThrow();
  }

  private Map<String, List<String>> allComposedOwnerRows(DSLContext owner) {
    Map<String, List<String>> rows = new LinkedHashMap<>();
    for (String table :
        owner
            .fetch(
                "SELECT table_name FROM information_schema.tables WHERE table_schema=current_schema() "
                    + "AND table_type='BASE TABLE' ORDER BY table_name")
            .getValues("table_name", String.class)) {
      String qualified = DSL.name(table).toString();
      var result =
          owner.fetch(
              // Whole rows of every table, kept several times, don't fit in the test's memory.
              "SELECT encode(sha256(convert_to(row_to_json(t)::text, 'UTF8')), 'hex') AS digest, "
                  + "xmin::text AS row_version FROM "
                  + qualified
                  + " t ORDER BY 1, 2");
      rows.put(table, ChunkedText.capture(result::formatJSON));
    }
    return rows;
  }
}
