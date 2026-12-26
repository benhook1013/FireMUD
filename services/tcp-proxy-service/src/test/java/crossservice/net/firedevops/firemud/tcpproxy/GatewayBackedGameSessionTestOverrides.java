package net.firedevops.firemud.tcpproxy;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import net.firedevops.firemud.gamesession.CrossServiceAppHarness;
import net.firedevops.firemud.springcloudgateway.service.GatewayRoute;
import net.firedevops.firemud.springcloudgateway.service.GatewayRouteService;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import reactor.core.publisher.Mono;

/** Shared Game Session overrides for gateway-backed TCP proxy cross-service tests. */
@TestConfiguration
public class GatewayBackedGameSessionTestOverrides
    extends CrossServiceAppHarness.GameSessionTestOverrides {

  @Bean
  @Primary
  GatewayRouteService gatewayRouteService() {
    return new GatewayRouteService() {
      @Override
      public Mono<GatewayRoute> upsert(GatewayRoute route) {
        return Mono.just(route);
      }

      @Override
      public Mono<Boolean> remove(String routeId) {
        return Mono.just(true);
      }
    };
  }

  @Bean
  @Primary
  Tracer tracer() {
    return GlobalOpenTelemetry.getTracer("test");
  }
}
