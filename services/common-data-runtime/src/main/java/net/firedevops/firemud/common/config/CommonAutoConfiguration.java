package net.firedevops.firemud.common.config;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Optional;
import net.firedevops.firemud.cache.LookCacheService;
import net.firedevops.firemud.cache.RedisLookCacheService;
import net.firedevops.firemud.cache.RedisScreenBufferService;
import net.firedevops.firemud.cache.ScreenBufferService;
import net.firedevops.firemud.common.conflict.ConflictTracker;
import net.firedevops.firemud.common.conflict.RedisConflictTracker;
import net.firedevops.firemud.common.redis.CacheRedis;
import net.firedevops.firemud.common.redis.CoordinationRedis;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.ObjectMapper;

@AutoConfiguration
@AutoConfigureAfter(RedisRoleAutoConfiguration.class)
@EnableConfigurationProperties({
  FiremudReconnectionProperties.class,
  FiremudCommandHistoryProperties.class
})
@Import(CommonCoreAutoConfiguration.class)
public class CommonAutoConfiguration {

  @Bean
  @ConditionalOnBean(CoordinationRedisConfiguration.class)
  @ConditionalOnMissingBean(ConflictTracker.class)
  public ConflictTracker conflictTracker(
      @CoordinationRedis StringRedisTemplate redisTemplate, MeterRegistry meterRegistry) {
    return new RedisConflictTracker(redisTemplate, meterRegistry);
  }

  @Bean
  @ConditionalOnBean(CacheRedisConfiguration.class)
  @ConditionalOnMissingBean(LookCacheService.class)
  public LookCacheService lookCacheService(
      @CacheRedis StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
    return new RedisLookCacheService(redisTemplate, objectMapper);
  }

  @Bean
  @ConditionalOnBean(CacheRedisConfiguration.class)
  @ConditionalOnMissingBean(ScreenBufferService.class)
  public ScreenBufferService screenBufferService(
      @CacheRedis StringRedisTemplate redisTemplate,
      ObjectMapper objectMapper,
      ReconnectionSettingsResolver reconnectionSettingsResolver) {
    return new RedisScreenBufferService(redisTemplate, objectMapper, reconnectionSettingsResolver);
  }

  @Bean
  @ConditionalOnMissingBean(ReconnectionSettingsResolver.class)
  public ReconnectionSettingsResolver reconnectionSettingsResolver(
      FiremudReconnectionProperties properties) {
    return (tenantId, gameInstanceId) -> properties;
  }

  @Bean
  @ConditionalOnMissingBean(ScreenBufferService.class)
  public ScreenBufferService noopScreenBufferService() {
    return new ScreenBufferService() {
      @Override
      public void append(
          long tenantId,
          long gameInstanceId,
          long characterId,
          java.util.List<ScreenBufferService.BufferedEntry> entries) {}

      @Override
      public void replace(
          long tenantId,
          long gameInstanceId,
          long characterId,
          java.util.List<ScreenBufferService.BufferedEntry> entries) {}

      @Override
      public Optional<BufferedScreen> get(long tenantId, long gameInstanceId, long characterId) {
        return Optional.empty();
      }

      @Override
      public void clear(long tenantId, long gameInstanceId, long characterId) {}
    };
  }
}
