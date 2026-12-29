package net.firedevops.firemud.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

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
  void lastSweepStatusDistinguishesUnknownAndFailedMeasurementsFromSuccess() {
    var registry = new SimpleMeterRegistry();
    var calls = new AtomicInteger();
    var failure = new IllegalStateException("synthetic unavailable");
    var cleanup =
        new LoginAttemptCleanup(
            registry,
            "test",
            (after, id) -> {
              int call = calls.incrementAndGet();
              if (call == 1 || call == 3) throw failure;
              return new LoginAttemptCleanup.Page(1, call == 2 ? 900 : 0, null, null);
            });
    var status = registry.get("test.login.cleanup.last.sweep.success").gauge();
    var oldest = registry.get("test.login.cleanup.oldest.seconds").gauge();
    var deleted = registry.get("test.login.cleanup.deleted").counter();
    assertThat(status.value()).isZero();
    assertThat(oldest.value()).isZero();
    assertThatThrownBy(cleanup::runPage).isSameAs(failure);
    assertThat(status.value()).isZero();
    assertThat(deleted.count()).isZero();
    cleanup.runPage();
    assertThat(status.value()).isOne();
    assertThat(oldest.value()).isEqualTo(900);
    assertThatThrownBy(cleanup::runPage).isSameAs(failure);
    assertThat(status.value()).isZero();
    assertThat(oldest.value()).isEqualTo(900);
    assertThat(deleted.count()).isOne();
    cleanup.runPage();
    assertThat(status.value()).isOne();
    assertThat(oldest.value()).isZero();
    assertThat(deleted.count()).isEqualTo(2);
  }

  @Test
  void failedScheduledPageLogsOwnerAndSafeCausesWithoutExceptionMessages() throws Exception {
    var logged = new CountDownLatch(1);
    var captured = new AtomicReference<ILoggingEvent>();
    var logger = (Logger) LoggerFactory.getLogger(LoginAttemptCleanup.class);
    var appender =
        new AppenderBase<ILoggingEvent>() {
          @Override
          protected void append(ILoggingEvent event) {
            captured.set(event);
            logged.countDown();
          }
        };
    appender.start();
    logger.addAppender(appender);
    try {
      var cleanup =
          new LoginAttemptCleanup(
              new SimpleMeterRegistry(),
              "account",
              (after, id) -> {
                throw new IllegalStateException(
                    "synthetic-player-secret", new SQLException("synthetic-row-value", "55P03"));
              });
      cleanup.schedule();
      assertThat(logged.await(5, TimeUnit.SECONDS)).isTrue();
      var event = captured.get();
      assertThat(event.getFormattedMessage())
          .contains("service=account", "IllegalStateException", "SQLException[55P03]")
          .doesNotContain("synthetic-player-secret", "synthetic-row-value");
      assertThat(event.getThrowableProxy()).isNull();
    } finally {
      logger.detachAppender(appender);
      appender.stop();
    }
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

  @Test
  void repeatedSchedulingSettlesOnlyOneDispatchedPage() {
    var dispatched = new ArrayList<Runnable>();
    var calls = new AtomicInteger();
    var cleanup =
        new LoginAttemptCleanup(
            new SimpleMeterRegistry(),
            "test",
            (after, id) -> {
              calls.incrementAndGet();
              return new LoginAttemptCleanup.Page(0, 0, null, null);
            },
            dispatched::add);

    cleanup.schedule();
    cleanup.schedule();
    assertThat(calls.get()).isZero();
    List.copyOf(dispatched).forEach(Runnable::run);
    assertThat(dispatched).hasSize(1);
    assertThat(calls.get()).isOne();

    // The completed worker releases the guard for the next timer invocation.
    dispatched.clear();
    cleanup.schedule();
    List.copyOf(dispatched).forEach(Runnable::run);
    assertThat(dispatched).hasSize(1);
    assertThat(calls.get()).isEqualTo(2);
  }
}
