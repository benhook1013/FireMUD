package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.lettuce.core.api.StatefulRedisConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.grpc.BlockingGrpcStubCustomizer;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import net.firedevops.firemud.gamesession.repository.GameplayAdmissionPointerEventRepository;
import net.firedevops.firemud.gamesession.repository.GameplayCommandRepository;
import net.firedevops.firemud.gamesession.repository.PinnedRedisClient;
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

class OrdinaryFirstWalkGameSessionConfigurationTest {
  private static final int[] PORTS = {
    FirstWalkPorts.GAME_SESSION_LAUNCH_READ,
    FirstWalkPorts.GAME_SESSION_MOVEMENT_DISPATCH,
    FirstWalkPorts.GAME_SESSION_OPERATOR,
    FirstWalkPorts.GAME_SESSION_ROSTER_READ,
    FirstWalkPorts.GAME_SESSION_ASSIGNMENT_SOURCE,
    FirstWalkPorts.GAME_SESSION_ASSIGNMENT_OPERATOR
  };
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withBean(GameLogicClient.class, () -> mock(GameLogicClient.class))
          .withBean(GameplayCommandRepository.class, () -> mock(GameplayCommandRepository.class))
          .withBean(
              GameplayAdmissionPointerEventRepository.class,
              () -> mock(GameplayAdmissionPointerEventRepository.class))
          .withBean(TextCommandParser.class, () -> mock(TextCommandParser.class))
          .withBean(
              BlockingGrpcStubCustomizer.class,
              () -> mock(BlockingGrpcStubCustomizer.class, call -> call.getArgument(0)))
          .withInitializer(OrdinaryFirstWalkGameSessionConfigurationTest::registerGameplay)
          .withUserConfiguration(OrdinaryFirstWalkGameSessionConfiguration.class);

  /** Its configuration is package-private to the repositories it composes. */
  private static void registerGameplay(
      org.springframework.context.ConfigurableApplicationContext context) {
    try {
      ((org.springframework.context.annotation.AnnotationConfigRegistry) context)
          .register(
              Class.forName(
                  "net.firedevops.firemud.gamesession.repository"
                      + ".OrdinaryFirstWalkGameplayConfiguration"));
    } catch (ClassNotFoundException missing) {
      throw new IllegalStateException(missing);
    }
  }

  @BeforeEach
  void install() throws Exception {
    install =
        FirstWalkTestInstall.create(directory, OrdinaryFirstWalkGameSessionConfiguration.SERVICE);
    install.write("game-session-coordination/username", "gamesession_coord_app");
    install.write("game-session-coordination/password", "test-only-password");
    install.write(
        "game-session-coordination/ca.crt", Files.readString(Path.of(install.tls().getCaCert())));
    Files.createDirectories(install.root().resolve("issuer-observer"));
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner);
    runner.run(context -> assertThat(context).doesNotHaveBean("firstWalkRegionExecutors"));
  }

  @Test
  void bindsItsSixPrivateListenersAndReleasesThem() {
    @SuppressWarnings("unchecked")
    StatefulRedisConnection<String, String> connection = mock(StatefulRedisConnection.class);
    when(connection.isOpen()).thenReturn(true);
    var redis = mock(PinnedRedisClient.class);
    when(redis.connect()).thenReturn(connection);
    FirstWalkStartupContract.exactWhenOn(
        runner
            .withAllowBeanDefinitionOverriding(true)
            .withBean("firstWalkCoordinationRedis", PinnedRedisClient.class, () -> redis),
        install,
        PORTS);
  }

  @Test
  void isNotReadyWithoutCoordinationRedis() {
    runner
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(
                  context
                      .getBean("firstWalkHealthIndicator", HealthIndicator.class)
                      .health()
                      .getStatus())
              .isEqualTo(Status.DOWN);
        });
  }

  @Test
  void refusesEveryOtherEnvironment() throws Exception {
    FirstWalkStartupContract.refusals(runner, install, PORTS);
    FirstWalkStartupContract.refusesWithout(runner, install, "pod-ip", "mount-root");
    install.write("game-session-coordination/username", "another_user");
    FirstWalkStartupContract.refuses(runner, install, "another Redis user", new String[0], PORTS);
  }
}
