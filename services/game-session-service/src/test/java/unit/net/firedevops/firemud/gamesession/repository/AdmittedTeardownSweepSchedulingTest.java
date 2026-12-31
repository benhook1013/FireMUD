package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AdmittedTeardownSweepSchedulingTest {
  @Test
  void finishesClaimedWorkWithoutClaimingAnotherItem() throws InterruptedException {
    UUID item = UUID.randomUUID();
    CountDownLatch releaseClaim = new CountDownLatch(1);
    AtomicReference<Thread> worker = new AtomicReference<>();
    AtomicInteger claims = new AtomicInteger();
    AtomicInteger attempts = new AtomicInteger();
    AtomicReference<UUID> attemptedItem = new AtomicReference<>();
    var sweep =
        new AdmittedTeardownSweep(
            duty -> {
              claims.incrementAndGet();
              worker.set(Thread.currentThread());
              try {
                if (!releaseClaim.await(10, TimeUnit.SECONDS)) return null;
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
              }
              return item;
            },
            (duty, id) -> {
              attempts.incrementAndGet();
              attemptedItem.set(id);
              return true;
            },
            Duration.ofSeconds(2));

    try {
      assertThat(sweep.run(AdmittedTeardownSweep.Duty.values()[0])).isEqualTo(1);
      assertThat(worker.get()).isNotNull();
      assertThat(attempts.get()).isZero();
    } finally {
      releaseClaim.countDown();
      Thread thread = worker.get();
      if (thread != null) {
        thread.join(5000);
        assertThat(thread.isAlive()).isFalse();
      }
    }
    assertThat(claims.get()).isEqualTo(1);
    assertThat(attempts.get()).isEqualTo(1);
    assertThat(attemptedItem.get()).isEqualTo(item);
  }

  @Test
  void finishesOrdinaryClaimAndStopsWhenNoMoreWork() {
    UUID item = UUID.randomUUID();
    AtomicInteger claims = new AtomicInteger();
    AtomicReference<UUID> attemptedItem = new AtomicReference<>();
    var sweep =
        new AdmittedTeardownSweep(
            duty -> claims.incrementAndGet() == 1 ? item : null,
            (duty, id) -> {
              attemptedItem.set(id);
              return true;
            },
            Duration.ofSeconds(2));

    assertThat(sweep.run(AdmittedTeardownSweep.Duty.values()[0])).isZero();
    assertThat(claims.get()).isEqualTo(2);
    assertThat(attemptedItem.get()).isEqualTo(item);
  }
}
