package net.firedevops.firemud.common.config;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/** A role's diagnostic gauge samples its own connection, never the metrics scrape thread. */
final class RedisRoleUpProbe implements SmartLifecycle, DisposableBean {
  private static final long REFRESH_SECONDS = 5;
  private static final long FRESH_NANOS = Duration.ofSeconds(10).toNanos();

  private final RedisConnectionFactory factory;
  private final LongSupplier nanoTime;
  private final ScheduledExecutorService worker;
  private @Nullable ScheduledFuture<?> task;
  private long generation;
  private volatile @Nullable Long lastSuccess;
  private volatile boolean closed;

  RedisRoleUpProbe(String role, RedisConnectionFactory factory) {
    this(role, factory, System::nanoTime);
  }

  RedisRoleUpProbe(String role, RedisConnectionFactory factory, LongSupplier nanoTime) {
    this.factory = factory;
    this.nanoTime = nanoTime;
    worker =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name(role + "-redis-up").factory());
  }

  @Override
  public synchronized void start() {
    if (task == null) {
      lastSuccess = null;
      closed = false;
      long run = ++generation;
      task =
          worker.scheduleWithFixedDelay(() -> refresh(run), 0, REFRESH_SECONDS, TimeUnit.SECONDS);
    }
  }

  @Override
  public synchronized boolean isRunning() {
    return task != null;
  }

  @Override
  public synchronized void stop() {
    closed = true;
    // Spring stops this dependent before the factory. Waiting for destroy() would leave
    // Lettuce.stop() waiting for the lock held by a probe stalled in getConnection().
    if (task != null) {
      task.cancel(true);
      task = null;
    }
  }

  void refresh() {
    long run;
    synchronized (this) {
      run = generation;
    }
    refresh(run);
  }

  private void refresh(long run) {
    boolean up;
    try (var connection = factory.getConnection()) {
      up = "PONG".equalsIgnoreCase(connection.ping());
    } catch (Exception unavailable) {
      up = false;
    }
    Long sample = up ? nanoTime.getAsLong() : null;
    synchronized (this) {
      // Cancellation need not stop an in-flight connection; never publish its stale result.
      if (!closed && generation == run) lastSuccess = sample;
    }
  }

  double value() {
    var success = lastSuccess;
    // Unknown, failed and stale readings are down. In particular, a hung refresh
    // cannot leave an old successful result up for a full Redis command timeout.
    return !closed && success != null && nanoTime.getAsLong() - success < FRESH_NANOS ? 1.0 : 0.0;
  }

  @Override
  public void destroy() {
    stop();
    worker.shutdownNow();
  }
}
