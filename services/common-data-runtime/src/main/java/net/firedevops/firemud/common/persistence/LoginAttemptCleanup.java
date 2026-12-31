package net.firedevops.firemud.common.persistence;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import net.firedevops.firemud.common.logging.FailureCauses;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs one bounded owner-local page off the shared timer. Each instance has its own scan cursor.
 */
public final class LoginAttemptCleanup {
  private static final Logger LOG = LoggerFactory.getLogger(LoginAttemptCleanup.class);
  private final AtomicBoolean running = new AtomicBoolean();
  private final AtomicLong oldestSeconds = new AtomicLong();
  private final AtomicBoolean lastSweepSucceeded = new AtomicBoolean();
  private final Counter deleted;
  private final Sweep sweep;
  private final Consumer<Runnable> launchWorker;
  private final String service;
  private OffsetDateTime afterTime;
  private UUID afterRequest;

  public LoginAttemptCleanup(MeterRegistry registry, String service, Sweep sweep) {
    this(
        registry,
        service,
        sweep,
        task -> Thread.ofVirtual().name("finished-login-cleanup").start(task));
  }

  LoginAttemptCleanup(
      MeterRegistry registry, String service, Sweep sweep, Consumer<Runnable> launchWorker) {
    this.sweep = sweep;
    this.launchWorker = launchWorker;
    this.service = service;
    deleted =
        Counter.builder(service + ".login.cleanup.deleted")
            .description("Finished LOGIN rows deleted")
            .register(registry);
    Gauge.builder(service + ".login.cleanup.oldest.seconds", oldestSeconds, AtomicLong::doubleValue)
        .description("Age of the oldest finished LOGIN row remaining, including holds")
        .register(registry);
    Gauge.builder(
            service + ".login.cleanup.last.sweep.success",
            lastSweepSucceeded,
            success -> success.get() ? 1.0 : 0.0)
        .description(
            "1 after the latest completed LOGIN cleanup page succeeded; 0 before success or after"
                + " failure")
        .register(registry);
  }

  @Scheduled(fixedDelayString = "${firemud.login.cleanup.interval-ms:15000}")
  public void schedule() {
    if (running.compareAndSet(false, true)) {
      launchWorker.accept(() -> {
        try {
          runPage();
        } catch (RuntimeException unavailable) {
          LOG.warn(
              "Finished LOGIN cleanup failed and will retry service={} causes={}",
              service,
              FailureCauses.of(unavailable));
        } finally {
          running.set(false);
        }
      });
    }
  }

  public synchronized void runPage() {
    try {
      Page page = sweep.run(afterTime, afterRequest);
      deleted.increment(page.deleted());
      oldestSeconds.set(page.oldestSeconds());
      afterTime = page.nextTime();
      afterRequest = page.nextRequest();
      lastSweepSucceeded.set(true);
    } catch (RuntimeException unavailable) {
      lastSweepSucceeded.set(false);
      throw unavailable;
    }
  }

  @FunctionalInterface
  public interface Sweep {
    Page run(OffsetDateTime afterTime, UUID afterRequest);
  }

  public record Page(long deleted, long oldestSeconds, OffsetDateTime nextTime, UUID nextRequest) {}
}
