package net.firedevops.firemud.common.config;

import io.lettuce.core.resource.ClientResources;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * Keeps the coordination client closed until the servers themselves have shown that it is safe:
 * Coordination Redis must not evict keys, and must not be the cache's process under another name
 * (ADR 0171).
 *
 * <p>A server that answers wrongly stops startup. One that cannot be asked yet, for example because
 * it is still starting, is asked again in the background; until it answers, nothing in the service
 * can use the client. Commands pay nothing for this, because a client that has not been started
 * refuses by itself.
 */
final class CoordinationRedisGate implements DisposableBean {
  private static final Logger LOGGER = LoggerFactory.getLogger(CoordinationRedisGate.class);
  private static final long RETRY_SECONDS = 2;

  private final RedisProperties properties;
  private final ClientResources resources;
  private ScheduledExecutorService retries;
  private volatile RuntimeException closedBecause;

  CoordinationRedisGate(RedisProperties properties, ClientResources resources) {
    this.properties = properties;
    this.resources = resources;
  }

  /** Starts {@code client} now if the servers allow it, or as soon as they do. */
  void openWhenSafe(LettuceConnectionFactory client) {
    client.setEarlyStartup(false);
    client.setAutoStartup(false);
    client.afterPropertiesSet();
    try {
      confirm();
      client.start();
    } catch (UnsafeCoordinationRedisException unsafe) {
      throw unsafe;
    } catch (RuntimeException unavailable) {
      closedBecause = unavailable;
      LOGGER.warn(
          "Coordination Redis stays closed until it can be confirmed as separate and non-evicting",
          unavailable);
      retries =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name("coordination-redis-gate").factory());
      retries.scheduleWithFixedDelay(
          () -> retry(client), RETRY_SECONDS, RETRY_SECONDS, TimeUnit.SECONDS);
    }
  }

  /** Throws why the client is still closed, if it is. */
  void requireOpen() {
    var reason = closedBecause;
    if (reason != null) {
      throw new IllegalStateException("Coordination Redis is closed", reason);
    }
  }

  @Override
  public void destroy() {
    if (retries != null) {
      retries.shutdownNow();
    }
  }

  private void retry(LettuceConnectionFactory client) {
    try {
      confirm();
      client.start();
      closedBecause = null;
      retries.shutdown();
      LOGGER.info("Coordination Redis is confirmed and open");
    } catch (UnsafeCoordinationRedisException unsafe) {
      if (!(closedBecause instanceof UnsafeCoordinationRedisException)) {
        LOGGER.error("Coordination Redis stays closed", unsafe);
      }
      closedBecause = unsafe;
    } catch (RuntimeException unavailable) {
      closedBecause = unavailable;
    }
  }

  private void confirm() {
    confirm(this::info);
  }

  void confirm(Function<RedisProperties.Role, Properties> probe) {
    var server = probe.apply(properties.getCoord());
    requireNoEviction(server);
    if (RedisRoleEndpoint.isConfigured(properties.getCache())
        && !properties.isEphemeralTestSharedEndpoint()) {
      var coordinationId = required(server, "run_id");
      var cacheId = required(probe.apply(properties.getCache()), "run_id");
      // A process restart between the two role samples can look like isolation.
      // Re-read coordination before classifying equality or opening the client.
      var confirmed = probe.apply(properties.getCoord());
      if (!coordinationId.equals(required(confirmed, "run_id"))) {
        throw new IllegalStateException("Coordination Redis changed during role confirmation");
      }
      requireNoEviction(confirmed);
      if (coordinationId.equals(cacheId)) {
        throw new UnsafeCoordinationRedisException(
            "FIREMUD_REDIS_COORD_* and FIREMUD_REDIS_CACHE_* reach the same Redis process.");
      }
    }
  }

  private static void requireNoEviction(Properties server) {
    var policy = required(server, "maxmemory_policy");
    if (!"noeviction".equals(policy)) {
      throw new UnsafeCoordinationRedisException(
          "Coordination Redis may evict keys: its maxmemory-policy is %s, not noeviction."
              .formatted(policy));
    }
  }

  /** Asks over a connection of its own, which is closed again. */
  private Properties info(RedisProperties.Role role) {
    var probe = RedisRoleEndpoint.of(role).connectionFactory(resources);
    try {
      probe.afterPropertiesSet();
      probe.start();
      try (var connection = probe.getConnection()) {
        return connection.serverCommands().info();
      }
    } finally {
      probe.destroy();
    }
  }

  private static String required(Properties info, String name) {
    var value = info == null ? null : info.getProperty(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("Redis INFO did not report " + name);
    }
    return value;
  }

  private static final class UnsafeCoordinationRedisException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    UnsafeCoordinationRedisException(String message) {
      super(message);
    }
  }
}
