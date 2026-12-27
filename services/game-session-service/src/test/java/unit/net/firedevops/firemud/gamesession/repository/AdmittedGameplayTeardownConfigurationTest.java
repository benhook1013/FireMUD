package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.lettuce.core.RedisClient;
import java.time.Clock;
import java.time.Duration;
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
    var finished = new CountDownLatch(1);
    when(owner.resumeUnfinished())
        .thenAnswer(call -> {
          entered.countDown();
          try {
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return 0;
          } finally {
            finished.countDown();
          }
        });
    var sweep = new AdmittedGameplayTeardownConfiguration.Sweep(owner);
    try {
      assertTimeoutPreemptively(Duration.ofSeconds(5), sweep::start);
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      assertTimeoutPreemptively(Duration.ofSeconds(5), sweep::start);
      verify(owner, after(200).times(1)).resumeUnfinished();
    } finally {
      release.countDown();
      if (entered.getCount() == 0) {
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }

  @Test
  void blockedReceiptDeliveryDoesNotHoldOrSuppressSubsequentCleanupSweeps() throws Exception {
    var owner = mock(CanonicalGameplayAdmittedTeardownOwner.class);
    var delivering = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var finished = new CountDownLatch(1);
    var firstCleanup = new CountDownLatch(1);
    when(owner.resumeReceiptDelivery())
        .thenAnswer(call -> {
          delivering.countDown();
          try {
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
            return 0;
          } finally {
            finished.countDown();
          }
        });
    when(owner.resumeUnfinished())
        .thenAnswer(call -> {
          firstCleanup.countDown();
          return 0;
        });
    var sweep = new AdmittedGameplayTeardownConfiguration.Sweep(owner);
    try {
      assertTimeoutPreemptively(Duration.ofSeconds(5), sweep::start);
      assertThat(delivering.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(firstCleanup.await(5, TimeUnit.SECONDS)).isTrue();
      // The receipt worker is definitely still inside Account. Cleanup can start another pass.
      assertTimeoutPreemptively(
          Duration.ofSeconds(5),
          () -> {
            for (int i = 0; i < 100; i++) {
              sweep.start();
              Thread.sleep(10);
            }
          });
      verify(owner, org.mockito.Mockito.atLeast(2)).resumeUnfinished();
      verify(owner, after(200).times(1)).resumeReceiptDelivery();
    } finally {
      release.countDown();
      if (delivering.getCount() == 0) {
        assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
      }
    }
  }
}
