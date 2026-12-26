package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.config.AccountJwtSignerMaterializerTrustBinding;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountInitialTenantBillingOwnerRepository;
import net.firedevops.firemud.accountservice.repository.AccountJwtSignerDesiredStateRepository;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionBirthRepository;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.AccountTenantCreationBootstrapOperationRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/** The signer, terms and database owners are mocks: this proves startup, not signing. */
class OrdinaryFirstWalkAccountConfigurationTest {
  private static final int[] PORTS = {
    FirstWalkPorts.ACCOUNT_DRAFT_ORDER,
    FirstWalkPorts.ACCOUNT_PUBLICATION,
    FirstWalkPorts.ACCOUNT_LAUNCH_PROTECTION,
    FirstWalkPorts.ACCOUNT_TENANT_AUTHORIZATION,
    FirstWalkPorts.ACCOUNT_OPERATOR_CUSTODY,
    FirstWalkPorts.ACCOUNT_OPERATOR
  };
  private static final List<Class<?>> ORDINARY_BEANS =
      List.of(
          DSLContext.class,
          AccountServiceImpl.class,
          AccountRepository.class,
          AccountAuthoritySourceEvidenceRepository.class,
          AccountAuthorityGenerationRepository.class,
          AccountAuthorityOutboxRepository.class,
          AccountPlatformRestrictionBirthRepository.class,
          FreshTenantIdentityAssociationRepository.class,
          AccountTenantCreationBootstrapOperationRepository.class,
          AccountTenantCreationBootstrapService.class,
          AccountInitialTenantBillingOwnerRepository.class,
          AccountAuditOutboxRepository.class,
          AccountDemoTenantEntitlementRepository.class,
          DataSource.class,
          AccountJwtSignerDesiredStateRepository.class,
          AccountJwtSignerMaterializerTrustBinding.class,
          AccountStartSessionOperatorAuthorizationService.class);
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final AtomicBoolean active = new AtomicBoolean();

  @BeforeEach
  void install() throws Exception {
    install = AccountFirstWalkTestInstall.create(directory);
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner());
  }

  @Test
  void opensNoListenerUntilTheSignerIsActiveThenReleasesEverything() {
    runner()
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          var health = context.getBean("firstWalkHealthIndicator", HealthIndicator.class);
          Thread.sleep(1500);
          assertThat(listening()).isEmpty();
          assertThat(Objects.requireNonNull(health.health()).getStatus()).isEqualTo(Status.DOWN);

          active.set(true);
          var deadline = System.nanoTime() + 20_000_000_000L;
          while (Objects.requireNonNull(health.health()).getStatus() != Status.UP
              && System.nanoTime() < deadline) {
            Thread.sleep(100);
          }
          assertThat(Objects.requireNonNull(health.health()).getStatus()).isEqualTo(Status.UP);
          assertThat(listening()).containsExactlyInAnyOrder(boxed());

          active.set(false);
          assertThat(Objects.requireNonNull(health.health()).getStatus()).isEqualTo(Status.DOWN);
        });
    assertThat(listening()).isEmpty();
  }

  @Test
  void refusesEveryOtherEnvironment() {
    active.set(true);
    var runner = runner();
    FirstWalkStartupContract.refusals(runner, install, PORTS);
    FirstWalkStartupContract.refusesWithout(
        runner, install, "pod-ip", "mount-root", "coordination-binding-id");
    FirstWalkStartupContract.refuses(
        runner,
        install,
        "checkout as well",
        new String[] {"firemud.account.checkout-receiving.enabled=true"},
        PORTS);
  }

  @Test
  void namesEverySwitchThatIsOff() {
    for (var name : OrdinaryFirstWalkAccountConfiguration.SWITCHES) {
      runner()
          .withPropertyValues(install.properties())
          .withPropertyValues(name + "=false")
          .run(context ->
              assertThat(context.getStartupFailure())
                  .rootCause()
                  .hasMessage(
                      "First walk refuses to start: these Account switches are off: " + name));
    }
  }

  @Test
  void refusesAMalformedOrMissingKeyWithoutQuotingIt() throws Exception {
    install.write("start-session-fingerprint/key", "ZZ".repeat(32));
    refusesWith("start-session-fingerprint/key is not 64 lower-case hex characters");
    Files.delete(install.root().resolve("start-session-fingerprint/key"));
    refusesWith("start-session-fingerprint/key is missing");
  }

  private void refusesWith(String reason) {
    runner()
        .withPropertyValues(install.properties())
        .run(context ->
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining(reason));
    assertThat(listening()).isEmpty();
  }

  private ApplicationContextRunner runner() {
    var runner = FirstWalkStartupContract.runner();
    for (var type : ORDINARY_BEANS) runner = withMock(runner, type);
    var signer = mock(AccountFirstWalkSigner.class);
    when(signer.active()).thenAnswer(ignored -> active.get());
    var limits = mock(AccountFirstWalkCredentialAbuse.class);
    runner =
        runner
            .withBean(PlatformTransactionManager.class, NoDatabaseTransactions::new)
            .withBean(
                "firstWalkCreatorTerms",
                AccountDevCreatorTermsInstallation.class,
                OrdinaryFirstWalkAccountConfigurationTest::installedTerms)
            .withBean("firstWalkSigner", AccountFirstWalkSigner.class, () -> signer)
            .withBean("firstWalkSignInLimits", AccountFirstWalkCredentialAbuse.class, () -> limits)
            .withBean(
                "firstWalkCredentialAbuse",
                AccountCredentialAbuseService.class,
                () -> mock(AccountCredentialAbuseService.class));
    // The protected JWKS graph needs a cluster; its own tests cover it. On a new installation it
    // has nothing to pin yet, which must not stop Account from starting.
    return runner
        .withBean(
            "accountPublicJwksApiBinding",
            AccountJwtJwksApiBinding.class,
            () -> mock(AccountJwtJwksApiBinding.class))
        .withBean(
            "accountPublicJwksClient",
            AccountJwtJwksConfigMapClient.class,
            () -> mock(AccountJwtJwksConfigMapClient.class))
        .withBean(
            "accountPublicTrustedJwks",
            AccountJwtJwksTrustedSource.class,
            OrdinaryFirstWalkAccountConfigurationTest::nothingPublishedYet)
        .withAllowBeanDefinitionOverriding(true)
        .withUserConfiguration(OrdinaryFirstWalkAccountConfiguration.class);
  }

  /** Marks a transaction as active, as the owners check, without a database behind it. */
  private static final class NoDatabaseTransactions extends AbstractPlatformTransactionManager {
    @Override
    protected Object doGetTransaction() {
      return this;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {}

    @Override
    protected void doCommit(DefaultTransactionStatus status) {}

    @Override
    protected void doRollback(DefaultTransactionStatus status) {}
  }

  private static AccountDevCreatorTermsInstallation installedTerms() {
    var terms = mock(AccountHostedTermsService.class);
    var installation = mock(AccountDevCreatorTermsInstallation.class);
    when(installation.hostedTerms()).thenReturn(terms);
    return installation;
  }

  private static AccountJwtJwksTrustedSource nothingPublishedYet() {
    var source = mock(AccountJwtJwksTrustedSource.class);
    when(source.sourceIdentity()).thenThrow(new IllegalStateException("nothing published"));
    return source;
  }

  private static <T> ApplicationContextRunner withMock(
      ApplicationContextRunner runner, Class<T> type) {
    return runner.withBean(type, () -> mock(type));
  }

  private static Integer[] boxed() {
    return java.util.Arrays.stream(PORTS).boxed().toArray(Integer[]::new);
  }

  private static List<Integer> listening() {
    var found = new ArrayList<Integer>();
    for (var port : PORTS) {
      try (var socket = new Socket()) {
        socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
        found.add(port);
      } catch (java.io.IOException closed) {
        // Not listening.
      }
    }
    return found;
  }
}
