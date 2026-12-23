package net.firedevops.firemud.accountservice.config;

import java.io.IOException;
import java.nio.file.Path;
import net.firedevops.firemud.accountservice.client.GameDesignFreshTenantIdentityClient;
import net.firedevops.firemud.accountservice.data.RunOwnedFixtureDemoTenantEnrollmentDriver;
import net.firedevops.firemud.accountservice.data.RunOwnedFixtureDemoTenantEnrollmentDriver.InstalledRefusalBudget;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.FreshTenantIdentityEnrollmentService;
import net.firedevops.firemud.accountservice.service.session.AccountInstalledFixtureScope;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Enrolls the run-owned fixture tenant and its demo entitlement into Account. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    name = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
    havingValue = "true")
public class RunOwnedFixtureDemoTenantConfiguration {

  @Bean(destroyMethod = "close")
  GameDesignFreshTenantIdentityClient runOwnedFixtureGameDesignTenantIdentityClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      @Value("${firemud.grpc.workload-namespace:}") String namespace)
      throws IOException {
    var client = new GameDesignFreshTenantIdentityClient(endpoints, tls, channels, namespace);
    client.init();
    return client;
  }

  @Bean
  RunOwnedFixtureDemoTenantEnrollmentDriver runOwnedFixtureDemoTenantEnrollmentDriver(
      GameDesignFreshTenantIdentityClient gameDesign,
      FreshTenantIdentityAssociationRepository fresh,
      AccountAuthorityGenerationRepository generations,
      AccountDemoTenantEntitlementRepository demos,
      DSLContext dsl,
      Environment environment,
      ObjectProvider<AccountInstalledFixtureScope> installedFixture,
      @Qualifier("transactionManager") PlatformTransactionManager transactions,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH:}") String capabilityPath,
      @Value("${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH:}") String receiptPath,
      @Value("${FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_SHA256:}") String capabilitySha256,
      @Value("${FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_BIRTH_ENABLED:false}")
          boolean installedCapacityBirth,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_SMOKE_RUN_ID:}") String runId,
      @Value("${FIREMUD_SMOKE_COMPOSE_PROJECT_NAME:}") String composeProjectName) {
    boolean preV1Waivers = PreV1GateWaivers.from(environment).enabled();
    AccountInstalledFixtureScope installedScope = null;
    InstalledRefusalBudget installedBudget = null;
    if (installedCapacityBirth) {
      installedScope = installedFixture.getIfAvailable();
      if (installedScope == null
          || preV1Waivers
          || !"dev".equals(namespace)
          || !runId.matches("firemud-play-[a-f0-9]{8}")
          || !runId.equals(composeProjectName)
          || !capabilitySha256.matches("[a-f0-9]{64}")) {
        throw new IllegalStateException(
            "Installed Account capacity birth requires an exact dev run");
      }
      installedBudget =
          new InstalledRefusalBudget(
              environment.getRequiredProperty(
                  "FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_MAX_REFUSALS", Integer.class),
              environment.getRequiredProperty(
                  "FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_REQUIRED_HEADROOM", Integer.class));
    }
    var importTransaction = new TransactionTemplate(transactions);
    importTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    importTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    return new RunOwnedFixtureDemoTenantEnrollmentDriver(
        new FreshTenantIdentityEnrollmentService(gameDesign, fresh, generations, importTransaction),
        demos,
        dsl,
        preV1Waivers,
        installedScope,
        capabilitySha256,
        Path.of(capabilityPath),
        Path.of(receiptPath),
        runId,
        composeProjectName,
        installedBudget);
  }
}
