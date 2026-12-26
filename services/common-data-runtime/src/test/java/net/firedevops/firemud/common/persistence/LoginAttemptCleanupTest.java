package net.firedevops.firemud.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LoginAttemptCleanupTest {

  @Test
  void aFailedPageDoesNotAdvancePastWorkOrChangeTheLastMeasurements() {
    var time = OffsetDateTime.parse("2026-01-01T00:00:00Z");
    var request = UUID.randomUUID();
    var calls = new AtomicInteger();
    var registry = new SimpleMeterRegistry();
    var cleanup =
        new LoginAttemptCleanup(
            registry,
            "test",
            (after, id) -> {
              int call = calls.incrementAndGet();
              if (call == 1 || call == 4) {
                assertThat(after).isNull();
                assertThat(id).isNull();
                return new LoginAttemptCleanup.Page(0, 900, time, request);
              }
              assertThat(after).isEqualTo(time);
              assertThat(id).isEqualTo(request);
              if (call == 2) throw new IllegalStateException("retry");
              return new LoginAttemptCleanup.Page(2, 0, null, null);
            });
    cleanup.runPage();
    assertThatThrownBy(cleanup::runPage).isInstanceOf(IllegalStateException.class);
    assertThat(registry.get("test.login.cleanup.deleted").counter().count()).isZero();
    assertThat(registry.get("test.login.cleanup.oldest.seconds").gauge().value()).isEqualTo(900);
    cleanup.runPage();
    assertThat(registry.get("test.login.cleanup.deleted").counter().count()).isEqualTo(2);
    assertThat(registry.get("test.login.cleanup.oldest.seconds").gauge().value()).isZero();
    cleanup.runPage();
    assertThat(calls.get()).isEqualTo(4);
  }

  @Test
  void aSlowPageDoesNotBlockTheSharedTimerOrQueueMoreWork() throws Exception {
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var finished = new CountDownLatch(1);
    var calls = new AtomicInteger();
    var cleanup =
        new LoginAttemptCleanup(
            new SimpleMeterRegistry(),
            "test",
            (after, id) -> {
              calls.incrementAndGet();
              started.countDown();
              try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
                finished.countDown();
                return new LoginAttemptCleanup.Page(0, 0, null, null);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
              }
            });
    try {
      cleanup.schedule();
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      cleanup.schedule();
    } finally {
      release.countDown();
    }
    assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(calls.get()).isOne();
  }
}
