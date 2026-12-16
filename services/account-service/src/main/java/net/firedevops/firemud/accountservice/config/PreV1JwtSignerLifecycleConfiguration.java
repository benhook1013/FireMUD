package net.firedevops.firemud.accountservice.config;

import java.time.Clock;
import net.firedevops.firemud.accountservice.repository.AccountJwtJwksPublicationRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksConfigMapClient;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksPrepublicationService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessProbeService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtSignerBootstrapCoordinator;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pre-v1 composition (ADR 0185) of Account's interim JWT signer lifecycle for Compose smoke.
 *
 * <p>Nothing in production composes the bootstrap coordinator, validator inventory or readiness
 * probe service yet. Under the pre-v1 gate waiver this wires them against the Compose stand-ins and
 * never schedules fixture-authored readiness. Installed qualification owns genuine per-Pod
 * invocation and promotion proof.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = PreV1GateWaivers.PROPERTY, havingValue = "true")
@ConditionalOnProperty(
    prefix = "firemud.account.jwt-signer.materialization",
    name = "enabled",
    havingValue = "true")
@Import(AccountProtectedJwksSourceConfiguration.class)
public class PreV1JwtSignerLifecycleConfiguration {
  @Bean
  AccountJwtJwksPrepublicationService preV1JwtPrepublication(
      AccountJwtSignerDesiredStateRepository desiredState,
      AccountJwtJwksPublicationRepository publications,
      AccountJwtSignerMaterializerTrustBinding materializerTrust,
      AccountJwtJwksConfigMapClient configMaps,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new AccountJwtJwksPrepublicationService(
        desiredState, publications, materializerTrust, configMaps, transactions);
  }

  @Bean
  AccountJwtValidatorInventorySource preV1JwtValidatorInventory(AccountJwtJwksApiBinding api) {
    return new AccountJwtValidatorInventorySource(
        api,
        new AccountJwtValidatorInventoryBinding(
            true, AccountJwtValidatorInventoryBinding.PROTECTED_BINDING_PATH.toString()),
        Clock.systemUTC());
  }

  @Bean
  AccountJwtReadinessProbeService preV1JwtReadinessProbes(
      AccountJwtReadinessProbeRepository readiness,
      AccountJwtValidatorInventorySource inventory,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new AccountJwtReadinessProbeService(
        readiness, new TransactionTemplate(transactions), Clock.systemUTC(), inventory);
  }

  @Bean
  AccountJwtSignerBootstrapCoordinator preV1JwtSignerBootstrapCoordinator(
      AccountJwtSignerMaterializerTrustBinding materializerTrust,
      AccountJwtJwksConfigMapClient configMaps,
      AccountJwtSignerDesiredStateRepository desiredState,
      AccountJwtJwksPrepublicationService prepublication,
      AccountJwtReadinessProbeRepository readiness,
      ObjectProvider<AccountJwtValidatorInventorySource> inventory,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new AccountJwtSignerBootstrapCoordinator(
        materializerTrust,
        configMaps,
        desiredState,
        prepublication,
        readiness,
        inventory,
        new TransactionTemplate(transactions));
  }

}
