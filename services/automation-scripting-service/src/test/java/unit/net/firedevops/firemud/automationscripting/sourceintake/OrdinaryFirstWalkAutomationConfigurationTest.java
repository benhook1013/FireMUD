package net.firedevops.firemud.automationscripting.sourceintake;

import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.test.FirstWalkStartupContract;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

class OrdinaryFirstWalkAutomationConfigurationTest {
  private static final int PORT = FirstWalkPorts.AUTOMATION_PUBLICATION;
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withBean(DSLContext.class, () -> mock(DSLContext.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withUserConfiguration(OrdinaryFirstWalkAutomationConfiguration.class);

  @BeforeEach
  void install() throws Exception {
    install =
        FirstWalkTestInstall.create(directory, OrdinaryFirstWalkAutomationConfiguration.SERVICE);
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
}
