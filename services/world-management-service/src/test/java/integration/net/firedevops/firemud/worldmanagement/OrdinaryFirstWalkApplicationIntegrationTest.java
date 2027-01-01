package net.firedevops.firemud.worldmanagement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.test.FiremudAuthTestProperties;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.test.PostgresBackedServiceTestSupport;
import net.firedevops.firemud.test.TestContainerImages;
import net.firedevops.firemud.worldmanagement.v1.CanonicalPlayerMovementServiceGrpc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
    classes = WorldManagementServiceApplication.class,
    properties = {
      "spring.grpc.server.port=0",
      "firemud.world.installed-movement.enabled=true",
      FiremudAuthTestProperties.JWT_SECRET,
      FiremudAuthTestProperties.JWT_EXPIRATION
    })
class OrdinaryFirstWalkApplicationIntegrationTest {
  @Container
  static PostgreSQLContainer<?> postgres =
      new PostgreSQLContainer<>(TestContainerImages.postgres());

  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(6379);

  private static FirstWalkTestInstall install;

  @DynamicPropertySource
  static void configure(DynamicPropertyRegistry registry) throws Exception {
    PostgresBackedServiceTestSupport.registerPostgresService(
        registry, postgres, "world_management_service");
    PostgresBackedServiceTestSupport.registerRedisService(registry, redis);
    install =
        FirstWalkTestInstall.create(
                Files.createTempDirectory("first-walk"),
                "world-management-service",
                "game-session-service")
            .set("firemud.first-walk.world-deployment-uid", "77777777-7777-4777-8777-777777777777")
            .set("firemud.first-walk.world-image", "firemud/world@sha256:" + "c".repeat(64));
    install.register(registry::add);
  }

  @Autowired private FirstWalkListeners listeners;

  @Test
  void theWholeServiceStartsWithItsPrivateListeners() {
    assertThat(listeners.running()).isTrue();
    assertThat(listeners.ports())
        .containsExactlyInAnyOrder(
            FirstWalkPorts.WORLD_AUTHORING,
            FirstWalkPorts.WORLD_LAUNCH,
            FirstWalkPorts.WORLD_PLAYER,
            FirstWalkPorts.WORLD_REGION_MOVES,
            FirstWalkPorts.WORLD_READ,
            FirstWalkPorts.WORLD_OPERATOR);
  }

  @Test
  void neitherPlayerListenerServesLegacyMovement(@TempDir Path directory) throws Exception {
    var tls = install.caller(directory.resolve("caller"), "game-session-service");
    for (int port : List.of(FirstWalkPorts.WORLD_PLAYER, FirstWalkPorts.WORLD_REGION_MOVES)) {
      var channel =
          new GrpcChannelFactory().buildChannelWithoutRetries("127.0.0.1:" + port, port, tls, true);
      try {
        var stub =
            CanonicalPlayerMovementServiceGrpc.newBlockingStub(channel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        assertThatThrownBy(
                () -> stub.commitMovement(CanonicalMovementDispatch.getDefaultInstance()))
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNIMPLEMENTED));
      } finally {
        channel.shutdownNow();
      }
    }
  }
}
