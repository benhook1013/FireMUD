package net.firedevops.firemud.accountservice.config;

import net.firedevops.firemud.account.v1.AccountJwtSignerMaterializationServiceGrpc;
import net.firedevops.firemud.accountservice.service.session.AccountDeployedSignerReadinessScope;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.grpc.server.GlobalServerInterceptor;

/**
 * Default-off signer lifecycle of an ordinary deployment: enrollment, prepublication and promotion
 * for the authenticated materializer, plus per-Pod readiness delivery for the authenticated
 * readiness harness (ADR 0014). It reads only protected mounts and never creates a key. Account
 * runs one Pod while this readiness proof covers only the local Pod's serving leaf.
 */
@Configuration(proxyBeanMethods = false)
@Profile("!installed-play-kind")
@Import(AccountSignerReadinessComponents.class)
@ConditionalOnProperty(
    name = {
      "firemud.account.jwt-signer.lifecycle.enabled",
      "firemud.account.jwt-signer.materialization.enabled"
    },
    havingValue = "true")
@ConditionalOnProperty(
    name = PreV1GateWaivers.PROPERTY,
    havingValue = "false",
    matchIfMissing = true)
public class AccountSignerLifecycleConfiguration {
  @Bean
  AccountDeployedSignerReadinessScope accountDeployedSignerReadinessScope(
      AccountJwtJwksApiBinding api,
      AccountJwtSignerMaterializerTrustBinding materializer,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${spring.grpc.server.ssl.enabled:false}") boolean tls,
      @Value("${spring.grpc.server.ssl.client-auth:NONE}") String clientAuth) {
    if (!tls || !"REQUIRE".equalsIgnoreCase(clientAuth)) {
      throw new IllegalStateException("Account signer lifecycle requires the mTLS listener");
    }
    return new AccountDeployedSignerReadinessScope(api, materializer, namespace);
  }

  @Bean
  @GlobalServerInterceptor
  AccountSignerReadinessPeerInterceptor accountSignerReadinessPeers(
      AccountInstalledFixtureReadiness readiness) {
    return new AccountSignerReadinessPeerInterceptor(readiness);
  }

  @Bean
  WorkloadGrpcMethods accountSignerMaterializerWorkloadMethods() {
    // AccountJwtSignerMaterializerTlsInterceptor admits only the pinned materializer.
    return WorkloadGrpcMethods.ofServices(
        AccountJwtSignerMaterializationServiceGrpc.getServiceDescriptor());
  }

  @Bean
  WorkloadGrpcMethods accountSignerReadinessWorkloadMethods() {
    return new WorkloadGrpcMethods(AccountSignerReadinessPeerInterceptor.protectedMethods());
  }
}
