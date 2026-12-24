package net.firedevops.firemud.springcloudgateway.config;

import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.springcloudgateway.websocket.AuthenticatedGameplayWebSocketClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Refuses to start the Gateway in first-walk mode unless its private TCP Proxy listener and its
 * mTLS link to Game Session are both set exactly. It opens nothing else: the public browser
 * WebSocket still needs a connect token (ADR 0029). Default off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkGatewayConfiguration {
  static final String SERVICE = "spring-cloud-gateway";
  private static final String BRIDGE = "firemud.gateway.gameplay.bridge.";
  private static final String GAME_SESSION =
      "wss://game-session-service.playable-dev.svc.cluster.local:8444/ws/game/tcp";
  private static final String TCP_PROXY = "spiffe://firemud/ns/playable-dev/sa/tcp-proxy-service";

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing,
      GatewayTcpProxyListenerProperties listener) {
    var workload = FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
    if (!GAME_SESSION.equals(environment.getProperty(BRIDGE + "authenticated-upstream-url"))) {
      throw FirstWalkWorkload.refused("the Game Session gameplay address is not " + GAME_SESSION);
    }
    if (!listener.isEnabled()
        || !"production_uri".equals(listener.getTrustProfile())
        || !TCP_PROXY.equals(listener.getProductionUri().getUriSan())) {
      throw FirstWalkWorkload.refused("the private listener does not admit exactly " + TCP_PROXY);
    }
    if (environment.getProperty(BRIDGE + "installed-tcp-readiness-enabled", Boolean.class, false)) {
      throw FirstWalkWorkload.refused("the fixture readiness relay is also enabled");
    }
    return workload;
  }

  /** TCP Proxy admits players while this is up; Game Session's own state shows on each connect. */
  @Bean
  HealthIndicator firstWalkHealthIndicator(
      FirstWalkWorkload workload,
      TcpProxyTlsListener listener,
      AuthenticatedGameplayWebSocketClient gameSession) {
    return () ->
        (listener.isRunning() && listener.isTlsMaterialHealthy() ? Health.up() : Health.down())
            .build();
  }
}
