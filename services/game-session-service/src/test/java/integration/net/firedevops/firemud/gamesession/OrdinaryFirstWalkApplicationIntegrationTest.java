package net.firedevops.firemud.gamesession;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.test.FiremudAuthTestProperties;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** The real application, its own database and its ordinary mTLS server, with the switch on. */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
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
}
