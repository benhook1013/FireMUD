package net.firedevops.firemud.common.config;

import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import net.firedevops.firemud.common.redis.CoordinationRedis;
import org.springframework.boot.data.redis.health.DataRedisHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The Coordination Redis client, gauge and health check. A service that uses this role imports it.
 *
 * <p>Injection points must name the role with {@link CoordinationRedis}; one that names none fails
 * at startup.
 */
@Configuration(proxyBeanMethods = false)
public class CoordinationRedisConfiguration {
  @Bean
  CoordinationRedisGate coordinationRedisGate(
      RedisProperties properties, ClientResources resources) {
    return new CoordinationRedisGate(properties, resources);
  }

  /** Stays closed until {@link CoordinationRedisGate} has confirmed the server. */
  @Bean(defaultCandidate = false)
  @CoordinationRedis
  LettuceConnectionFactory coordinationRedisConnectionFactory(
      RedisProperties properties, ClientResources resources, CoordinationRedisGate gate) {
    var client =
        RedisRoleClients.connectionFactory("FIREMUD_REDIS_COORD", properties.getCoord(), resources);
    gate.openWhenSafe(client);
    return client;
  }

  @Bean(defaultCandidate = false)
  @CoordinationRedis
  RedisTemplate<String, Object> coordinationRedisTemplate(
      @CoordinationRedis RedisConnectionFactory factory) {
    return RedisRoleClients.objectTemplate(factory);
  }

  @Bean(defaultCandidate = false)
  @CoordinationRedis
  StringRedisTemplate coordinationStringRedisTemplate(
      @CoordinationRedis RedisConnectionFactory factory) {
    return new StringRedisTemplate(factory);
  }

  @Bean
  Gauge coordinationRedisUpGauge(
      @CoordinationRedis RedisConnectionFactory factory, MeterRegistry registry) {
    return RedisRoleClients.upGauge("coordination", factory, registry);
  }

  @Bean
  DataRedisHealthIndicator coordinationRedisHealthIndicator(
      @CoordinationRedis RedisConnectionFactory factory, CoordinationRedisGate gate) {
    return new DataRedisHealthIndicator(factory) {
      @Override
      protected void doHealthCheck(Health.Builder builder) throws Exception {
        gate.requireOpen();
        super.doHealthCheck(builder);
      }
    };
  }
}
