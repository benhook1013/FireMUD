package net.firedevops.firemud.gamelogic.sourceintake;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import net.firedevops.firemud.gamelogic.v1.GameLogicServiceGrpc;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.gamelogic.client.OrdinaryLookEntityClient;
import net.firedevops.firemud.gamelogic.client.OrdinaryLookWorldClient;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.service.impl.OrdinaryLookGrpcService;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Starts Game Logic's private publication and LOOK listeners in {@code playable-dev}. Default off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkGameLogicConfiguration {
  static final String SERVICE = "game-logic-service";

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    return FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
  }

  @Bean(destroyMethod = "close")
  @DependsOnDatabaseInitialization
  FirstWalkListeners firstWalkListeners(
      FirstWalkWorkload workload,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      MeterRegistry meters,
      LookAggregationService look)
      throws IOException {
    return FirstWalkListeners.start(listeners -> {
      listeners.add(
          OrdinaryDevGameLogicPublicationRegistration.createUnstarted(
              true,
              FirstWalkWorkload.NAMESPACE,
              workload.address(FirstWalkPorts.GAME_LOGIC_PUBLICATION),
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              dsl,
              transactions,
              meters,
              FirstWalkWorkload.endpoint("account-service", FirstWalkPorts.ACCOUNT_PUBLICATION),
              FirstWalkWorkload.endpoint(
                  "game-design-service", FirstWalkPorts.GAME_DESIGN_PUBLICATION),
              workload.tls()));
      look(listeners, workload, look);
    });
  }

  /** LOOK for Game Session; World and Entity are the only two owners it reads. */
  private static void look(
      FirstWalkListeners listeners, FirstWalkWorkload workload, LookAggregationService look)
      throws IOException {
    var sources = new ServiceEndpointsProperties();
    sources.setWorldManagementService(
        FirstWalkWorkload.endpoint("world-management-service", FirstWalkPorts.WORLD_LOOK));
    sources.setEntityManagementService(
        FirstWalkWorkload.endpoint("entity-management-service", FirstWalkPorts.ENTITY_LOOK));
    var channels = new GrpcChannelFactory();
    var world =
        listeners.open(
            new OrdinaryLookWorldClient(sources, workload.tls(), channels),
            OrdinaryLookWorldClient::init);
    var entity =
        listeners.open(
            new OrdinaryLookEntityClient(sources, workload.tls(), channels),
            OrdinaryLookEntityClient::init);
    listeners.add(
        OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
            true,
            FirstWalkWorkload.NAMESPACE,
            workload.address(FirstWalkPorts.GAME_LOGIC_LOOK),
            OrdinaryDevAuthoringPrivateServerFactory.Purpose.GAME_LOGIC_FIRST_WALK_LOOK,
            workload.keys(),
            workload.trust(),
            workload.logging(),
            workload.metrics(),
            workload.tracing(),
            List.of(
                new OrdinaryLookGrpcService(FirstWalkWorkload.NAMESPACE, world, entity, look)
                    .bindService())));
  }

  /**
   * Planning a MOVE admits only Game Session's certificate. Services here share no token key, so a
   * caller token could only ever be refused.
   */
  @Bean
  WorkloadGrpcMethods firstWalkMovePlanning() {
    return new WorkloadGrpcMethods(
        Set.of(GameLogicServiceGrpc.getPlanCanonicalMoveMethod().getFullMethodName()));
  }

  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners) {
    return () -> (listeners.running() ? Health.up() : Health.down()).build();
  }
}
