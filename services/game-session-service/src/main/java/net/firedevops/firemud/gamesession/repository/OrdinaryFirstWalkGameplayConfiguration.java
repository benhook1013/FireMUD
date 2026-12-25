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
import net.firedevops.firemud.common.account.authority.AccountIssuerAuthoritySourceClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.world.GrpcFirstWalkInstanceSourceClient;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Game Session's issuer, currentness, region evidence and player-reading owners for an ordinary
 * {@code playable-dev} first walk. Default off. Nothing here opens the issuer or starts a region:
 * the launch and login owners do that through these beans.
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
        world(FirstWalkPorts.WORLD_READ), workload.tls(), new GrpcChannelFactory());
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  GrpcFirstWalkInstanceSourceClient firstWalkInstances(FirstWalkWorkload workload) {
    return new GrpcFirstWalkInstanceSourceClient(
        world(FirstWalkPorts.WORLD_READ), workload.tls(), new GrpcChannelFactory());
  }

  /** Account's issuer source stays on Account's ordinary mTLS server. */
  @Bean(initMethod = "init", destroyMethod = "close")
  AccountIssuerAuthoritySourceClient firstWalkIssuerAuthority(FirstWalkWorkload workload) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService(FirstWalkWorkload.endpoint("account-service", 6565));
    return new AccountIssuerAuthoritySourceClient(
        endpoints, workload.tls(), new GrpcChannelFactory(), NS);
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

  static ServiceEndpointsProperties world(int port) {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService(FirstWalkWorkload.endpoint(WORLD, port));
    return endpoints;
  }
}
