package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.lettuce.core.RedisClient;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class AdmittedGameplayTeardownConfigurationTest {
  private static final String GAMEPLAY = "firemud.game-session.authenticated-gameplay.enabled=";
  private static final String TEARDOWN = "firemud.game-session.admitted-teardown.enabled=";

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withUserConfiguration(AdmittedGameplayTeardownConfiguration.class);

  @Test
  void staysUnregisteredUnlessBothSelectorsAreOn() {
    for (var properties :
        List.of(new String[0], new String[] {GAMEPLAY + true}, new String[] {TEARDOWN + true})) {
      runner
          .withPropertyValues(properties)
          .run(context ->
              assertThat(context).hasNotFailed().doesNotHaveBean(AdmittedGameplayTeardown.class));
    }
  }

  @Test
  void selectedWithoutItsSourcesFailsStartup() {
    runner
        .withPropertyValues(GAMEPLAY + true, TEARDOWN + true)
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void selectedWithItsSourcesRegistersTheOwnerAndItsSweep() {
    runner
        .withPropertyValues(GAMEPLAY + true, TEARDOWN + true)
        .withBean(
            AdmittedGameplayTeardownConfiguration.Sources.class,
            () ->
                new AdmittedGameplayTeardownConfiguration.Sources(
                    mock(DSLContext.class),
                    mock(RedisClient.class),
                    RedisScriptCatalog.fromContributions(List.of()),
                    mock(CanonicalGameplayTenantGameplayTagRepository.class),
                    mock(
                        CanonicalGameplayIssuerBootstrapPartitionRedisOwner.CurrentIssuerStateSource
                            .class),
                    mock(AccountTenantCapacityClient.class),
                    transitionId -> {},
                    transitionId -> false,
                    Clock.systemUTC()))
        .run(context ->
            assertThat(context)
                .hasNotFailed()
                .hasSingleBean(AdmittedGameplayTeardown.class)
                .hasSingleBean(AdmittedGameplayTeardownConfiguration.Sweep.class));
  }

  @Test
  void aSlowSweepNeverBlocksItsSchedulerNorOverlapsItself() throws Exception {
    var owner = mock(CanonicalGameplayAdmittedTeardownOwner.class);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(owner.resumeUnfinished())
        .thenAnswer(call -> {
          entered.countDown();
          release.await();
          return 0;
        });
    var sweep = new AdmittedGameplayTeardownConfiguration.Sweep(owner);
    try {
      sweep.start();
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      sweep.start();
      verify(owner, after(200).times(1)).resumeUnfinished();
    } finally {
      release.countDown();
    }
  }
}
