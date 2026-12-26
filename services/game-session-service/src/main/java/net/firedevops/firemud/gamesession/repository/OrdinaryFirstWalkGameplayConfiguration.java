package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.RedisCredentials;
import io.lettuce.core.RedisCredentialsProvider;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.client.OrdinaryLookClient;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Game Session's issuer, region and movement owners for an ordinary {@code playable-dev} first
 * walk. Default off. Nothing here opens the issuer or starts a region: the launch and login owners
 * do that through these beans.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkGameplayConfiguration {
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final String WORLD = "world-management-service";
  private static final String REDIS_HOST = "redis-coord.playable-dev.svc.cluster.local";
  private static final int REDIS_PORT = 6380;
  private static final String REDIS_USER = "gamesession_coord_app";
  private static final String REDIS_MOUNT = "game-session-coordination";
  private static final Duration REDIS_TIMEOUT = Duration.ofSeconds(1);
  private static final Duration REGION_IDLE_WAIT = Duration.ofMillis(250);

  @Bean
  static OrdinaryFirstWalkPlaySwitches firstWalkPlaySwitches(Environment environment) {
    return new OrdinaryFirstWalkPlaySwitches(environment);
  }

  /** Connects only when an owner first needs it. */
  @Bean(destroyMethod = "shutdown")
  ReusingPinnedRedisClient firstWalkCoordinationRedis(FirstWalkWorkload workload) {
    return new ReusingPinnedRedisClient(
        coordinationUri(workload),
        SslOptions.builder().trustManager(workload.path(REDIS_MOUNT, "ca.crt").toFile()).build());
  }

  /** The one Coordination endpoint; its owners open pinned connections with the client above. */
  static RedisURI coordinationUri(FirstWalkWorkload workload) {
    var password = workload.password(REDIS_MOUNT, REDIS_USER);
    try {
      var credentials = RedisCredentials.just(REDIS_USER, password);
      return RedisURI.Builder.redis(REDIS_HOST, REDIS_PORT)
          .withSsl(true)
          .withVerifyPeer(true)
          .withDatabase(0)
          .withTimeout(REDIS_TIMEOUT)
          .withAuthentication(RedisCredentialsProvider.from(() -> credentials))
          .build();
    } finally {
      Arrays.fill(password, '\0');
    }
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  GrpcFirstWalkIssuerCohortSourceClient firstWalkIssuerCohorts(FirstWalkWorkload workload) {
    return new GrpcFirstWalkIssuerCohortSourceClient(
        world(FirstWalkPorts.WORLD_READ), workload.tls(), workload.channels());
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  GrpcFirstWalkInstanceSourceClient firstWalkInstances(FirstWalkWorkload workload) {
    return new GrpcFirstWalkInstanceSourceClient(
        world(FirstWalkPorts.WORLD_READ), workload.tls(), workload.channels());
  }

  /** Account's issuer source stays on Account's ordinary mTLS server. */
  @Bean(initMethod = "init", destroyMethod = "close")
  AccountIssuerAuthoritySourceClient firstWalkIssuerAuthority(FirstWalkWorkload workload) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(FirstWalkWorkload.endpoint("account-service", 6565));
    return new AccountIssuerAuthoritySourceClient(
        endpoints, workload.tls(), workload.channels(), NS);
  }

  @Bean
  OrdinaryFirstWalkIssuerCurrentness firstWalkIssuerCurrentness(
      FirstWalkWorkload workload,
      GrpcFirstWalkIssuerCohortSourceClient firstWalkIssuerCohorts,
      PinnedRedisClient firstWalkCoordinationRedis) {
    return new OrdinaryFirstWalkIssuerCurrentness(
        firstWalkIssuerCohorts, firstWalkCoordinationRedis, workload.path("pod", "uid"));
  }

  @Bean
  @DependsOnDatabaseInitialization
  OrdinaryFirstWalkIssuerBootstrap firstWalkIssuerBootstrap(
      DSLContext dsl,
      AccountIssuerAuthoritySourceClient firstWalkIssuerAuthority,
      OrdinaryFirstWalkIssuerCurrentness currentness) {
    return new OrdinaryFirstWalkIssuerBootstrap(NS, dsl, firstWalkIssuerAuthority, currentness);
  }

  @Bean
  @DependsOnDatabaseInitialization
  OrdinaryFirstWalkCurrentness firstWalkCurrentness(
      DSLContext dsl, GrpcFirstWalkInstanceSourceClient firstWalkInstances) {
    return new OrdinaryFirstWalkCurrentness(
        new CanonicalGameInstanceLaunchAssociationRepository(dsl, NS), firstWalkInstances);
  }

  @Bean
  OrdinaryDevRegionIncarnationSource firstWalkRegionIncarnations(
      GrpcFirstWalkIssuerCohortSourceClient firstWalkIssuerCohorts, DSLContext dsl) {
    return new OrdinaryDevRegionIncarnationSource(firstWalkIssuerCohorts, dsl);
  }

  @Bean
  OrdinaryFirstWalkInitialAccountBarrierObservationSource firstWalkInitialAccountBarrier(
      FirstWalkWorkload workload, DSLContext dsl, OrdinaryFirstWalkIssuerCurrentness currentness) {
    return new OrdinaryFirstWalkInitialAccountBarrierObservationSource(
        NS, dsl, currentness, workload.directory("issuer-observer"), Clock.systemUTC());
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  CanonicalWorldMovementClient firstWalkWorldMovement(FirstWalkWorkload workload) {
    return new CanonicalWorldMovementClient(
        world(FirstWalkPorts.WORLD_PLAYER), workload.tls(), workload.channels(), NS);
  }

  /** One owner both executes moves and answers World's callback about them. */
  @Bean
  CanonicalMovementReceivingOwner firstWalkMovementOwner(
      DSLContext dsl,
      PinnedRedisClient firstWalkCoordinationRedis,
      GameLogicClient planner,
      CanonicalWorldMovementClient firstWalkWorldMovement) {
    return new CanonicalMovementReceivingOwner(
        NS,
        new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
            dsl,
            firstWalkCoordinationRedis,
            new CanonicalGameplayTenantGameplayTagRepository(dsl, NS, 1),
            NS,
            Clock.systemUTC()),
        new CanonicalMovementExecutor(new CanonicalMovementRootRepository(dsl)),
        planner,
        firstWalkWorldMovement);
  }

  @Bean
  OrdinaryFirstWalkMovementDispatch firstWalkMovementDispatch(
      CanonicalMovementReceivingOwner firstWalkMovementOwner) {
    return new OrdinaryFirstWalkMovementDispatch(
        CanonicalMovementDispatchReadGrpcService.forOrdinary(NS, firstWalkMovementOwner)
            .bindService());
  }

  @Bean
  CanonicalMovementReceiptRecoveryOwner firstWalkMovementRecovery(
      DSLContext dsl,
      CanonicalWorldMovementClient firstWalkWorldMovement,
      CanonicalMovementReceivingOwner firstWalkMovementOwner) {
    return new CanonicalMovementReceiptRecoveryOwner(
        new CanonicalMovementBatchRepository(dsl),
        firstWalkWorldMovement,
        firstWalkMovementOwner::forget);
  }

  @Bean(destroyMethod = "close")
  OrdinaryFirstWalkRegionExecutors firstWalkRegionExecutors(
      DSLContext dsl,
      CanonicalMovementReceivingOwner firstWalkMovementOwner,
      CanonicalMovementReceiptRecoveryOwner firstWalkMovementRecovery,
      GameplayCommandRepository commands,
      TextCommandParser parser,
      OrdinaryFirstWalkCurrentness currentness,
      OrdinaryFirstWalkIssuerBootstrap issuer) {
    var batches = new CanonicalMovementBatchRepository(dsl);
    return new OrdinaryFirstWalkRegionExecutors(
        target -> currentness.requireServing(target).identity(),
        // An exact repeat only reads the installed issuer back and proves it again.
        issuer::ensureOpen,
        (installation, requireRegistration) ->
            new OrdinaryFirstWalkRegionExecutor(
                NS,
                installation,
                firstWalkMovementOwner,
                firstWalkMovementRecovery,
                batches,
                commands,
                parser,
                requireRegistration,
                REGION_IDLE_WAIT,
                Clock.systemUTC()));
  }

  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  OrdinaryFirstWalkPlayerSources firstWalkPlayerSources(
      FirstWalkWorkload workload,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      GameplayAdmissionPointerEventRepository pointerEvents,
      MeterRegistry meters)
      throws IOException {
    return new OrdinaryFirstWalkPlayerSources(workload, dsl, transactions, pointerEvents, meters);
  }

  /** The ordinary initial-admission owner reads its realm and pointer through these two. */
  @Bean
  GameSessionCanonicalRealmCatalogRepository firstWalkRealmCatalogs(
      OrdinaryFirstWalkPlayerSources players) {
    return players.catalogs();
  }

  @Bean
  GameSessionCanonicalAdmissionPointerRepository firstWalkAdmissionPointers(
      OrdinaryFirstWalkPlayerSources players) {
    return players.pointers();
  }

  /** LOOK for the ordinary command owner; Game Logic answers it from World and Entity. */
  @Bean(initMethod = "init", destroyMethod = "close")
  OrdinaryGameplayLook firstWalkLook(
      FirstWalkWorkload workload, DSLContext dsl, PinnedRedisClient firstWalkCoordinationRedis) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameLogicService(
        FirstWalkWorkload.endpoint("game-logic-service", FirstWalkPorts.GAME_LOGIC_LOOK));
    var clock = Clock.systemUTC();
    var admissions =
        new CanonicalGameplayOriginalNewFinalAdmissionReadRepository(
            dsl,
            firstWalkCoordinationRedis,
            new CanonicalGameplayTenantGameplayTagRepository(dsl, NS, 1),
            NS,
            clock);
    return new OrdinaryGameplayLook(
        (admission, deadline) ->
            CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
                clock,
                clock.millis() + Math.max(1, deadline.timeRemaining(TimeUnit.MILLISECONDS)),
                deadline,
                budget ->
                    admissions.readMovementBinding(
                        admission.originalTransitionId(),
                        NS,
                        admission.finalSessionSha256(),
                        budget)),
        new OrdinaryLookClient(endpoints, workload.tls(), workload.channels()));
  }

  static ServiceEndpointsProperties world(int port) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService(FirstWalkWorkload.endpoint(WORLD, port));
    return endpoints;
  }
}
