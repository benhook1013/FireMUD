package net.firedevops.firemud.gamedesign.config;

import net.firedevops.firemud.common.account.StartSessionRedeemedOperationProjectionClient;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamedesign.service.impl.PendingWorldLaunchReadAuthorizer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The scoped World read is absent by default and requires real file-backed owner mTLS clients. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "firemud.game-design.pending-world-launch-read",
    name = "enabled",
    havingValue = "true")
public class PendingWorldLaunchReadConfiguration {
  @Bean(initMethod = "init", destroyMethod = "close")
  StartSessionRedeemedOperationProjectionClient pendingWorldLaunchAccountOwner(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      @Value("${firemud.grpc.workload-namespace:}") String namespace) {
    return new StartSessionRedeemedOperationProjectionClient(endpoints, tls, channels, namespace);
  }

  @Bean(initMethod = "init", destroyMethod = "close")
  CanonicalGameInstanceLaunchAssociationClient pendingWorldLaunchGameSessionOwner(
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${firemud.game-design.pending-world-launch-read.game-session-private-target:}")
          String privateTarget) {
    if (privateTarget.isBlank()) {
      throw new IllegalArgumentException("Explicit Game Session private verifier target required");
    }
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setGameSessionService(privateTarget);
    return new CanonicalGameInstanceLaunchAssociationClient(endpoints, tls, channels, namespace);
  }

  @Bean
  PendingWorldLaunchReadAuthorizer pendingWorldLaunchReadAuthorizer(
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Qualifier("pendingWorldLaunchAccountOwner")
          StartSessionRedeemedOperationProjectionClient accountOwner,
      @Qualifier("pendingWorldLaunchGameSessionOwner")
          CanonicalGameInstanceLaunchAssociationClient gameSessionOwner) {
    return new PendingWorldLaunchReadAuthorizer(namespace, accountOwner, gameSessionOwner);
  }
}
