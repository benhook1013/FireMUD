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

  /** Uses only servers that {@link CoordinationRedisGate} has checked. */
  @Bean(defaultCandidate = false)
  @CoordinationRedis
  LettuceConnectionFactory coordinationRedisConnectionFactory(CoordinationRedisGate gate) {
    return gate.client();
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

  @Bean(defaultCandidate = false)
  @CoordinationRedis
  RedisRoleUpProbe coordinationRedisUpProbe(@CoordinationRedis RedisConnectionFactory factory) {
    return new RedisRoleUpProbe("coordination", factory);
  }

  @Bean
  Gauge coordinationRedisUpGauge(
      @CoordinationRedis RedisRoleUpProbe probe, MeterRegistry registry) {
    return RedisRoleClients.upGauge("coordination", probe, registry);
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
