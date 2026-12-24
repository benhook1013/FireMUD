package net.firedevops.firemud.entitymanagement.sourceintake;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.util.List;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.common.security.OrdinaryDevAuthoringPrivateServerFactory;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.service.PreseededActorAssignmentReceiptService;
import net.firedevops.firemud.entitymanagement.service.impl.OrdinaryLookEntityGrpcService;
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
 * Starts Entity Management's private publication and LOOK listeners in {@code playable-dev}.
 * Default off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkEntityConfiguration {
  static final String SERVICE = "entity-management-service";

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
      MeterRegistry meters,
      CharacterRepository characters,
      PlatformTransactionManager transactions)
      throws IOException {
    return FirstWalkListeners.start(listeners -> {
        listeners.add(
            OrdinaryDevEntityPublicationRegistration.createUnstarted(
                true,
                FirstWalkWorkload.NAMESPACE,
                workload.address(FirstWalkPorts.ENTITY_PUBLICATION),
                workload.keys(),
                workload.trust(),
                workload.logging(),
                workload.metrics(),
                workload.tracing(),
                dsl,
                meters,
                FirstWalkWorkload.endpoint("account-service", FirstWalkPorts.ACCOUNT_PUBLICATION),
                FirstWalkWorkload.endpoint(
                    "world-management-service", FirstWalkPorts.WORLD_AUTHORING),
                workload.tls()));
      listeners.add(
          OrdinaryDevAuthoringPrivateServerFactory.createUnstarted(
              true,
              FirstWalkWorkload.NAMESPACE,
              workload.address(FirstWalkPorts.ENTITY_LOOK),
              OrdinaryDevAuthoringPrivateServerFactory.Purpose.ENTITY_FIRST_WALK_LOOK,
              workload.keys(),
              workload.trust(),
              workload.logging(),
              workload.metrics(),
              workload.tracing(),
              List.of(
                  new OrdinaryLookEntityGrpcService(
                          FirstWalkWorkload.NAMESPACE,
                          PreseededActorAssignmentReceiptService.ordinaryDev(
                              characters, transactions),
                          dsl,
                          transactions)
                      .bindService())));
    });
  }

  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners) {
    return () -> (listeners.running() ? Health.up() : Health.down()).build();
  }
}
