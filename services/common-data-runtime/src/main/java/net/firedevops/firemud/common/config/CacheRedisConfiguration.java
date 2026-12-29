package net.firedevops.firemud.common.config;

import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import net.firedevops.firemud.common.redis.CacheRedis;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.data.redis.health.DataRedisHealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The Cache/Rate-Limit Redis client, gauge and health check. A service that uses this role imports
 * it.
 *
 * <p>Injection points must name the role with {@link CacheRedis}; one that names none fails at
 * startup.
 */
@Configuration(proxyBeanMethods = false)
public class CacheRedisConfiguration {
  /** In a service that has both roles, refuses the process that Coordination Redis uses. */
  @Bean(defaultCandidate = false)
  @CacheRedis
  LettuceConnectionFactory cacheRedisConnectionFactory(
      RedisProperties properties,
      ClientResources resources,
      @Nullable CoordinationRedisGate coordination) {
    return RedisRoleClients.connectionFactory(
        "FIREMUD_REDIS_CACHE",
        properties.getCache(),
        coordination == null ? resources : coordination.cacheResources());
  }

  @Bean(defaultCandidate = false)
  @CacheRedis
  RedisTemplate<String, Object> cacheRedisTemplate(@CacheRedis RedisConnectionFactory factory) {
    return RedisRoleClients.objectTemplate(factory);
  }

  @Bean(defaultCandidate = false)
  @CacheRedis
  StringRedisTemplate cacheStringRedisTemplate(@CacheRedis RedisConnectionFactory factory) {
    return new StringRedisTemplate(factory);
  }

  @Bean(defaultCandidate = false)
  @CacheRedis
  RedisRoleUpProbe cacheRedisUpProbe(@CacheRedis RedisConnectionFactory factory) {
    return new RedisRoleUpProbe("cache", factory);
  }

  @Bean
  Gauge cacheRedisUpGauge(@CacheRedis RedisRoleUpProbe probe, MeterRegistry registry) {
    return RedisRoleClients.upGauge("cache", probe, registry);
  }

  @Bean
  DataRedisHealthIndicator cacheRedisHealthIndicator(@CacheRedis RedisConnectionFactory factory) {
    return new DataRedisHealthIndicator(factory);
  }
}
