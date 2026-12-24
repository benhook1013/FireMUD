package net.firedevops.firemud.gamelogic.sourceintake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamelogic.v1.GameLogicServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.GetDraftDesignDigestRequest;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

class OrdinaryFirstWalkGameLogicConfigurationTest {
  private static final int PORT = FirstWalkPorts.GAME_LOGIC_PUBLICATION;
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(
              PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withUserConfiguration(OrdinaryFirstWalkGameLogicConfiguration.class);

  @BeforeEach
  void install() throws Exception {
    install = FirstWalkTestInstall.create(
            directory,
            OrdinaryFirstWalkGameLogicConfiguration.SERVICE,
            "game-design-service",
            "world-management-service");
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner);
  }

  @Test
  void bindsItsOnePrivateListenerAndReleasesIt() {
    FirstWalkStartupContract.exactWhenOn(runner, install, PORT);
  }

  @Test
  void refusesEveryOtherEnvironment() {
    FirstWalkStartupContract.refusals(runner, install, PORT);
    FirstWalkStartupContract.refusesWithout(runner, install, "pod-ip", "mount-root");
  }

  /** A real mTLS call reaches the service; another service's valid certificate does not. */
  @Test
  void admitsOnlyGameDesignOverRealMtls() {
    runner
        .withPropertyValues(install.properties())
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(digestAs("game-design-service"))
                  .isNotIn(
                      Status.Code.UNAVAILABLE,
                      Status.Code.UNAUTHENTICATED,
                      Status.Code.PERMISSION_DENIED,
                      Status.Code.UNIMPLEMENTED);
              assertThat(digestAs("world-management-service"))
                  .isIn(Status.Code.UNAUTHENTICATED, Status.Code.PERMISSION_DENIED);
            });
  }

  private Status.Code digestAs(String caller) throws Exception {
    ManagedChannel channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                "127.0.0.1:" + PORT, PORT, install.caller(directory.resolve(caller), caller), true);
    try {
      GameLogicServiceGrpc.newBlockingStub(channel)
          .withDeadlineAfter(10, TimeUnit.SECONDS)
          .getDraftDesignDigest(GetDraftDesignDigestRequest.getDefaultInstance());
      return Status.Code.OK;
    } catch (StatusRuntimeException refused) {
      return refused.getStatus().getCode();
    } finally {
      channel.shutdownNow();
    }
  }
}
