package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.lettuce.core.RedisClient;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.repository.AdmittedTeardownSweep.Duty;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.support.TransactionSynchronizationManager;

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
                    java.util.Set::of,
                    Clock.systemUTC()))
        .run(context ->
            assertThat(context)
                .hasNotFailed()
                .hasSingleBean(AdmittedGameplayTeardown.class)
                .hasSingleBean(AdmittedGameplayTeardownConfiguration.Sweep.class));
  }

  @Test
  void aCallerCannotDispatchWorkFromInsideItsTransaction() {
    var sweep =
        new AdmittedTeardownSweep(
            duty -> {
              throw new AssertionError("Unexpected claim");
            },
            (duty, id) -> false,
            Duration.ofSeconds(4));
    TransactionSynchronizationManager.initSynchronization();
    try {
      assertThatThrownBy(sweep::run)
          .isInstanceOf(CanonicalGameplayBindingInventoryConflictException.class);
    } finally {
      TransactionSynchronizationManager.clearSynchronization();
    }
  }

  @Test
  void aBlockedCallCannotTakeTheNextSliceOrOverlapItself() throws Exception {
    var claimed = new ConcurrentHashMap<Duty, Integer>();
    var resume = new CountDownLatch(1);
    var finished = new CountDownLatch(1);
    var sweep =
        new AdmittedTeardownSweep(
            duty -> {
              int count = claimed.merge(duty, 1, Integer::sum);
              return duty == Duty.RELEASE || count == 1 ? UUID.randomUUID() : null;
            },
            (duty, id) -> {
              if (duty == Duty.RELEASE) {
                try {
                  if (!resume.await(5, TimeUnit.SECONDS))
                    throw new AssertionError("Blocked scheduler");
                } catch (InterruptedException stopped) {
                  throw new AssertionError(stopped);
                } finally {
                  finished.countDown();
                }
              }
              return true;
            },
            Duration.ofMillis(250));
    try {
      assertThat(sweep.run()).isOne();
      assertThat(sweep.run()).isOne();
      assertThat(claimed)
          .containsEntry(Duty.RELEASE, 1)
          .containsEntry(Duty.FINAL, 3)
          .containsEntry(Duty.RECEIPT, 3);
    } finally {
      resume.countDown();
    }
    assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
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
