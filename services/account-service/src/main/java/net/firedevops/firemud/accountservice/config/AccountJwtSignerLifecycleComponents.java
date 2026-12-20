package net.firedevops.firemud.accountservice.config;

import java.time.Clock;
import net.firedevops.firemud.accountservice.repository.AccountJwtJwksPublicationRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtReadinessProbeRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureReadiness;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksConfigMapClient;
import net.firedevops.firemud.accountservice.service.session.AccountJwtJwksPrepublicationService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtReadinessProbeService;
import net.firedevops.firemud.accountservice.service.session.AccountJwtSignerBootstrapCoordinator;
import net.firedevops.firemud.accountservice.service.session.AccountJwtValidatorInventorySource;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Protected signer lifecycle owners shared by explicitly selected callers. */
@Import(AccountProtectedJwksSourceConfiguration.class)
class AccountJwtSignerLifecycleComponents {
  @Bean
  AccountJwtJwksPrepublicationService accountJwtPrepublication(
      AccountJwtSignerDesiredStateRepository desiredState,
      AccountJwtJwksPublicationRepository publications,
      AccountJwtSignerMaterializerTrustBinding materializerTrust,
      AccountJwtJwksConfigMapClient configMaps,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new AccountJwtJwksPrepublicationService(
        desiredState, publications, materializerTrust, configMaps, transactions);
  }

  @Bean
  AccountJwtValidatorInventorySource accountJwtValidatorInventory(
      AccountJwtJwksApiBinding api, Environment environment) {
    return new AccountJwtValidatorInventorySource(
        api,
        new AccountJwtValidatorInventoryBinding(
            true, AccountJwtValidatorInventoryBinding.PROTECTED_BINDING_PATH.toString()),
        Clock.systemUTC(),
        installedSignerInventory(environment));
  }

  static boolean installedSignerInventory(Environment environment) {
    boolean installedSigner =
        environment.acceptsProfiles(Profiles.of(AccountInstalledFixtureReadiness.PROFILE))
            && environment.getProperty(
                AccountInstalledFixtureReadiness.ENABLED, Boolean.class, false)
            && environment.getProperty(
                "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", Boolean.class, false)
            && !PreV1GateWaivers.from(environment).enabled();
    if (installedSigner) {
      CommonSecurityAutoConfiguration.requireInstalledAccountSignerFixture(environment);
    }
    return installedSigner;
  }

  @Bean
  AccountJwtReadinessProbeService accountJwtReadinessProbes(
      AccountJwtReadinessProbeRepository readiness,
      AccountJwtValidatorInventorySource inventory,
      @Qualifier("transactionManager") PlatformTransactionManager transactions) {
    return new AccountJwtReadinessProbeService(
        readiness, new TransactionTemplate(transactions), Clock.systemUTC(), inventory);
  }

  @Bean
  AccountJwtSignerBootstrapCoordinator accountJwtSignerBootstrapCoordinator(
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
