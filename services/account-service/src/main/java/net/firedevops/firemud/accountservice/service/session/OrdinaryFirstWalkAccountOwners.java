package net.firedevops.firemud.accountservice.service.session;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import net.firedevops.firemud.account.v1.AccountGameplayAdmissionLeaseServiceGrpc;
import net.firedevops.firemud.account.v1.AccountIssuerAuthoritySourceServiceGrpc;
import net.firedevops.firemud.account.v1.AccountPlayerAdmissionEntitlementReadServiceGrpc;
import net.firedevops.firemud.account.v1.AccountServiceGrpc;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountPlayerSignInLimits;
import net.firedevops.firemud.accountservice.service.session.AccountOperatorAuthorizationFingerprintKeyring.KeyMaterial;
import net.firedevops.firemud.accountservice.service.session.AccountOperatorAuthorizationFingerprintKeyring.OwnerKeySource;
import net.firedevops.firemud.accountservice.service.session.AccountOperatorAuthorizationFingerprintKeyring.Snapshot;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.security.WorkloadGrpcMethods;
import org.jooq.DSLContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * The owners that decide who may sign, accept terms and sign in, from this installation's own
 * mounts. Default off, and only for {@code playable-dev}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = FirstWalkWorkload.ENABLED, havingValue = "true")
class OrdinaryFirstWalkAccountOwners {
  private static final int BINDING_BYTES = 4 * 1024;

  /** The key the materializer delivers, never one that existed before Account asked for it. */
  @Bean
  @SuppressFBWarnings(
      value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
      justification = "The signer and JWKS mounts are fixed; configuration cannot redirect them.")
  AccountControlUiSignerOwner firstWalkControlUiSigner(
      FirstWalkWorkload workload,
      AccountJwtSignerDesiredStateRepository signers,
      AccountJwtSignerMaterializerTrustBinding trust,
      AccountJwtJwksApiBinding api) {
    return new AccountControlUiSignerOwner(
        signers,
        trust,
        api,
        Path.of("/var/run/secrets/firemud/jwt"),
        Path.of("/var/run/secrets/firemud/jwks"));
  }

  @Bean
  @DependsOnDatabaseInitialization
  AccountFirstWalkSigner firstWalkSigner(
      AccountControlUiSignerOwner firstWalkControlUiSigner,
      PlatformTransactionManager transactions) {
    var signer = new AccountFirstWalkSigner(firstWalkControlUiSigner, transactions);
    // A restart with a missing or different key must stop here, not wait for ever.
    signer.active();
    return signer;
  }

  @Bean
  @DependsOnDatabaseInitialization
  AccountDevCreatorTermsInstallation firstWalkCreatorTerms(
      FirstWalkWorkload workload,
      AccountJwtJwksApiBinding api,
      DSLContext dsl,
      FreshTenantIdentityAssociationRepository identities,
      AccountTenantCreationBootstrapOperationRepository bootstrapOperations,
      PlatformTransactionManager transactions) {
    var installation =
        new AccountDevCreatorTermsInstallation(
            true,
            FirstWalkWorkload.NAMESPACE,
            AccountFirstWalkCreatorTerms.terms(workload),
            dsl,
            new IndividualCreatorPartyRepository(dsl, identities, bootstrapOperations),
            AccountFirstWalkCreatorTerms.environment(workload, api),
            transactions);
    installation.install();
    return installation;
  }

  @Bean
  AccountHostedTermsService firstWalkHostedTerms(
      AccountDevCreatorTermsInstallation firstWalkCreatorTerms) {
    return firstWalkCreatorTerms.hostedTerms();
  }

  @Bean(destroyMethod = "close")
  AccountFirstWalkCredentialAbuse firstWalkSignInLimits(FirstWalkWorkload workload) {
    return new AccountFirstWalkCredentialAbuse(
        AccountFirstWalkCoordination.openCache(workload),
        AccountFirstWalkMounts.key(workload, "account-abuse-hmac"),
        Clock.systemUTC());
  }

  @Bean
  @DependsOnDatabaseInitialization
  AccountCredentialAbuseService firstWalkCredentialAbuse(
      AccountFirstWalkCredentialAbuse firstWalkSignInLimits,
      DSLContext dsl,
      PlatformTransactionManager transactions) {
    return firstWalkSignInLimits.install(dsl, transactions);
  }

  @Bean
  AccountPlayerSignInLimits.Attempts firstWalkPlayerSignInAttempts(
      AccountFirstWalkCredentialAbuse firstWalkSignInLimits) {
    return firstWalkSignInLimits.players();
  }

  @Bean
  AccountTenantCreationAdmissionCoordinationQualification firstWalkCoordinationQualification(
      FirstWalkWorkload workload,
      DataSource database,
      LettuceAccountCoordinationPinnedConnectionProvider firstWalkCoordinationConnections) {
    return new AccountFirstWalkCoordinationQualification(
        database,
        firstWalkCoordinationConnections,
        () -> workload.file("coordination-binding", "binding.json", BINDING_BYTES),
        workload.setting("coordination-binding-id"));
  }

  /** Receivers the first walk needs on 6565; each handler authenticates its calling workload. */
  @Bean
  WorkloadGrpcMethods firstWalkWorkloadMethods() {
    var methods =
        new HashSet<>(
            WorkloadGrpcMethods.ofServices(
                    AccountGameplayAdmissionLeaseServiceGrpc.getServiceDescriptor(),
                    AccountIssuerAuthoritySourceServiceGrpc.getServiceDescriptor(),
                    AccountPlayerAdmissionEntitlementReadServiceGrpc.getServiceDescriptor())
                .fullMethodNames());
    // AccountService also has player methods, so only the ones for Game Session are named.
    methods.add(AccountServiceGrpc.getRetireInitialGameplayLoginMethod().getFullMethodName());
    methods.add(AccountServiceGrpc.getCommitTenantCapacityAdmissionMethod().getFullMethodName());
    methods.add(
        AccountServiceGrpc.getReadTenantCapacityAdmissionOutcomeMethod().getFullMethodName());
    methods.add(
        AccountServiceGrpc.getReadTenantCapacityAdmissionReservationMethod().getFullMethodName());
    methods.add(AccountServiceGrpc.getRetireFinalizedTenantCapacityMethod().getFullMethodName());
    return new WorkloadGrpcMethods(methods);
  }

  /** Reads the mounted key afresh each time, so withdrawing it takes effect at once. */
  @Bean
  OwnerKeySource firstWalkStartSessionFingerprintKey(FirstWalkWorkload workload) {
    OwnerKeySource source =
        () -> {
          var key = AccountFirstWalkMounts.key(workload, "start-session-fingerprint");
          try {
            return new Snapshot(
                new KeyMaterial(
                    AccountFirstWalkMounts.keyId(key), new SecretKeySpec(key, "HmacSHA256")),
                List.of());
          } finally {
            Arrays.fill(key, (byte) 0);
          }
        };
    source.readCurrent();
    return source;
  }
}
