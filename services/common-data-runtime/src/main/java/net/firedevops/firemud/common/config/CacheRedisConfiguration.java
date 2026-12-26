package net.firedevops.firemud.common.config;

import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import net.firedevops.firemud.common.redis.CacheRedis;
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
  @Bean(defaultCandidate = false)
  @CacheRedis
  LettuceConnectionFactory cacheRedisConnectionFactory(
      RedisProperties properties, ClientResources resources) {
    return RedisRoleClients.connectionFactory(
        "FIREMUD_REDIS_CACHE", properties.getCache(), resources);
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

  @Bean
  Gauge cacheRedisUpGauge(@CacheRedis RedisConnectionFactory factory, MeterRegistry registry) {
    return RedisRoleClients.upGauge("cache", factory, registry);
  }

  @Bean
  DataRedisHealthIndicator cacheRedisHealthIndicator(@CacheRedis RedisConnectionFactory factory) {
    return new DataRedisHealthIndicator(factory);
  }
}
