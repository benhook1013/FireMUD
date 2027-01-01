package net.firedevops.firemud.gamesession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.BindableService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.sql.DataSource;
import net.firedevops.firemud.common.firstwalk.FirstWalkListeners;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.GatewayConnectContextKeys;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GatewayVerificationKeySource;
import net.firedevops.firemud.gamesession.command.text.TextCommandInterpreter;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.region.RegionScheduler;
import net.firedevops.firemud.gamesession.repository.AdmittedGameplayTeardown;
import net.firedevops.firemud.gamesession.repository.OrdinaryGameplayAdmissionOwner;
import net.firedevops.firemud.gamesession.repository.RegionalPlay;
import net.firedevops.firemud.gamesession.service.FirstPartyConnectContextService;
import net.firedevops.firemud.gamesession.service.GameplayCommandRecoveryService;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginCleanupSweep;
import net.firedevops.firemud.gamesession.service.InitialGameplayLoginOwner;
import net.firedevops.firemud.gamesession.service.TickService;
import net.firedevops.firemud.gamesession.service.directtext.DirectTextAuthenticatedLobbyOwner;
import net.firedevops.firemud.gamesession.service.impl.TickScheduler;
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
import org.springframework.test.util.ReflectionTestUtils;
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

  private static RSAPublicKey gatewayKey;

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
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(3072);
    gatewayKey = (RSAPublicKey) generator.generateKeyPair().getPublic();
    install.write(
        "connect-context-verification/public.pem",
        "-----BEGIN PUBLIC KEY-----\n"
            + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(gatewayKey.getEncoded())
            + "\n-----END PUBLIC KEY-----\n");
    install.register(registry::add);
    // As application.yml mounts it; the test classpath has its own application.yml.
    String bundle = "spring.ssl.bundle.pem.firemud-grpc.";
    registry.add(bundle + "keystore.certificate", () -> "file:" + install.tls().getCertChain());
    registry.add(bundle + "keystore.private-key", () -> "file:" + install.tls().getPrivateKey());
    registry.add(bundle + "truststore.certificate", () -> "file:" + install.tls().getCaCert());
  }

  @Autowired private FirstWalkListeners listeners;

  @Test
  void theWholeServiceStartsWithItsPrivateListeners() {
    assertThat(listeners.running()).isTrue();
    assertThat(listeners.ports())
        .containsExactlyInAnyOrder(
            FirstWalkPorts.GAME_SESSION_LAUNCH_READ,
            FirstWalkPorts.GAME_SESSION_OPERATOR,
            FirstWalkPorts.GAME_SESSION_ROSTER_READ,
            FirstWalkPorts.GAME_SESSION_ASSIGNMENT_SOURCE,
            FirstWalkPorts.GAME_SESSION_ASSIGNMENT_OPERATOR);
  }

  /**
   * Nested so that the two applications never hold the fixed private ports together. The same real
   * application with LOGIN and PLAY switched on. Only Account's public keys are controlled: Game
   * Session reads them while it starts, and no Account runs here.
   */
  @Nested
  @TestPropertySource(
      properties = {
        "firemud.first-walk.browser.enabled=true",
        "firemud.gameplay.authenticated-listener.enabled=true",
        "firemud.gameplay.authenticated-listener.port=18444",
        "firemud.game-session.ordinary-first-walk-admission.enabled=true",
        "firemud.game-session.authenticated-gameplay.enabled=true",
        "firemud.game-session.admitted-teardown.enabled=true",
        "firemud.game-session.account-public-jwks.enabled=true",
        "firemud.game-session.account-public-jwks.maximum-cache-age-millis=60000",
        "firemud.canonical-gameplay-roster-owner-read.enabled=true",
        "firemud.canonical-game-instance-launch-association-owner-read.enabled=true",
        "firemud.first-walk.coordination-binding-id="
            + "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "firemud.services.account-service=account-service.playable-dev.svc.cluster.local:6565"
      })
  class WithPlaySwitchedOn {
    @MockitoBean private AccountPublicJwksCache accountKeys;
    @Autowired private ApplicationContext context;

    @Test
    void browserConnectionsTrustOnlyTheMountedGatewayKey() {
      var keys = context.getBean(GatewayVerificationKeySource.class);
      assertThat(keys.publicKeyFor(GatewayConnectContextKeys.keyId(gatewayKey)))
          .isEqualTo(gatewayKey);
      assertThat(keys.publicKeyFor("another-key")).isNull();
      assertThat(context.getBean(FirstPartyConnectContextService.class).verify("guess")).isEmpty();
    }

    @Test
    void legacyTextCannotStartASoloCommandOnTheInstalledService() {
      var interpreter = context.getBean(TextCommandInterpreter.class);
      var parser = context.getBean(TextCommandParser.class);
      for (var line :
          List.of(
              "WEAR sword",
              "REMOVE sword",
              "BLOCK",
              "PUT stone INTO bag",
              "GET stone",
              "TAKE stone FROM bag",
              "MOVE north",
              "LOOK")) {
        var command = parser.parse(line);
        assertThat(command.type()).as(line).isNotEqualTo(TextCommandType.UNKNOWN);
        assertThat(interpreter.interpret("71", line, true).commandResult().errorCode())
            .as(line)
            .isEqualTo("FEATURE_UNAVAILABLE");
        assertThat(interpreter.interpret("71", command, true).commandResult().errorCode())
            .as(line)
            .isEqualTo("FEATURE_UNAVAILABLE");
      }
    }

    @Test
    void neitherStartupNorDirectCallsCanResumeLegacyWork() {
      assertThat(context.getBeansOfType(GameplayCommandRecoveryService.class)).isEmpty();
      var ticks = context.getBean(TickService.class);
      assertThatThrownBy(() -> ticks.enqueueCommand(1L, 2L, "command", "BLOCK", true))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Numeric ticks are disabled in first walk");
      assertThatThrownBy(() -> ticks.processTick(1L, 2L))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("Numeric ticks are disabled in first walk");
    }

    @Test
    void endRecoveryAndShutdownWorkWhileCommandsHoldEveryPrimaryConnection() throws Exception {
      var play = context.getBean(RegionalPlay.class);
      var primary = context.getBean(DataSource.class).unwrap(HikariDataSource.class);
      var held = new ArrayList<Connection>();
      try {
        for (int i = 0; i < primary.getMaximumPoolSize(); i++) held.add(primary.getConnection());
        // Waiting for a primary connection would outlast this limit.
        assertTimeoutPreemptively(
            Duration.ofSeconds(10),
            () -> {
              ReflectionTestUtils.invokeMethod(play, "recoverEnds");
              play.awaitTeardowns();
            });
      } finally {
        for (var connection : held) connection.close();
      }
    }

    @Test
    void composesOneOwnerForEachStepAndAccountsThreeReads() {
      assertThat(context.getBeansOfType(TickScheduler.class)).isEmpty();
      for (var owner :
          new Class<?>[] {
            InitialGameplayLoginOwner.class,
            InitialGameplayLoginCleanupSweep.class,
            DirectTextAuthenticatedLobbyOwner.class,
            OrdinaryGameplayAdmissionOwner.class,
            RegionScheduler.class,
            RegionalPlay.class,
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
