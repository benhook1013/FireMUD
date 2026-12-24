package net.firedevops.firemud.gamesession;

import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.BindableService;
import java.nio.file.Files;
import java.nio.file.Path;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayCommandOwner;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupSweep;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import net.firedevops.firemud.test.FiremudAuthTestProperties;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.annotation.DirtiesContext.ClassMode;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The real application, its own database and its ordinary mTLS server, with the switch on. */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext(classMode = ClassMode.AFTER_EACH_TEST_METHOD)
@SuppressWarnings("resource")
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = GameSessionServiceApplication.class,
    properties = {
      "spring.grpc.server.port=0",
      FiremudAuthTestProperties.JWT_SECRET,
      FiremudAuthTestProperties.JWT_EXPIRATION,
      "spring.application.name=game-session-service"
    })
class OrdinaryFirstWalkApplicationIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) throws Exception {
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "game_session_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
    var install =
        FirstWalkTestInstall.create(
            Files.createTempDirectory("first-walk"), "game-session-service");
    install.write("game-session-coordination/username", "gamesession_coord_app");
    install.write("game-session-coordination/password", "test-only-password");
    install.write(
        "game-session-coordination/ca.crt", Files.readString(Path.of(install.tls().getCaCert())));
    Files.createDirectories(install.root().resolve("issuer-observer"));
    install.register(registry::add);
  }

  @Autowired private FirstWalkListeners listeners;

  @Test
  void theWholeServiceStartsWithItsPrivateListeners() {
    assertThat(listeners.running()).isTrue();
    assertThat(listeners.ports())
        .containsExactlyInAnyOrder(
            FirstWalkPorts.GAME_SESSION_LAUNCH_READ,
            FirstWalkPorts.GAME_SESSION_MOVEMENT_DISPATCH,
            FirstWalkPorts.GAME_SESSION_OPERATOR,
            FirstWalkPorts.GAME_SESSION_ROSTER_READ,
            FirstWalkPorts.GAME_SESSION_ASSIGNMENT_SOURCE,
            FirstWalkPorts.GAME_SESSION_ASSIGNMENT_OPERATOR);
  }

  /**
   * Nested so that the two applications never hold the fixed private ports together. The same real
   * application with LOGIN, PLAY and MOVE switched on. Only Account's public keys are controlled:
   * Game Session reads them while it starts, and no Account runs here.
   */
  @Nested
  @TestPropertySource(
      properties = {
        "firemud.game-session.ordinary-first-walk-admission.enabled=true",
        "firemud.game-session.authenticated-gameplay.enabled=true",
        "firemud.game-session.admitted-teardown.enabled=true",
        "firemud.game-session.account-public-jwks.enabled=true",
        "firemud.game-session.account-public-jwks.maximum-cache-age-millis=60000",
        "firemud.canonical-gameplay-roster-owner-read.enabled=true",
        "firemud.canonical-game-instance-launch-association-owner-read.enabled=true",
        "firemud.first-walk.coordination-binding-id="
            + "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "firemud.services.account-service=account-service.playable-dev.svc.cluster.local:6565",
        "firemud.services.game-logic-service=game-logic-service.playable-dev.svc.cluster.local:6565"
      })
  class WithPlaySwitchedOn {
    @MockitoBean private AccountPublicJwksCache accountKeys;
    @Autowired private ApplicationContext context;

    @Test
    void composesOneOwnerForEachStepAndAccountsThreeReads() {
      for (var owner :
          new Class<?>[] {
            InitialGameplayLoginOwner.class,
            InitialGameplayLoginCleanupSweep.class,
            DirectTextAuthenticatedLobbyOwner.class,
            OrdinaryGameplayAdmissionOwner.class,
            OrdinaryGameplayCommandOwner.class,
            AdmittedGameplayTeardown.class
          }) {
        assertThat(context.getBeanNamesForType(owner)).as(owner.getSimpleName()).hasSize(1);
      }
      var services =
          context.getBeansOfType(BindableService.class).values().stream()
              .map(service -> service.bindService().getServiceDescriptor().getName())
              .toList();
      for (var read :
          new String[] {
            "CanonicalGameplayAdmissionDecisionReadService",
            "OriginalNewCapacityExecutionReadService",
            "OriginalNewFinalAdmissionReadService"
          }) {
        assertThat(services).filteredOn(name -> name.endsWith(read)).as(read).hasSize(1);
      }
    }
  }
}
