package net.firedevops.firemud.tcpproxy.config;

import java.util.List;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.tcpproxy.health.TcpProxyTrafficReadinessHealthIndicator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

/**
 * Refuses to start TCP Proxy in first-walk mode unless it reaches the Gateway's private listener
 * and leaves the choice of world to the player. Default off.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkTcpProxyConfiguration {
  static final String SERVICE = "tcp-proxy-service";
  private static final String GATEWAY =
      "wss://spring-cloud-gateway-mtls.playable-dev.svc.cluster.local/ws/game";
  private static final List<String> FIXED_WORLD =
      List.of("GAME_INSTANCE_ID", "TENANT_ID", "WORLD_SLUG", "REALM_SLUG", "POINTER_VERSION");

  @Bean
  FirstWalkWorkload firstWalkWorkload(
      Environment environment,
      CommonGrpcClientProperties tls,
      LoggingInterceptor logging,
      MetricsInterceptor metrics,
      TracingInterceptor tracing) {
    var workload = FirstWalkWorkload.require(environment, SERVICE, tls, logging, metrics, tracing);
    if (!GATEWAY.equals(environment.getProperty("GATEWAY_WS_URL"))) {
      throw FirstWalkWorkload.refused("GATEWAY_WS_URL is not " + GATEWAY);
    }
    for (var setting : FIXED_WORLD) {
      if (StringUtils.hasText(environment.getProperty("TCP_PROXY_DEFAULT_" + setting))) {
        throw FirstWalkWorkload.refused("TCP_PROXY_DEFAULT_" + setting + " fixes the world");
      }
    }
    if (environment.getProperty(
        "firemud.tcp-proxy.protected-gameplay-readiness", Boolean.class, false)) {
      throw FirstWalkWorkload.refused("the fixture readiness probe is also enabled");
    }
    return workload;
  }

  /** Up while Telnet listens and the Gateway's own first-walk health is up. */
  @Bean
  HealthIndicator firstWalkHealthIndicator(
      FirstWalkWorkload workload, TcpProxyTrafficReadinessHealthIndicator traffic) {
    return traffic::health;
  }
}
