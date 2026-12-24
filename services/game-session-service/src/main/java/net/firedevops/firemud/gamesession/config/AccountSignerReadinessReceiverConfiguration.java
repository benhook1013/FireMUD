package net.firedevops.firemud.gamesession.config;

import io.grpc.BindableService;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import net.firedevops.firemud.gamesession.service.GameSessionFixtureJwtReadinessReceiver;
import net.firedevops.firemud.gamesession.v1.GameSessionJwtReadinessReceiverServiceGrpc;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Default-off Game Session side of Account's signer-readiness proof in an ordinary deployment (ADR
 * 0014). The receiver authenticates the Account workload, rereads Account's exact probe owner and
 * denies every probe; it grants no login or gameplay authority.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!installed-play-kind")
@ConditionalOnProperty(
    name = "firemud.game-session.account-signer-readiness.enabled",
    havingValue = "true")
public class AccountSignerReadinessReceiverConfiguration {
  @Bean
  BindableService accountSignerReadinessReceiver(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties client,
      GrpcChannelFactory channels,
      SslBundles bundles,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${spring.grpc.server.ssl.enabled:false}") boolean tls,
      @Value("${spring.grpc.server.ssl.bundle:}") String bundle,
      @Value("${spring.grpc.server.ssl.client-auth:NONE}") String clientAuth) {
    if (!tls
        || !"firemud-grpc".equals(bundle)
        || !"REQUIRE".equalsIgnoreCase(clientAuth)
        || client.isPlaintext()
        || client.getCaCert() == null) {
      throw new IllegalStateException("Account signer readiness requires the mTLS listener");
    }
    // The installed fixture passes a closed-world check here; an ordinary signer may rotate while
    // players are online, and the receiver still authenticates every call.
    return GameSessionFixtureJwtReadinessReceiver.explicitRegistration(
        namespace, endpoints, client, channels, bundles, () -> {});
  }

  @Bean
  WorkloadGrpcMethods accountSignerReadinessWorkloadMethods() {
    return WorkloadGrpcMethods.ofServices(
        GameSessionJwtReadinessReceiverServiceGrpc.getServiceDescriptor());
  }
}
