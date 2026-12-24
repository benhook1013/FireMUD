package net.firedevops.firemud.worldmanagement.tenant;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import net.firedevops.firemud.common.account.sourceintake.AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionWorldParticipationHistoricalReadClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountStartSessionActivationProtectionAcquisitionClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountStartSessionActivationProtectionSettlementClient;
import net.firedevops.firemud.common.account.startsession.GrpcAccountStartSessionWorldParticipationSettlementClient;
import net.firedevops.firemud.common.authoring.DraftCommitOrderReadClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldLaunchDescriptorClient;
import net.firedevops.firemud.common.gamedesign.AuthoredWorldVersionStateClient;
import net.firedevops.firemud.common.gamedesign.GameDesignPublicationTerminalClient;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.gamesession.HistoricalOriginalStartSessionOwnerEvidenceReadClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.publication.AccountPublicationAuthorizationReadClient;
import net.firedevops.firemud.common.publication.AuthoredDraftPublishSelectionReadClient;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceClient;
import net.firedevops.firemud.worldmanagement.client.GrpcGameSessionCanonicalInitialAdmissionOwnerClient;
import net.firedevops.firemud.worldmanagement.service.RoomService;
import net.firedevops.firemud.worldmanagement.service.WorldDraftDesignDigestService;
import net.firedevops.firemud.worldmanagement.service.impl.OrdinaryLookWorldGrpcService;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Starts World's private first-walk listeners in {@code playable-dev}. Default off. The listeners
 * answer only what their owners allow: before the install tool registers this process, every
 * launch, placement and move is still refused by {@link WorldFirstWalkInstallationRegistry}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkWorldConfiguration {
  static final String SERVICE = "world-management-service";
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final String ACCOUNT = "account-service";
  private static final String GAME_DESIGN = "game-design-service";
  private static final String GAME_SESSION = "game-session-service";
  private static final int ORDINARY_PORT = 6565;

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    return FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
  }

  /** The registration authority for exactly this Pod, Deployment and image. */
  @Bean
  @DependsOnDatabaseInitialization
  WorldFirstWalkInstallationRegistry firstWalkInstallationRegistry(
      FirstWalkWorkload workload, DSLContext dsl, PlatformTransactionManager transactions) {
    var expected =
        new WorldFirstWalkInstallationArtifact.Installation(
            new WorldFirstWalkInstallationArtifact.Scope(
                workload.uuidSetting("cluster-uid"),
                workload.uuidSetting("namespace-uid"),
                workload.setting("generation")),
            workload.uuidSetting("world-deployment-uid"),
            workload.setting("world-image"),
            workload.podUid());
    return new WorldFirstWalkInstallationRegistry(dsl, transactions, NS, expected);
  }

  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  FirstWalkListeners firstWalkListeners(
      FirstWalkWorkload workload,
      WorldFirstWalkInstallationRegistry registry,
      Environment environment,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldDraftDesignDigestService digest,
      ObjectMapper mapper,
      RoomService rooms)
      throws IOException {
    var target = workload.target();
    var operatorTrust = workload.operatorTrust();
    var preparationTimeout =
        environment.getProperty(
            FirstWalkWorkload.PREFIX + ".preparation-timeout",
            Duration.class,
            Duration.ofMinutes(2));
    if (preparationTimeout.compareTo(Duration.ofSeconds(1)) < 0
        || preparationTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
      throw FirstWalkWorkload.refused("preparation-timeout must be between 1 second and 5 minutes");
    }
    var intakes = new WorldAuthoredSourceIntakeRepository(dsl);
    var associations =
        new WorldCanonicalInstanceAssociationRepository(
            dsl,
            new WorldCompleteLaunchBindingRepository(dsl),
            intakes,
            new WorldAuthoredVersionIdentityRepository(dsl));
    return FirstWalkListeners.start(listeners -> {
      authoring(listeners, workload, target, dsl, transactions, digest, mapper);
      listeners.add(
          WorldFirstWalkReadRpcRegistration.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.WORLD_READ),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              new WorldCanonicalInstanceLifecycleReadRepository(dsl, transactions, associations),
              registry));
      launch(
          listeners,
          workload,
          registry,
          dsl,
          transactions,
          preparationTimeout,
          new WorldCanonicalFrozenTopologyRepository(
              dsl,
              new WorldAuthoredGraphSnapshotRepository(dsl),
              new WorldDraftTopologyCommitRepository(
                  dsl, new WorldDesignPublicationFenceRepository(dsl, intakes), mapper),
              digest));
      player(listeners, workload, registry, dsl, transactions, associations, rooms);
      listeners.add(
          WorldFirstWalkInstallationOperatorRpcRegistration.createUnstarted(
              true,
              NS,
              FirstWalkWorkload.operatorAddress(FirstWalkPorts.WORLD_OPERATOR),
              workload.keys(),
              operatorTrust,
              registry));
    });
  }

  /** Up while every private listener is bound; registration is reported by the owners' answers. */
  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners) {
    return () -> (listeners.running() ? Health.up() : Health.down()).build();
  }

  /** Draft reads and publication reads live on separate private listeners of the same owners. */
  private static void authoring(
      FirstWalkListeners listeners,
      FirstWalkWorkload workload,
      net.firedevops.firemud.common.firstwalk.FirstWalkAuthoredTarget target,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldDraftDesignDigestService digest,
      ObjectMapper mapper)
      throws IOException {
    var draft =
        endpoints(FirstWalkPorts.ACCOUNT_DRAFT_ORDER, FirstWalkPorts.GAME_DESIGN_SOURCE_READ);
    var publication =
        endpoints(FirstWalkPorts.ACCOUNT_PUBLICATION, FirstWalkPorts.GAME_DESIGN_PUBLICATION);
    var tls = workload.tls();
    var channels = new GrpcChannelFactory();
    var clients =
        new WorldPlayableDevAuthoringManualFactory.OwnerClients(
            listeners.open(
                new DraftCommitOrderReadClient(draft, tls, channels, NS),
                DraftCommitOrderReadClient::init),
            listeners.open(
                new AuthoredDraftPublishSelectionReadClient(publication, tls, channels, NS),
                AuthoredDraftPublishSelectionReadClient::init),
            listeners.open(
                new AuthoredWorldVersionStateClient(draft, tls, channels, NS),
                AuthoredWorldVersionStateClient::init),
            listeners.open(
                new AccountPublicationAuthorizationReadClient(publication, tls, channels, NS),
                AccountPublicationAuthorizationReadClient::init),
            listeners.open(
                new AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient(
                    publication, tls, channels, NS),
                AccountSelectedOwnerIntakeWorldClosureAuthorizationGrpcClient::init),
            listeners.open(
                new GameDesignPublicationTerminalClient(publication, tls, channels, NS),
                GameDesignPublicationTerminalClient::init));
    listeners.add(
        WorldPlayableDevAuthoringRegistration.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.WORLD_AUTHORING),
            new WorldPlayableDevAuthoringManualFactory.Target(
                target.tenantId(), target.versionId(), target.gameDesignVersionRowId()),
            target.worldSlug(),
            dsl,
            transactions,
            digest,
            mapper,
            clients,
            listeners.open(
                new AuthoredWorldSourceClient(draft, tls, channels, NS),
                AuthoredWorldSourceClient::init),
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing()));
  }

  private static void launch(
      FirstWalkListeners listeners,
      FirstWalkWorkload workload,
      WorldFirstWalkInstallationRegistry registry,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      Duration preparationTimeout,
      WorldCanonicalFrozenTopologyRepository frozenTopologies)
      throws IOException {
    var owners =
        endpoints(FirstWalkPorts.ACCOUNT_LAUNCH_PROTECTION, FirstWalkPorts.GAME_DESIGN_LAUNCH_READ);
    owners.setGameSessionService(
        FirstWalkWorkload.endpoint(GAME_SESSION, FirstWalkPorts.GAME_SESSION_LAUNCH_READ));
    var tls = workload.tls();
    var channels = new GrpcChannelFactory();
    var clients =
        new WorldAuthoredRuntimeManualFactory.OwnerClients(
            listeners.open(
                new AuthoredWorldSourceClient(owners, tls, channels, NS),
                AuthoredWorldSourceClient::init),
            listeners.open(
                new AuthoredWorldVersionStateClient(owners, tls, channels, NS),
                AuthoredWorldVersionStateClient::init),
            listeners.open(
                new AuthoredWorldLaunchDescriptorClient(owners, tls, channels, NS),
                AuthoredWorldLaunchDescriptorClient::init),
            listeners.open(
                new CanonicalGameInstanceLaunchAssociationClient(owners, tls, channels, NS),
                CanonicalGameInstanceLaunchAssociationClient::init),
            listeners.open(
                new AccountStartSessionWorldParticipationAcquisitionClient(
                    owners, tls, channels, NS),
                AccountStartSessionWorldParticipationAcquisitionClient::init),
            listeners.open(
                new AccountStartSessionWorldParticipationHistoricalReadClient(
                    owners, tls, channels, NS),
                AccountStartSessionWorldParticipationHistoricalReadClient::init),
            listeners.open(
                new HistoricalOriginalStartSessionOwnerEvidenceReadClient(
                    owners, tls, channels, NS),
                HistoricalOriginalStartSessionOwnerEvidenceReadClient::init),
            listeners.open(
                new GrpcAccountStartSessionActivationProtectionAcquisitionClient(
                    owners, tls, channels, NS),
                GrpcAccountStartSessionActivationProtectionAcquisitionClient::init),
            listeners.open(
                new GrpcGameSessionCanonicalInitialAdmissionOwnerClient(owners, tls, channels, NS),
                GrpcGameSessionCanonicalInitialAdmissionOwnerClient::init));
    listeners.add(
        OrdinaryDevWorldLaunchRegistration.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.WORLD_LAUNCH),
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing(),
            dsl,
            transactions,
            preparationTimeout,
            frozenTopologies,
            registry,
            clients,
            listeners.open(
                new GrpcAccountStartSessionWorldParticipationSettlementClient(
                    owners, tls, channels, NS),
                GrpcAccountStartSessionWorldParticipationSettlementClient::init),
            listeners.open(
                new GrpcAccountStartSessionActivationProtectionSettlementClient(
                    owners, tls, channels, NS),
                GrpcAccountStartSessionActivationProtectionSettlementClient::init)));
  }

  /**
   * Placement and MOVE for Game Session, and the current room for Game Logic's LOOK. All need the
   * current registration for anything new.
   */
  private static void player(
      FirstWalkListeners listeners,
      FirstWalkWorkload workload,
      WorldFirstWalkInstallationRegistry registry,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      WorldCanonicalInstanceAssociationRepository associations,
      RoomService rooms)
      throws IOException {
    var placement = new ServiceEndpointsProperties();
    placement.setEntityManagementService(
        FirstWalkWorkload.endpoint("entity-management-service", ORDINARY_PORT));
    placement.setGameSessionService(
        FirstWalkWorkload.endpoint(GAME_SESSION, FirstWalkPorts.GAME_SESSION_LAUNCH_READ));
    var dispatch = new ServiceEndpointsProperties();
    dispatch.setGameSessionService(
        FirstWalkWorkload.endpoint(GAME_SESSION, FirstWalkPorts.GAME_SESSION_MOVEMENT_DISPATCH));
    var tls = workload.tls();
    var channels = new GrpcChannelFactory();
    var location =
        listeners.own(
            CanonicalInitialPlayerLocationManualFactory.createFirstWalk(
                NS, dsl, transactions, associations, registry, placement, tls, channels));
    var movement =
        listeners.own(
            CanonicalInitialPlayerLocationManualFactory.createFirstWalkMovement(
                NS,
                dsl,
                transactions,
                registry,
                location.locationOwner(),
                dispatch,
                tls,
                channels));
    listeners.add(
        OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.WORLD_PLAYER),
            OrdinaryDevAuthoringPrivateServerFactory.Purpose.WORLD_FIRST_WALK_PLAYER,
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing(),
            List.of(
                io.grpc.ServerInterceptors.interceptForward(
                    location.service(), location.peerInterceptor()),
                movement.bindService())));
    listeners.add(
        OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.WORLD_LOOK),
            OrdinaryDevAuthoringPrivateServerFactory.Purpose.WORLD_FIRST_WALK_LOOK,
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing(),
            List.of(
                new OrdinaryLookWorldGrpcService(NS, location.locationOwner(), rooms)
                    .bindService())));
  }

  private static ServiceEndpointsProperties endpoints(int accountPort, int gameDesignPort) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(FirstWalkWorkload.endpoint(ACCOUNT, accountPort));
    endpoints.setGameDesignService(FirstWalkWorkload.endpoint(GAME_DESIGN, gameDesignPort));
    return endpoints;
  }
}
