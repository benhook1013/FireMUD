package net.firedevops.firemud.worldmanagement.tenant;

import static net.firedevops.firemud.worldmanagement.tenant.OrdinaryFirstWalkCluster.Ordered.ASSIGNED;
import static net.firedevops.firemud.worldmanagement.tenant.OrdinaryFirstWalkCluster.Ordered.NAME_TAKEN;
import static net.firedevops.firemud.worldmanagement.tenant.OrdinaryFirstWalkCluster.Ordered.PLAYER_NOT_ELIGIBLE;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.completeBinding;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.controlledSource;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.database;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.digestService;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.firstWalkArtifact;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.publishWorld;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.rows;
import static net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.templateRead;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import integration.net.firedevops.firemud.gamesession.repository.CanonicalHumanPublicationOwnerTestFixtures;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiOriginalOrderFixture;
import net.firedevops.firemud.accountservice.service.session.AccountFirstWalkApplicationFixture.Player;
import net.firedevops.firemud.accountservice.service.session.AccountOrdinaryDevLaunchProtectionRegistration;
import net.firedevops.firemud.accountservice.service.session.AccountOriginalStartSessionAuthorizationProofFixture;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationHistoricalReadClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountInitialAdmissionSettlementReadClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountStartSessionActivationProtectionAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountStartSessionActivationProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountStartSessionWorldParticipationSettlementClient;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchResult;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.authoring.WorldManifest;
import net.firedevops.firemud.common.authoring.WorldThings;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorEvidence;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorGrpcCodec;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.StartSessionLaunchDescriptorGrpcCodec;
import net.firedevops.firemud.common.gamedesign.StartSessionTemplateAssociationReadGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.GrpcOriginalStartSessionCurrentAttemptClient;
import net.firedevops.firemud.common.gamesession.HistoricalOriginalStartSessionOwnerEvidenceReadClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.operator.StartSessionAuthorityEvidenceBundle;
import net.firedevops.firemud.common.operator.StartSessionPostAuthorizationExecutionTuple;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicyEvidence;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicyReadGrpcCodec;
import net.firedevops.firemud.common.publication.PublishedRealmEntryPolicySetEvidence;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceGrpcCodec;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.testing.WorldContentFixture;
import net.firedevops.firemud.common.world.GrpcWorldOriginalStartSessionActivationTerminalReadClient;
import net.firedevops.firemud.common.world.WorldStartSessionExecutionTerminalReadClient;
import net.firedevops.firemud.entitymanagement.items.RegionItemRepository;
import net.firedevops.firemud.entitymanagement.items.RegionItemsRpc;
import net.firedevops.firemud.entitymanagement.items.WorldItemSetup;
import net.firedevops.firemud.gamedesign.v1.AuthoredWorldSourceReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignStartSessionLaunchDescriptorServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GameDesignStartSessionTemplateAssociationReadServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.GetLaunchDescriptorResponse;
import net.firedevops.firemud.gamedesign.v1.PublishedRealmEntryPolicyServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.ResolveFreshTenantCreationResponse;
import net.firedevops.firemud.gamedesign.v1.ResolveLaunchDescriptorResponse;
import net.firedevops.firemud.gamedesign.v1.TenantIdentityServiceGrpc;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.repository.CanonicalGameInstanceLaunchAssociationRepository;
import net.firedevops.firemud.gamesession.repository.CanonicalInitialAdmissionRepository;
import net.firedevops.firemud.gamesession.repository.GameInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalAdmissionPointerRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalRealmCatalogRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository.AttemptClaim;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerEventRepository;
import net.firedevops.firemud.gamesession.service.CanonicalPlayerRouteReadService;
import net.firedevops.firemud.gamesession.service.OrdinaryDevLaunchOwner;
import net.firedevops.firemud.gamesession.service.OrdinaryDevLaunchOwnerManualFactory;
import net.firedevops.firemud.gamesession.service.impl.OrdinaryDevLaunchReadRegistration;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.LoopbackMtlsTestPki.IdentitySpec;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.client.GrpcGameSessionCanonicalInitialAdmissionOwnerClient;
import net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.Database;
import net.firedevops.firemud.worldmanagement.tenant.WorldOriginalStartSessionPreparationOwnerCompositionCrossServiceTest.PublishedWorld;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.json.JsonMapper;

/**
 * The ordinary launch owner over the real Game Session, World and Account owners, their SQL and
 * their private mTLS listeners. Account's held first-walk authorization issues the version 2 tuple.
 * Game Design's answers are controlled: a mTLS server returns the evidence of one world that
 * World's own owners froze and published here. The Account actor and Logging claim are the existing
 * issuer fixture's, and the installation is synthetic.
 */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class OrdinaryDevLaunchOwnerCrossServiceTest {
  private static final String NAMESPACE = OrdinaryFirstWalkLaunchRequest.NAMESPACE;
  private static final String ACCOUNT_SERVICE = "account-service";
  private static final String ENTITY_SERVICE = "entity-management-service";
  private static final String GAME_DESIGN = "game-design-service";
  private static final String GAME_SESSION = "game-session-service";
  private static final String WORLD_SERVICE = "world-management-service";
  private static final long TEMPLATE_ID = 91L;
  private static final Network NETWORK = Network.newNetwork();

  @Container
  static final PostgreSQLContainer<?> WORLD =
      // WorldWork counts rows, and the plans depend on when statistics arrive. The composition
      // takes them at fixed points instead: while the tables are empty and before the launch.
      new PostgreSQLContainer<>(TestContainerImages.postgres())
          .withCommand("postgres", "-c", "fsync=off", "-c", "autovacuum=off");

  @Container
  static final PostgreSQLContainer<?> GS =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static final PostgreSQLContainer<?> ACCOUNT =
      new PostgreSQLContainer<>(TestContainerImages.postgres())
          .withCommand("postgres", "-c", "fsync=on", "-c", "synchronous_commit=on");

  @Container
  static final GenericContainer<?> REDIS =
      OrdinaryFirstWalkCluster.tls(
          new GenericContainer<>(TestContainerImages.redis())
              .withNetwork(NETWORK)
              .withNetworkAliases("ordinary-launch-primary")
              .withExposedPorts(6379)
              .withCommand(
                  OrdinaryFirstWalkCluster.redisCommand(
                      "--appendonly", "yes", "--appendfsync", "always")),
          "redis-coord");

  @Container
  static final GenericContainer<?> REPLICA =
      new GenericContainer<>(TestContainerImages.redis())
          .withNetwork(NETWORK)
          .dependsOn(REDIS)
          .withCommand(
              "redis-server",
              "--bind",
              "0.0.0.0",
              "--protected-mode",
              "no",
              "--appendonly",
              "yes",
              "--appendfsync",
              "always",
              "--replicaof",
              "ordinary-launch-primary",
              "6379");

  @TempDir Path temporary;

  @Test
  void launchReachesRunningWithTheFirstOpenPointerAndRepeatsToTheSameReceipt() throws Exception {
    try (var launch = new Composition(temporary, new LossyChannels())) {
      assertThatThrownBy(() -> launch.owner().continueRetained(launch.request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("no retained launch");

      var result = launch.owner().launch(launch.claim, launch.request);

      launch.assertCommitted(result);
      var before = launch.ownerRows();
      assertThat(launch.owner().launch(launch.claim, launch.request)).isEqualTo(result);
      launch.restartGameSession();
      assertThat(launch.owner().continueRetained(launch.request)).isEqualTo(result);
      assertThat(launch.owner().read(launch.request.operatorOperationId())).contains(result);
      assertThat(launch.ownerRows()).isEqualTo(before);

      var changed = launch.withRealmSlug("another-realm");
      assertThatThrownBy(() -> launch.owner().continueRetained(changed))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("different request");
      assertThat(launch.ownerRows()).isEqualTo(before);
    }
  }

  /**
   * Account's own sweep asks Game Session over its private listener. The refusal frees the
   * creator's hold and stops the authorization that was already redeemed.
   */
  @Test
  void anExpiredUnusedLaunchIsRefusedForGoodAndAFinishedOneIsSettledByItsReceipt()
      throws Exception {
    try (var unused = new Composition(temporary, new LossyChannels(), SHORT_ATTEMPT)) {
      UUID operation = unused.request.operatorOperationId();
      // Game Session's clock still finds the grant current, so Account keeps the hold.
      assertThat(unused.sweepAccount()).isNull();
      assertThat(count(unused.gameSession, "game_session_refused_first_walk_launch")).isZero();

      assertThat(unused.sweepAccountUntilSettled()).isEqualTo("NOT_APPLIED");
      assertThat(count(unused.gameSession, "game_session_refused_first_walk_launch")).isOne();
      assertThatThrownBy(() -> unused.owner().launch(unused.claim, unused.request))
          .isInstanceOf(RuntimeException.class);
      assertThat(unused.owner().read(operation)).isEmpty();
      assertThat(count(unused.gameSession, "game_instances")).isZero();
      assertThat(count(unused.world, "world_instance")).isZero();
    }
    try (var finished = new Composition(temporary.resolve("finished"), new LossyChannels())) {
      finished.assertCommitted(finished.owner().launch(finished.claim, finished.request));
      assertThat(finished.sweepAccount()).isEqualTo("COMMITTED");
    }
  }

  /**
   * The original attempt ends while the launch is partway through World's steps. Account's sweep
   * has World exclude the unfinished step, Game Session refuses the launch, and nothing stays held,
   * so the creator can launch the same world again.
   */
  @ParameterizedTest
  @EnumSource(StuckStep.class)
  void aLaunchThatEndedPartwayIsRefusedForGoodAndTheWorldCanBeLaunchedAgain(StuckStep stuck)
      throws Exception {
    var channels = new LossyChannels();
    Optional<WorldContent> content =
        stuck == StuckStep.ITEMS_PLACED_BUT_ACTIVATION_NEVER_RETAINED
            ? Optional.of(WorldContentFixture.regionalWithThings(100))
            : Optional.empty();
    try (var launch = new Composition(temporary, channels, SHORT_ATTEMPT, content)) {
      if (stuck.reaches) channels.loseFirstReplyOf(stuck.method);
      else channels.refuseCallsOf(stuck.method);
      assertThatThrownBy(() -> launch.owner().launch(launch.claim, launch.request))
          .isInstanceOf(RuntimeException.class);
      assertThat(channels.interrupted).contains(stuck.method);
      channels.restore();
      var stopped = launch.request;
      assertThat(
              launch
                  .gameSession
                  .dsl()
                  .fetchSingle(
                      "SELECT activation_input_bytes IS NOT NULL"
                          + " FROM game_session_ordinary_first_walk_launch")
                  .get(0, Boolean.class))
          .isEqualTo(stuck.activationRetained);

      assertThat(launch.sweepAccount()).as("the attempt is still live").isNull();
      assertThat(count(launch.gameSession, "game_session_refused_first_walk_launch")).isZero();

      assertThat(launch.sweepAccountUntilSettled()).isEqualTo("NOT_APPLIED");
      launch.assertNothingProtected();
      assertThat(launch.activeWorldInstances()).isZero();
      UUID refusedInstance = null;
      if (content.isPresent()) {
        refusedInstance =
            launch
                .world
                .dsl()
                .fetchSingle(
                    "SELECT canonical_game_instance_id FROM world_canonical_instance_preparation")
                .get(0, UUID.class);
        assertStartingItems(launch, refusedInstance);
      }
      launch.restartGameSession();
      assertThatThrownBy(() -> launch.owner().continueRetained(stopped))
          .isInstanceOf(RuntimeException.class);
      assertThat(launch.activeWorldInstances()).isZero();
      assertThat(count(launch.gameSession, "gameplay_admission_pointer")).isZero();

      launch.authorizeAgain();
      var result = launch.owner().launch(launch.claim, launch.request);
      assertThat(result.operatorOperationId()).isNotEqualTo(stopped.operatorOperationId());
      if (refusedInstance != null) {
        assertThat(result.gameInstanceId()).isNotEqualTo(refusedInstance);
        assertStartingItems(launch, refusedInstance);
        assertStartingItems(launch, result.gameInstanceId());
        assertThat(count(launch.entity, "entity_item_setup")).isEqualTo(2L);
        assertThat(count(launch.entity, "entity_item")).isEqualTo(8L);
      }
      assertThat(launch.activeWorldInstances()).isEqualTo(1L);
      assertThat(launch.currentTarget().canonicalGameInstanceId())
          .isEqualTo(result.gameInstanceId());
      launch.assertNothingProtected();
      assertThat(launch.sweepAccount()).isEqualTo("COMMITTED");
    }
  }

  /**
   * World's ACTIVE instance outlives the original attempt. Nobody may then call the launch not
   * applied, so the creator's hold stays.
   */
  @Test
  void aLaunchWhoseWorldIsActiveIsNeverRefused() throws Exception {
    var channels = new LossyChannels();
    try (var launch = new Composition(temporary, channels, SHORT_ATTEMPT)) {
      channels.loseFirstReplyOf("ActivateOriginalStartSessionProtected");
      assertThatThrownBy(() -> launch.owner().launch(launch.claim, launch.request))
          .isInstanceOf(RuntimeException.class);
      channels.restore();
      assertThat(launch.activeWorldInstances()).isEqualTo(1L);

      Thread.sleep(SHORT_ATTEMPT);
      assertThat(launch.sweepAccount()).isNull();
      launch.assertNothingProtected();
      assertThat(count(launch.gameSession, "game_session_refused_first_walk_launch")).isZero();
      assertThat(launch.activeWorldInstances()).isEqualTo(1L);
      assertThatThrownBy(() -> launch.owner().continueRetained(launch.request))
          .isInstanceOf(RuntimeException.class);
    }
  }

  private static final Duration SHORT_ATTEMPT = Duration.ofSeconds(45);

  private enum StuckStep {
    PARTICIPATION_TAKEN_BUT_WORLD_NEVER_PREPARED(
        "AcquireStartSessionWorldParticipation", true, false),
    WORLD_PREPARED_BUT_ACTIVATION_NEVER_RETAINED("PrepareCanonicalWorldInstance", true, false),
    ITEMS_PLACED_BUT_ACTIVATION_NEVER_RETAINED("SetUpWorldItems", true, false),
    ACTIVATION_RETAINED_BUT_NEVER_PROTECTED(
        "AcquireOriginalStartSessionActivationProtection", false, true),
    ACTIVATION_PROTECTED_BUT_WORLD_NEVER_FINISHED(
        "AcquireOriginalStartSessionActivationProtection", true, true);

    private final String method;
    private final boolean reaches;
    private final boolean activationRetained;

    StuckStep(String method, boolean reaches, boolean activationRetained) {
      this.method = method;
      this.reaches = reaches;
      this.activationRetained = activationRetained;
    }
  }

  /** Every call of the launch loses its first reply after the other owner finished it. */
  @Test
  void launchResumesAfterALostReplyAtEveryRemoteStepAndAcrossRestarts() throws Exception {
    var channels = new LossyChannels();
    try (var launch =
        new Composition(
            temporary,
            channels,
            Duration.ofMinutes(5),
            Optional.of(WorldContentFixture.regionalWithThings(100)))) {
      channels.loseFirstReplies();
      OrdinaryFirstWalkLaunchResult result = null;
      boolean restarted = false;
      for (int attempt = 0; result == null; attempt++) {
        assertThat(attempt).as("lost %s", channels.lost).isLessThan(60);
        int lostBefore = channels.lost.size();
        try {
          result =
              restarted
                  ? launch.owner().continueRetained(launch.request)
                  : launch.owner().launch(launch.claim, launch.request);
        } catch (RuntimeException interrupted) {
          // A run may only stop because a reply was lost during it.
          if (channels.lost.size() == lostBefore) throw interrupted;
          if (launch.templatePinned()) {
            launch.restartGameSession();
            restarted = true;
          }
        }
      }

      assertThat(restarted).isTrue();
      assertThat(channels.lost).containsAll(REMOTE_STEPS);
      launch.assertCommitted(result);
      assertThat(launch.owner().continueRetained(launch.request)).isEqualTo(result);
      // Asking Entity again placed nothing twice: a lamp, a stack of coins, a bag and a cloak.
      assertThat(count(launch.entity, "entity_item_setup")).isOne();
      assertThat(count(launch.entity, "entity_item")).isEqualTo(4L);
      assertStartingItems(launch, result.gameInstanceId());
    }
  }

  private static void assertStartingItems(Composition launch, UUID instance) {
    UUID tenant = launch.request.canonicalTenantId();
    var start =
        launch
            .world
            .dsl()
            .fetchSingle(
                """
                SELECT runtime_room_instance_id FROM world_canonical_instance_topology_identity
                WHERE canonical_game_instance_id=? AND family='ROOM' AND template_id=?
                """,
                instance,
                WorldManifest.placeId(tenant, "room", "r-0"))
            .get(0, Long.class);
    var items =
        launch
            .entity
            .dsl()
            .fetch(
                """
                SELECT kind_id, quantity FROM entity_item
                WHERE tenant_id=? AND game_instance_id=? AND room_instance_id=?
                """,
                tenant,
                instance,
                start);
    assertThat(items.intoMap(0, 1))
        .isEqualTo(
            Map.of(
                WorldThings.kindId(tenant, "lamp"),
                1,
                WorldThings.kindId(tenant, "coin"),
                10,
                WorldThings.kindId(tenant, "bag"),
                1,
                WorldThings.kindId(tenant, "cloak"),
                1));
  }

  /**
   * Restarting before the template pin leaves only the live claim able to continue, and without the
   * current World registration no instance starts, activates or opens.
   */
  @Test
  void launchRefusesALostClaimAndAMissingRegistrationWithoutOpeningAnything() throws Exception {
    var channels = new LossyChannels();
    try (var launch = new Composition(temporary, channels)) {
      channels.loseFirstReplyOf("ReadStartSessionTemplateAssociation");
      assertThatThrownBy(() -> launch.owner().launch(launch.claim, launch.request))
          .hasMessageContaining("reply lost");
      launch.restartGameSession();
      assertThatThrownBy(() -> launch.owner().continueRetained(launch.request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("reconciliation only");

      launch.revokeRegistration();
      assertThatThrownBy(() -> launch.owner().launch(launch.claim, launch.request))
          .isInstanceOf(RuntimeException.class);
      assertThat(count(launch.gameSession, "game_instances")).isZero();
      assertThat(count(launch.world, "world_instance")).isZero();

      launch.world.firstWalk().register(firstWalkArtifact(UUID.randomUUID()));
      channels.loseFirstReplyOf("PrepareCanonicalWorldInstance");
      // The JVM's first preparation can also outlast its own five-second deadline on a busy
      // machine. Either way Game Session does not know the outcome.
      assertThatThrownBy(() -> launch.owner().launch(launch.claim, launch.request))
          .hasMessageMatching("(?s).*(reply lost|DEADLINE_EXCEEDED).*");
      launch.revokeRegistration();
      assertThatThrownBy(() -> launch.owner().continueRetained(launch.request))
          .isInstanceOf(RuntimeException.class);
      // The lost preparation may never have reached World, so there may be no row at all.
      assertThat(launch.activeWorldInstances()).isZero();
      assertThat(count(launch.gameSession, "gameplay_admission_pointer")).isZero();

      launch.world.firstWalk().register(firstWalkArtifact(UUID.randomUUID()));
      launch.assertCommitted(launch.owner().continueRetained(launch.request));
    }
  }

  /**
   * The launched instance is the one a new player logs in to and joins. Game Session, World and
   * Account answer from their own stores; public ingress, DEMO policy and the published policy's
   * server are controlled, and no character is played.
   */
  @Test
  void aNewPlayerLogsInAndJoinsTheLaunchedWorldAlsoAfterARestart() throws Exception {
    try (var launch = new Composition(temporary, new LossyChannels())) {
      var launched = launch.owner().launch(launch.claim, launch.request);
      launch.assertCommitted(launched);
      launch.restartGameSession();
      launch.issuer.settleFirstWalkLaunch(launched);
      var target = launch.currentTarget();
      assertThat(target.canonicalGameInstanceId()).isEqualTo(launched.gameInstanceId());
      assertThat(target.pointerVersion()).isEqualTo(1L);
      WorldPublishedAdmissionSourceComposition.exercise(
          launch.directory,
          launch.gameSession.dsl(),
          launch.gameSession.manager(),
          REDIS.getHost(),
          REDIS.getMappedPort(6379),
          target,
          launch.issuer.creatorAccountId(),
          launch.account,
          launch.endpoints.worldRegistration(),
          launch.client(GAME_SESSION),
          true);
    }
  }

  private static long count(Database database, String table) {
    return database.dsl().fetchSingle("SELECT count(*) FROM " + table).get(0, Long.class);
  }

  private static final Set<String> REMOTE_STEPS =
      Set.of(
          "ResolveAuthoredWorldSource",
          "ResolveFreshTenantCreation",
          "ListPublishedRealmEntryPolicies",
          "ReadStartSessionTemplateAssociation",
          "ResolveStartSessionLaunchDescriptor",
          "ResolveLaunchDescriptor",
          "GetLaunchDescriptor",
          "GetCompleteLaunchBinding",
          "ReadCurrentFirstWalkIssuerCohort",
          "PrepareCanonicalWorldInstance",
          "ReadPublishedThings",
          "ReadPreparedRooms",
          "SetUpWorldItems",
          "ActivateOriginalStartSessionProtected",
          "AcquireCanonicalInitialAdmissionHold",
          "SettleCanonicalInitialAdmissionHold",
          "AcquireStartSessionAdmissionProtection",
          "SettleOriginalStartSessionAdmissionProtection",
          "AcquireStartSessionWorldParticipation",
          "SettleOriginalStartSessionWorldParticipation",
          "AcquireOriginalStartSessionActivationProtection",
          "SettleOriginalStartSessionActivationProtection");

  /**
   * The ordinary walk through the five services' real applications, after the launch above. Each
   * application is composed by its own production settings and listens under its cluster name.
   *
   * <p>Stand-ins:
   *
   * <ul>
   *   <li>Game Design's published answers;
   *   <li>the Gateway and TCP proxy: the typing client uses their certificate and headers;
   *   <li>Kubernetes: Account's signer files and rotation, the validator Pods, the Pod identities
   *       and the mounted public JWKS;
   *   <li>the install tool: World's registration of each Game Session Pod, the Redis users, the
   *       fenced result for an empty legacy binding table, the call that opens the issuer, and the
   *       process that signs the INITIAL observations;
   *   <li>the creator, the legal inputs, the nonpaid entitlement and the retained rows of the
   *       completed tenant creation and initial Draft, which are fixtures.
   * </ul>
   *
   * <p>The world is as large as a content file may make it, and a record that repeated it would be
   * too large to send.
   *
   * <p>The character is ordered through Account's real operator listener: the creator signs in, and
   * a separate account that has joined receives it.
   */
  @ParameterizedTest
  @ValueSource(ints = {100, 500, 2000})
  void aCharacterWalksToTheNextRoomAndIsStillThereAfterARestart(int rooms) throws Exception {
    var content = WorldContentFixture.regionalWithThings(rooms);
    try (var launch =
        new Composition(
            temporary, new LossyChannels(), Duration.ofMinutes(5), Optional.of(content))) {
      var binding = launch.published.captured().request().plan().binding();
      assertThat(binding.world()).contains(content.manifest());
      assertThat(launch.world.dsl().fetchCount(org.jooq.impl.DSL.table("world_draft_part")))
          .isEqualTo(content.manifest().parts().size());
      launch.work.report("published", rooms);
      verifyRegionRead(launch.world, binding);
      launch.world.dsl().execute("VACUUM ANALYZE");
      OrdinaryFirstWalkLaunchResult launched;
      try (var sample = new WorldContentFixture.Sample("launch", content)) {
        launched = launch.owner().launch(launch.claim, launch.request);
      }
      launch.work.verify(content.manifest());
      assertThat(launch.world.dsl().fetchCount(org.jooq.impl.DSL.table("room_instance")))
          .isEqualTo(rooms);
      assertThat(launch.world.dsl().fetchCount(org.jooq.impl.DSL.table("room_instance_exit")))
          .isEqualTo(content.manifest().exits());
      assertThat(
              launch
                  .world
                  .dsl()
                  .fetchSingle(
                      """
                      SELECT count(*) FROM room_instance a JOIN room_instance_exit x ON x.from_room_instance_record_id=a.id
                      JOIN room_instance b ON x.to_room_instance_record_id=b.id
                      WHERE x.direction='EAST' AND a.zone_instance_id<>b.zone_instance_id AND
                      ((a.name=? AND b.name=? AND a.region_instance_id=b.region_instance_id)
                      OR (a.name=? AND b.name='Room 2' AND a.region_instance_id<>b.region_instance_id))
                      """,
                      "Selected start",
                      "Selected destination",
                      "Selected destination")
                  .get(0, Integer.class))
          .isEqualTo(2);
      launch.assertCommitted(launched);
      launch.restartGameSession();
      launch.issuer.settleFirstWalkLaunch(launched);
      try (var cluster = launch.cluster()) {
        cluster.answerForGameDesign(launch.gameDesignAnswers.services());
        cluster.start();
        cluster.openIssuer();
        var first = cluster.accounts().player(PASSWORD);
        var order = UUID.randomUUID();
        // The creator can never play, and nobody else can before JOIN. Neither uses the order up.
        for (var refused : List.of(cluster.accounts().creator(), first)) {
          assertThat(cluster.assign(order, refused.accountId(), "Ash"))
              .isEqualTo(PLAYER_NOT_ELIGIBLE);
        }
        String world;
        try (var player = cluster.connect()) {
          world = signIn(player, first);
          assertThat(player.type("JOIN " + world)).startsWith("OK");
          assertThat(cluster.assign(order, first.accountId(), "Ash")).isEqualTo(ASSIGNED);
          if (rooms == 100) {
            playAfterAnInterruptedFirstStart(launch.gameSession.dsl(), player, world);
          } else {
            assertThat(player.type("PLAY " + world)).startsWith("OK");
          }
          assertThat(player.type("LOOK"))
              .contains(FIRST_ROOM, "EAST", "On the ground: ")
              .contains("a brass lamp", "10 copper coins", "a canvas bag", "a wool cloak");
          assertThat(player.type("GET LAMP")).startsWith("OK").contains("You pick up");
          assertThat(player.type("GET 3 COINS")).contains("You pick up 3 copper coins.");
          assertThat(player.type("LOOK"))
              .contains("7 copper coins", "a canvas bag")
              .doesNotContain("lamp");
          assertThat(player.type("MOVE NORTH"))
              .startsWith("ERROR")
              .contains("MOVE_NOT_APPLIED")
              .doesNotContain("Room: ");
          assertThat(player.type("LOOK")).contains(FIRST_ROOM);
          assertThat(player.type("MOVE EAST"))
              .startsWith("OK")
              .containsSubsequence("You move east.", SECOND_ROOM)
              .doesNotContain(FIRST_ROOM);
          assertThat(player.type("DROP COIN")).contains("You drop a copper coin.");
          assertThat(player.type("LOOK")).contains(SECOND_ROOM, "On the ground: a copper coin");
          if (rooms == 2000)
            assertThat(tablesHoldingTheWorld())
                .containsExactly("room", "room_instance", "world_draft_part");
          assertThat(cluster.numericTickInstances()).isZero();
          cluster.restartGameSession();
        }
        var second = cluster.accounts().player(PASSWORD);
        // A clean restart releases the old grant. A retry loop would hide a leaked lease.
        try (var returning = cluster.connect()) {
          signIn(returning, first);
          assertThat(returning.type("JOIN " + world)).startsWith("OK");
          assertThat(returning.type("PLAY " + world)).startsWith("OK");
          assertThat(returning.type("LOOK")).contains(SECOND_ROOM, "On the ground: a copper coin");
          assertThat(returning.type("INVENTORY"))
              .contains("You are carrying", "a brass lamp", "2 copper coins");
          try (var other = playing(cluster, second, world, "Bryn")) {
            assertThat(other.type("LOOK")).contains(FIRST_ROOM);
            assertThat(returning.type("LOOK")).contains(SECOND_ROOM);
          }
          severalJoinAtOnce(cluster, world);
          // This player stood in the second room and saw every one of them arrive.
          readArrivals(
              returning, TOGETHER.stream().map(name -> name + " arrives from the west.").toList());
          assertThat(readsUntil(returning, "LOGOUT", "OK")).contains("OK");
        }
        // Leaving together must not refuse either player.
        for (int round = 0; round < 3; round++) {
          try (var one = playing(cluster, first, world, null);
              var two = playing(cluster, second, world, null);
              var leaving = Executors.newFixedThreadPool(2)) {
            assertThat(one.type("LOOK")).contains(SECOND_ROOM);
            assertThat(two.type("LOOK")).contains(FIRST_ROOM);
            var answers =
                leaving.invokeAll(
                    List.<Callable<String>>of(() -> one.type("LOGOUT"), () -> two.type("LOGOUT")));
            for (var answer : answers) assertThat(answer.get()).startsWith("OK");
          }
        }
        try (var returning = playing(cluster, first, world, null)) {
          assertThat(returning.type("LOOK")).contains(SECOND_ROOM);
          // The room to the east is in the other region. Its exit exists but can't be used yet.
          assertThat(content.rooms().get("r-1").exits()).containsKey(WorldContent.Direction.EAST);
          assertThat(returning.type("MOVE EAST")).contains("MOVE_NOT_APPLIED");
          assertThat(returning.type("LOOK")).contains(SECOND_ROOM);
          var onward = content.rooms().get("r-51");
          assertThat(returning.type("MOVE SOUTH")).contains(onward.name());
          assertThat(returning.type("LOOK")).contains(onward.name(), onward.description().strip());
        }
      }
    }
  }

  /**
   * The statistics describe only the smaller world when the larger one is saved and launched, so
   * every plan is made for the wrong number of places. {@link WorldWork} bounds the rows read.
   */
  @Test
  void aLargerWorldIsSavedAndLaunchedWithoutScanningBesideAnotherOne() throws Exception {
    var small = WorldContentFixture.regional(100);
    var large = WorldContentFixture.regional(500);
    try (var first =
        new Composition(
            Files.createDirectory(temporary.resolve("first")),
            new LossyChannels(),
            Duration.ofMinutes(5),
            Optional.of(small))) {
      first.assertCommitted(first.owner().launch(first.claim, first.request));
      first.work.verify(small.manifest());
      try (var second =
          new Composition(
              Files.createDirectory(temporary.resolve("second")),
              new LossyChannels(),
              Duration.ofMinutes(5),
              Optional.of(large),
              Optional.of(first.world))) {
        second.owner().launch(second.claim, second.request);
        second.work.verify(large.manifest());
        assertThat(count(second.world, "room_instance")).isEqualTo(600);
        assertThat(count(second.world, "room_instance_exit"))
            .isEqualTo((long) small.manifest().exits() + large.manifest().exits());
      }
    }
  }

  /**
   * Count work inside the real owner transactions, including triggers and index-only scans. Each
   * size gets the same allowance per place and a fixed allowance for the operation. A nested scan
   * of every previous row per place will exceed it regardless of machine speed.
   */
  private static final class WorldWork implements TransactionExecutionListener {
    private record Sample(long writes, long reads) {}

    private final Database database;
    private final Map<TransactionExecution, Map<String, Sample>> baselines =
        new ConcurrentHashMap<>();
    private final Map<String, Long> reads = new ConcurrentHashMap<>();
    private final Map<String, Long> writes = new ConcurrentHashMap<>();

    WorldWork(Database database) {
      this.database = database;
    }

    @Override
    public void afterBegin(TransactionExecution transaction, Throwable failure) {
      // A pooled backend can still have unflushed counts from the previous transaction.
      if (failure == null) baselines.put(transaction, sample());
    }

    @Override
    public void afterRollback(TransactionExecution transaction, Throwable failure) {
      baselines.remove(transaction);
    }

    @Override
    public void beforeCommit(TransactionExecution transaction) {
      var start = baselines.remove(transaction);
      sample()
          .forEach((table, end) -> {
            reads.merge(table, end.reads() - start.get(table).reads(), Long::sum);
            writes.merge(table, end.writes() - start.get(table).writes(), Long::sum);
          });
    }

    private Map<String, Sample> sample() {
      var result = new java.util.HashMap<String, Sample>();
      for (var row :
          database
              .dsl()
              .fetch(
                  """
                  SELECT relname, n_tup_ins, seq_tup_read + idx_tup_fetch +
                      (SELECT coalesce(sum(pg_stat_get_xact_tuples_returned(indexrelid)), 0)
                       FROM pg_index WHERE indrelid = s.relid) AS reads
                  FROM pg_stat_xact_user_tables s
                  WHERE schemaname = current_schema() AND relname IN (
                      'room', 'room_exit', 'world_design_aggregate_epoch',
                      'world_authored_topology_identity', 'world_region_draft_execution_manifest',
                      'world_draft_part_place', 'world_draft_part_transition', 'world_draft_part_activation',
                      'world_canonical_frozen_topology', 'room_instance', 'room_instance_exit',
                      'world_canonical_instance_topology_identity',
                      'world_canonical_instance_preparation_execution_manifest')
                  """)) {
        String table = row.get(0, String.class);
        result.put(table, new Sample(row.get(1, Long.class), row.get(2, Long.class)));
      }
      return result;
    }

    void report(String phase, int rooms) {
      System.out.printf(
          "WORLD_READS %s rooms=%d %s%n", phase, rooms, new java.util.TreeMap<>(reads));
    }

    void verify(WorldManifest manifest) {
      database.manager().getTransactionExecutionListeners().remove(this);
      int rooms = manifest.rooms();
      report("launched", rooms);
      assertThat(writes)
          .containsEntry("world_draft_part_place", (long) rooms + manifest.exits())
          .containsEntry("world_draft_part_transition", 3L * (rooms + manifest.exits()))
          .containsEntry("world_draft_part_activation", 1L)
          .containsEntry("room", (long) rooms)
          .containsEntry("room_exit", (long) manifest.exits())
          .containsEntry("world_canonical_frozen_topology", 1L)
          .containsEntry("room_instance", (long) rooms)
          .containsEntry("room_instance_exit", (long) manifest.exits());
      long places = (long) rooms + manifest.exits() + manifest.zones();
      assertThat(reads.get("world_draft_part_place"))
          .as("Read only this upload's rooms, destinations, exits and cleanup rows")
          .isLessThanOrEqualTo(10L * (rooms + manifest.exits()));
      assertThat(reads.get("room")).isGreaterThanOrEqualTo((long) rooms);
      assertThat(reads.values().stream().mapToLong(Long::longValue).sum())
          .as("World heap and index rows read for %s places: %s", places, reads)
          .isLessThanOrEqualTo(5000L + 256L * places);
    }
  }

  /** Observe the actual SQL result sets, including any unwanted read before filtering. */
  private static void verifyRegionRead(Database database, DraftCommitBinding binding) {
    var reads = new ArrayList<String>();
    var listener =
        new org.jooq.ExecuteListener() {
          private static final long serialVersionUID = 1L;

          @Override
          public void recordEnd(org.jooq.ExecuteContext ctx) {
            var record = ctx.record();
            if (record != null && record.field("content") != null) {
              reads.add(DevOperatorAction.sha256(record.get("content", byte[].class)));
            }
          }
        };
    var dsl = org.jooq.impl.DSL.using(database.dsl().configuration().deriveAppending(listener));
    var destinations = new ArrayList<String>();
    new WorldDraftParts(dsl)
        .readRegion(
            binding,
            "north",
            (ref, part) -> {
              if (part.rooms().containsKey("r-1")) {
                var destination = part.rooms().get("r-1").exits().get("east");
                destinations.add(destination.region() + "/" + destination.room());
              }
            });
    assertThat(destinations).containsExactly("south/r-2");
    assertThat(reads)
        .containsExactlyElementsOf(
            binding.world().orElseThrow().parts().stream()
                .filter(p -> p.region().equals("north"))
                .map(p -> p.digest())
                .toList());
  }

  /** Retain the original large-value check and independently bound the actual stored byte count. */
  private static List<String> tablesHoldingTheWorld() throws Exception {
    var tables = new ArrayList<String>();
    for (var postgres : List.of(WORLD, GS, ACCOUNT)) {
      try (var connection =
              DriverManager.getConnection(
                  postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
          var columnQuery = connection.createStatement();
          var valueQuery = connection.createStatement();
          var columns =
              columnQuery.executeQuery(
                  "SELECT format('%I.%I', table_schema, table_name) AS place, table_name,"
                      + " quote_ident(column_name) AS value, data_type FROM"
                      + " information_schema.columns JOIN information_schema.tables USING"
                      + " (table_schema, table_name) WHERE table_type = 'BASE TABLE' AND data_type"
                      + " IN ('text', 'character varying', 'bytea', 'json', 'jsonb') AND"
                      + " table_schema NOT IN ('pg_catalog', 'information_schema') AND table_name"
                      + " NOT LIKE '%_runtime_family_catalog_epoch'")) {
        while (columns.next()) {
          boolean bytes = "bytea".equals(columns.getString("data_type"));
          String value = columns.getString("value") + (bytes ? "" : "::text");
          // One value never holds the world, and a copy split over many values still shows a
          // room's own text. Encoded copies would need far more than one value may hold.
          try (var held =
              valueQuery.executeQuery(
                  "SELECT max(octet_length(%1$s)), count(*) FILTER (WHERE position(%2$s in %1$s) > 0) FROM %3$s"
                      .formatted(
                          value,
                          bytes ? "'Meadows '::bytea" : "'Meadows '",
                          columns.getString("place")))) {
            held.next();
            String table = columns.getString("table_name");
            if (held.getLong(2) > 0) tables.add(table);
            assertThat(held.getLong(1))
                .as("%s.%s", columns.getString("place"), columns.getString("value"))
                .isLessThanOrEqualTo(262144L);
          }
        }
      }
    }
    return tables.stream().distinct().sorted().toList();
  }

  /**
   * The same launched world from a browser: Account's sign-in and discovery behind the real
   * Gateway, one connect token for one WebSocket, and Game Session's plain text answers. The
   * stand-ins are those of the walk above, except that here the Gateway is the real application.
   */
  @Test
  void aBrowserPlayerWalksThroughTheGatewayAndGoesOnOverTelnet() throws Exception {
    try (var launch = new Composition(temporary, new LossyChannels())) {
      var launched = launch.owner().launch(launch.claim, launch.request);
      launch.assertCommitted(launched);
      launch.restartGameSession();
      launch.issuer.settleFirstWalkLaunch(launched);
      try (var cluster = launch.cluster()) {
        cluster.answerForGameDesign(launch.gameDesignAnswers.services());
        cluster.withBrowser().start();
        cluster.openIssuer();
        var account = cluster.accounts().player(PASSWORD);
        String world;
        try (var browser = cluster.browser(account, PASSWORD)) {
          world = browser.world();
          browser.join();
          assertThat(cluster.assign(UUID.randomUUID(), account.accountId(), "Ash"))
              .isEqualTo(ASSIGNED);
          var cookie = browser.connectCookie();
          try (var player = browser.open(cookie)) {
            // At once, because a token that has also expired is refused as expired.
            assertThat(browser.refusal(cookie)).isEqualTo("CONNECT_TOKEN_REPLAYED");
            assertThat(player.type("LOGIN")).startsWith("OK");
            assertThat(player.type("PLAY " + world)).startsWith("OK");
            assertThat(player.type("LOOK")).contains(FIRST_ROOM, "EAST");
            assertThat(player.type("MOVE NORTH"))
                .startsWith("ERROR")
                .contains("MOVE_NOT_APPLIED")
                .doesNotContain("Room: ");
            assertThat(player.type("LOOK")).contains(FIRST_ROOM);
            assertThat(player.type("MOVE EAST"))
                .startsWith("OK")
                .containsSubsequence("You move east.", SECOND_ROOM)
                .doesNotContain(FIRST_ROOM);
            assertThat(player.type("LOOK")).contains(SECOND_ROOM);
            assertThat(player.type("LOGOUT")).startsWith("OK");
          }
          browser.logOut(cookie);
        }
        try (var telnet = playing(cluster, account, world, null)) {
          assertThat(telnet.type("LOOK")).contains(SECOND_ROOM);
        }
      }
    }
  }

  /**
   * Three players in the same launched world: two over Telnet's listener and one in a browser. The
   * things they share come from the world's content file.
   */
  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void threePlayersTalkAndShareThingsAlsoAcrossRestarts(CapturedOutput logs) throws Exception {
    try (var launch =
        new Composition(
            temporary,
            new LossyChannels(),
            Duration.ofMinutes(5),
            Optional.of(WorldContentFixture.regionalWithThings(100)))) {
      var launched = launch.owner().launch(launch.claim, launch.request);
      launch.assertCommitted(launched);
      launch.restartGameSession();
      launch.issuer.settleFirstWalkLaunch(launched);
      try (var cluster = launch.cluster()) {
        cluster.answerForGameDesign(launch.gameDesignAnswers.services());
        cluster.withBrowser().start();
        cluster.openIssuer();
        String world;
        var accounts = new ArrayList<Player>();
        for (var name : List.of("Ash", "Bryn", "Cyd")) {
          var account = cluster.accounts().player(PASSWORD);
          accounts.add(account);
          joined(cluster, account).close();
          assertThat(cluster.assign(UUID.randomUUID(), account.accountId(), name))
              .isEqualTo(ASSIGNED);
        }
        try (var page = cluster.browser(accounts.get(1), PASSWORD)) {
          world = page.world();
        }
        Callable<OrdinaryFirstWalkCluster.Connection> ashOverTelnet =
            () -> joined(cluster, accounts.get(0));
        try (var ash = new OrdinaryFirstWalkPlayer("Ash", world, ashOverTelnet);
            var bryn =
                new OrdinaryFirstWalkPlayer(
                    "Bryn", world, () -> inBrowser(cluster, accounts.get(1)));
            var cyd =
                new OrdinaryFirstWalkPlayer("Cyd", world, () -> joined(cluster, accounts.get(2)));
            var ashAgain = new OrdinaryFirstWalkPlayer("Ash again", world, ashOverTelnet)) {
          try {
            var walk =
                new OrdinaryFirstWalkThings(ash, bryn, cyd, launch.world, launch.gameSession.dsl());
            for (var player : List.of(ash, bryn, cyd)) player.enter();
            for (var player : List.of(ash, bryn, cyd)) player.forget();
            walk.walk();
            cluster.stopEntity();
            walk.refuseUnsealedItem();
            cluster.startEntity();
            walk.whileCoinsMove(() -> {
              cluster.restartGameSession();
              return null;
            });
            walk.enterAgain();
            walk.countTheCoins();
            walk.whileCoinsMove(() -> {
              cluster.stopEntity();
              walk.typeWhileEntityIsAway();
              TimeUnit.SECONDS.sleep(10);
              cluster.startEntity();
              return null;
            });
            walk.entityIsBack();
            walk.countTheCoins();
            walk.playFromAnotherConnection(ashAgain);
            ashAgain.type("LOGOUT");
            ashAgain.reads(
                "Logged out of this connection. Character cleanup is pending; PLAY may be unavailable until it completes.");
            cluster.awaitFreePlace();
            OrdinaryFirstWalkTelnet.returnThroughProxy(
                temporary, accounts.get(0).email(), PASSWORD, world, bryn);
            OrdinaryFirstWalkThings.requireNothingLostOrMade(launch.entity.dsl());
          } finally {
            var transcripts = Path.of("build/reports/launched-things-walk");
            for (var player : List.of(ash, bryn, cyd, ashAgain)) player.save(transcripts);
          }
        }
      }
    }
    assertThat(logs.getAll().lines()).anyMatch(line -> line.contains("GameSessionService"));
    assertThat(logs.getAll().lines().filter(OrdinaryFirstWalkThings.SPOKEN.asPredicate()))
        .as("speech in a log")
        .isEmpty();
  }

  private static OrdinaryFirstWalkCluster.Connection joined(
      OrdinaryFirstWalkCluster cluster, Player account) throws Exception {
    var player = cluster.connect();
    try {
      assertThat(player.type("JOIN " + signIn(player, account))).startsWith("OK");
      return player;
    } catch (Throwable failure) {
      player.close();
      throw failure;
    }
  }

  private static OrdinaryFirstWalkCluster.Connection inBrowser(
      OrdinaryFirstWalkCluster cluster, Player account) throws Exception {
    try (var page = cluster.browser(account, PASSWORD)) {
      var player = page.open(page.connectCookie());
      try {
        assertThat(player.type("LOGIN")).startsWith("OK");
        return player;
      } catch (Throwable failure) {
        player.close();
        throw failure;
      }
    }
  }

  private static final List<String> TOGETHER = List.of("Cole", "Dara", "Edda", "Finn", "Gwen");

  /** Types one line and returns all that the player reads up to its answer. */
  private static void readArrivals(
      OrdinaryFirstWalkCluster.Connection player, List<String> expected) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
    var read = new StringBuilder();
    while (!expected.stream().allMatch(read.toString()::contains)) {
      long remaining = deadline - System.nanoTime();
      assertThat(remaining).as("arrivals after <%s>", read).isPositive();
      var next = player.next(remaining);
      assertThat(next).as("arrivals after <%s>", read).isNotNull();
      read.append(next).append('\n');
    }
  }

  private static String readsUntil(
      OrdinaryFirstWalkCluster.Connection player, String typed, String answer) throws Exception {
    player.send(typed);
    var read = new StringBuilder();
    while (true) {
      var next = player.next(TimeUnit.SECONDS.toNanos(40));
      assertThat(next).as("answer to %s after <%s>", typed, read).isNotNull();
      read.append(next).append('\n');
      if (next.startsWith(answer)) return read.toString();
    }
  }

  /**
   * The region's first start fails at its last step, after its one claim was used and its baseline
   * was written. The player who began it only types on, on the same connection.
   */
  private static void playAfterAnInterruptedFirstStart(
      DSLContext gameSession, OrdinaryFirstWalkCluster.Connection player, String world)
      throws Exception {
    gameSession.execute(
        "CREATE FUNCTION cut_off_first_start() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'Controlled end of the first start'; END $$");
    gameSession.execute(
        "CREATE TRIGGER cut_off_first_start BEFORE INSERT ON game_session_region_runtime_status"
            + " FOR EACH ROW EXECUTE FUNCTION cut_off_first_start()");
    try {
      assertThat(player.type("PLAY " + world)).doesNotStartWith("OK");
    } finally {
      gameSession.execute("DROP FUNCTION cut_off_first_start() CASCADE");
    }
    var starts = "SELECT phase FROM game_session_region_timeline_preparation ORDER BY created_at";
    assertThat(gameSession.fetch(starts).getValues(0, String.class))
        .containsExactly("REDIS_INITIALIZED");
    long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
    while (true) {
      var answer = player.type("PLAY " + world);
      if (answer.startsWith("OK")) break;
      assertThat(System.nanoTime()).as("PLAY stayed refused: %s", answer).isLessThan(end);
      // The attempt may outlive its JOIN and the world selection. Select the world again normally.
      if (answer.contains("Run JOIN")) {
        var worlds = player.type("WORLDS");
        assertThat(worlds).startsWith("OK");
        assertThat(worlds.lines().skip(1).map(String::strip).toList()).contains(world);
        assertThat(player.type("REALMS " + world)).startsWith("OK");
        assertThat(player.type("JOIN " + world)).startsWith("OK");
      }
      TimeUnit.SECONDS.sleep(5);
    }
    assertThat(gameSession.fetch(starts).getValues(0, String.class))
        .startsWith("SUPERSEDED")
        .hasSize(2);
  }

  /** Five players enter in the same moment and walk off in the same moment. Nobody types twice. */
  private static void severalJoinAtOnce(OrdinaryFirstWalkCluster cluster, String world)
      throws Exception {
    var players = new ArrayList<OrdinaryFirstWalkCluster.Connection>();
    try (var together = Executors.newFixedThreadPool(5)) {
      for (var name : TOGETHER) {
        var account = cluster.accounts().player(PASSWORD);
        var player = joined(cluster, account);
        players.add(player);
        assertThat(cluster.assign(UUID.randomUUID(), account.accountId(), name))
            .isEqualTo(ASSIGNED);
      }
      for (var typed : List.of("PLAY " + world, "MOVE EAST")) {
        var answers =
            together.invokeAll(
                players.stream()
                    .<Callable<String>>map(player ->
                        () ->
                            typed.equals("MOVE EAST")
                                ? readsUntil(player, typed, "OK")
                                : player.type(typed))
                    .toList());
        for (var answer : answers) {
          if (typed.equals("MOVE EAST")) {
            assertThat(answer.get()).containsSubsequence("You move east.", SECOND_ROOM);
          } else {
            assertThat(answer.get()).startsWith("OK");
          }
        }
      }
      // Those who walk a moment later may arrive before this answer.
      for (var player : players) {
        assertThat(readsUntil(player, "LOOK", "OK LOOK")).contains(SECOND_ROOM);
      }
    } finally {
      for (var player : players) player.close();
    }
  }

  /**
   * Signs in and plays again until the region has passed from the stopped process to the new one.
   */
  private static OrdinaryFirstWalkCluster.Connection playing(
      OrdinaryFirstWalkCluster cluster, Player account, String world, String newCharacter)
      throws Exception {
    long end = System.nanoTime() + TimeUnit.MINUTES.toNanos(3);
    while (true) {
      String answer;
      var player = cluster.connect();
      try {
        signIn(player, account);
        assertThat(player.type("JOIN " + world)).startsWith("OK");
        if (newCharacter != null) {
          var order = UUID.randomUUID();
          // The first player's name is taken however it is written; that doesn't use the order up.
          assertThat(cluster.assign(order, account.accountId(), "aSH")).isEqualTo(NAME_TAKEN);
          assertThat(cluster.assign(order, account.accountId(), newCharacter)).isEqualTo(ASSIGNED);
          newCharacter = null;
        }
        answer = player.type("PLAY " + world);
        if (answer.startsWith("OK")) return player;
      } catch (Throwable failure) {
        player.close();
        throw failure;
      }
      player.close();
      if (System.nanoTime() > end) throw new AssertionError("PLAY stayed refused: " + answer);
      TimeUnit.SECONDS.sleep(10);
    }
  }

  private static final String FIRST_ROOM = "Room: Selected start";
  private static final String SECOND_ROOM = "Room: Selected destination";
  private static final String PASSWORD = "Correct-horse-7-battery";

  private static String signIn(OrdinaryFirstWalkCluster.Connection player, Player account)
      throws Exception {
    assertThat(player.type("LOGIN " + account.email() + " " + PASSWORD)).startsWith("OK");
    var worlds = player.type("WORLDS");
    assertThat(worlds).startsWith("OK");
    var world = worlds.lines().skip(1).findFirst().orElseThrow().strip();
    assertThat(player.type("REALMS " + world)).startsWith("OK");
    return world;
  }

  /** The owners, their listeners and one published world with its redeemed StartSession. */
  private static final class Composition implements AutoCloseable {
    private final Deque<AutoCloseable> opened = new ArrayDeque<>();
    private final Path directory;
    private final LossyChannels channels;
    private final LoopbackMtlsTestPki.Pki pki;
    private final Database world;
    private final WorldWork work;
    private final Database gameSession;
    private final Database entity;
    private final AccountControlUiOriginalOrderFixture account;
    private final AccountOriginalStartSessionAuthorizationProofFixture issuer;
    private final Duration attemptLifetime;
    private OrdinaryFirstWalkLaunchRequest request;
    private AttemptClaim claim;
    private final PublishedWorld published;
    private final ControlledGameDesign gameDesignAnswers;
    private final OrdinaryDevLaunchOwnerManualFactory.Endpoints endpoints;
    private final ServiceEndpointsProperties gameSessionReads = new ServiceEndpointsProperties();
    private AccountOrdinaryDevLaunchProtectionRegistration.OwnerClients accountClients;
    private OrdinaryDevLaunchOwnerManualFactory.Components launch;

    private Composition(Path directory, LossyChannels channels) throws Exception {
      this(directory, channels, Duration.ofMinutes(5));
    }

    private Composition(Path directory, LossyChannels channels, Duration attemptLifetime)
        throws Exception {
      this(directory, channels, attemptLifetime, Optional.empty());
    }

    private Composition(
        Path directory,
        LossyChannels channels,
        Duration attemptLifetime,
        Optional<WorldContent> further)
        throws Exception {
      this(directory, channels, attemptLifetime, further, Optional.empty());
    }

    /**
     * {@code attemptLifetime} bounds Account's authorization and Game Session's original lease. A
     * {@code shared} World database belongs to an earlier composition, which closes it.
     */
    private Composition(
        Path directory,
        LossyChannels channels,
        Duration attemptLifetime,
        Optional<WorldContent> further,
        Optional<Database> shared)
        throws Exception {
      this.attemptLifetime = attemptLifetime;
      this.directory = directory;
      this.channels = channels;
      try {
        pki =
            LoopbackMtlsTestPki.createInProcess(
                "Ordinary launch test CA",
                List.of(ACCOUNT_SERVICE, GAME_DESIGN, GAME_SESSION, WORLD_SERVICE, ENTITY_SERVICE)
                    .stream()
                    .flatMap(service ->
                        List.of(
                            new IdentitySpec(service + "-server", uri(service), true),
                            new IdentitySpec(service + "-client", uri(service), false))
                            .stream())
                    .toArray(IdentitySpec[]::new));
        var tenant = UUID.randomUUID();
        var source = controlledSource("ordinary-launch", tenant);
        var creation = CanonicalHumanPublicationOwnerTestFixtures.creationEvidence(source);
        account =
            open(
                new AccountControlUiOriginalOrderFixture(
                    ACCOUNT.getJdbcUrl(),
                    ACCOUNT.getUsername(),
                    ACCOUNT.getPassword(),
                    REDIS.getHost(),
                    REDIS.getMappedPort(6379),
                    directory.resolve("account"),
                    creation,
                    true));
        world =
            shared.isPresent()
                ? shared.orElseThrow()
                : open(database(WORLD, WORLD_SERVICE, true, true));
        work = new WorldWork(world);
        if (further.isPresent()) {
          world.manager().addListener(work);
          // A live server has usually analyzed the transient tables after the last world emptied
          // them. Plans made for an empty table, or for the worlds already there, must still not
          // scan it for each place.
          world.dsl().execute("VACUUM ANALYZE");
        }
        gameSession = open(database(GS, GAME_SESSION, true));
        entity = open(database(WORLD, ENTITY_SERVICE, true));
        issuer =
            new AccountOriginalStartSessionAuthorizationProofFixture(
                account, directory.resolve("issuer"), NAMESPACE, attemptLifetime);
        published =
            publishWorld(world, issuer.creatorAccountId(), source, "PRESEEDED_ONLY", further);
        var set = published.publishedSet();
        request =
            new OrdinaryFirstWalkLaunchRequest(
                UUID.randomUUID(),
                tenant,
                issuer.creatorAccountId(),
                published.version().canonicalVersionId(),
                TEMPLATE_ID,
                source.operationId(),
                published.intake().intakeRequestId(),
                creation.creationRequestId(),
                creation.requestDigest(),
                source.worldSlug(),
                source.worldSlug(),
                set.publishWorkflowId(),
                set.publishedReleaseBundleDigest());
        var attempts = attempts();
        claim = redeem(attempts);

        var gameDesign = new ServiceEndpointsProperties();
        var accountProtections = new ServiceEndpointsProperties();
        var accountAuthority = new ServiceEndpointsProperties();
        var worldRuntime = new ServiceEndpointsProperties();
        var worldRegistration = new ServiceEndpointsProperties();
        var items = new ServiceEndpointsProperties();
        items.setEntityManagementService(
            "localhost:"
                + start(
                        server(
                            ENTITY_SERVICE,
                            0,
                            RegionItemsRpc.bind(
                                entity.dsl(),
                                new RegionItemRepository(entity.dsl(), entity.manager(), 100, 200),
                                new WorldItemSetup(entity.dsl(), entity.manager(), 200))))
                    .getPort());
        endpoints =
            new OrdinaryDevLaunchOwnerManualFactory.Endpoints(
                gameDesign,
                worldRuntime,
                worldRegistration,
                accountProtections,
                accountAuthority,
                items);
        int worldPort = freePort();
        worldRuntime.setWorldManagementService("localhost:" + worldPort);

        gameDesignAnswers =
            new ControlledGameDesign(
                published,
                creation,
                further.map(WorldContent::things).orElseGet(WorldThings::empty));
        gameDesign.setGameDesignService(
            "localhost:" + start(server(GAME_DESIGN, 0, gameDesignAnswers.services())).getPort());
        accountAuthority.setAccountService(
            "localhost:"
                + start(server(ACCOUNT_SERVICE, 0, List.of(issuer.grpcService().bindService())))
                    .getPort());
        gameSessionReads.setGameSessionService(
            "localhost:"
                + start(
                        OrdinaryDevLaunchReadRegistration.createUnstarted(
                            true,
                            NAMESPACE,
                            "127.0.0.1:" + freePort(),
                            pki.keyManagerFactory(pki.identity(GAME_SESSION + "-server")),
                            pki.trustManagerFactory(),
                            logging(GAME_SESSION),
                            metrics(),
                            tracing(),
                            gameSession.dsl(),
                            gameSession.manager(),
                            attempts))
                    .getPort());
        accountClients = accountClients(gameSessionReads, worldRuntime);
        accountProtections.setAccountService(
            "localhost:"
                + start(
                        issuer.launchProtectionServer(
                            "127.0.0.1:" + freePort(),
                            pki.keyManagerFactory(pki.identity(ACCOUNT_SERVICE + "-server")),
                            pki.trustManagerFactory(),
                            logging(ACCOUNT_SERVICE),
                            metrics(),
                            tracing(),
                            accountClients))
                    .getPort());
        var lifecycle =
            new WorldCanonicalInstanceLifecycleReadRepository(
                world.dsl(),
                world.manager(),
                new WorldCanonicalInstanceAssociationRepository(
                    world.dsl(),
                    new WorldCompleteLaunchBindingRepository(world.dsl()),
                    new WorldAuthoredSourceIntakeRepository(world.dsl()),
                    new WorldAuthoredVersionIdentityRepository(world.dsl())));
        worldRegistration.setWorldManagementService(
            "localhost:"
                + start(
                        WorldFirstWalkReadRpcRegistration.createUnstarted(
                            true,
                            NAMESPACE,
                            "127.0.0.1:" + freePort(),
                            pki.keyManagerFactory(pki.identity(WORLD_SERVICE + "-server")),
                            pki.trustManagerFactory(),
                            logging(WORLD_SERVICE),
                            metrics(),
                            tracing(),
                            lifecycle,
                            world.firstWalk()))
                    .getPort());
        start(
            worldLaunchServer(
                "127.0.0.1:" + worldPort, gameDesign, gameSessionReads, accountProtections));
        restartGameSession();
      } catch (Exception | Error failure) {
        close();
        throw failure;
      }
    }

    /** The five applications on this launch's databases and Redis, not yet started. */
    private OrdinaryFirstWalkCluster cluster() throws Exception {
      return new OrdinaryFirstWalkCluster(
          directory.resolve("c"),
          world,
          gameSession,
          entity,
          WORLD,
          GS,
          ACCOUNT,
          REDIS,
          published,
          account);
    }

    private String sweepAccount() throws Exception {
      var channel =
          new GrpcChannelFactory()
              .buildChannelWithoutRetries(
                  gameSessionReads.getGameSessionService(), 6565, client(ACCOUNT_SERVICE), true);
      try {
        return issuer.sweepExpiredLaunch(request.operatorOperationId(), channel, accountClients);
      } finally {
        channel.shutdownNow();
      }
    }

    private String sweepAccountUntilSettled() throws Exception {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
      String outcome = null;
      while (outcome == null && System.nanoTime() < deadline) {
        Thread.sleep(1_000L);
        outcome = sweepAccount();
      }
      return outcome;
    }

    /** The creator asks for the same published world again, under a new operation. */
    private void authorizeAgain() {
      request =
          new OrdinaryFirstWalkLaunchRequest(
              UUID.randomUUID(),
              request.canonicalTenantId(),
              request.creatorAccountId(),
              request.canonicalVersionId(),
              request.gameTemplateId(),
              request.sourceOperationId(),
              request.worldIntakeRequestId(),
              request.tenantCreationRequestId(),
              request.tenantCreationRequestDigest(),
              request.worldSlug(),
              request.realmSlug(),
              request.publishWorkflowId(),
              request.publishedReleaseDigest());
      claim = redeem(attempts());
    }

    private long activeWorldInstances() {
      return world
          .dsl()
          .fetchSingle("SELECT count(*) FROM world_instance WHERE status = 'ACTIVE'")
          .get(0, Long.class);
    }

    private void assertNothingProtected() {
      for (var kind :
          List.of("world_participation", "activation_protection", "admission_protection")) {
        var parent = "account_start_session_" + kind;
        assertThat(issuer.sourceDsl().fetchCount(org.jooq.impl.DSL.table(parent + "s")))
            .as(kind)
            .isEqualTo(
                issuer.sourceDsl().fetchCount(org.jooq.impl.DSL.table(parent + "_settlements")));
      }
    }

    private OrdinaryDevLaunchOwner owner() {
      return launch.owner();
    }

    /** Replaces every Game Session object of the launch, as a new process would. */
    private void restartGameSession() throws Exception {
      if (launch != null) launch.close();
      launch =
          OrdinaryDevLaunchOwnerManualFactory.create(
              true,
              NAMESPACE,
              gameSession.dsl(),
              gameSession.manager(),
              attempts(),
              endpoints,
              client(GAME_SESSION),
              channels);
    }

    /** Game Session's own current route, read the way the first walk's LOGIN and PLAY read it. */
    private CanonicalPlayableTarget currentTarget() {
      var catalogs =
          new GameSessionCanonicalRealmCatalogRepository(
              gameSession.dsl(), gameSession.manager(), NAMESPACE);
      var admissions =
          new CanonicalInitialAdmissionRepository(
              gameSession.dsl(),
              catalogs,
              new GameSessionCanonicalAdmissionPointerRepository(
                  gameSession.dsl(),
                  catalogs,
                  new GameplayAdmissionPointerEventRepository(gameSession.dsl())));
      return new CanonicalPlayerRouteReadService(
              NAMESPACE,
              catalogs,
              admissions,
              new CanonicalGameInstanceLaunchAssociationRepository(gameSession.dsl(), NAMESPACE))
          .readCurrentTarget(request.canonicalTenantId());
    }

    private GameSessionStartSessionOperatorAttemptRepository attempts() {
      return new GameSessionStartSessionOperatorAttemptRepository(
          gameSession.dsl(), attemptLifetime);
    }

    private AttemptClaim redeem(GameSessionStartSessionOperatorAttemptRepository attempts) {
      var reserved = new AtomicReference<AttemptClaim>();
      var redeemed =
          issuer.issueAndRedeemFirstWalkLaunch(
              request,
              new AccountOriginalStartSessionAuthorizationProofFixture.OwnerAttemptLifecycle() {
                @Override
                public AccountOriginalStartSessionAuthorizationProofFixture.OwnerClaim reserve(
                    StartSessionPostAuthorizationExecutionTuple tuple) {
                  var retained =
                      Objects.requireNonNull(
                              gameSession.write().execute(status -> attempts.reserve(tuple)))
                          .claim()
                          .orElseThrow();
                  reserved.set(retained);
                  return new AccountOriginalStartSessionAuthorizationProofFixture.OwnerClaim(
                      retained.ownerAttemptId(), retained.ownerMutationId(), retained.ownerFence());
                }

                @Override
                public void attachAccountRedemptionProjection(
                    AccountOriginalStartSessionAuthorizationProofFixture.OwnerClaim owner,
                    StartSessionPostAuthorizationExecutionTuple tuple) {
                  gameSession
                      .write()
                      .executeWithoutResult(status ->
                          attempts.attachAccountRedemptionProjection(
                              reserved.get(),
                              new GameSessionStartSessionOperatorAttemptRepository
                                  .AccountRedemptionProjection(
                                  tuple.authorizationReferenceFingerprint(),
                                  tuple.authorityEvidenceBundleBytes(),
                                  StartSessionAuthorityEvidenceBundle.decode(
                                          tuple.authorityEvidenceBundleBytes())
                                      .issuanceOperationId(),
                                  Long.parseLong(tuple.issuanceFence()),
                                  tuple.canonicalBytes())));
                }
              });
      // World, Account and Game Session below all accept exactly this first-walk launch version.
      assertThat(redeemed.canonicalJson())
          .contains("\"tupleSchemaVersion\":\"2\"")
          .contains(uri(GAME_SESSION));
      return reserved.get();
    }

    private AccountOrdinaryDevLaunchProtectionRegistration.OwnerClients accountClients(
        ServiceEndpointsProperties gameSessionReads, ServiceEndpointsProperties worldRuntime)
        throws Exception {
      var tls = client(ACCOUNT_SERVICE);
      var launches =
          open(
              new CanonicalGameInstanceLaunchAssociationClient(
                  gameSessionReads, tls, channels, NAMESPACE));
      launches.init();
      var attempt =
          open(
              new GrpcOriginalStartSessionCurrentAttemptClient(
                  gameSessionReads, tls, channels, NAMESPACE));
      attempt.init();
      var admissions =
          open(
              new GrpcAccountInitialAdmissionSettlementReadClient(
                  gameSessionReads, tls, channels, NAMESPACE));
      admissions.init();
      var preparations =
          open(
              new WorldStartSessionExecutionTerminalReadClient(
                  worldRuntime, tls, channels, NAMESPACE));
      preparations.init();
      var activations =
          open(
              new GrpcWorldOriginalStartSessionActivationTerminalReadClient(
                  worldRuntime, tls, channels, NAMESPACE));
      activations.init();
      return new AccountOrdinaryDevLaunchProtectionRegistration.OwnerClients(
          launches, attempt, admissions, preparations, activations);
    }

    private Server worldLaunchServer(
        String address,
        ServiceEndpointsProperties gameDesign,
        ServiceEndpointsProperties gameSessionReads,
        ServiceEndpointsProperties accountProtections)
        throws Exception {
      var tls = client(WORLD_SERVICE);
      var sources = open(new AuthoredWorldSourceClient(gameDesign, tls, channels, NAMESPACE));
      sources.init();
      var versions =
          open(new AuthoredWorldVersionStateClient(gameDesign, tls, channels, NAMESPACE));
      versions.init();
      var descriptors =
          open(new AuthoredWorldLaunchDescriptorClient(gameDesign, tls, channels, NAMESPACE));
      descriptors.init();
      var launches =
          open(
              new CanonicalGameInstanceLaunchAssociationClient(
                  gameSessionReads, tls, channels, NAMESPACE));
      launches.init();
      var history =
          open(
              new HistoricalOriginalStartSessionOwnerEvidenceReadClient(
                  gameSessionReads, tls, channels, NAMESPACE));
      history.init();
      var admissions =
          open(
              new GrpcGameSessionCanonicalInitialAdmissionOwnerClient(
                  gameSessionReads, tls, channels, NAMESPACE));
      admissions.init();
      var participation =
          open(
              new AccountStartSessionWorldParticipationAcquisitionClient(
                  accountProtections, tls, channels, NAMESPACE));
      participation.init();
      var participationHistory =
          open(
              new AccountStartSessionWorldParticipationHistoricalReadClient(
                  accountProtections, tls, channels, NAMESPACE));
      participationHistory.init();
      var participationSettlement =
          open(
              new GrpcAccountStartSessionWorldParticipationSettlementClient(
                  accountProtections, tls, channels, NAMESPACE));
      participationSettlement.init();
      var activation =
          open(
              new GrpcAccountStartSessionActivationProtectionAcquisitionClient(
                  accountProtections, tls, channels, NAMESPACE));
      activation.init();
      var activationSettlement =
          open(
              new GrpcAccountStartSessionActivationProtectionSettlementClient(
                  accountProtections, tls, channels, NAMESPACE));
      activationSettlement.init();
      return OrdinaryDevWorldLaunchRegistration.createUnstarted(
          true,
          NAMESPACE,
          address,
          pki.keyManagerFactory(pki.identity(WORLD_SERVICE + "-server")),
          pki.trustManagerFactory(),
          logging(WORLD_SERVICE),
          metrics(),
          tracing(),
          world.dsl(),
          world.manager(),
          Duration.ofSeconds(10),
          new WorldCanonicalFrozenTopologyRepository(
              world.dsl(),
              new WorldAuthoredGraphSnapshotRepository(world.dsl()),
              new WorldDraftTopologyCommitRepository(
                  world.dsl(),
                  new WorldDesignPublicationFenceRepository(
                      world.dsl(), new WorldAuthoredSourceIntakeRepository(world.dsl())),
                  JsonMapper.builder().build()),
              digestService(world.dsl())),
          world.firstWalk(),
          new WorldAuthoredRuntimeManualFactory.OwnerClients(
              sources,
              versions,
              descriptors,
              launches,
              participation,
              participationHistory,
              history,
              activation,
              admissions),
          participationSettlement,
          activationSettlement);
    }

    private void revokeRegistration() {
      var current = world.firstWalk().current().identity();
      world.firstWalk().revoke(current.revision(), current.digest());
    }

    private boolean templatePinned() {
      return count(gameSession, "game_session_start_session_template_association_pin") == 1L;
    }

    private OrdinaryFirstWalkLaunchRequest withRealmSlug(String realmSlug) {
      return new OrdinaryFirstWalkLaunchRequest(
          request.operatorOperationId(),
          request.canonicalTenantId(),
          request.creatorAccountId(),
          request.canonicalVersionId(),
          request.gameTemplateId(),
          request.sourceOperationId(),
          request.worldIntakeRequestId(),
          request.tenantCreationRequestId(),
          request.tenantCreationRequestDigest(),
          request.worldSlug(),
          realmSlug,
          request.publishWorkflowId(),
          request.publishedReleaseDigest());
    }

    /** One instance in each owner, the first OPEN pointer, and nothing left protected. */
    private void assertCommitted(OrdinaryFirstWalkLaunchResult result) {
      assertThat(result.operatorOperationId()).isEqualTo(request.operatorOperationId());
      assertThat(result.requestDigest()).isEqualTo(request.digest());
      assertThat(result.pointerVersion()).isEqualTo(1L);
      var instance =
          gameSession.dsl().fetchSingle("SELECT game_instance_uuid,status FROM game_instances");
      assertThat(instance.get("game_instance_uuid", UUID.class)).isEqualTo(result.gameInstanceId());
      assertThat(instance.get("status", String.class)).isEqualTo("RUNNING");
      // Its region executors run a source-bound instance, never the numeric tick.
      assertThat(new GameInstanceRepository(gameSession.dsl()).findRunningForNumericTick())
          .isEmpty();
      var pointer =
          gameSession
              .dsl()
              .fetchSingle(
                  "SELECT admission_state,pointer_version FROM gameplay_admission_pointer");
      assertThat(pointer.get("admission_state", String.class)).isEqualTo("OPEN");
      assertThat(pointer.get("pointer_version", Long.class)).isEqualTo(1L);
      assertThat(world.dsl().fetchSingle("SELECT status FROM world_instance").get(0, String.class))
          .isEqualTo("ACTIVE");
      assertThat(count(world, "initial_admission_bind_hold")).isEqualTo(1L);
      for (var table :
          List.of(
              "account_start_session_world_participation_settlements",
              "account_start_session_activation_protection_settlements",
              "account_start_session_admission_protection_settlements")) {
        assertThat(issuer.sourceDsl().fetchCount(org.jooq.impl.DSL.table(table)))
            .as(table)
            .isEqualTo(1);
      }
    }

    private Map<String, List<String>> ownerRows() {
      var result =
          new java.util.TreeMap<>(
              rows(
                  gameSession.dsl(),
                  "game_instances",
                  "gameplay_admission_pointer",
                  "gameplay_admission_pointer_event",
                  "game_session_canonical_instance_launch",
                  "game_session_ordinary_first_walk_launch"));
      result.putAll(rows(world.dsl(), "world_instance", "initial_admission_bind_hold"));
      return result;
    }

    private CommonGrpcClientProperties client(String service) throws Exception {
      return pki.clientProperties(directory, pki.identity(service + "-client"));
    }

    private Server server(String service, int port, List<ServerServiceDefinition> services)
        throws Exception {
      var identity = pki.identity(service + "-server");
      var builder =
          NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", port))
              .sslContext(
                  GrpcSslContexts.configure(
                          SslContextBuilder.forServer(
                              identity.privateKey(), identity.certificate()))
                      .trustManager(pki.caCertificate())
                      .clientAuth(ClientAuth.REQUIRE)
                      .build());
      for (var definition : services) {
        builder.addService(
            ServerInterceptors.intercept(definition, new GrpcPeerIdentityInterceptor()));
      }
      return builder.build();
    }

    private Server start(Server server) throws Exception {
      server.start();
      opened.push(() -> {
        server.shutdownNow();
        assertThat(server.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
      });
      return server;
    }

    private <T extends AutoCloseable> T open(T resource) {
      opened.push(resource);
      return resource;
    }

    @Override
    public void close() throws Exception {
      if (launch != null) launch.close();
      Exception failure = null;
      while (!opened.isEmpty()) {
        try {
          opened.pop().close();
        } catch (Exception closeFailure) {
          if (failure == null) failure = closeFailure;
          else failure.addSuppressed(closeFailure);
        }
      }
      if (failure != null) throw failure;
    }

    /**
     * Below the ports that Linux hands out by itself, so that no other server or connection of this
     * test gets this one before the server it is meant for opens it.
     */
    private static int freePort() throws Exception {
      BindException taken = null;
      for (int left = 50; left > 0; left--) {
        int port = ThreadLocalRandom.current().nextInt(20_000, 32_000);
        try (var socket = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
          return socket.getLocalPort();
        } catch (BindException failure) {
          taken = failure;
        }
      }
      throw taken;
    }

    private static String uri(String service) {
      return "spiffe://firemud/ns/" + NAMESPACE + "/sa/" + service;
    }

    private static LoggingInterceptor logging(String service) {
      return new LoggingInterceptor(
          new RuntimeIdentity(
              service, "fixture", "localhost", Instant.EPOCH, "test", "test", "test"));
    }

    private static MetricsInterceptor metrics() {
      return new MetricsInterceptor(new SimpleMeterRegistry());
    }

    private static TracingInterceptor tracing() {
      return new TracingInterceptor(OpenTelemetry.noop().getTracer("ordinary-launch-test"));
    }
  }

  /** Controlled Game Design answers for one published world, over its real wire contracts. */
  private record ControlledGameDesign(
      PublishedWorld world, FreshTenantCreationEvidence creation, WorldThings things) {
    private List<ServerServiceDefinition> services() {
      return List.of(
          ServerServiceDefinition.builder(AuthoredWorldSourceReadServiceGrpc.SERVICE_NAME)
              .addMethod(
                  AuthoredWorldSourceReadServiceGrpc.getResolveAuthoredWorldSourceMethod(),
                  answer(wire ->
                      AuthoredWorldSourceGrpcCodec.toReadResponse(
                          AuthoredWorldSourceGrpcCodec.fromReadRequest(NAMESPACE, wire),
                          world.source())))
              .build(),
          ServerServiceDefinition.builder(
                  io.grpc.ServiceDescriptor.newBuilder(TenantIdentityServiceGrpc.SERVICE_NAME)
                      .addMethod(TenantIdentityServiceGrpc.getResolveFreshTenantCreationMethod())
                      .build())
              .addMethod(
                  TenantIdentityServiceGrpc.getResolveFreshTenantCreationMethod(),
                  answer(wire ->
                      ResolveFreshTenantCreationResponse.newBuilder()
                          .setSchemaVersion(creation.schemaVersion())
                          .setTargetNamespace(creation.targetNamespace())
                          .setCreationRequestId(creation.creationRequestId().toString())
                          .setOperationId(creation.operationId().toString())
                          .setRequestDigest(creation.requestDigest())
                          .setCanonicalTenantId(creation.canonicalTenantId().toString())
                          .setSourceGameRowId(creation.sourceGameRowId())
                          .setSourceGameTenantKey(creation.sourceGameTenantKey())
                          .setProvenanceKind(creation.provenanceKind())
                          .setEvidenceDigest(creation.evidenceDigest())
                          .build()))
              .build(),
          ServerServiceDefinition.builder(PublishedRealmEntryPolicyServiceGrpc.SERVICE_NAME)
              .addMethod(
                  PublishedRealmEntryPolicyServiceGrpc.getListPublishedRealmEntryPoliciesMethod(),
                  answer(wire ->
                      PublishedRealmEntryPolicyReadGrpcCodec.toResponse(
                          PublishedRealmEntryPolicyReadGrpcCodec.fromRequest(wire), policies())))
              .addMethod(
                  PublishedRealmEntryPolicyServiceGrpc.getReadPublishedThingsMethod(),
                  answer(wire ->
                      PublishedRealmEntryPolicyReadGrpcCodec.toResponse(
                          PublishedRealmEntryPolicyReadGrpcCodec.fromRequest(wire), things)))
              .build(),
          ServerServiceDefinition.builder(
                  GameDesignStartSessionTemplateAssociationReadServiceGrpc.SERVICE_NAME)
              .addMethod(
                  GameDesignStartSessionTemplateAssociationReadServiceGrpc
                      .getReadStartSessionTemplateAssociationMethod(),
                  answer(wire -> {
                    var read = StartSessionTemplateAssociationReadGrpcCodec.fromRequest(wire);
                    return StartSessionTemplateAssociationReadGrpcCodec.toResponse(
                        templateRead(
                            read,
                            world.source(),
                            world.publishedSet(),
                            world.intake(),
                            descriptor(descriptorRequest(read.decodedTuple()))));
                  }))
              .build(),
          ServerServiceDefinition.builder(
                  GameDesignStartSessionLaunchDescriptorServiceGrpc.SERVICE_NAME)
              .addMethod(
                  GameDesignStartSessionLaunchDescriptorServiceGrpc
                      .getResolveStartSessionLaunchDescriptorMethod(),
                  answer(wire -> {
                    var read = StartSessionLaunchDescriptorGrpcCodec.fromRequest(wire);
                    var descriptor = descriptor(descriptorRequest(read.decodedTuple()));
                    return StartSessionLaunchDescriptorGrpcCodec.toDescriptorResponse(
                        read,
                        templateRead(
                            read, world.source(), world.publishedSet(), world.intake(), descriptor),
                        descriptor);
                  }))
              .build(),
          ServerServiceDefinition.builder(GameDesignServiceGrpc.SERVICE_NAME)
              .addMethod(
                  GameDesignServiceGrpc.getResolveLaunchDescriptorMethod(),
                  answer(wire -> {
                    // Game Design keeps one descriptor per control-plane request.
                    var expected = descriptorRequest(wire.getControlPlaneRequestId());
                    if (!AuthoredWorldLaunchDescriptorGrpcCodec.toResolveRequest(expected)
                        .equals(wire)) {
                      throw new IllegalArgumentException("Descriptor request differs");
                    }
                    return ResolveLaunchDescriptorResponse.newBuilder()
                        .setLaunchDescriptor(
                            AuthoredWorldLaunchDescriptorGrpcCodec.toLaunchDescriptorMessage(
                                descriptor(expected)))
                        .build();
                  }))
              .addMethod(
                  GameDesignServiceGrpc.getGetLaunchDescriptorMethod(),
                  answer(wire ->
                      GetLaunchDescriptorResponse.newBuilder()
                          .setRequestId(wire.getRequestId())
                          .setLaunchDescriptor(
                              AuthoredWorldLaunchDescriptorGrpcCodec.toLaunchDescriptorMessage(
                                  descriptor(descriptorRequest(wire.getControlPlaneRequestId()))))
                          .build()))
              .addMethod(
                  GameDesignServiceGrpc.getGetCompleteLaunchBindingMethod(),
                  answer(wire ->
                      AuthoredWorldLaunchDescriptorGrpcCodec.toCompleteResponse(
                          wire,
                          completeBinding(
                              descriptor(descriptorRequest(wire.getControlPlaneRequestId())),
                              world.publishedSet()))))
              .build());
    }

    private AuthoredWorldLaunchDescriptorEvidence.Request descriptorRequest(
        StartSessionPostAuthorizationExecutionTuple tuple) {
      return descriptorRequest(tuple.controlPlaneRequestId());
    }

    /** What Game Design's StartSession descriptor producer records for a launch. */
    private AuthoredWorldLaunchDescriptorEvidence.Request descriptorRequest(
        String controlPlaneRequestId) {
      return new AuthoredWorldLaunchDescriptorEvidence.Request(
          NAMESPACE,
          controlPlaneRequestId,
          world.source().canonicalTenantId(),
          world.source().worldSlug(),
          world.source().operationId(),
          world.source().evidenceDigest(),
          TEMPLATE_ID,
          false,
          null,
          false,
          null,
          false,
          null,
          true,
          "{}");
    }

    private AuthoredWorldLaunchDescriptorEvidence descriptor(
        AuthoredWorldLaunchDescriptorEvidence.Request request) {
      return AuthoredWorldLaunchDescriptorEvidence.create(
          request,
          "controlled-ordinary-descriptor",
          world.version().gameDesignVersionId(),
          false,
          null,
          "{}",
          "controlled-generation-free",
          world.publishedSet().publicationVersionStateEpoch(),
          92L,
          world.publishedSet().publishedReleaseBundleRef(),
          false,
          null);
    }

    private PublishedRealmEntryPolicySetEvidence policies() {
      var set = world.publishedSet();
      return new PublishedRealmEntryPolicySetEvidence(
          set.target(),
          set.versionNumber(),
          set.sourceCommitId(),
          set.sourceEpoch(),
          set.publishedReleaseBundleRef(),
          set.publishedReleaseBundleDigest(),
          set.publishWorkflowId(),
          set.manifestHash(),
          set.publicationVersionStateEpoch(),
          set.operationBytes(),
          set.captureBytes(),
          set.terminalEvidenceBytes(),
          set.policyCount(),
          set.policySetDigest(),
          set.policies().stream()
              .map(policy ->
                  new PublishedRealmEntryPolicyEvidence(
                      policy.policyId(),
                      policy.source().commitId(),
                      policy.source().revisionId(),
                      policy.source().logicalRevisionId(),
                      policy.source().policy(),
                      policy.policyDigest()))
              .toList());
    }

    private static <Q, R> io.grpc.ServerCallHandler<Q, R> answer(Function<Q, R> owner) {
      return ServerCalls.asyncUnaryCall((Q wire, StreamObserver<R> observer) -> {
        final R reply;
        try {
          reply = owner.apply(wire);
        } catch (RuntimeException refused) {
          observer.onError(
              Status.FAILED_PRECONDITION
                  .withDescription("Controlled Game Design refused: " + refused.getMessage())
                  .asRuntimeException());
          return;
        }
        observer.onNext(reply);
        observer.onCompleted();
      });
    }
  }

  /**
   * Real channels that can drop the first reply of each method after the called owner answered, so
   * its effect is committed and the caller only sees an unavailable peer.
   */
  private static final class LossyChannels extends GrpcChannelFactory {
    private final Set<String> lost = ConcurrentHashMap.newKeySet();
    private final Set<String> interrupted = ConcurrentHashMap.newKeySet();
    private volatile Predicate<String> losing = method -> false;
    private volatile Predicate<String> refusing = method -> false;

    /** The called owner never sees these calls. */
    private void refuseCallsOf(String chosen) {
      refusing = chosen::equals;
    }

    private void restore() {
      losing = method -> false;
      refusing = method -> false;
    }

    private void loseFirstReplies() {
      losing = method -> true;
    }

    private void loseFirstReplyOf(String chosen) {
      losing = chosen::equals;
    }

    @Override
    protected NettyChannelBuilder createTlsBuilder(String resolved, int defaultPort) {
      return super.createTlsBuilder(resolved, defaultPort).intercept(new LoseReply());
    }

    private final class LoseReply implements ClientInterceptor {
      @Override
      public <Q, R> ClientCall<Q, R> interceptCall(
          MethodDescriptor<Q, R> method, CallOptions options, io.grpc.Channel next) {
        return new ForwardingClientCall.SimpleForwardingClientCall<>(
            next.newCall(method, options)) {
          @Override
          public void start(Listener<R> listener, Metadata headers) {
            if (refusing.test(method.getBareMethodName())) {
              interrupted.add(method.getBareMethodName());
              throw Status.UNAVAILABLE.withDescription("call refused").asRuntimeException();
            }
            super.start(
                new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                  private R reply;

                  @Override
                  public void onMessage(R message) {
                    reply = message;
                  }

                  @Override
                  public void onClose(Status status, Metadata trailers) {
                    if (reply != null
                        && status.isOk()
                        && losing.test(method.getBareMethodName())
                        && lost.add(method.getBareMethodName())) {
                      interrupted.add(method.getBareMethodName());
                      super.onClose(
                          Status.UNAVAILABLE.withDescription("reply lost"), new Metadata());
                      return;
                    }
                    if (reply != null) super.onMessage(reply);
                    super.onClose(status, trailers);
                  }
                },
                headers);
          }
        };
      }
    }
  }
}
