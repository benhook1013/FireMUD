package net.firedevops.firemud.gamelogic.sourceintake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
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
          .withBean(LookAggregationService.class, () -> mock(LookAggregationService.class))
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withUserConfiguration(OrdinaryFirstWalkGameLogicConfiguration.class);

  @BeforeEach
  void install() throws Exception {
    install =
        FirstWalkTestInstall.create(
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
  void bindsItsPrivateListenerAndReleasesIt() {
    FirstWalkStartupContract.exactWhenOn(
        runner, install, PORT, FirstWalkPorts.GAME_LOGIC_REGION_PLANNING);
  }

  @Test
  void refusesEveryOtherEnvironment() {
    FirstWalkStartupContract.refusals(
        runner, install, PORT, FirstWalkPorts.GAME_LOGIC_REGION_PLANNING);
    FirstWalkStartupContract.refusesWithout(runner, install, "pod-ip", "mount-root");
  }

  /** A real mTLS call reaches the service; another service's valid certificate does not. */
  @Test
  void admitsOnlyGameDesignOverRealMtls() {
    runner
        .withPropertyValues(install.properties())
        .run(context -> {
          assertThat(context).hasNotFailed();
          // The empty request is Game Design's own mistake, seen only after it is admitted.
          assertThat(digestAs("game-design-service")).isEqualTo("INVALID_ARGUMENT");
          assertThat(digestAs("world-management-service")).isEqualTo("PERMISSION_DENIED");
        });
  }

  private String digestAs(String caller) throws Exception {
    ManagedChannel channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                "127.0.0.1:" + PORT, PORT, install.caller(directory.resolve(caller), caller), true);
    try {
      return GameLogicServiceGrpc.newBlockingStub(channel)
          .withDeadlineAfter(10, TimeUnit.SECONDS)
          .getDraftDesignDigest(GetDraftDesignDigestRequest.getDefaultInstance())
          .getError()
          .getCode();
    } catch (StatusRuntimeException refused) {
      return refused.getStatus().getCode().name();
    } finally {
      channel.shutdownNow();
    }
  }
}
