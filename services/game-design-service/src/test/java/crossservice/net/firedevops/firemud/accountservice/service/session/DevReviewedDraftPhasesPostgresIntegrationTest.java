package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.accountservice.authordraft.AccountDraftTerminalReconciliationService;
import net.firedevops.firemud.accountservice.service.session.AccountDevReviewedDraftPhase.Outcome;
import net.firedevops.firemud.accountservice.service.session.AccountDevReviewedDraftPhase.PublishOutcome;
import net.firedevops.firemud.automationscripting.sourceintake.OrdinaryDevAutomationPublicationRegistration;
import net.firedevops.firemud.common.account.sourceintake.AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.DevOperatorGrant;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.CommitRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec.ProposalRequest;
import net.firedevops.firemud.common.authoring.DevReviewedDraftPhaseCredentials;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.DraftCommitOrderReadClient;
import net.firedevops.firemud.common.authoring.GameDesignDraftTerminalReadClient;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityClient;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldDraftTerminalReadClient;
import net.firedevops.firemud.common.authoring.WorldHelpTopics;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalClient;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationReadClient;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionReadClient;
import net.firedevops.firemud.common.publication.GameDesignPublicationOperationBinding;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.security.OrdinaryDevPrivateListener;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeClient;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.entitymanagement.sourceintake.OrdinaryDevEntityPublicationRegistration;
import net.firedevops.firemud.gamedesign.model.VersionLifecycleState;
import net.firedevops.firemud.gamedesign.publication.GameDesignSourceRepository;
import net.firedevops.firemud.gamedesign.publication.RealmPolicyPublicationRepository;
import net.firedevops.firemud.gamedesign.publication.RealmPolicyPublicationService;
import net.firedevops.firemud.gamedesign.publication.TemplateReferenceRepository;
import net.firedevops.firemud.gamedesign.repository.AccountAuthorizedTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.DevInitialDraftCreationRepository;
import net.firedevops.firemud.gamedesign.repository.GameAuthoredWorldSourceDeliveryRepository;
import net.firedevops.firemud.gamedesign.repository.GameRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationOriginalOutcomeRepository;
import net.firedevops.firemud.gamedesign.repository.GameTenantCreationRepository;
import net.firedevops.firemud.gamedesign.repository.VersionRepository;
import net.firedevops.firemud.gamedesign.service.impl.DevInitialDraftCreationService;
import net.firedevops.firemud.gamedesign.service.impl.OrdinaryDevGdsPublicationRegistration;
import net.firedevops.firemud.gamedesign.service.impl.OrdinaryDevGdsReviewedDraftRegistration;
import net.firedevops.firemud.gamedesign.service.impl.OrdinaryDevGdsSourceReadRegistration;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftPhaseServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevReviewedDraftProposalServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.StageWorldPartResponse;
import net.firedevops.firemud.gamelogic.sourceintake.OrdinaryDevGameLogicPublicationRegistration;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate.ConnectionSettings;
import net.firedevops.firemud.test.ForkPostgresDatabaseTemplate.Database;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.repository.GenerationRuleRepository;
import net.firedevops.firemud.worldmanagement.repository.RegionRepository;
import net.firedevops.firemud.worldmanagement.repository.RoomExitRepository;
import net.firedevops.firemud.worldmanagement.repository.RoomRepository;
import net.firedevops.firemud.worldmanagement.repository.WorldEntitySpawnBindingRepository;
import net.firedevops.firemud.worldmanagement.repository.ZoneRepository;
import net.firedevops.firemud.worldmanagement.service.impl.WorldDraftDesignDigestServiceImpl;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayableDevAuthoringManualFactory;
import net.firedevops.firemud.worldmanagement.tenant.WorldPlayableDevAuthoringRegistration;
import org.flywaydb.core.Flyway;
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.DataSourceConnectionProvider;
import org.jooq.impl.DefaultConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.jooq.autoconfigure.SpringTransactionProvider;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

/**
 * Commits and separately publishes the reviewed two-room world through the actual playable-dev
 * listeners of all six owners, over mTLS and real databases. The creator, legal, environment and
 * signer inputs come from the controlled Account fixture, and the initial Draft's operator grant is
 * controlled; this proves the two phases, not creator sign-in or installation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class DevReviewedDraftPhasesPostgresIntegrationTest {
  private static final AtomicInteger NEXT_PORT =
      new AtomicInteger(ThreadLocalRandom.current().nextInt(20_000, 30_000));
  private static final String NAMESPACE = "playable-dev";
  private static final String ACCOUNT_SERVICE = "account-service";
  private static final String GDS_SERVICE = "game-design-service";
  private static final String WORLD_SERVICE = "world-management-service";
  private static final String GAME_LOGIC_SERVICE = "game-logic-service";
  private static final String ENTITY_SERVICE = "entity-management-service";
  private static final String AUTOMATION_SERVICE = "automation-scripting-service";
  private static final String ASSET_ORIGIN = "https://assets.example.test/assets";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final WorldContent CONTENT = WorldContentFixture.twoRoomsWithThings();
  private static final Network NETWORK = Network.newNetwork();

  // Each owner is migrated once per test JVM; every case then works in its own copy.
  static final ForkPostgresDatabaseTemplate ACCOUNTS =
      new ForkPostgresDatabaseTemplate(AccountControlUiOwnerSourcesFixture::migrateCurrentTemplate);
  static final ForkPostgresDatabaseTemplate GAME_DESIGNS = owners("game-design");
  private static final ForkPostgresDatabaseTemplate WORLDS = owners("world-management");

  /** Game Logic, Entity and Automation keep separate schemas here. */
  private static final ForkPostgresDatabaseTemplate CONTENT_OWNERS =
      owners("game-logic", "entity-management", "automation-scripting");

  @Container
  static final GenericContainer<?> REDIS = redis().withNetworkAliases("dev-draft-primary");

  @Container
  static final GenericContainer<?> REPLICA =
      redis("--replicaof", "dev-draft-primary", "6379").dependsOn(REDIS);

  @TempDir Path temporary;
  private final List<AutoCloseable> resources = new ArrayList<>();
  private final SimpleMeterRegistry ownerTimings = new SimpleMeterRegistry();
  private final AtomicLong firstUpload = new AtomicLong();
  private final AtomicLong commitSent = new AtomicLong();
  private final AtomicReference<String> losePartDigest = new AtomicReference<>();
  private final AtomicBoolean loseReply = new AtomicBoolean();
  private final AtomicReference<Runnable> beforePhase = new AtomicReference<>(() -> {});
  private GenuineWorldSourceProofPki pki;
  private Store gameDesign;
  private Store world;
  private Store gameLogic;
  private Store entity;
  private Store automation;
  private AccountControlUiOriginalOrderFixture account;
  private DevInitialDraftCreationReceipt initial;
  private String creator;
  private AccountDevReviewedDraftPhase phase;
  private ManagedChannel gdsChannel;
  private String gdsReviewedAddress;
  private String worldAddress;
  private String accountOrderAddress;
  private String gdsReadAddress;
  private String accountPublicationAddress;
  private String gdsPublicationAddress;
  private String gameLogicAddress;
  private String entityAddress;
  private String automationAddress;
  private Server worldServer;
  private Server entityServer;

  @BeforeEach
  void composeActualOwners() throws Exception {
    pki = new GenuineWorldSourceProofPki(temporary.resolve("pki"), NAMESPACE);
    gdsReviewedAddress = freeAddress();
    gdsReadAddress = freeAddress();
    worldAddress = freeAddress();
    accountOrderAddress = freeAddress();
    accountPublicationAddress = freeAddress();
    gdsPublicationAddress = freeAddress();
    gameLogicAddress = freeAddress();
    entityAddress = freeAddress();
    automationAddress = freeAddress();
    gameDesign = store(opened(GAME_DESIGNS.checkout()), "game-design");
    world = store(opened(WORLDS.checkout()), "world-management");
    var content = opened(CONTENT_OWNERS.checkout());
    gameLogic = store(content, "game-logic");
    entity = store(content, "entity-management");
    automation = store(content, "automation-scripting");
    var tenant = UUID.randomUUID();
    account =
        new AccountControlUiOriginalOrderFixture(
            opened(ACCOUNTS.checkout()),
            REDIS.getHost(),
            REDIS.getMappedPort(6379),
            temporary.resolve("account"),
            tenant,
            Clock.systemUTC());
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
            new MetricsInterceptor(ownerTimings),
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
            new MetricsInterceptor(ownerTimings),
            tracing(),
            signedIn.actors(),
            signedIn.sources().terms,
            signedIn.sources().fences,
            signedIn.sources().manager));
    startPublicationOwners(signedIn);
    var reviewed =
        OrdinaryDevGdsReviewedDraftRegistration.createUnstarted(
            true,
            NAMESPACE,
            gdsReviewedAddress,
            keys(GDS_SERVICE),
            trust(GDS_SERVICE),
            logging(),
            new MetricsInterceptor(ownerTimings),
            tracing(),
            gameDesign.dsl(),
            gameDesign.transactions(),
            worldAddress,
            accountOrderAddress,
            new OrdinaryDevGdsReviewedDraftRegistration.PublicationInputs(
                accountPublicationAddress,
                gameLogicAddress,
                entityAddress,
                automationAddress,
                ASSET_ORIGIN),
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
                ClientInterceptors.intercept(gdsChannel, phaseFaults())),
            new AccountDraftTerminalReconciliationService(
                signedIn.sources().fences,
                signedIn.sources().manager,
                gdsTerminal,
                worldTerminal,
                NAMESPACE),
            new AccountPublicationAuthorizationRepository(signedIn.sources().dsl));
  }

  private void startPublicationOwners(AccountControlUiOriginalOrderFixture.IssuedCreator signedIn)
      throws Exception {
    startOwned(
        AccountDevPublicationRegistration.createUnstarted(
            true,
            NAMESPACE,
            accountPublicationAddress,
            keys(ACCOUNT_SERVICE),
            trust(ACCOUNT_SERVICE),
            logging(),
            new MetricsInterceptor(ownerTimings),
            tracing(),
            signedIn.actors(),
            account.registry(),
            signedIn.sources().terms,
            signedIn.sources().fences,
            signedIn.sources().dsl,
            signedIn.sources().manager,
            Clock.systemUTC(),
            new AccountDevPublicationRegistration.OwnerEndpoints(
                gdsPublicationAddress,
                gameLogicAddress,
                worldAddress,
                entityAddress,
                automationAddress),
            pki.client(ACCOUNT_SERVICE)));
    startOwned(
        OrdinaryDevGdsPublicationRegistration.createUnstarted(
            true,
            NAMESPACE,
            gdsPublicationAddress,
            keys(GDS_SERVICE),
            trust(GDS_SERVICE),
            logging(),
            metrics(),
            tracing(),
            gameDesign.dsl(),
            gameDesign.transactions(),
            accountPublicationAddress,
            pki.client(GDS_SERVICE)));
    startOwned(
        OrdinaryDevGameLogicPublicationRegistration.createUnstarted(
            true,
            NAMESPACE,
            gameLogicAddress,
            keys(GAME_LOGIC_SERVICE),
            trust(GAME_LOGIC_SERVICE),
            logging(),
            metrics(),
            tracing(),
            gameLogic.dsl(),
            gameLogic.transactions(),
            new SimpleMeterRegistry(),
            accountPublicationAddress,
            gdsPublicationAddress,
            pki.client(GAME_LOGIC_SERVICE)));
    entityServer = startOwned(entityListener());
    startOwned(
        OrdinaryDevAutomationPublicationRegistration.createUnstarted(
            true,
            NAMESPACE,
            automationAddress,
            keys(AUTOMATION_SERVICE),
            trust(AUTOMATION_SERVICE),
            logging(),
            metrics(),
            tracing(),
            automation.dsl(),
            new SimpleMeterRegistry(),
            accountPublicationAddress,
            worldAddress,
            pki.client(AUTOMATION_SERVICE)));
  }

  private OrdinaryDevPrivateListener entityListener() throws Exception {
    return OrdinaryDevEntityPublicationRegistration.createUnstarted(
        true,
        NAMESPACE,
        entityAddress,
        keys(ENTITY_SERVICE),
        trust(ENTITY_SERVICE),
        logging(),
        metrics(),
        tracing(),
        entity.dsl(),
        new SimpleMeterRegistry(),
        accountPublicationAddress,
        worldAddress,
        pki.client(ENTITY_SERVICE));
  }

  private Server startOwned(OrdinaryDevPrivateListener listener) throws Exception {
    resources.add(listener);
    return start(listener.server());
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
    assertThatThrownBy(() -> phase.prepare(initial, operation, CONTENT))
        .isInstanceOf(io.grpc.StatusRuntimeException.class);
    assertNothingCommitted();
    deliverSource();

    var reviewed = phase.prepare(initial, operation, CONTENT);
    assertThat(phase.prepare(initial, operation, CONTENT).canonicalBytes())
        .isEqualTo(reviewed.canonicalBytes());
    assertThat(phase.prepare(initial, UUID.randomUUID(), CONTENT).commitId())
        .isNotEqualTo(reviewed.commitId());
    assertNothingCommitted();
    assertThatThrownBy(() -> phase.commit(creator, initial, operation, CONTENT, DIGEST))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() ->
            phase.commit("not-a-current-creator", initial, operation, CONTENT, reviewed.digest()))
        .isInstanceOf(RuntimeException.class);
    assertNothingCommitted();

    var committed = phase.commit(creator, initial, operation, CONTENT, reviewed.digest());
    assertThat(committed.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(committed.commitId()).isEqualTo(reviewed.commitId());
    assertCommitted(reviewed);
    var binding = retained(operation);

    // Exact repeats read the settled result; review after commit still shows the same proposal.
    assertThat(phase.commit(creator, initial, operation, CONTENT, reviewed.digest()))
        .isEqualTo(committed);
    assertThat(phase.prepare(initial, operation, CONTENT).canonicalBytes())
        .isEqualTo(reviewed.canonicalBytes());
    assertThatThrownBy(() -> phase.commit(creator, initial, operation, CONTENT, DIGEST))
        .isInstanceOf(IllegalStateException.class);
    // A different operation cannot replace the committed world, and leaves no Account order.
    var other = UUID.randomUUID();
    assertThatThrownBy(() -> phase.prepare(initial, other, CONTENT))
        .isInstanceOf(io.grpc.StatusRuntimeException.class);
    assertThat(actors().readRetainedOriginalDraft(other)).isEmpty();
    assertCommitted(reviewed);
    assertPhaseCredentialIsExact(new CommitRequest(initial, binding));
  }

  @Test
  void anExactRetryReusesTheWinnersReservationAndACompetingCommitHoldsNothing() throws Exception {
    deliverSource();
    var winner = UUID.randomUUID();
    var loser = UUID.randomUUID();
    var reviewed = phase.prepare(initial, winner, CONTENT);
    var competed = new java.util.concurrent.atomic.AtomicBoolean();
    // The winner has reserved at Account but Game Design has not selected it yet.
    Runnable compete =
        () -> {
          var other = phase.prepare(initial, loser, CONTENT);
          assertThatThrownBy(() -> phase.commit(creator, initial, loser, CONTENT, other.digest()))
              .isInstanceOf(IllegalStateException.class)
              .hasMessageContaining("already holds this Version");
          // A retry that looked before the winner reserved asks for its own reservation too.
          var retry =
              actors()
                  .reserveReviewedDraft(
                      creator,
                      new ProposalRequest(winner, initial, CONTENT),
                      reviewed,
                      account
                          .preparedOriginalCreator()
                          .sources()
                          .terms
                          .captureCurrentEnvironmentBoundary());
          assertThat(retry.original().canonicalBytes())
              .isEqualTo(retained(winner).canonicalBytes());
          competed.set(true);
        };
    beforePhase.set(compete);

    assertThat(phase.commit(creator, initial, winner, CONTENT, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);

    assertThat(competed).isTrue();
    assertThat(actors().readRetainedOriginalDraft(loser)).isEmpty();
    assertCommitted(reviewed);
  }

  @Test
  void aLostCommitReplyIsSettledFromTheOwnersInTheSameCall() throws Exception {
    deliverSource();
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation, CONTENT);
    loseReply.set(true);

    assertThat(phase.commit(creator, initial, operation, CONTENT, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);

    assertThat(loseReply).isFalse();
    var changed = WorldContent.parse(CONTENT.canonicalJson().replace("Test Hall", "Lobby"));
    assertThatThrownBy(() -> phase.prepare(initial, operation, changed))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> phase.commit(creator, initial, operation, changed, reviewed.digest()))
        .isInstanceOf(IllegalStateException.class);
    assertThat(phase.commit(creator, initial, operation, CONTENT, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);
    assertCommitted(reviewed);
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {100, 500, 2000})
  void aLargeRegionalWorldCommitsAndPublishesAcrossThePrivateListeners(int rooms) throws Exception {
    deliverSource();
    var content = WorldContentFixture.regional(rooms);
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation, content);
    assertThat(reviewed.world()).contains(content.manifest());
    ownerTimings.clear();
    long started = System.nanoTime();
    try (var sample = new WorldContentFixture.Sample("rpc-commit", content)) {
      assertThat(phase.commit(creator, initial, operation, content, reviewed.digest()).outcome())
          .isEqualTo(Outcome.COMMITTED);
    }
    long settled = System.nanoTime();
    System.out.printf(
        "WORLD_PHASE rooms=%d reserveMs=%d uploadMs=%d commitAndSettleMs=%d%n",
        rooms,
        TimeUnit.NANOSECONDS.toMillis(firstUpload.get() - started),
        TimeUnit.NANOSECONDS.toMillis(commitSent.get() - firstUpload.get()),
        TimeUnit.NANOSECONDS.toMillis(settled - commitSent.get()));
    try (var sample = new WorldContentFixture.Sample("rpc-publish", content)) {
      assertThat(phase.publish(creator, initial, operation, UUID.randomUUID()).outcome())
          .isEqualTo(PublishOutcome.PUBLISHED);
    }
    // Each timer is a server span. Nested calls are included in the caller's duration.
    for (var timer : ownerTimings.find("grpc.server.requests").timers()) {
      System.out.printf(
          "WORLD_RPC rooms=%d method=%s calls=%d totalMs=%.1f maxMs=%.1f%n",
          rooms,
          timer.getId().getTag("method"),
          timer.count(),
          timer.totalTime(TimeUnit.MILLISECONDS),
          timer.max(TimeUnit.MILLISECONDS));
    }
    assertPublished();
    assertThat(world.count("room")).isEqualTo(rooms);
    assertThat(world.count("world_draft_part")).isEqualTo(content.manifest().parts().size());
  }

  @Test
  void losingTheMiddlePartReplyAndRestartingWorldDoesNotPublishAPrefix() throws Exception {
    deliverSource();
    var content = WorldContentFixture.regional(100);
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation, content);
    int half = content.manifest().parts().size() / 2;
    // HELP and starting items use the same RPC. Target the actual World part's receipt.
    losePartDigest.set(content.manifest().parts().get(half - 1).digest());
    assertThat(phase.commit(creator, initial, operation, content, reviewed.digest()).outcome())
        .isEqualTo(Outcome.UNRESOLVED);
    assertThat(losePartDigest.get()).isNull();
    var held = retained(operation);
    assertThat(world.count("world_draft_part")).isEqualTo(half);
    var prepared =
        world
            .dsl()
            .fetch(
                "SELECT template_id,private_row_key FROM world_draft_part_place ORDER BY template_id");
    assertThat(prepared).isNotEmpty();
    assertThat(world.count("world_design_aggregate_epoch")).isZero();
    assertThat(world.count("world_draft_part_activation")).isZero();
    assertThat(world.count("world_topology_draft_commit")).isZero();
    assertThat(world.count("world_draft_graph_application")).isZero();
    assertThat(gameDesign.count("game_design_draft_commit")).isZero();
    assertThat(world.count("room")).isZero();
    worldServer.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
    worldServer = start(worldListener());
    var result = phase.commit(creator, initial, operation, content, reviewed.digest());
    for (int retry = 0; retry < 30 && result.outcome() == Outcome.UNRESOLVED; retry++) {
      TimeUnit.MILLISECONDS.sleep(500);
      result = phase.commit(creator, initial, operation, content, reviewed.digest());
    }
    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(retained(operation).canonicalBytes()).isEqualTo(held.canonicalBytes());
    assertThat(world.count("world_draft_part")).isEqualTo(content.manifest().parts().size());
    assertThat(world.count("world_draft_graph_application")).isEqualTo(1);
    assertThat(world.count("room")).isEqualTo(100);
    assertThat(world.count("world_draft_part_activation")).isOne();
    assertThat(world.count("world_draft_part_transition")).isZero();
    assertThat(world.count("world_draft_part_place")).isZero();
    assertThat(
            world
                .dsl()
                .fetch(
                    "SELECT template_id,private_row_key FROM world_authored_topology_identity ORDER BY template_id"))
        .containsAll(prepared);
    assertThat(gameDesign.count("game_design_draft_commit")).isEqualTo(1);
  }

  @Test
  void anUnavailableWorldLeavesTheSameOperationToFinishLater() throws Exception {
    deliverSource();
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation, CONTENT);
    // World stops only after Account has reserved the operation and begins the commit call.
    beforePhase.set(() -> worldServer.shutdownNow());

    assertThat(phase.commit(creator, initial, operation, CONTENT, reviewed.digest()).outcome())
        .isEqualTo(Outcome.UNRESOLVED);
    var held = retained(operation);

    worldServer = start(worldListener());
    // Repeating the operation is all it takes, once the owners have reconnected.
    var result = phase.commit(creator, initial, operation, CONTENT, reviewed.digest());
    for (int retry = 0; retry < 30 && result.outcome() == Outcome.UNRESOLVED; retry++) {
      TimeUnit.MILLISECONDS.sleep(500);
      result = phase.commit(creator, initial, operation, CONTENT, reviewed.digest());
    }
    assertThat(result.outcome()).isEqualTo(Outcome.COMMITTED);
    assertThat(retained(operation).canonicalBytes()).isEqualTo(held.canonicalBytes());
    assertCommitted(reviewed);
  }

  @Test
  void publishesSuccessorWithoutChangingTheFirstRelease() throws Exception {
    deliverSource();
    var first = initial;
    var original = first.request();
    var next =
        new DevInitialDraftCreationRequest(
            UUID.randomUUID(),
            UUID.randomUUID(),
            original.tenantOriginal(),
            original.tenantReceipt(),
            original.accountTenantCreationReceiptDigest(),
            "Another edition",
            original.registrationRequestId(),
            original.tenantSlug(),
            original.worldSlug(),
            original.worldDisplayName(),
            first.target().canonicalVersionId());
    assertThat(DevInitialDraftCreationGrpcCodec.decodeRequest(next.canonicalBytes()))
        .isEqualTo(next);
    var owner =
        draftOwner(
            gameDesign,
            action ->
                new DevOperatorGrant(
                    action, UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L));
    assertThatThrownBy(() -> owner.create(next)).isInstanceOf(IllegalStateException.class);
    var commit = UUID.randomUUID();
    commit(commit);
    var publish = UUID.randomUUID();
    assertThat(phase.publish(creator, first, commit, publish).outcome())
        .isEqualTo(PublishOutcome.PUBLISHED);
    initial = owner.create(next);
    assertThat(owner.create(next)).isEqualTo(initial);
    assertThat(initial.source()).isEqualTo(first.source());
    assertThat(initial.target().canonicalVersionId())
        .isNotEqualTo(first.target().canonicalVersionId());
    assertThat(owner.readCommitted(original)).contains(first);
    deliverSource();
    var revised =
        WorldContent.parse(
            WorldContentFixture.twoRoomsJson()
                .replace("The test garden", "Revised garden")
                .replace("Test Hall", "New Hall"));
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation, revised);
    assertThat(phase.commit(creator, initial, operation, revised, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);
    var secondPublish = UUID.randomUUID();
    assertThat(phase.publish(creator, initial, operation, secondPublish).outcome())
        .isEqualTo(PublishOutcome.PUBLISHED);
    assertThat(phase.publish(creator, initial, operation, secondPublish).outcome())
        .isEqualTo(PublishOutcome.PUBLISHED);
    assertThat(phase.publish(creator, first, commit, publish).outcome())
        .isEqualTo(PublishOutcome.PUBLISHED);
    assertThat(gameDesign.count("published_release_bundle")).isEqualTo(2);
    assertThat(world.count("world_authored_version_identity")).isEqualTo(2);
    assertThat(world.count("world_authored_source_intake")).isOne();
    var published =
        new RealmPolicyPublicationService(
            new RealmPolicyPublicationRepository(gameDesign.dsl()), gameDesign.transactions());
    for (var release : List.of(first, initial)) {
      var target = release.target();
      var content = release.equals(first) ? CONTENT : revised;
      assertThat(
              published
                  .readPublishedHelpTopics(target.canonicalTenantId(), target.canonicalVersionId())
                  .orElseThrow()
                  .digest())
          .isEqualTo(WorldHelpTopics.of(content).digest());
      assertThat(
              published
                  .readPublishedThings(target.canonicalTenantId(), target.canonicalVersionId())
                  .orElseThrow()
                  .digest())
          .isEqualTo(content.things().digest());
    }
  }

  @Test
  void publishesTheCommittedWorldOnlyWhenAskedAndOnlyOnce() throws Exception {
    deliverSource();
    var commit = UUID.randomUUID();
    var publish = UUID.randomUUID();
    assertThatThrownBy(() -> phase.publish(creator, initial, commit, publish))
        .isInstanceOf(IllegalStateException.class);
    commit(commit);
    // Committing leaves the Draft unpublished until this separate request.
    assertNothingPublished();
    assertThat(phase.publish("not-a-current-creator", initial, commit, publish).outcome())
        .isEqualTo(PublishOutcome.UNRESOLVED);
    assertThat(gameDesign.count("published_release_bundle")).isZero();

    var published = phase.publish(creator, initial, commit, publish);
    assertThat(published.outcome()).isEqualTo(PublishOutcome.PUBLISHED);
    assertPublished();

    // Game Design started afresh still answers HELP from what was published.
    var help =
        new RealmPolicyPublicationService(
                new RealmPolicyPublicationRepository(gameDesign.dsl()), gameDesign.transactions())
            .readPublishedHelpTopics(
                initial.target().canonicalTenantId(), initial.target().canonicalVersionId())
            .orElseThrow();
    assertThat(help.digest()).isEqualTo(WorldHelpTopics.of(CONTENT).digest());
    assertThat(help.topics().get("garden").aliases()).containsExactly("lawn");
    var things =
        new RealmPolicyPublicationService(
                new RealmPolicyPublicationRepository(gameDesign.dsl()), gameDesign.transactions())
            .readPublishedThings(
                initial.target().canonicalTenantId(), initial.target().canonicalVersionId())
            .orElseThrow();
    assertThat(things.digest()).isEqualTo(CONTENT.things().digest());

    // A settled publication is read back, even without a usable sign-in.
    assertThat(phase.publish("not-a-current-creator", initial, commit, publish))
        .isEqualTo(published);
    // Another operation cannot publish the same Version again.
    assertThat(phase.publish(creator, initial, commit, UUID.randomUUID()).outcome())
        .isEqualTo(PublishOutcome.UNRESOLVED);
    assertPublished();
  }

  @Test
  void aLostPublishReplyIsSettledFromAccountsRecordInTheSameCall() throws Exception {
    deliverSource();
    var commit = UUID.randomUUID();
    commit(commit);
    loseReply.set(true);

    assertThat(phase.publish(creator, initial, commit, UUID.randomUUID()).outcome())
        .isEqualTo(PublishOutcome.PUBLISHED);

    assertThat(loseReply).isFalse();
    assertPublished();
  }

  @Test
  void anInterruptedPublicationContinuesWithTheSameOperation() throws Exception {
    deliverSource();
    var commit = UUID.randomUUID();
    var publish = UUID.randomUUID();
    commit(commit);
    // Entity stops after Account has ordered the publication and World has frozen the Version.
    entityServer.shutdownNow();

    assertThat(phase.publish(creator, initial, commit, publish).outcome())
        .isEqualTo(PublishOutcome.UNRESOLVED);
    assertThat(gameDesign.count("published_release_bundle")).isZero();
    // The publication's own order, or a part that an owner has taken in.
    assertThat(documentedHolds()).isPositive();

    entityServer = startOwned(entityListener());
    var result = phase.publish(creator, initial, commit, publish);
    for (int retry = 0; retry < 30 && result.outcome() == PublishOutcome.UNRESOLVED; retry++) {
      TimeUnit.MILLISECONDS.sleep(500);
      result = phase.publish(creator, initial, commit, publish);
    }
    assertThat(result.outcome()).isEqualTo(PublishOutcome.PUBLISHED);
    assertPublished();
  }

  @ParameterizedTest
  @CsvSource({"10,x", "3,\\\""})
  void theLargestAcceptedWorldIsCommittedPublishedAndReadBackFromItsRelease(int rooms, String text)
      throws Exception {
    deliverSource();
    var content = WorldContentFixture.largest(rooms, text);
    var operation = UUID.randomUUID();
    var reviewed = phase.prepare(initial, operation, content);

    assertThat(phase.commit(creator, initial, operation, content, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);
    assertThat(world.count("room")).isEqualTo(rooms);
    assertThat(phase.publish(creator, initial, operation, UUID.randomUUID()).outcome())
        .isEqualTo(PublishOutcome.PUBLISHED);

    assertPublished();
    // Game Session reads the topics whose digest this evidence carries.
    var published =
        gameDesign
            .dsl()
            .fetchSingle("SELECT request_bytes FROM game_design_publication_operation")
            .get(0, byte[].class);
    var selection =
        GameDesignPublicationOperationBinding.fromStored(published).account().input().selection();
    var selected =
        net.firedevops.firemud.gamedesign.draft.IsolatedPublicationOwnerSetup.selectedCommit(
            gameDesign.dsl(), selection.selectedCommit());
    assertThat(selected.world()).contains(content.manifest());
    assertThat(selection.helpTopicsDigest()).isEqualTo(WorldHelpTopics.of(content).digest());
  }

  private void commit(UUID operation) {
    var reviewed = phase.prepare(initial, operation, CONTENT);
    assertThat(phase.commit(creator, initial, operation, CONTENT, reviewed.digest()).outcome())
        .isEqualTo(Outcome.COMMITTED);
  }

  private void assertNothingPublished() {
    assertThat(gameDesign.count("published_release_bundle")).isZero();
    assertThat(gameDesign.count("game_design_publication_operation")).isZero();
    assertThat(accountCount("account_selected_publication_authorizations")).isZero();
  }

  /** What the operations page tells an operator to wait for before switching the first walk off. */
  private long documentedHolds() {
    try {
      var page =
          Files.readString(
              Path.of("../../design/architecture/microservices/account-service")
                  .resolve("runtime-and-data.md"));
      int query = page.indexOf("```sql\nSELECT (SELECT count(*) FROM account_dev_operator");
      var sql = page.substring(query + "```sql\n".length(), page.indexOf("```", query + 3));
      return account.receivingSources().dsl.fetchSingle(sql).get(0, Long.class);
    } catch (IOException unreadable) {
      throw new UncheckedIOException(unreadable);
    }
  }

  private void assertPublished() {
    assertThat(documentedHolds()).isZero();
    assertThat(gameDesign.count("published_release_bundle")).isEqualTo(1);
    assertThat(gameDesign.count("game_design_publication_operation")).isEqualTo(1);
    assertThat(accountCount("account_selected_publication_authorizations")).isEqualTo(1);
    assertThat(accountCount("account_selected_publication_settlements")).isEqualTo(1);
    var version =
        new VersionRepository(gameDesign.dsl())
            .findByCanonicalTenantIdAndCanonicalVersionId(
                initial.target().canonicalTenantId(), initial.target().canonicalVersionId())
            .orElseThrow();
    assertThat(version.getVersionState()).isEqualTo(VersionLifecycleState.PUBLISHED);
    assertOneTemplateWithItsBaseReference();
  }

  /** A launch names a template, and reads it only once the tenant's references are enforced. */
  private void assertOneTemplateWithItsBaseReference() {
    var tenant = initial.target().canonicalTenantId();
    var references = new TemplateReferenceRepository(gameDesign.dsl());
    var phase = references.requireEnforced(tenant);
    assertThat(phase.inventoryTemplateCount()).isEqualTo(1);
    var published =
        gameDesign
            .dsl()
            .fetchSingle(
                "SELECT template_id, commit_id "
                    + "FROM game_design_selected_template_world_source_association "
                    + "WHERE canonical_tenant_id = ?",
                tenant);
    assertThat(references.readExactBaseReference(tenant, published.get("template_id", Long.class)))
        .hasValueSatisfying(base -> {
          assertThat(base.canonicalVersionId()).isEqualTo(initial.target().canonicalVersionId());
          assertThat(base.sourceCommitId()).isEqualTo(published.get("commit_id", UUID.class));
        });
  }

  private int accountCount(String table) {
    return account.receivingSources().dsl.fetchCount(DSL.table(table));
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
      var receipt =
          intake.intake(
              new WorldAuthoredSourceIntakeGrpcCodec.IntakeRequest(
                  1,
                  NAMESPACE,
                  initial.worldIntakeRequestId(),
                  source.canonicalTenantId(),
                  source.worldSlug(),
                  source.operationId(),
                  source.evidenceDigest()));
      var deliveries = new GameAuthoredWorldSourceDeliveryRepository(gameDesign.dsl());
      var claim = deliveries.read(source.operationId()).orElseThrow();
      gameDesign.write().executeWithoutResult(status -> deliveries.acknowledge(claim, receipt));
      versions.associate(DevInitialDraftSourceDeliveryGrpcCodec.associationRequest(initial));
    }
  }

  private Server worldListener() throws Exception {
    var tls = pki.client(WORLD_SERVICE);
    var factory = new GrpcChannelFactory();
    // Draft reads and publication reads live on separate private listeners of the same owners.
    var publication = endpoints();
    publication.setAccountService(accountPublicationAddress);
    publication.setGameDesignService(gdsPublicationAddress);
    var order = opened(new DraftCommitOrderReadClient(endpoints(), tls, factory, NAMESPACE));
    var version = opened(new AuthoredWorldVersionStateClient(endpoints(), tls, factory, NAMESPACE));
    var source = opened(new AuthoredWorldSourceClient(endpoints(), tls, factory, NAMESPACE));
    var selection =
        opened(new AuthoredDraftPublishSelectionReadClient(publication, tls, factory, NAMESPACE));
    var heldPublication =
        opened(new AccountPublicationAuthorizationReadClient(publication, tls, factory, NAMESPACE));
    var heldOwnerIntake =
        opened(
            new AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient(
                publication, tls, factory, NAMESPACE));
    var terminal =
        opened(new GameDesignPublicationTerminalClient(publication, tls, factory, NAMESPACE));
    order.init();
    version.init();
    source.init();
    selection.init();
    heldPublication.init();
    heldOwnerIntake.init();
    terminal.init();
    var clients =
        new WorldPlayableDevAuthoringManualFactory.OwnerClients(
            order, selection, version, heldPublication, heldOwnerIntake, terminal);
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
        new WorldDraftDesignDigestServiceImpl(
            new RegionRepository(world.dsl()),
            new ZoneRepository(world.dsl()),
            new RoomRepository(world.dsl()),
            new RoomExitRepository(world.dsl()),
            new GenerationRuleRepository(world.dsl()),
            new WorldEntitySpawnBindingRepository(world.dsl())),
        new ObjectMapper(),
        clients,
        source,
        keys(WORLD_SERVICE),
        trust(WORLD_SERVICE),
        logging(),
        new MetricsInterceptor(ownerTimings),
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

  private <T extends AutoCloseable> T opened(T resource) {
    resources.add(resource);
    return resource;
  }

  private ClientInterceptor phaseFaults() {
    return new ClientInterceptor() {
      @Override
      public <Q, R> ClientCall<Q, R> interceptCall(
          MethodDescriptor<Q, R> method, CallOptions options, Channel next) {
        var call = next.newCall(method, options);
        boolean staging = "StageWorldPart".equals(method.getBareMethodName());
        if (staging) {
          firstUpload.compareAndSet(0, System.nanoTime());
          if (losePartDigest.get() == null) return call;
        } else {
          if (!DevReviewedDraftPhaseServiceGrpc.SERVICE_NAME.equals(method.getServiceName()))
            return call;
          if ("CommitReviewedDraft".equals(method.getBareMethodName())) {
            commitSent.set(System.nanoTime());
          }
          beforePhase.getAndSet(() -> {}).run();
          if (!loseReply.compareAndSet(true, false)) return call;
        }
        return new ForwardingClientCall.SimpleForwardingClientCall<>(call) {
          @Override
          public void start(Listener<R> listener, Metadata headers) {
            super.start(
                new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                  private volatile boolean drop = !staging;

                  @Override
                  public void onMessage(R message) {
                    if (staging && message instanceof StageWorldPartResponse part) {
                      String target = losePartDigest.get();
                      drop =
                          part.getDigest().equals(target)
                              && losePartDigest.compareAndSet(target, null);
                    }
                    if (!drop) super.onMessage(message);
                  }

                  @Override
                  public void onClose(Status status, Metadata trailers) {
                    if (drop) super.onClose(Status.UNAVAILABLE, new Metadata());
                    else super.onClose(status, trailers);
                  }
                },
                headers);
          }
        };
      }
    };
  }

  static SslManagerBundle managers(GenuineWorldSourceProofPki pki, String service) {
    var identity = pki.server(service);
    return SslManagerBundle.from(
        new PemSslStoreBundle(
            PemSslStoreDetails.forCertificate("file:" + identity.certificate())
                .withPrivateKey("file:" + identity.key()),
            PemSslStoreDetails.forCertificate("file:" + pki.ca())),
        org.springframework.boot.ssl.SslBundleKey.NONE);
  }

  private KeyManagerFactory keys(String service) {
    return managers(pki, service).getKeyManagerFactory();
  }

  private TrustManagerFactory trust(String service) {
    return managers(pki, service).getTrustManagerFactory();
  }

  static LoggingInterceptor logging() {
    return new LoggingInterceptor(
        new RuntimeIdentity(
            "dev-reviewed-draft", "fixture", "localhost", Instant.EPOCH, "test", "test", "test"));
  }

  static MetricsInterceptor metrics() {
    return new MetricsInterceptor(new SimpleMeterRegistry());
  }

  static TracingInterceptor tracing() {
    return new TracingInterceptor(OpenTelemetry.noop().getTracer("dev-reviewed-draft"));
  }

  static String freeAddress() throws Exception {
    // Below the usual ephemeral range, so no client connection takes the port before the server.
    while (true) {
      int port = NEXT_PORT.getAndIncrement();
      try (var ignored = new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))) {
        return "127.0.0.1:" + port;
      } catch (java.net.BindException taken) {
        // Try the next port.
      }
    }
  }

  static GenericContainer<?> redis(String... extra) {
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

  private static ForkPostgresDatabaseTemplate owners(String... services) {
    return new ForkPostgresDatabaseTemplate(database -> {
      for (String service : services) migrate(database, service);
    });
  }

  private static void migrate(ConnectionSettings database, String service) {
    var data = dataSource(database, service);
    String schema = data.getSchema();
    var flyway =
        Flyway.configure()
            .dataSource(data)
            .schemas(schema)
            .defaultSchema(schema)
            .table("flyway_schema_history_" + service.replace('-', '_'))
            .placeholders(Map.of("serviceSchema", schema));
    if (!"game-design".equals(service)) {
      flyway.locations(migrations(service + "-service"), migrations("common-saga") + "/saga");
    } else {
      flyway.locations(migrations(service + "-service"));
    }
    if ("entity-management".equals(service)) {
      // Its concurrent index builds cannot run under a transactional migration lock.
      flyway
          .getConfigurationExtension(PostgreSQLConfigurationExtension.class)
          .setTransactionalLock(false);
    }
    flyway.load().migrate();
  }

  private static DriverManagerDataSource dataSource(ConnectionSettings database, String service) {
    var data =
        new DriverManagerDataSource(database.url(), database.username(), database.password());
    data.setSchema(service.replace('-', '_'));
    return data;
  }

  static Store store(Database database, String service) {
    var data = dataSource(database.connectionSettings(), service);
    // As Spring Boot configures it: a jOOQ transaction joins the owner's current transaction.
    var transactions = new DataSourceTransactionManager(data);
    var configuration = new DefaultConfiguration();
    configuration.set(SQLDialect.POSTGRES);
    configuration.set(new DataSourceConnectionProvider(new TransactionAwareDataSourceProxy(data)));
    configuration.set(new SpringTransactionProvider(transactions));
    return new Store(DSL.using(configuration), transactions);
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

  record Store(DSLContext dsl, DataSourceTransactionManager transactions) {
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
    return draftOwner(
            store,
            action ->
                new DevOperatorGrant(
                    action, UUID.randomUUID(), DIGEST, System.currentTimeMillis() + 60_000L))
        .create(authorizedDraftRequest(store, canonicalTenant, actor, DIGEST));
  }

  static DevInitialDraftCreationService draftOwner(
      Store store, DevInitialDraftCreationService.ProtectedCurrentOrderReader account) {
    var games = new GameRepository(store.dsl());
    var versions = new VersionRepository(store.dsl());
    return new DevInitialDraftCreationService(
        true,
        NAMESPACE,
        new GameTenantCreationOriginalOutcomeRepository(store.dsl()),
        new GameTenantCreationRepository(store.dsl(), games),
        new AccountAuthorizedTenantCreationRepository(store.dsl()),
        games,
        versions,
        new DevInitialDraftCreationRepository(
            store.dsl(), versions, new GameDesignSourceRepository(store.dsl())),
        account,
        store.transactions());
  }

  /** Creates the genuine tenant, then returns the request for its first Draft. */
  static DevInitialDraftCreationRequest authorizedDraftRequest(
      Store store, UUID canonicalTenant, UUID actor, String accountCompletionDigest) {
    // Game Design normally generates this ID before Account learns it. The Account fixture needs a
    // tenant before it has an actor, so pin the generated value to the fixture's.
    store
        .dsl()
        .execute(
            """
            CREATE FUNCTION pin_test_tenant() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN NEW.canonical_tenant_id := '$TENANT'; RETURN NEW; END $$;
            CREATE TRIGGER zz_pin_test_tenant BEFORE INSERT ON game
            FOR EACH ROW EXECUTE FUNCTION pin_test_tenant();
            """
                .replace("$TENANT", canonicalTenant.toString()));
    var games = new GameRepository(store.dsl());
    var tenants = new GameTenantCreationRepository(store.dsl(), games);
    var originals = new GameTenantCreationOriginalOutcomeRepository(store.dsl());
    var dispatches = new AccountAuthorizedTenantCreationRepository(store.dsl());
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
    return new DevInitialDraftCreationRequest(
        UUID.randomUUID(),
        UUID.randomUUID(),
        binding,
        tenant,
        accountCompletionDigest,
        "Initial Draft",
        UUID.randomUUID(),
        key,
        "two-room",
        "Two Room");
  }
}
