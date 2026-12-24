package net.firedevops.firemud.gamesession.service.impl;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import net.firedevops.firemud.common.authoring.GrpcPreseededAssignmentOperationClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.gamesession.client.FirstWalkLaunchAuthorizationClient;
import net.firedevops.firemud.gamesession.client.StartSessionOperatorRedemptionClient;
import net.firedevops.firemud.gamesession.repository.GameSessionStartSessionOperatorAttemptRepository;
import net.firedevops.firemud.gamesession.repository.OrdinaryDevAssignmentOperatorOwner;
import net.firedevops.firemud.gamesession.repository.OrdinaryDevAssignmentOperatorRegistration;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkCurrentness;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkIssuerBootstrap;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkMovementDispatch;
import net.firedevops.firemud.gamesession.repository.OrdinaryFirstWalkPlayerSources;
import net.firedevops.firemud.gamesession.repository.PinnedRedisClient;
import net.firedevops.firemud.gamesession.service.OrdinaryDevLaunchOwnerManualFactory;
import net.firedevops.firemud.gamesession.service.OrdinaryFirstWalkLaunchCoordinator;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/** Starts Game Session's private first-walk listeners in {@code playable-dev}. Default off. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkGameSessionConfiguration {
  static final String SERVICE = "game-session-service";
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final String ACCOUNT = "account-service";
  private static final String WORLD = "world-management-service";
  private static final Duration OWNER_CLAIM_LEASE = Duration.ofSeconds(60);

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    return FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
  }

  /** Lives in the listeners' configuration only; the human StartSession route keeps its own. */
  record Launches(GameSessionStartSessionOperatorAttemptRepository attempts) {}

  @Bean
  Launches firstWalkLaunches(FirstWalkWorkload workload, DSLContext dsl) {
    return new Launches(
        new GameSessionStartSessionOperatorAttemptRepository(dsl, OWNER_CLAIM_LEASE));
  }

  /** The launch owner and the clients it keeps open. */
  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  OrdinaryDevLaunchOwnerManualFactory.Components firstWalkLaunchOwner(
      FirstWalkWorkload workload,
      Launches launches,
      DSLContext dsl,
      PlatformTransactionManager transactions)
      throws IOException {
    var gameDesign = new ServiceEndpointsProperties();
    gameDesign.setGameDesignService(
        FirstWalkWorkload.endpoint("game-design-service", FirstWalkPorts.GAME_DESIGN_LAUNCH_READ));
    return OrdinaryDevLaunchOwnerManualFactory.create(
        true,
        NS,
        dsl,
        transactions,
        launches.attempts(),
        new OrdinaryDevLaunchOwnerManualFactory.Endpoints(
            gameDesign,
            world(FirstWalkPorts.WORLD_LAUNCH),
            world(FirstWalkPorts.WORLD_READ),
            account(FirstWalkPorts.ACCOUNT_LAUNCH_PROTECTION),
            account(6565)),
        workload.tls(),
        new GrpcChannelFactory());
  }

  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  FirstWalkListeners firstWalkListeners(
      FirstWalkWorkload workload,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      Launches launches,
      OrdinaryDevLaunchOwnerManualFactory.Components launchOwner,
      OrdinaryFirstWalkCurrentness currentness,
      OrdinaryFirstWalkIssuerBootstrap issuer,
      BlockingGrpcStubCustomizer stubs,
      OrdinaryFirstWalkMovementDispatch dispatch,
      OrdinaryFirstWalkPlayerSources players,
      GrpcFirstWalkInstanceSourceClient instances)
      throws IOException {
    return FirstWalkListeners.start(listeners -> {
      listeners.add(
          OrdinaryDevLaunchReadRegistration.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_SESSION_LAUNCH_READ),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              transactions,
              launches.attempts()));
      listeners.add(
          OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.GAME_SESSION_MOVEMENT_DISPATCH),
              OrdinaryDevAuthoringPrivateServerFactory.Purpose
                  .GAME_SESSION_FIRST_WALK_MOVEMENT_DISPATCH,
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              List.of(dispatch.service())));
      var tls = workload.tls();
      var channels = new GrpcChannelFactory();
      listeners.add(
          OrdinaryFirstWalkLaunchOperatorRpcRegistration.createUnstarted(
              true,
              NS,
              FirstWalkWorkload.operatorAddress(FirstWalkPorts.GAME_SESSION_OPERATOR),
              workload.keys(),
              workload.operatorTrust(),
              OrdinaryFirstWalkLaunchCoordinator.create(
                  true,
                  NS,
                  dsl,
                  transactions,
                  launches.attempts(),
                  listeners.open(
                      new StartSessionOperatorRedemptionClient(
                          account(6565), tls, channels, stubs, NS),
                      StartSessionOperatorRedemptionClient::initialize),
                  listeners.open(
                      new FirstWalkLaunchAuthorizationClient(
                          account(FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY), tls, channels, NS),
                      FirstWalkLaunchAuthorizationClient::init),
                  launchOwner.owner(),
                  currentness,
                  issuer)));
      assignment(listeners, workload, players, instances, currentness);
    });
  }

  /** What Entity and Account read here to assign the one character, and the operator's command. */
  private static void assignment(
      FirstWalkListeners listeners,
      FirstWalkWorkload workload,
      OrdinaryFirstWalkPlayerSources players,
      GrpcFirstWalkInstanceSourceClient instances,
      OrdinaryFirstWalkCurrentness currentness)
      throws IOException {
    listeners.add(
        OrdinaryDevGameSessionRosterReadRegistration.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.GAME_SESSION_ROSTER_READ),
            players.published(),
            players.references(),
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing()));
    listeners.add(
        OrdinaryFirstWalkAssignmentSourceRegistration.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.GAME_SESSION_ASSIGNMENT_SOURCE),
            players.bindings(),
            players.routes(),
            players.published(),
            players.launches(),
            instances,
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing()));
    var custody =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                FirstWalkWorkload.endpoint(ACCOUNT, FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY),
                FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY,
                workload.tls(),
                true);
    listeners.own(custody::shutdownNow);
    listeners.add(
        OrdinaryDevAssignmentOperatorRegistration.createUnstarted(
            true,
            NS,
            FirstWalkWorkload.operatorAddress(FirstWalkPorts.GAME_SESSION_ASSIGNMENT_OPERATOR),
            workload.keys(),
            workload.operatorTrust(),
            workload.operatorCa(),
            workload.workloadCa(),
            new OrdinaryDevAssignmentOperatorOwner(
                true,
                NS,
                new GrpcPreseededAssignmentOperationClient(custody),
                players.assignments(),
                players.routes(),
                players.published(),
                currentness)));
  }

  /**
   * Whether this process can take part in a first walk at all: its private listeners are bound and
   * Coordination Redis accepts its user. The database and cache have their own indicators, and
   * {@code gameplayPathReadiness} stays as strict as before.
   */
  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners, PinnedRedisClient redis) {
    return () -> {
      if (!listeners.running()) return Health.down().withDetail("listeners", "stopped").build();
      try (var connection = redis.connect()) {
        return (connection.isOpen() ? Health.up() : Health.down()).build();
      } catch (RuntimeException unavailable) {
        return Health.down().withDetail("coordinationRedis", "unavailable").build();
      }
    };
  }

  private static ServiceEndpointsProperties world(int port) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService(FirstWalkWorkload.endpoint(WORLD, port));
    return endpoints;
  }

  private static ServiceEndpointsProperties account(int port) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(FirstWalkWorkload.endpoint(ACCOUNT, port));
    return endpoints;
  }
}
