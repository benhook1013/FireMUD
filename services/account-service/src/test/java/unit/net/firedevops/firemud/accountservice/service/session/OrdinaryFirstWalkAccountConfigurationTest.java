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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountDemoTenantEntitlementRepository;
import net.firedevops.firemud.accountservice.repository.AccountInitialTenantBillingOwnerRepository;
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

/** The signer, terms, sign-in and database owners are mocks: this proves startup, not signing. */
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
          PlatformTransactionManager.class,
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
          AccountDemoTenantEntitlementRepository.class);
  private static final List<Class<?>> EXTERNAL_OWNERS =
      List.of(
          AccountControlUiSignerOwner.class,
          AccountDevCreatorTermsInstallation.class,
          AccountCredentialAbuseService.class,
          AccountTenantCreationAdmissionCoordinationQualification.class,
          AccountStartSessionOperatorAuthorizationService.class);

  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final AtomicBoolean active = new AtomicBoolean();
  private final AtomicBoolean signerClosed = new AtomicBoolean();
  private final AtomicReference<LoadedSignerMaterial> started = new AtomicReference<>();

  @BeforeEach
  void install() throws Exception {
    install =
        FirstWalkTestInstall.create(directory, OrdinaryFirstWalkAccountConfiguration.SERVICE)
            .accountSigner("playable-dev-test")
            .set("firemud.first-walk.coordination-binding-id", "test-only-binding");
    install.write("account-coordination/username", "account_coord_app");
    install.write("account-coordination/password", "test-only-password");
    install.write(
        "account-coordination/ca.crt", Files.readString(Path.of(install.tls().getCaCert())));
    Files.createDirectories(install.root().resolve("control-ui-keyring"));
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner(EXTERNAL_OWNERS, true));
  }

  @Test
  void opensNoListenerUntilTheSignerIsActiveThenReleasesEverything() {
    runner(EXTERNAL_OWNERS, true)
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(started.get().kid()).isEqualTo("playable-dev-test");
          var health = context.getBean("firstWalkHealthIndicator", HealthIndicator.class);
          Thread.sleep(1500);
          assertThat(listening()).isEmpty();
          assertThat(health.health().getStatus()).isEqualTo(Status.DOWN);

          active.set(true);
          var deadline = System.nanoTime() + 20_000_000_000L;
          while (health.health().getStatus() != Status.UP && System.nanoTime() < deadline) {
            Thread.sleep(100);
          }
          assertThat(listening()).containsExactlyInAnyOrder(boxed());

          active.set(false);
          assertThat(health.health().getStatus()).isEqualTo(Status.DOWN);
        });
    assertThat(signerClosed).isTrue();
    assertThat(listening()).isEmpty();
  }

  @Test
  void refusesEveryOtherEnvironment() {
    active.set(true);
    var runner = runner(EXTERNAL_OWNERS, true);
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
  void namesEveryOwnerThatNobodySupplies() {
    runner(List.of(), false)
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .hasMessageContaining("the ordinary Account signer")
              .hasMessageContaining("the committed Control UI signer")
              .hasMessageContaining("the installed creator terms")
              .hasMessageContaining("the credential abuse policy")
              .hasMessageContaining("Coordination qualification")
              .hasMessageContaining("StartSession operator authorization");
        });
  }

  @Test
  void refusesASignerWhoseHalvesDoNotMatchWithoutQuotingIt() throws Exception {
    var privateKey = Files.readString(install.root().resolve("account-signer/private.pem"));
    install.accountSigner("playable-dev-test");
    install.write("account-signer/private.pem", privateKey);
    active.set(true);
    runner(EXTERNAL_OWNERS, true)
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasFailed();
          assertThat(context.getStartupFailure())
              .rootCause()
              .hasMessage(
                  "First walk refuses to start: account-signer is not one mounted RSA signer");
        });
    assertThat(started.get()).isNull();
    assertThat(listening()).isEmpty();
  }

  private ApplicationContextRunner runner(List<Class<?>> owners, boolean signer) {
    var runner = FirstWalkStartupContract.runner();
    for (var type : ORDINARY_BEANS) runner = withMock(runner, type);
    for (var type : owners) {
      runner =
          type == AccountDevCreatorTermsInstallation.class
              ? runner.withBean(
                  AccountDevCreatorTermsInstallation.class,
                  OrdinaryFirstWalkAccountConfigurationTest::installedTerms)
              : withMock(runner, type);
    }
    if (signer) {
      runner =
          runner.withBean(
              AccountOrdinarySignerStarter.class,
              () ->
                  material -> {
                    started.set(material);
                    return new AccountOrdinarySignerStarter.Handle() {
                      @Override
                      public boolean active() {
                        return active.get();
                      }

                      @Override
                      public void close() {
                        signerClosed.set(true);
                      }
                    };
                  });
    }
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
