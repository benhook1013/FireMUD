package net.firedevops.firemud.entitymanagement.config;

import net.firedevops.firemud.common.config.CacheRedisConfiguration;
import net.firedevops.firemud.common.config.CoordinationRedisConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Entity keeps tick locks in Coordination Redis; entity graphs are cached. */
@Configuration(proxyBeanMethods = false)
@Import({CoordinationRedisConfiguration.class, CacheRedisConfiguration.class})
public class RedisRoles {}
