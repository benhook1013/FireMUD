package net.firedevops.firemud.gamedesign;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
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
    classes = GameDesignServiceApplication.class,
    properties = {
      "spring.grpc.server.port=0",
      FiremudAuthTestProperties.JWT_SECRET,
      FiremudAuthTestProperties.JWT_EXPIRATION,
      "asset.store.endpoint=http://localhost:9000",
      "asset.store.bucket=test-bucket",
      "asset.store.region=us-east-1",
      "asset.store.access-key=test-access-key",
      "asset.store.secret-key=test-secret-key"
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
        registry, postgres, "game_design_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
    var install =
        FirstWalkTestInstall.create(Files.createTempDirectory("first-walk"), "game-design-service")
            .set("firemud.first-walk.public-asset-origin", "https://assets.example.test/assets");
    install.register(registry::add);
  }

  @Autowired private FirstWalkListeners listeners;

  @Test
  void theWholeServiceStartsWithItsPrivateListeners() {
    assertThat(listeners.running()).isTrue();
    assertThat(listeners.ports())
        .containsExactlyInAnyOrder(
            FirstWalkPorts.GAME_DESIGN_TENANT_CREATION,
            FirstWalkPorts.GAME_DESIGN_INITIAL_DRAFT,
            FirstWalkPorts.GAME_DESIGN_SOURCE_DELIVERY,
            FirstWalkPorts.GAME_DESIGN_SOURCE_READ,
            FirstWalkPorts.GAME_DESIGN_REVIEWED_DRAFT,
            FirstWalkPorts.GAME_DESIGN_PUBLICATION,
            FirstWalkPorts.GAME_DESIGN_LAUNCH_READ);
  }
}
