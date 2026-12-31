package net.firedevops.firemud.common.config;

import io.lettuce.core.resource.ClientResources;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

/** Builds the parts of one role's client. */
final class RedisRoleClients {
  private RedisRoleClients() {}

  static LettuceConnectionFactory connectionFactory(
      String environmentPrefix, RedisProperties.Role role, ClientResources resources) {
    if (!RedisRoleEndpoint.isConfigured(role)) {
      throw new IllegalStateException(
          "This service needs %1$s_HOST and %1$s_PORT, or %1$s_URL.".formatted(environmentPrefix));
    }
    return RedisRoleEndpoint.of(role).connectionFactory(resources);
  }

  static RedisTemplate<String, Object> objectTemplate(RedisConnectionFactory factory) {
    var template = new RedisTemplate<String, Object>();
    template.setConnectionFactory(factory);
    return template;
  }

  static Gauge upGauge(String role, RedisRoleUpProbe probe, MeterRegistry registry) {
    return Gauge.builder("redis.up", probe, RedisRoleUpProbe::value)
        .tag("redis_role", role)
        .register(registry);
  }
}
