package net.firedevops.firemud.automationscripting.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import net.firedevops.firemud.automationscripting.config.ScriptOutboxProperties;
import net.firedevops.firemud.automationscripting.config.ScriptRuntimeProperties;
import net.firedevops.firemud.automationscripting.service.AutomationQueueService;
import net.firedevops.firemud.automationscripting.service.PluginRuntimeStateService;
import net.firedevops.firemud.automationscripting.service.ScriptWorkItemExecutionService;
import net.firedevops.firemud.automationscripting.service.ScriptWorkItemService;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The first walk registers Automation's runtime and plugin stores with their writers off, and has
 * no queues.
 */
class FirstWalkScheduledJobTest {
  private static final Class<?>[] JOBS = {
    ScriptWorkItemExecutionJob.class,
    ScriptOutboxCleanupJob.class,
    PluginPolicyReconciliationJob.class,
    AutomationQueueHealthInspectionJob.class
  };

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withBean(ScheduledJobReadinessGuard.class, () -> mock(ScheduledJobReadinessGuard.class))
          .withBean(AutomationQueueService.class, () -> mock(AutomationQueueService.class))
          .withBean(ScriptWorkItemService.class, () -> mock(ScriptWorkItemService.class))
          .withBean(
              ScriptWorkItemExecutionService.class,
              () -> mock(ScriptWorkItemExecutionService.class))
          .withBean(PluginRuntimeStateService.class, () -> mock(PluginRuntimeStateService.class))
          .withBean(ScriptOutboxProperties.class)
          .withBean(ScriptRuntimeProperties.class)
          .withUserConfiguration(JOBS);

  @Test
  void runOrdinarilyAndAreOffInTheFirstWalk() {
    for (var job : JOBS) {
      runner.run(context -> assertThat(context).hasSingleBean(job));
      runner
          .withPropertyValues(FirstWalkWorkload.ENABLED + "=false")
          .run(context -> assertThat(context).hasSingleBean(job));
      runner
          .withPropertyValues(FirstWalkWorkload.ENABLED + "=true")
          .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(job));
    }
  }
}
