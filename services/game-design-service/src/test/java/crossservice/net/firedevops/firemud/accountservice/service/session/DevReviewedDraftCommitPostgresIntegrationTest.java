package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.Status;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftTerminalReconciliationService;
import net.firedevops.firemud.accountservice.service.session.AccountDevReviewedDraftPhase.Outcome;
import net.firedevops.firemud.common.account.sourceintake.AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.CommitRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftPhaseCredentials;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitOrderReadClient;
import net.firedevops.firemud.common.authoring.GameDesignDraftTerminalReadClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldDraftTerminalReadClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalClient;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationReadClient;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionReadClient;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.repository.AccountAuthorizedTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.DevInitialDraftCreationRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.impl.DevInitialDraftCreationService;
import net.firedevops.firemud.gamedesign.service.impl.OrdinaryDevGdsReviewedDraftRegistration;
import net.firedevops.firemud.gamedesign.service.impl.OrdinaryDevGdsSourceReadRegistration;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayableDevAuthoringManualFactory;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayableDevAuthoringRegistration;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.ssl.SslManagerBundle;
import org.springframework.boot.ssl.pem.PemSslStoreBundle;
import org.springframework.boot.ssl.pem.PemSslStoreDetails;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Commits the reviewed two-room world through the actual playable-dev listeners of all three
 * owners, over mTLS and real databases. The creator, legal, environment and signer inputs come from
 * the controlled Account fixture, and the initial Draft's operator grant is controlled; this proves
 * the commit phase, not creator sign-in or installation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class DevReviewedDraftCommitPostgresIntegrationTest {
  private static final String NAMESPACE = "playable-dev";
  private static final String ACCOUNT_SERVICE = "account-service";
  private static final String GDS_SERVICE = "game-design-service";
  private static final String WORLD_SERVICE = "world-management-service";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> GD =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final PostgreSQLContainer<?> WORLD =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final PostgreSQLContainer<?> ACCOUNT =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final GenericContainer<?> REDIS = redis().withNetworkAliases("dev-draft-primary");

  @Container
  static final GenericContainer<?> REPLICA =
      redis("--replicaof", "dev-draft-primary", "6379").dependsOn(REDIS);

  @TempDir Path temporary;
  private final List<AutoCloseable> resources = new ArrayList<>();
  private final AtomicBoolean loseCommitReply = new AtomicBoolean();
  private final AtomicReference<Runnable> beforeCommit = new AtomicReference<>(() -> {});
  private GenuineWorldSourceProofPki pki;
  private Store gameDesign;
  private Store world;
  private AccountControlUiOriginalOrderFixture account;
  private DevInitialDraftCreationReceipt initial;
  private String creator;
  private AccountDevReviewedDraftPhase phase;
  private ManagedChannel gdsChannel;
  private String gdsReviewedAddress;
  private String worldAddress;
  private String accountOrderAddress;
  private String gdsReadAddress;
  private Server worldServer;

  @BeforeEach
  void composeActualOwners() throws Exception {
    pki = new GenuineWorldSourceProofPki(temporary.resolve("pki"), NAMESPACE);
    gdsReviewedAddress = freeAddress();
    gdsReadAddress = freeAddress();
    worldAddress = freeAddress();
    accountOrderAddress = freeAddress();
    gameDesign = store(GD, "game-design");
    world = store(WORLD, "world-management");
    var tenant = UUID.randomUUID();
    account =
        new AccountControlUiOriginalOrderFixture(
            ACCOUNT.getJdbcUrl(),
            ACCOUNT.getUsername(),
            ACCOUNT.getPassword(),
            REDIS.getHost(),
            REDIS.getMappedPort(6379),
            temporary.resolve("account"),
            tenant);
    resources.add(account);
    var signedIn = account.preparedOriginalCreator();
    creator = signedIn.compact();
    initial = createInitialDraft(gameDesign, tenant, signedIn.sources().account.getAccountUuid());

    start(
        OrdinaryDevGdsSourceReadRegistration.createUnstarted(
            true,
            NAMESPACE,
            gdsReadAddress,
            keys(GDS_SERVICE),
            trust(GDS_SERVICE),
            logging(),
            metrics(),
            tracing(),
            gameDesign.dsl(),
            gameDesign.transactions()));
    worldServer = start(worldListener());
    start(
        AccountDevDraftOrderRegistration.createUnstarted(
            true,
            NAMESPACE,
            accountOrderAddress,
            keys(ACCOUNT_SERVICE),
            trust(ACCOUNT_SERVICE),
            logging(),
            metrics(),
            tracing(),
            signedIn.actors(),
            signedIn.sources().terms,
            signedIn.sources().fences,
            signedIn.sources().manager));
    var reviewed =
        OrdinaryDevGdsReviewedDraftRegistration.createUnstarted(
            true,
            NAMESPACE,
            gdsReviewedAddress,
            keys(GDS_SERVICE),
            trust(GDS_SERVICE),
            logging(),
            metrics(),
            tracing(),
            gameDesign.dsl(),
            gameDesign.transactions(),
            worldAddress,
            accountOrderAddress,
            pki.client(GDS_SERVICE));
    resources.add(reviewed);
    start(reviewed.server());

    gdsChannel = channel(ACCOUNT_SERVICE);
    var accountTls = pki.client(ACCOUNT_SERVICE);
    var gdsTerminal =
        opened(
            new GameDesignDraftTerminalReadClient(
                endpoints(), accountTls, new GrpcChannelFactory(), NAMESPACE));
    gdsTerminal.init();
    var worldTerminal =
        opened(
            new WorldDraftTerminalReadClient(
                endpoints(), accountTls, new GrpcChannelFactory(), NAMESPACE));
    worldTerminal.init();
    phase =
        new AccountDevReviewedDraftPhase(
            true,
            NAMESPACE,
            signedIn.actors(),
            signedIn.sources().terms,
            new AccountDevReviewedDraftClient(
                ClientInterceptors.intercept(gdsChannel, commitFaults())),
            new AccountDraftTerminalReconciliationService(
                signedIn.sources().fences,
                signedIn.sources().manager,
                gdsTerminal,
                worldTerminal,
                NAMESPACE));
  }

  @AfterEach
  void closeOwners() throws Exception {
    for (var resource : resources.reversed()) resource.close();
    resources.clear();
  }

  @Test
  void commitsTheExactReviewedWorldOnceAndRepeatsReturnTheSameResult() throws Exception {
    var operation = UUID.randomUUID();
    // World has not received the authored source yet: nothing may be reserved anywhere.
    assertThatThrownBy(() -> phase.prepare(initial, operation))
        .isInstanceOf(io.grpc.StatusRuntimeException.class);
    assertNothingCommitted();
    deliverSource();

    var reviewed = phase.prepare(initial, operation);
    assertThat(phase.prepare(initial, operation).canonicalBytes())
        .isEqualTo(reviewed.canonicalBytes());
    assertThat(phase.prepare(initial, UUID.randomUUID()).commitId())
        .isNotEqualTo(reviewed.commitId());
    assertNothingCommitted();
    assertThatThrownBy(() -> phase.commit(creator, initial, operation, DIGEST))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> phase.commit("not-a-current-creator", initial, operation, reviewed.digest()))
        .isInstanceOf(RuntimeException.class);
    assertNothingCommitted();

    var committed = phase.commit(creator, initial, operation, reviewed.digest());
    assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(committed.commitId()).isEqualTo(reviewed.commitId());
    assertCommitted(reviewed);
    var binding = retained(operation);

    // Exact repeats read the settled result; review after commit still shows the same proposal.
    assertThat(phase.commit(creator, initial, operation, reviewed.digest())).isEqualTo(committed);
    assertThat(phase.prepare(initial, operation).canonicalBytes())
        .isEqualTo(reviewed.canonicalBytes());
    assertThatThrownBy(() -> phase.commit(creator, initial, operation, DIGEST))
        .isInstanceOf(IllegalStateException.class);
    // A different operation cannot replace the committed world, and leaves no Account order.
    var other = UUID.randomUUID();
    assertThatThrownBy(() -> phase.prepare(initial, other))
        .isInstanceOf(io.grpc.StatusRuntimeException.class);
    assertThat(actors().readRetainedOriginalDraft(other)).isEmpty();
    assertCommitted(reviewed);
    assertPhaseCredentialIsExact(new CommitRequest(initial, binding));
  }

  @Test
  void aLostCommitReplyIsSettledFromTheOwnersInTheSameCall() throws Exception {
    deliverSource();
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation);
    loseCommitReply.set(true);

    assertThat(phase.commit(creator, initial, operation, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);

    assertThat(loseCommitReply).isFalse();
    assertCommitted(reviewed);
  }

  @Test
  void anUnavailableWorldLeavesTheSameOperationToFinishLater() throws Exception {
    deliverSource();
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation);
    // World stops only after Account has reserved the operation and begins the commit call.
    beforeCommit.set(() -> worldServer.shutdownNow());

    assertThat(phase.commit(creator, initial, operation, reviewed.digest()).outcome())
        .isEqualTo(Outcome.UNRESOLVED);
    var held = retained(operation);

    worldServer = start(worldListener());
    // Repeating the operation is all it takes, once the owners have reconnected.
    var result = phase.commit(creator, initial, operation, reviewed.digest());
    for (int retry = 0; retry < 30 && result.outcome() == Outcome.UNRESOLVED; retry++) {
      TimeUnit.MILLISECONDS.sleep(500);
      result = phase.commit(creator, initial, operation, reviewed.digest());
    }
    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(retained(operation).canonicalBytes()).isEqualTo(held.canonicalBytes());
    assertCommitted(reviewed);
  }

  /** The dedicated listener admits only Account, and only a credential for this exact call. */
  private void assertPhaseCredentialIsExact(CommitRequest request) throws Exception {
    var wire = DevReviewedDraftGrpcCodec.toRequest(request);
    var method = DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod();
    var phases =
        DevReviewedDraftPhaseServiceGrpc.newBlockingStub(gdsChannel)
            .withDeadlineAfter(30, TimeUnit.SECONDS);
    assertRefused(Status.Code.UNAUTHENTICATED, () -> phases.commitReviewedDraft(wire));
    assertRefused(
        Status.Code.UNAUTHENTICATED,
        () ->
            phases
                .withCallCredentials(
                    DevReviewedDraftPhaseCredentials.forCall(
                        method, request.operationId(), DIGEST, creator))
                .commitReviewedDraft(wire));
    assertRefused(
        Status.Code.UNAUTHENTICATED,
        () ->
            phases
                .withCallCredentials(
                    DevReviewedDraftPhaseCredentials.forCall(
                        method, UUID.randomUUID(), request.digest(), creator))
                .commitReviewedDraft(wire));
    // The credential refuses to travel on any method except the one it was made for.
    assertRefused(
        Status.Code.UNAUTHENTICATED,
        () ->
            phases
                .withCallCredentials(
                    DevReviewedDraftPhaseCredentials.forCall(
                        DevReviewedDraftProposalServiceGrpc.getPrepareReviewedDraftMethod(),
                        request.operationId(),
                        request.digest(),
                        creator))
                .commitReviewedDraft(wire));
    var exact =
        DevReviewedDraftPhaseCredentials.forCall(
            method, request.operationId(), request.digest(), creator);
    assertRefused(
        Status.Code.PERMISSION_DENIED,
        () ->
            DevReviewedDraftPhaseServiceGrpc.newBlockingStub(channel(WORLD_SERVICE))
                .withDeadlineAfter(30, TimeUnit.SECONDS)
                .withCallCredentials(exact)
                .commitReviewedDraft(wire));
    DevReviewedDraftGrpcCodec.verifyResponse(
        request, phases.withCallCredentials(exact).commitReviewedDraft(wire));
  }

  private static void assertRefused(
      Status.Code expected, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call)
        .satisfies(
            failure -> assertThat(Status.fromThrowable(failure).getCode()).isEqualTo(expected));
  }

  private void assertNothingCommitted() {
    assertThat(world.count("world_draft_graph_application")).isZero();
    assertThat(gameDesign.count("game_design_draft_commit")).isZero();
    assertThat(
            account
                .receivingSources()
                .dsl
                .fetchCount(DSL.table("account_draft_authorization_fences")))
        .isZero();
  }

  private void assertCommitted(DraftCommitBinding reviewed) {
    assertThat(world.count("world_draft_graph_application")).isEqualTo(1);
    assertThat(world.count("room")).isEqualTo(2);
    assertThat(world.count("room_exit")).isEqualTo(2);
    assertThat(gameDesign.count("game_design_draft_commit")).isEqualTo(1);
    assertThat(
            account
                .receivingSources()
                .dsl
                .fetchCount(DSL.table("account_draft_authorization_fences")))
        .isEqualTo(1);
    var synchronizedSources =
        new GameDesignSourceRepository(gameDesign.dsl())
            .readSynchronized(reviewed.target(), reviewed.commitId())
            .orElseThrow();
    assertThat(synchronizedSources.policy().binding()).isEqualTo(reviewed);
  }

  private AccountControlUiActorService actors() {
    return account.preparedOriginalCreator().actors();
  }

  private DraftAuthorizationFenceBinding retained(UUID operation) {
    return actors().readRetainedOriginalDraft(operation).orElseThrow();
  }

  /** Authoring part 1 owns this delivery; here its two World calls are made directly. */
  private void deliverSource() throws Exception {
    var tls = pki.client(GDS_SERVICE);
    try (var intake =
            new WorldAuthoredSourceIntakeClient(
                endpoints(), tls, new GrpcChannelFactory(), NAMESPACE);
        var versions =
            new WorldAuthoredVersionIdentityClient(
                endpoints(), tls, new GrpcChannelFactory(), NAMESPACE)) {
      intake.init();
      versions.init();
      var source = initial.source();
      intake.intake(
          new WorldAuthoredSourceIntakeGrpcCodec.IntakeRequest(
              1,
              NAMESPACE,
              initial.worldIntakeRequestId(),
              source.canonicalTenantId(),
              source.worldSlug(),
              source.operationId(),
              source.evidenceDigest()));
      versions.associate(DevInitialDraftSourceDeliveryGrpcCodec.associationRequest(initial));
    }
  }

  private Server worldListener() throws Exception {
    var tls = pki.client(WORLD_SERVICE);
    var factory = new GrpcChannelFactory();
    var order = opened(new DraftCommitOrderReadClient(endpoints(), tls, factory, NAMESPACE));
    var version = opened(new AuthoredWorldVersionStateClient(endpoints(), tls, factory, NAMESPACE));
    var source = opened(new AuthoredWorldSourceClient(endpoints(), tls, factory, NAMESPACE));
    order.init();
    version.init();
    source.init();
    // Publication-only clients stay unopened: this phase must never reach them.
    var clients =
        new WorldPlayableDevAuthoringManualFactory.OwnerClients(
            order,
            new AuthoredDraftPublishSelectionReadClient(endpoints(), tls, factory, NAMESPACE),
            version,
            new AccountPublicationAuthorizationReadClient(endpoints(), tls, factory, NAMESPACE),
            new AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient(
                endpoints(), tls, factory, NAMESPACE),
            new GameDesignPublicationTerminalClient(endpoints(), tls, factory, NAMESPACE));
    return WorldPlayableDevAuthoringRegistration.createUnstarted(
        true,
        NAMESPACE,
        worldAddress,
        new WorldPlayableDevAuthoringManualFactory.Target(
            initial.target().canonicalTenantId(),
            initial.target().canonicalVersionId(),
            initial.target().gameDesignVersionRowId()),
        initial.source().worldSlug(),
        world.dsl(),
        world.transactions(),
        mock(WorldDraftDesignDigestService.class),
        new ObjectMapper(),
        clients,
        source,
        keys(WORLD_SERVICE),
        trust(WORLD_SERVICE),
        logging(),
        metrics(),
        tracing());
  }

  private ServiceEndpointsProperties endpoints() {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameDesignService(gdsReadAddress);
    endpoints.setWorldManagementService(worldAddress);
    endpoints.setAccountService(accountOrderAddress);
    return endpoints;
  }

  private ManagedChannel channel(String service) throws Exception {
    var channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(gdsReviewedAddress, 6565, pki.client(service), true);
    resources.add(channel::shutdownNow);
    return channel;
  }

  private Server start(Server server) throws Exception {
    resources.add(() -> {
      server.shutdownNow();
      server.awaitTermination(5, TimeUnit.SECONDS);
    });
    return server.start();
  }

  private <T extends AbstractReloadingBlockingGrpcClient<?>> T opened(T client) {
    resources.add(client);
    return client;
  }

  private ClientInterceptor commitFaults() {
    return new ClientInterceptor() {
      @Override
      public <Q, R> ClientCall<Q, R> interceptCall(
          MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
        var call = next.newCall(method, options);
        if (!DevReviewedDraftPhaseServiceGrpc.getCommitReviewedDraftMethod()
            .getFullMethodName()
            .equals(method.getFullMethodName())) return call;
        beforeCommit.getAndSet(() -> {}).run();
        if (!loseCommitReply.compareAndSet(true, false)) return call;
        return new ForwardingClientCall.SimpleForwardingClientCall<>(call) {
          @Override
          public void start(Listener<R> listener, Metadata headers) {
            super.start(
                new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                  @Override
                  public void onMessage(R message) {
                    // The owner has answered; the caller never learns it.
                  }

                  @Override
                  public void onClose(Status status, Metadata trailers) {
                    super.onClose(Status.UNAVAILABLE, new Metadata());
                  }
                },
                headers);
          }
        };
      }
    };
  }

  private SslManagerBundle managers(String service) {
    var identity = pki.server(service);
    return SslManagerBundle.from(
        new PemSslStoreBundle(
            PemSslStoreDetails.forCertificate("file:" + identity.certificate())
                .withPrivateKey("file:" + identity.key()),
            PemSslStoreDetails.forCertificate("file:" + pki.ca())),
        org.springframework.boot.ssl.SslBundleKey.NONE);
  }

  private KeyManagerFactory keys(String service) {
    return managers(service).getKeyManagerFactory();
  }

  private TrustManagerFactory trust(String service) {
    return managers(service).getTrustManagerFactory();
  }

  private static LoggingInterceptor logging() {
    return new LoggingInterceptor(
        new RuntimeIdentity(
            "dev-reviewed-draft", "fixture", "localhost", Instant.EPOCH, "test", "test", "test"));
  }

  private static MetricsInterceptor metrics() {
    return new MetricsInterceptor(new SimpleMeterRegistry());
  }

  private static TracingInterceptor tracing() {
    return new TracingInterceptor(OpenTelemetry.noop().getTracer("dev-reviewed-draft"));
  }

  private static String freeAddress() throws Exception {
    try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      return "127.0.0.1:" + socket.getLocalPort();
    }
  }

  private static GenericContainer<?> redis(String... extra) {
    var command =
        new ArrayList<>(
            List.of(
                "redis-server",
                "--bind",
                "0.0.0.0",
                "--protected-mode",
                "no",
                "--appendonly",
                "yes",
                "--appendfsync",
                "always"));
    command.addAll(List.of(extra));
    return new GenericContainer<>(TestContainerImages.redis())
        .withNetwork(NETWORK)
        .withExposedPorts(6379)
        .withCommand(command.toArray(String[]::new));
  }

  private static Store store(PostgreSQLContainer<?> postgres, String service) {
    String schema = service.replace('-', '_') + "_" + UUID.randomUUID().toString().replace("-", "");
    var data =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    data.setSchema(schema);
    var flyway =
        Flyway.configure()
            .dataSource(data)
            .schemas(schema)
            .defaultSchema(schema)
            .table("flyway_schema_history")
            .placeholders(Map.of("serviceSchema", schema));
    if ("world-management".equals(service)) {
      flyway.locations(migrations(service + "-service"), migrations("common-saga") + "/saga");
    } else {
      flyway.locations(migrations(service + "-service"));
    }
    flyway.load().migrate();
    return new Store(
        DSL.using(new TransactionAwareDataSourceProxy(data), SQLDialect.POSTGRES),
        new DataSourceTransactionManager(data));
  }

  private static String migrations(String module) {
    for (Path current = Path.of("").toAbsolutePath();
        current != null;
        current = current.getParent()) {
      Path target = current.resolve("services/" + module + "/src/main/resources/db/migration");
      if (Files.isDirectory(target)) return "filesystem:" + target;
    }
    throw new IllegalStateException("Owner migration directory unavailable");
  }

  private record Store(DSLContext dsl, DataSourceTransactionManager transactions) {
    int count(String table) {
      return dsl.fetchCount(DSL.table(table));
    }

    TransactionTemplate write() {
      var template = new TransactionTemplate(transactions);
      template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      return template;
    }
  }

  /** Actual Game Design owners; only Account's operator grant and the tenant ID are controlled. */
  private static DevInitialDraftCreationReceipt createInitialDraft(
      Store store, UUID canonicalTenant, UUID actor) {
    // Game Design normally generates this ID before Account learns it. The Account fixture needs a
    // tenant before it has an actor, so pin the generated value to the fixture's.
    store
        .dsl()
        .execute(
            """
            CREATE FUNCTION pin_test_tenant() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN NEW.canonical_tenant_id := '%s'; RETURN NEW; END $$;
            CREATE TRIGGER zz_pin_test_tenant BEFORE INSERT ON game
            FOR EACH ROW EXECUTE FUNCTION pin_test_tenant();
            """
                .formatted(canonicalTenant));
    var games = new GameRepository(store.dsl());
    var tenants = new GameTenantCreationRepository(store.dsl(), games);
    var originals = new GameTenantCreationOriginalOutcomeRepository(store.dsl());
    var dispatches = new AccountAuthorizedTenantCreationRepository(store.dsl());
    var versions = new VersionRepository(store.dsl());
    var requestId = UUID.randomUUID();
    var key = "dev-" + UUID.randomUUID().toString().substring(0, 20);
    var binding =
        new Binding(
            NAMESPACE,
            requestId,
            UUID.randomUUID(),
            actor,
            GameTenantCreationDigest.requestDigest(
                NAMESPACE, requestId, key, "Realm", "Description"),
            DIGEST);
    var tenant =
        Objects.requireNonNull(
            store
                .write()
                .execute(ignored -> {
                  originals.claimLocked(binding);
                  var created =
                      tenants.createCandidate(NAMESPACE, requestId, key, "Realm", "Description");
                  originals.markCreatedLocked(binding, created);
                  dispatches.recordAuthorizedDispatch(
                      binding, UUID.randomUUID(), System.currentTimeMillis() + 60_000L);
                  return created;
                }));
    assertThat(tenant.canonicalTenantId()).isEqualTo(canonicalTenant);
    return new DevInitialDraftCreationService(
            true,
            NAMESPACE,
            originals,
            tenants,
            dispatches,
            games,
            versions,
            new DevInitialDraftCreationRepository(
                store.dsl(), versions, new GameDesignSourceRepository(store.dsl())),
            action ->
                new DevOperatorGrant(
                    action, UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L),
            store.transactions())
        .create(
            new DevInitialDraftCreationRequest(
                UUID.randomUUID(),
                UUID.randomUUID(),
                binding,
                tenant,
                DIGEST,
                "Initial Draft",
                UUID.randomUUID(),
                key,
                "two-room",
                "Two Room"));
  }
}
