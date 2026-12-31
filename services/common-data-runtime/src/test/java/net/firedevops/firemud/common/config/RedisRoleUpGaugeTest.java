package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.redis.CacheRedis;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

class RedisRoleUpGaugeTest {
  @Test
  void scrapeDoesNotWaitForStalledConnectionAndClosingTheContextInterruptsTheProbe()
      throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    var factory = mock(LettuceConnectionFactory.class);
    // Lettuce stops under the same lock that getConnection holds while connecting.
    // Bound the wait here so a late interrupt fails the test instead of hanging shutdown.
    var releasedDuringStop = new AtomicBoolean();
    when(factory.isRunning()).thenReturn(true);
    doAnswer(
            invocation -> {
              releasedDuringStop.set(interrupted.await(2, TimeUnit.SECONDS));
              invocation.getArgument(0, Runnable.class).run();
              return null;
            })
        .when(factory)
        .stop(any(Runnable.class));
    when(factory.getConnection())
        .thenAnswer(invocation -> {
          entered.countDown();
          try {
            release.await();
            throw new IllegalStateException("Connection unavailable");
          } catch (InterruptedException e) {
            interrupted.countDown();
            throw e;
          }
        });

    try (var scrapes = Executors.newSingleThreadExecutor()) {
      try {
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RedisRoleAutoConfiguration.class))
            .withUserConfiguration(StalledCacheConfiguration.class)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
            .withBean(StalledFactory.class, () -> new StalledFactory(factory))
            .run(context -> {
              assertThat(context).hasNotFailed();
              var gauge =
                  context
                      .getBean(MeterRegistry.class)
                      .get("redis.up")
                      .tag("redis_role", "cache")
                      .gauge();
              var scrape = scrapes.submit(gauge::value);
              try {
                assertThat(scrape.get(2, TimeUnit.SECONDS)).isZero();
                assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                assertThat(scrapes.submit(gauge::value).get(2, TimeUnit.SECONDS)).isZero();
              } finally {
                scrape.cancel(true);
              }
            });
        assertThat(releasedDuringStop).isTrue();
      } finally {
        release.countDown();
      }
    }
  }

  @Test
  void readingsAreRoleLocalFailClosedAndRecoverOnlyAfterFreshSuccessfulProbe() {
    var now = new AtomicLong();
    var cacheFactory = mock(RedisConnectionFactory.class);
    var coordinationFactory = mock(RedisConnectionFactory.class);
    var cacheConnection = mock(RedisConnection.class);
    var coordinationConnection = mock(RedisConnection.class);
    when(cacheFactory.getConnection()).thenReturn(cacheConnection);
    when(coordinationFactory.getConnection()).thenReturn(coordinationConnection);
    when(cacheConnection.ping())
        .thenReturn("PONG")
        .thenThrow(new IllegalStateException("Redis unavailable"))
        .thenReturn("not PONG")
        .thenReturn("pong");
    when(coordinationConnection.ping()).thenReturn("PONG");

    var cache = new RedisRoleUpProbe("cache", cacheFactory, now::get);
    var coordination = new RedisRoleUpProbe("coordination", coordinationFactory, now::get);
    var registry = new SimpleMeterRegistry();
    try {
      var cacheGauge = RedisRoleClients.upGauge("cache", cache, registry);
      var coordinationGauge = RedisRoleClients.upGauge("coordination", coordination, registry);
      assertThat(cacheGauge.value()).isZero();
      assertThat(coordinationGauge.value()).isZero();
      verifyNoInteractions(cacheFactory, coordinationFactory);

      cache.refresh();
      assertThat(cacheGauge.value()).isEqualTo(1.0);
      assertThat(coordinationGauge.value()).isZero();

      now.addAndGet(Duration.ofSeconds(10).toNanos());
      assertThat(cacheGauge.value()).isZero();
      coordination.refresh();
      assertThat(coordinationGauge.value()).isEqualTo(1.0);
      assertThat(cacheGauge.value()).isZero();

      cache.refresh();
      assertThat(cacheGauge.value()).isZero();
      cache.refresh();
      assertThat(cacheGauge.value()).isZero();
      cache.refresh();
      assertThat(cacheGauge.value()).isEqualTo(1.0);
      assertThat(coordinationGauge.value()).isEqualTo(1.0);
      verify(cacheFactory, times(4)).getConnection();
      verify(cacheConnection, times(4)).close();
      verify(coordinationFactory).getConnection();
      verify(coordinationConnection).close();

      cache.destroy();
      assertThat(cacheGauge.value()).isZero();
      assertThat(coordinationGauge.value()).isEqualTo(1.0);
    } finally {
      cache.destroy();
      coordination.destroy();
      registry.close();
    }
  }

  private record StalledFactory(LettuceConnectionFactory factory) {}

  @Configuration(proxyBeanMethods = false)
  static class StalledCacheConfiguration extends CacheRedisConfiguration {
    private final LettuceConnectionFactory stalled;

    StalledCacheConfiguration(StalledFactory stalled) {
      this.stalled = stalled.factory();
    }

    @Override
    @Bean(defaultCandidate = false)
    @CacheRedis
    LettuceConnectionFactory cacheRedisConnectionFactory(
        RedisProperties properties,
        ClientResources resources,
        @Nullable CoordinationRedisGate coordination) {
      return stalled;
    }
  }
}
