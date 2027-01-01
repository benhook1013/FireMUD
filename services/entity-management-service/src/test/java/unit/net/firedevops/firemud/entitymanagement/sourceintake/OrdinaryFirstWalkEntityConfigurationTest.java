package net.firedevops.firemud.entitymanagement.sourceintake;

import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import net.firedevops.firemud.common.firstwalk.FirstWalkPorts;
import net.firedevops.firemud.entitymanagement.repository.CharacterRepository;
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
    FirstWalkPorts.ENTITY_PUBLICATION,
    FirstWalkPorts.ENTITY_ASSIGNMENT,
    FirstWalkPorts.ENTITY_REGION_LOOK
  };
  @TempDir Path directory;
  private FirstWalkTestInstall install;
  private final ApplicationContextRunner runner =
      FirstWalkStartupContract.runner()
          .withBean(DSLContext.class, () -> DSL.using(SQLDialect.POSTGRES))
          .withBean(CharacterRepository.class, () -> mock(CharacterRepository.class))
          .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class))
          .withUserConfiguration(OrdinaryFirstWalkEntityConfiguration.class);

  @BeforeEach
  void install() throws Exception {
    install = FirstWalkTestInstall.create(directory, OrdinaryFirstWalkEntityConfiguration.SERVICE);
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
}
