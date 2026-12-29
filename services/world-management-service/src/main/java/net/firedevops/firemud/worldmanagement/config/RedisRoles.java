package net.firedevops.firemud.worldmanagement.config;

import net.firedevops.firemud.common.config.CacheRedisConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** World only caches rooms. */
@Configuration(proxyBeanMethods = false)
@Import(CacheRedisConfiguration.class)
public class RedisRoles {}
