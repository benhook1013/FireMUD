package net.firedevops.firemud.gamedesign.service.impl;

import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.gamedesign.service.CompleteLaunchBindingService;
import net.firedevops.firemud.gamedesign.service.PublishedReleaseBundleService;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

class OrdinaryFirstWalkGameDesignConfigurationTest {
  private static final int[] PORTS = {
    FirstWalkPorts.GAME_DESIGN_TENANT_CREATION,
    FirstWalkPorts.GAME_DESIGN_INITIAL_DRAFT,
    FirstWalkPorts.GAME_DESIGN_SOURCE_DELIVERY,
    FirstWalkPorts.GAME_DESIGN_SOURCE_READ,
    FirstWalkPorts.GAME_DESIGN_REVIEWED_DRAFT,
    FirstWalkPorts.GAME_DESIGN_PUBLICATION,
    FirstWalkPorts.GAME_DESIGN_LAUNCH_READ
  };
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(
              PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withBean(GameDesignGrpcService.class, () -> mock(GameDesignGrpcService.class))
          .withBean(
              CompleteLaunchBindingService.class, () -> mock(CompleteLaunchBindingService.class))
          .withBean(
              PublishedReleaseBundleService.class, () -> mock(PublishedReleaseBundleService.class))
          .withBean(ObjectMapper.class, ObjectMapper::new)
          .withUserConfiguration(OrdinaryFirstWalkGameDesignConfiguration.class);

  @BeforeEach
  void install() throws Exception {
    install =
        FirstWalkTestInstall.create(directory, OrdinaryFirstWalkGameDesignConfiguration.SERVICE)
            .set("firemud.first-walk.public-asset-origin", "https://assets.example.test");
  }

  @Test
  void isOffByDefault() {
    FirstWalkStartupContract.offByDefault(runner);
  }

  @Test
  void bindsItsSevenPrivateListenersAndReleasesThem() {
    FirstWalkStartupContract.exactWhenOn(runner, install, PORTS);
  }

  @Test
  void refusesEveryOtherEnvironment() {
    FirstWalkStartupContract.refusals(runner, install, PORTS);
    FirstWalkStartupContract.refusesWithout(
        runner, install, "pod-ip", "mount-root", "public-asset-origin");
    FirstWalkStartupContract.refuses(
        runner,
        install,
        "another pending launch reader",
        new String[] {"firemud.game-design.pending-world-launch-read.enabled=true"},
        PORTS);
  }
}
