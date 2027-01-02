package net.firedevops.firemud.gamelogic.sourceintake;

import io.grpc.Server;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.gamelogic.client.RegionLookSources;
import net.firedevops.firemud.gamelogic.region.RegionPlanningRpc;
import net.firedevops.firemud.gamelogic.region.RegionalPlanningConfiguration;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.service.RegionLookResolver;
import org.jooq.DSLContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Starts Game Logic's private publication and LOOK listeners in {@code playable-dev}. Default off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
@Import(RegionalPlanningConfiguration.class)
class OrdinaryFirstWalkGameLogicConfiguration {
  static final String SERVICE = "game-logic-service";

  @Bean(destroyMethod = "close")
  RegionLookSources regionLookSources(FirstWalkWorkload workload) throws IOException {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setWorldManagementService(
        FirstWalkWorkload.endpoint("world-management-service", FirstWalkPorts.WORLD_REGION_MOVES));
    endpoints.setEntityManagementService(
        FirstWalkWorkload.endpoint("entity-management-service", FirstWalkPorts.ENTITY_REGION_LOOK));
    return new RegionLookSources(endpoints, workload.tls(), workload.channels());
  }

  @Bean
  RegionPlanningRpc.RegionLook regionLook(
      RegionLookSources sources, LookAggregationService projection) {
    return new RegionLookResolver(sources, projection);
  }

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
      @Qualifier("planningListener") Server planningListener,
      DSLContext dsl,
      PlatformTransactionManager transactions,
      MeterRegistry meters)
      throws IOException {
    return FirstWalkListeners.start(listeners -> {
      listeners.add(planningListener);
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
    });
  }

  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners) {
    return () -> (listeners.running() ? Health.up() : Health.down()).build();
  }
}
