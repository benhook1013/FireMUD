package net.firedevops.firemud.accountservice.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import net.firedevops.firemud.accountservice.AccountServiceApplication;
import net.firedevops.firemud.accountservice.config.AccountJwtJwksApiBinding;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The real Account application with the switch on. The owners that no production code supplies yet
 * are mocks, so this proves the wiring of everything else, never signing or sign-in.
 */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SuppressWarnings("resource")
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = AccountServiceApplication.class,
    properties = {
      "spring.config.import=classpath:account-main-application.yml",
      "spring.grpc.server.port=0",
      "firemud.mail.verification-url=https://account.test/verify-email?token=%s"
    })
@Import(OrdinaryFirstWalkApplicationIntegrationTest.ActiveSigner.class)
class OrdinaryFirstWalkApplicationIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) throws Exception {
    PostgresBackedServiceTestSupport.registerPostgresService(registry, postgres, "account_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
    var install =
        FirstWalkTestInstall.create(Files.createTempDirectory("first-walk"), "account-service")
            .accountSigner("playable-dev-test")
            .set("firemud.first-walk.coordination-binding-id", "test-only-binding");
    install.write("account-coordination/username", "account_coord_app");
    install.write("account-coordination/password", "test-only-password");
    install.write(
        "account-coordination/ca.crt", Files.readString(Path.of(install.tls().getCaCert())));
    Files.createDirectories(install.root().resolve("control-ui-keyring"));
    install.register(registry::add);
  }

  @MockitoBean private AccountControlUiSignerOwner controlUiSigner;
  @MockitoBean private AccountHostedTermsService terms;
  @MockitoBean private AccountCredentialAbuseService abuse;
  @MockitoBean private AccountTenantCreationAdmissionCoordinationQualification qualification;
  @MockitoBean private AccountStartSessionOperatorAuthorizationService startSession;

  @MockitoBean(name = "accountPublicJwksApiBinding")
  private AccountJwtJwksApiBinding jwksApi;

  @MockitoBean(name = "accountPublicJwksClient")
  private AccountJwtJwksConfigMapClient jwksClient;

  @MockitoBean(name = "accountPublicTrustedJwks")
  private AccountJwtJwksTrustedSource jwks;

  @Autowired private AccountFirstWalkServing serving;

  @Test
  void theWholeServiceStartsAndServesOnceItsSignerIsActive() throws Exception {
    var deadline = System.nanoTime() + 20_000_000_000L;
    while (!serving.ready() && System.nanoTime() < deadline) Thread.sleep(100);
    assertThat(serving.ready()).isTrue();
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class ActiveSigner {
    @Bean
    AccountOrdinarySignerStarter testSigner() {
      return material ->
          new AccountOrdinarySignerStarter.Handle() {
            @Override
            public boolean active() {
              return true;
            }

            @Override
            public void close() {
              // Nothing was started.
            }
          };
    }
  }
}
