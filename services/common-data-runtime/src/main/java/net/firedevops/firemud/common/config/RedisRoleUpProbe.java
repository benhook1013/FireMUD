package net.firedevops.firemud.common.config;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.data.redis.connection.RedisConnectionFactory;

/** A role's diagnostic gauge samples its own connection, never the metrics scrape thread. */
final class RedisRoleUpProbe implements InitializingBean, DisposableBean {
  private static final long REFRESH_SECONDS = 5;
  private static final long FRESH_NANOS = Duration.ofSeconds(10).toNanos();

  private final RedisConnectionFactory factory;
  private final LongSupplier nanoTime;
  private final ScheduledExecutorService worker;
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
  public void afterPropertiesSet() {
    // Only one check can be in flight per role; a stalled check cannot pile up work.
    worker.scheduleWithFixedDelay(this::refresh, 0, REFRESH_SECONDS, TimeUnit.SECONDS);
  }

  void refresh() {
    boolean up;
    try (var connection = factory.getConnection()) {
      up = "PONG".equalsIgnoreCase(connection.ping());
    } catch (Exception unavailable) {
      up = false;
    }
    lastSuccess = up ? nanoTime.getAsLong() : null;
  }

  double value() {
    var success = lastSuccess;
    // Unknown, failed and stale readings are down. In particular, a hung refresh
    // cannot leave an old successful result up for a full Redis command timeout.
    return !closed && success != null && nanoTime.getAsLong() - success < FRESH_NANOS ? 1.0 : 0.0;
  }

  @Override
  public void destroy() {
    closed = true;
    // Interrupt the one outstanding probe, without waiting for an unresponsive Redis
    // transport during context shutdown. The dependent connection factory closes next.
    worker.shutdownNow();
  }
}
