package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.firedevops.firemud.common.config.RedisRoleAutoConfiguration;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.config.RedisRoles;
import net.firedevops.firemud.gamesession.repository.GameInstanceRepository;
import net.firedevops.firemud.gamesession.repository.GameplayCommandRepository;
import net.firedevops.firemud.gamesession.repository.RuntimeRegionStatusRepository;
import net.firedevops.firemud.gamesession.service.SessionAuthenticationService;
import net.firedevops.firemud.test.TestContainerImages;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Game Session's two Redis roles against two real servers (ADR 0171). */
@Testcontainers(disabledWithoutDocker = true)
@SuppressWarnings("resource")
class RedisRoleSeparationIntegrationTest {
  private static final int REDIS_PORT = 6379;

  @Container
  static final GenericContainer<?> COORDINATION =
      new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(REDIS_PORT);

  @Container
  static final GenericContainer<?> CACHE =
      new GenericContainer<>(TestContainerImages.redis())
          .withExposedPorts(REDIS_PORT)
          .withCommand("redis-server", "--maxmemory", "64mb", "--maxmemory-policy", "allkeys-lru");

  private final ApplicationContextRunner gameSession =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(RedisRoleAutoConfiguration.class))
          .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
          .withUserConfiguration(RedisRoles.class);

  @BeforeEach
  void emptyBothServers() throws Exception {
    redis(COORDINATION, "FLUSHALL");
    redis(CACHE, "FLUSHALL");
  }

  @Test
  void theTickQueueReachesOnlyCoordinationAndLimitsReachOnlyTheCache() throws Exception {
    gameSession
        .withUserConfiguration(Consumers.class)
        .withPropertyValues(endpoint("coord", COORDINATION))
        .withPropertyValues(endpoint("cache", CACHE))
        .run(context -> {
          context
              .getBean(TickQueueControlService.class)
              .enqueueCommand(42L, 9001L, "cmd-1", "look", false);
          var limiter = context.getBean(SessionRateLimiterImpl.class);
          // The limiter counter expires in one second, so key absence alone is not proof of wiring.
          assertThat(ReflectionTestUtils.getField(limiter, "redisTemplate"))
              .isSameAs(context.getBean("cacheStringRedisTemplate", StringRedisTemplate.class));
          assertThat(limiter.allow(7L)).isTrue();
          assertThat(context.getBean(IpConnectionLimiterImpl.class).tryRegister("192.0.2.1", 7L))
              .isTrue();

          assertThat(redis(COORDINATION, "KEYS", "*"))
              .contains("gamesession:tick:queue:42:9001")
              .doesNotContain("ratelimit:", "ipconn:", "sessionip:");
          assertThat(redis(CACHE, "KEYS", "*"))
              .contains("ipconn:192.0.2.1", "sessionip:7")
              .doesNotContain("gamesession:tick:");
          assertThat(context.getBeansOfType(HealthIndicator.class).values())
              .hasSize(2)
              .allSatisfy(check -> assertThat(status(check)).isEqualTo(Status.UP));
        });
  }

  @Test
  void oneServerUnderTwoAddressesStopsStartup() throws IOException {
    // Bridge IPs need not be reachable from the host (Docker Desktop). Forward a distinct
    // host-loopback port to the same published Redis endpoint, without changing the Redis process.
    try (var listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var forwarding = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        forwarding.execute(() -> acceptRedis(listener, forwarding, () -> COORDINATION));
        String host = listener.getInetAddress().getHostAddress();
        int port = listener.getLocalPort();
        assertThat(
                host.equals(COORDINATION.getHost())
                    && port == COORDINATION.getMappedPort(REDIS_PORT))
            .isFalse();
        gameSession
            .withPropertyValues(endpoint("coord", COORDINATION))
            .withPropertyValues(
                "firemud.redis.cache.host=" + host, "firemud.redis.cache.port=" + port)
            .run(context ->
                assertThat(context)
                    .getFailure()
                    .rootCause()
                    .hasMessageContaining("reach the same Redis process"));
      } finally {
        listener.close();
        forwarding.shutdownNow();
      }
    }
  }

  @Test
  void lateCoordinationCannotBeUsedAsTheCacheDuringRecovery() throws Exception {
    try (var late =
            new GenericContainer<>(TestContainerImages.redis())
                .withExposedPorts(REDIS_PORT)
                .withCommand("redis-server", "--requirepass", "late-start");
        var listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var forwarding = Executors.newVirtualThreadPerTaskExecutor()) {
      late.start();
      var server = new AtomicReference<GenericContainer<?>>(late);
      forwarding.execute(() -> acceptRedis(listener, forwarding, server::get));
      try {
        gameSession
            .withPropertyValues(endpoint("coord", late))
            .withPropertyValues(
                "firemud.redis.cache.host=" + listener.getInetAddress().getHostAddress(),
                "firemud.redis.cache.port=" + listener.getLocalPort())
            .run(context -> {
              var coordination =
                  context.getBean("coordinationRedisHealthIndicator", HealthIndicator.class);
              var cache = context.getBean("cacheRedisHealthIndicator", HealthIndicator.class);
              assertThat(status(coordination)).isEqualTo(Status.DOWN);
              redis(late, "-a", "late-start", "CONFIG", "SET", "requirepass", "");
              // Before and after the background retry, the forwarded cache reaches the
              // same server. No successful cache handshake may survive that discovery.
              for (long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                  System.nanoTime() < end;
                  Thread.sleep(250)) {
                assertThat(status(cache)).isEqualTo(Status.DOWN);
                assertThat(status(coordination)).isEqualTo(Status.DOWN);
              }
              server.set(CACHE);
              awaitStatus(coordination, Status.UP);
              awaitStatus(cache, Status.UP);
            });
      } finally {
        listener.close();
        forwarding.shutdownNow();
      }
    }
  }

  private static void acceptRedis(
      ServerSocket listener, ExecutorService forwarding, Supplier<GenericContainer<?>> server) {
    try {
      while (!listener.isClosed()) {
        var incoming = listener.accept();
        forwarding.execute(() -> relayRedis(incoming, forwarding, server.get()));
      }
    } catch (IOException ignored) {
      // Closing the listener ends the accept loop.
    }
  }

  private static void relayRedis(
      Socket incoming, ExecutorService forwarding, GenericContainer<?> server) {
    try (incoming;
        var upstream = new Socket()) {
      upstream.connect(
          new InetSocketAddress(server.getHost(), server.getMappedPort(REDIS_PORT)), 5000);
      forwarding.execute(() -> forwardRedis(upstream, incoming));
      forwardRedis(incoming, upstream);
    } catch (IOException ignored) {
      // A closed Redis connection or teardown ends both relay directions.
    }
  }

  private static void forwardRedis(Socket source, Socket target) {
    try (source;
        target) {
      source.getInputStream().transferTo(target.getOutputStream());
    } catch (IOException ignored) {
      // Closing either endpoint interrupts the peer's copying thread.
    }
  }

  @Test
  void aCoordinationServerThatEvictsStopsStartup() {
    gameSession
        .withPropertyValues(endpoint("coord", CACHE))
        .withPropertyValues(endpoint("cache", COORDINATION))
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("may evict keys")
                .hasMessageContaining("allkeys-lru"));
  }

  @Test
  void nothingUsesACoordinationServerUntilItHasAnswered() throws Exception {
    var password = "not-given-to-the-service";
    try (var late =
        new GenericContainer<>(TestContainerImages.redis())
            .withExposedPorts(REDIS_PORT)
            .withCommand("redis-server", "--requirepass", password)) {
      late.start();
      gameSession
          .withUserConfiguration(Consumers.class)
          .withPropertyValues(endpoint("coord", late))
          .withPropertyValues(endpoint("cache", CACHE))
          .run(context -> {
            var check = context.getBean("coordinationRedisHealthIndicator", HealthIndicator.class);
            var queue = context.getBean(TickQueueControlService.class);
            assertThat(status(check)).isEqualTo(Status.DOWN);

            // The server is reachable and would now accept the write, but was not yet confirmed as
            // non-evicting: a background writer such as the tick scheduler must still be refused.
            redis(late, "-a", password, "CONFIG", "SET", "maxmemory-policy", "allkeys-lru");
            redis(late, "-a", password, "CONFIG", "SET", "requirepass", "");
            for (long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
                System.nanoTime() < end;
                Thread.sleep(250)) {
              assertThatThrownBy(() -> queue.enqueueCommand(42L, 9001L, "cmd-1", "look", false))
                  .isInstanceOf(IllegalStateException.class);
            }
            assertThat(redis(late, "KEYS", "*")).isBlank();
            assertThat(status(check)).isEqualTo(Status.DOWN);

            redis(late, "CONFIG", "SET", "maxmemory-policy", "noeviction");
            for (long end = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                status(check) != Status.UP && System.nanoTime() < end; ) {
              Thread.sleep(250);
            }
            assertThat(status(check)).isEqualTo(Status.UP);
            queue.enqueueCommand(42L, 9001L, "cmd-1", "look", false);
            assertThat(redis(late, "KEYS", "*")).contains("gamesession:tick:queue:42:9001");
          });
    }
  }

  /**
   * The address stays the same while the server behind it is replaced, as when a pod is. Until a
   * safe server is back, whether it is new or only restarted, nothing may be written.
   */
  @Test
  void aServerReplacedAfterItsCheckReceivesNothing() throws Exception {
    try (var replacement =
            new GenericContainer<>(TestContainerImages.redis()).withExposedPorts(REDIS_PORT);
        var listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var forwarding = Executors.newVirtualThreadPerTaskExecutor()) {
      replacement.start();
      // Only the startup check reaches the original server. The background gauge can
      // open the shared client before the test callback runs, ahead of the first write.
      var startup = new AtomicBoolean(true);
      var server = new AtomicReference<GenericContainer<?>>(CACHE);
      forwarding.execute(() ->
          acceptRedis(
              listener, forwarding, () -> startup.getAndSet(false) ? COORDINATION : server.get()));
      try {
        gameSession
            .withUserConfiguration(Consumers.class)
            .withPropertyValues(
                "firemud.redis.coord.host=" + listener.getInetAddress().getHostAddress(),
                "firemud.redis.coord.port=" + listener.getLocalPort())
            .withPropertyValues(endpoint("cache", CACHE))
            .run(context -> {
              var check =
                  context.getBean("coordinationRedisHealthIndicator", HealthIndicator.class);
              var queue = context.getBean(TickQueueControlService.class);

              assertThat(startup).isFalse();
              assertThatThrownBy(() -> enqueue(queue, "before-the-first-write"))
                  .hasStackTraceContaining("may evict keys");
              assertThat(redis(CACHE, "KEYS", "*")).isBlank();
              assertThat(redis(COORDINATION, "KEYS", "*")).isBlank();
              assertThat(status(check)).isEqualTo(Status.DOWN);

              server.set(COORDINATION);
              // No writer, metrics scrape or established connection to drive recovery.
              awaitStatus(check, Status.UP);
              enqueue(queue, "first");
              assertThat(status(check)).isEqualTo(Status.UP);

              // The client reconnects by itself, and holds this write until it has a safe server.
              server.set(CACHE);
              redis(COORDINATION, "CLIENT", "KILL", "TYPE", "normal");
              awaitStatus(check, Status.DOWN);
              var held =
                  CompletableFuture.runAsync(() -> enqueue(queue, "while-replaced"), forwarding);
              Thread.sleep(1500);
              assertThat(held).isNotDone();
              assertThat(redis(CACHE, "KEYS", "*")).isBlank();

              // A new, empty and safe server needs nobody's help.
              server.set(replacement);
              held.get(45, TimeUnit.SECONDS);
              awaitStatus(check, Status.UP);
              assertThat(redis(replacement, "KEYS", "*")).contains("gamesession:tick:queue:42");
              assertThat(redis(CACHE, "KEYS", "*")).isBlank();
            });
      } finally {
        listener.close();
        forwarding.shutdownNow();
      }
    }
  }

  @Test
  void reconnectChecksEvictionEvenWhenTheRedisProcessIsUnchanged() {
    gameSession
        .withPropertyValues(endpoint("coord", COORDINATION))
        .withPropertyValues(endpoint("cache", CACHE))
        .run(context -> {
          var check = context.getBean("coordinationRedisHealthIndicator", HealthIndicator.class);
          var values =
              context
                  .getBean("coordinationStringRedisTemplate", StringRedisTemplate.class)
                  .opsForValue();
          String key = "reconnect-test";
          values.set(key, "first");
          assertThat(redis(COORDINATION, "GET", key).strip()).isEqualTo("first");
          assertThat(status(check)).isEqualTo(Status.UP);
          String runId =
              redis(COORDINATION, "INFO", "server")
                  .lines()
                  .filter(line -> line.startsWith("run_id:"))
                  .findFirst()
                  .orElseThrow();

          // The cached run_id proves role separation, but the policy can change in place.
          CompletableFuture<Void> held;
          try {
            assertThat(
                    redis(COORDINATION, "CONFIG", "SET", "maxmemory-policy", "allkeys-lru").strip())
                .isEqualTo("OK");
            assertThat(redis(COORDINATION, "--raw", "CLIENT", "KILL", "TYPE", "normal").strip())
                .matches("[1-9][0-9]*");
            held =
                CompletableFuture.runAsync(
                    () -> values.set(key, "second"), Thread::startVirtualThread);
            assertThatThrownBy(() -> held.get(1, TimeUnit.SECONDS))
                .isInstanceOf(TimeoutException.class);
            awaitStatus(check, Status.DOWN);
            assertThat(redis(COORDINATION, "GET", key).strip()).isEqualTo("first");
          } finally {
            redis(COORDINATION, "CONFIG", "SET", "maxmemory-policy", "noeviction");
          }

          held.get(45, TimeUnit.SECONDS);
          awaitStatus(check, Status.UP);
          assertThat(redis(COORDINATION, "GET", key).strip()).isEqualTo("second");
          assertThat(redis(COORDINATION, "INFO", "server")).contains(runId);
        });
  }

  /** The cache's address moves to the Coordination server that was already checked. */
  @Test
  void aCacheThatMovesOntoCoordinationIsRefusedAlone() throws Exception {
    try (var listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var forwarding = Executors.newVirtualThreadPerTaskExecutor()) {
      var server = new AtomicReference<GenericContainer<?>>(CACHE);
      forwarding.execute(() -> acceptRedis(listener, forwarding, server::get));
      try {
        gameSession
            .withUserConfiguration(Consumers.class)
            .withPropertyValues(endpoint("coord", COORDINATION))
            .withPropertyValues(
                "firemud.redis.cache.host=" + listener.getInetAddress().getHostAddress(),
                "firemud.redis.cache.port=" + listener.getLocalPort())
            .run(context -> {
              var coordination =
                  context.getBean("coordinationRedisHealthIndicator", HealthIndicator.class);
              var cache = context.getBean("cacheRedisHealthIndicator", HealthIndicator.class);
              var queue = context.getBean(TickQueueControlService.class);
              var limits = context.getBean(IpConnectionLimiterImpl.class);
              assertThat(limits.tryRegister("192.0.2.1", 7L)).isTrue();
              enqueue(queue, "first");

              server.set(COORDINATION);
              redis(CACHE, "CLIENT", "KILL", "TYPE", "normal");
              awaitStatus(cache, Status.DOWN);
              var held =
                  CompletableFuture.supplyAsync(
                      () -> limits.tryRegister("192.0.2.2", 8L), forwarding);
              Thread.sleep(1500);
              assertThat(held).isNotDone();

              // Coordination goes on, on a new connection as well.
              redis(COORDINATION, "CLIENT", "KILL", "TYPE", "normal");
              awaitStatus(coordination, Status.UP);
              enqueue(queue, "second");
              assertThat(redis(COORDINATION, "KEYS", "*"))
                  .contains("gamesession:tick:queue:42")
                  .doesNotContain("ipconn:", "sessionip:");

              server.set(CACHE);
              assertThat(held.get(45, TimeUnit.SECONDS)).isTrue();
              awaitStatus(cache, Status.UP);
              assertThat(redis(CACHE, "KEYS", "*")).contains("ipconn:192.0.2.2");
              assertThat(redis(COORDINATION, "KEYS", "*")).doesNotContain("ipconn:");
            });
      } finally {
        listener.close();
        forwarding.shutdownNow();
      }
    }
  }

  private static void enqueue(TickQueueControlService queue, String commandId) {
    queue.enqueueCommand(42L, 9001L, commandId, "look", false);
  }

  private static void awaitStatus(HealthIndicator check, Status expected) throws Exception {
    for (long end = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        status(check) != expected && System.nanoTime() < end; ) {
      Thread.sleep(250);
    }
    assertThat(status(check)).isEqualTo(expected);
  }

  private static Status status(HealthIndicator check) {
    return Objects.requireNonNull(check.health()).getStatus();
  }

  private static String[] endpoint(String role, GenericContainer<?> server) {
    return new String[] {
      "firemud.redis." + role + ".host=" + server.getHost(),
      "firemud.redis." + role + ".port=" + server.getMappedPort(REDIS_PORT)
    };
  }

  private static String redis(GenericContainer<?> server, String... command) throws Exception {
    var arguments = new ArrayList<>(List.of("redis-cli"));
    arguments.addAll(List.of(command));
    return server.execInContainer(arguments.toArray(String[]::new)).getStdout();
  }

  @Configuration(proxyBeanMethods = false)
  @Import({
    TickQueueControlService.class,
    SessionRateLimiterImpl.class,
    IpConnectionLimiterImpl.class
  })
  static class Consumers {
    @Bean
    GameplayCommandRepository gameplayCommandRepository() {
      var commands = mock(GameplayCommandRepository.class);
      when(commands.lockAcceptedCommandForStaging(anyLong(), anyLong(), any(), any(), anyBoolean()))
          .thenReturn(true);
      when(commands.markAcceptedCommandStaged(anyLong(), anyLong(), any(), any(Instant.class)))
          .thenReturn(true);
      return commands;
    }

    @Bean
    GameInstanceRepository gameInstanceRepository() {
      return mock(GameInstanceRepository.class);
    }

    @Bean
    RuntimeRegionStatusRepository runtimeRegionStatusRepository() {
      return mock(RuntimeRegionStatusRepository.class);
    }

    @Bean
    SessionAuthenticationService sessionAuthenticationService() {
      return mock(SessionAuthenticationService.class);
    }

    @Bean
    RuntimeIdentity runtimeIdentity() {
      return new RuntimeIdentity(
          "game-session-service", "role-test", "test-host", Instant.EPOCH, null, null, null);
    }

    @Bean(destroyMethod = "shutdownNow")
    ScheduledExecutorService queueLockRenewalExecutor() {
      return Executors.newSingleThreadScheduledExecutor();
    }
  }
}
