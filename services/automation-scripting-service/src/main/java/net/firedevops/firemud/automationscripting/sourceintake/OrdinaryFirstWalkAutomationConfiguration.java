package net.firedevops.firemud.automationscripting.sourceintake;

import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Starts Automation Scripting's private publication listener in {@code playable-dev}. Default off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkAutomationConfiguration {
  static final String SERVICE = "automation-scripting-service";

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
      FirstWalkWorkload workload, DSLContext dsl, MeterRegistry meters) throws IOException {
    return FirstWalkListeners.start(listeners ->
        listeners.add(
            OrdinaryDevAutomationPublicationRegistration.createUnstarted(
                true,
                FirstWalkWorkload.NAMESPACE,
                workload.address(FirstWalkPorts.AUTOMATION_PUBLICATION),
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
                workload.tls())));
  }

  @Bean
  HealthIndicator firstWalkHealthIndicator(FirstWalkListeners listeners) {
    return () -> (listeners.running() ? Health.up() : Health.down()).build();
  }
}
