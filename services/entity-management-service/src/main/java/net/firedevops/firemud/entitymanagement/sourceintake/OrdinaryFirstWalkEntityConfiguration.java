package net.firedevops.firemud.entitymanagement.sourceintake;

import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.List;
import net.firedevops.firemud.common.authoring.GrpcDevOperatorCustodyClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.entitymanagement.client.AccountPreseededActorStagingEligibilityClient;
import net.firedevops.firemud.entitymanagement.client.AccountRuntimeIdentityClient;
import net.firedevops.firemud.entitymanagement.client.GameSessionCanonicalGameplayRosterOwnerReadClient;
import net.firedevops.firemud.entitymanagement.client.GameSessionPreseededActorAssignmentOwnerReadClient;
import net.firedevops.firemud.entitymanagement.config.OrdinaryDevPreseededAssignmentRegistration;
import net.firedevops.firemud.entitymanagement.items.ItemHistory;
import net.firedevops.firemud.entitymanagement.items.RegionItemRepository;
import net.firedevops.firemud.entitymanagement.items.RegionItemsRpc;
import net.firedevops.firemud.entitymanagement.items.WorldItemSetup;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Starts Entity Management's private publication and assigned-character listeners in {@code
 * playable-dev}. Default off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkEntityConfiguration {
  static final String SERVICE = "entity-management-service";
  private static final String NS = FirstWalkWorkload.NAMESPACE;
  private static final String ACCOUNT = "account-service";

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    return FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
  }

  @Bean
  ItemHistory itemHistory(
      DSLContext dsl,
      PlatformTransactionManager transactions,
      @Value("${firemud.items.history-days:30}") int days) {
    return new ItemHistory(dsl, transactions, days);
  }

  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  FirstWalkListeners firstWalkListeners(
      FirstWalkWorkload workload,
      DSLContext dsl,
      CharacterRepository characters,
      PlatformTransactionManager transactions,
      MeterRegistry meters,
      @Value("${firemud.items.carry-limit:100}") int carryLimit,
      @Value("${firemud.items.ground-limit:200}") int groundLimit)
      throws IOException {
    return FirstWalkListeners.start(listeners -> {
      listeners.add(
          OrdinaryDevEntityPublicationRegistration.createUnstarted(
              true,
              NS,
              workload.address(FirstWalkPorts.ENTITY_PUBLICATION),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              meters,
              FirstWalkWorkload.endpoint(ACCOUNT, FirstWalkPorts.ACCOUNT_PUBLICATION),
              FirstWalkWorkload.endpoint(
                  "world-management-service", FirstWalkPorts.WORLD_AUTHORING),
              workload.tls()));
      assignment(listeners, workload, characters, transactions, meters);
      var items = new RegionItemRepository(dsl, transactions, carryLimit, groundLimit);
      var policy = GrpcRequestBytePolicy.ordinary();
      var factory =
          new BoundedGrpcServerFactory(
              workload.address(FirstWalkPorts.ENTITY_REGION_LOOK),
              List.of(),
              workload.keys(),
              workload.trust(),
              TlsServerCredentials.ClientAuth.REQUIRE,
              policy,
              policy.transportMaximumBytes());
      for (var service :
          RegionItemsRpc.bind(dsl, items, new WorldItemSetup(dsl, transactions, groundLimit))) {
        factory.addService(
            ServerInterceptors.interceptForward(
                service, workload.tracing(), workload.logging(), workload.metrics()));
      }
      listeners.add(factory.createServer());
    });
  }

  /** The assigned character: Account's custody and Game Session's published realm decide it. */
  private static void assignment(
      FirstWalkListeners listeners,
      FirstWalkWorkload workload,
      CharacterRepository characters,
      PlatformTransactionManager transactions,
      MeterRegistry meters)
      throws IOException {
    var tls = workload.tls();
    var channels = workload.channels();
    var account = new ServiceEndpointsProperties();
    account.setAccountService(FirstWalkWorkload.endpoint(ACCOUNT, 6565));
    var gameSession = new ServiceEndpointsProperties();
    gameSession.setGameSessionService(
        FirstWalkWorkload.endpoint(
            "game-session-service", FirstWalkPorts.GAME_SESSION_ROSTER_READ));
    var custody =
        channels.buildChannelWithoutRetries(
            FirstWalkWorkload.endpoint(ACCOUNT, FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY),
            FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY,
            tls,
            true);
    listeners.own(custody::shutdownNow);
    listeners.add(
        OrdinaryDevPreseededAssignmentRegistration.createUnstarted(
            true,
            NS,
            workload.address(FirstWalkPorts.ENTITY_ASSIGNMENT),
            new GrpcDevOperatorCustodyClient(custody),
            listeners.open(
                new AccountRuntimeIdentityClient(account, tls, channels, NS),
                AccountRuntimeIdentityClient::init),
            listeners.open(
                new AccountPreseededActorStagingEligibilityClient(account, tls, channels, NS),
                AccountPreseededActorStagingEligibilityClient::init),
            listeners.open(
                new GameSessionPreseededActorAssignmentOwnerReadClient(
                    gameSession, tls, channels, NS),
                GameSessionPreseededActorAssignmentOwnerReadClient::init),
            listeners.open(
                new GameSessionCanonicalGameplayRosterOwnerReadClient(
                    gameSession, tls, channels, NS),
                GameSessionCanonicalGameplayRosterOwnerReadClient::init),
            characters,
            transactions,
            meters,
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing()));
  }

  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners) {
    return () -> (listeners.running() ? Health.up() : Health.down()).build();
  }
}
