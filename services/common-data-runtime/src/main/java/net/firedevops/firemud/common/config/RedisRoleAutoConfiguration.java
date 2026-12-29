package net.firedevops.firemud.common.config;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.lettuce.core.metrics.MicrometerCommandLatencyRecorder;
import io.lettuce.core.metrics.MicrometerOptions;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * What both Redis roles share, and the startup check that they are separate processes (ADR 0171).
 * The clients come from {@link CoordinationRedisConfiguration} and {@link CacheRedisConfiguration}.
 */
@AutoConfiguration(before = DatabaseAutoConfiguration.class)
@ConditionalOnClass(LettuceConnectionFactory.class)
@EnableConfigurationProperties(RedisProperties.class)
public class RedisRoleAutoConfiguration {
  private static final Logger LOGGER = LoggerFactory.getLogger(RedisRoleAutoConfiguration.class);

  @SuppressFBWarnings(
      value = "CT_CONSTRUCTOR_THROW",
      justification = "Startup must stop when both Redis roles use one endpoint")
  public RedisRoleAutoConfiguration(RedisProperties properties) {
    requireSeparateProcesses(properties);
  }

  private static void requireSeparateProcesses(RedisProperties properties) {
    if (!RedisRoleEndpoint.isConfigured(properties.getCoord())
        || !RedisRoleEndpoint.isConfigured(properties.getCache())) {
      return;
    }
    var coordination = RedisRoleEndpoint.of(properties.getCoord());
    var cache = RedisRoleEndpoint.of(properties.getCache());
    if (properties.isEphemeralTestSharedEndpoint()) {
      LOGGER.warn(
          "Coordination Redis ({}) and Cache/Rate-Limit Redis ({}) may share a process because firemud.redis.ephemeral-test-shared-endpoint is set. This run proves nothing about Redis role isolation.",
          coordination,
          cache);
    } else if (coordination.sameProcessAs(cache)) {
      throw new IllegalStateException(
          "Coordination Redis (%s) and Cache/Rate-Limit Redis (%s) are the same endpoint. Point FIREMUD_REDIS_COORD_* and FIREMUD_REDIS_CACHE_* at separate Redis processes."
              .formatted(coordination, cache));
    }
  }

  /**
   * A role-importing service must not also expose an ambient factory. In particular, an explicit
   * Spring Boot Redis host or URL opts into Boot's legacy client; fail before instantiation if both
   * were selected, rather than silently route an unqualified consumer to it.
   */
  @Bean
  static BeanFactoryPostProcessor rejectAmbientRedisWithRoleClients() {
    return beans -> {
      if (!beans.containsBeanDefinition("coordinationRedisConnectionFactory")
          && !beans.containsBeanDefinition("cacheRedisConnectionFactory")) {
        return;
      }
      for (String name : beans.getBeanNamesForType(RedisConnectionFactory.class, true, false)) {
        if (!name.equals("coordinationRedisConnectionFactory")
            && !name.equals("cacheRedisConnectionFactory")) {
          throw new IllegalStateException(
              "Named FireMUD Redis roles cannot share a context with an ambient Redis connection factory");
        }
      }
    };
  }

  @Bean
  @Lazy
  @ConditionalOnMissingBean
  public ClientResources lettuceClientResources(MeterRegistry registry) {
    return DefaultClientResources.builder()
        .commandLatencyRecorder(
            new MicrometerCommandLatencyRecorder(registry, MicrometerOptions.create()))
        .build();
  }
}
