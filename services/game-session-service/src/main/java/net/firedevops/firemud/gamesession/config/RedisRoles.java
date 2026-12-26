package net.firedevops.firemud.gamesession.config;

import net.firedevops.firemud.common.config.CacheRedisConfiguration;
import net.firedevops.firemud.common.config.CoordinationRedisConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Game Session keeps ticks and sessions in Coordination Redis; rate limits and screens are cached.
 */
@Configuration(proxyBeanMethods = false)
@Import({CoordinationRedisConfiguration.class, CacheRedisConfiguration.class})
public class RedisRoles {}
