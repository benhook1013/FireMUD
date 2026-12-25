package net.firedevops.firemud.entitymanagement.sourceintake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryLookEntityServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundRequest;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

class OrdinaryFirstWalkEntityConfigurationTest {
  private static final int[] PORTS = {
    FirstWalkPorts.ENTITY_PUBLICATION, FirstWalkPorts.ENTITY_ASSIGNMENT, FirstWalkPorts.ENTITY_LOOK
  };
  private static final int LOOK_PORT = FirstWalkPorts.ENTITY_LOOK;
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(
              CharacterRepository.class,
              () -> new CharacterRepository(DSL.using(SQLDialect.POSTGRES)))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withUserConfiguration(OrdinaryFirstWalkEntityConfiguration.class);

  @BeforeEach
  void install() throws Exception {
    install =
        FirstWalkTestInstall.create(
            directory,
            OrdinaryFirstWalkEntityConfiguration.SERVICE,
            "game-logic-service",
            "game-session-service");
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner);
  }

  @Test
  void bindsItsPrivateListenersAndReleasesThem() {
    FirstWalkStartupContract.exactWhenOn(runner, install, PORTS);
  }

  @Test
  void refusesEveryOtherEnvironment() {
    FirstWalkStartupContract.refusals(runner, install, PORTS);
    FirstWalkStartupContract.refusesWithout(runner, install, "pod-ip", "mount-root");
  }

  /** Only Game Logic reaches LOOK; its empty request is refused before any read. */
  @Test
  void admitsOnlyGameLogicToLookOverRealMtls() {
    runner
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          assertThat(lookAs("game-logic-service")).isEqualTo(Status.Code.INVALID_ARGUMENT);
          assertThat(lookAs("game-session-service")).isEqualTo(Status.Code.PERMISSION_DENIED);
        });
  }

  private Status.Code lookAs(String caller) throws Exception {
    var channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                "127.0.0.1:" + LOOK_PORT,
                LOOK_PORT,
                install.caller(directory.resolve("look-" + caller), caller),
                true);
    try {
      OrdinaryLookEntityServiceGrpc.newBlockingStub(channel)
          .withDeadlineAfter(10, TimeUnit.SECONDS)
          .readOrdinaryLookGround(ReadOrdinaryLookGroundRequest.getDefaultInstance());
      return Status.Code.OK;
    } catch (StatusRuntimeException refused) {
      return refused.getStatus().getCode();
    } finally {
      channel.shutdownNow();
    }
  }
}
