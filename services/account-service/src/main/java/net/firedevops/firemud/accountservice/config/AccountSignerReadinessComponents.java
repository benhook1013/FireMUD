package net.firedevops.firemud.accountservice.config;

import io.grpc.BindableService;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.service.session.AccountFixtureGameSessionReadinessClient;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness.LocalPod;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksTrustedSource;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessProbeService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource;
import net.firedevops.firemud.accountservice.service.session.AccountSignerReadinessScope;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Readiness delivery and its receivers, shared by the ordinary signer lifecycle and the installed
 * fixture. The importing configuration supplies the scope and admits the exact peers.
 */
@Import(AccountJwtSignerLifecycleComponents.class)
class AccountSignerReadinessComponents {
  @Bean
  AccountInstalledFixtureReadiness accountInstalledFixtureReadiness(
      AccountSignerReadinessScope scope,
      AccountJwtReadinessProbeService probes,
      AccountJwtReadinessProbeRepository repository,
      AccountJwtValidatorInventorySource inventory,
      AccountJwtJwksTrustedSource jwks,
      AccountJwtSignerMaterializerTrustBinding materializer,
      AccountJwtReadinessTrustBinding readiness,
      @Qualifier("transactionManager") PlatformTransactionManager transactions,
      ApplicationAvailability availability,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${firemud.account.jwt-signer.lifecycle.pod-uid:${FIREMUD_KIND_POD_UID:}}")
          String podUid,
      @Value("${firemud.account.jwt-signer.lifecycle.pod-ip:${FIREMUD_KIND_POD_IP:}}") String podIp,
      @Value("${spring.grpc.server.port:6565}") int port,
      @Value("${FIREMUD_GRPC_CERT_CHAIN_PATH:}") String certificate,
      @Value("${FIREMUD_GRPC_PRIVATE_KEY_PATH:}") String privateKey,
      @Value("${FIREMUD_GRPC_CA_CERT_PATH:}") String ca)
      throws IOException, GeneralSecurityException {
    return new AccountInstalledFixtureReadiness(
        scope,
        probes,
        repository,
        inventory,
        jwks,
        materializer,
        readiness,
        new TransactionTemplate(transactions),
        new LocalPod(namespace, podUid, podIp, port),
        () -> availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC,
        Path.of(certificate),
        Path.of(privateKey),
        Path.of(ca),
        1);
  }

  @Bean
  BindableService accountInstalledReadinessOwnReceiver(
      AccountInstalledFixtureReadiness fixture, AccountJwtJwksApiBinding api) {
    return fixture.ownReceiver(api);
  }

  @Bean
  BindableService accountInstalledReadinessDeliveryReceiver(
      AccountInstalledFixtureReadiness fixture) {
    return fixture.deliveryReceiver();
  }

  @Bean
  BindableService accountInstalledReadinessOwnerReceiver(
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      AccountJwtReadinessProbeService probes,
      AccountJwtValidatorInventorySource inventory,
      AccountJwtJwksTrustedSource jwks,
      AccountJwtSignerMaterializerTrustBinding materializer,
      AccountJwtJwksApiBinding api) {
    return AccountFixtureGameSessionReadinessClient.explicitOwnerRegistration(
        namespace, probes, inventory, jwks, materializer, api);
  }

  @Bean(destroyMethod = "shutdownNow")
  ScheduledExecutorService accountInstalledReadinessPlanSchedule(
      AccountInstalledFixtureReadiness fixture) {
    var executor =
        Executors.newSingleThreadScheduledExecutor(task -> {
          var thread = new Thread(task, "account-installed-signer-readiness");
          thread.setDaemon(true);
          return thread;
        });
    executor.scheduleWithFixedDelay(fixture::maintainPlan, 10, 5, TimeUnit.SECONDS);
    return executor;
  }
}
