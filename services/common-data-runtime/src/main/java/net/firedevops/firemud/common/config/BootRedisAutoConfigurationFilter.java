package net.firedevops.firemud.common.config;

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;

/**
 * Keeps Spring Boot's own Redis client out of services on this runtime. Boot would otherwise add an
 * ambient client with no role, pointed at localhost. An application that configures Boot's client
 * itself, as Gateway does, keeps it.
 */
final class BootRedisAutoConfigurationFilter
    implements AutoConfigurationImportFilter, EnvironmentAware {
  private static final String BOOT_REDIS =
      "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration";

  private boolean bootClientConfigured;

  @Override
  public void setEnvironment(Environment environment) {
    bootClientConfigured =
        environment.containsProperty("spring.data.redis.host")
            || environment.containsProperty("spring.data.redis.url");
  }

  @Override
  public boolean[] match(String[] autoConfigurationClasses, AutoConfigurationMetadata metadata) {
    var matches = new boolean[autoConfigurationClasses.length];
    for (int i = 0; i < matches.length; i++) {
      var candidate = autoConfigurationClasses[i];
      matches[i] = bootClientConfigured || candidate == null || !candidate.equals(BOOT_REDIS);
    }
    return matches;
  }
}
