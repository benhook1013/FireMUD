package net.firedevops.firemud.socialgroups.config;

import net.firedevops.firemud.common.config.CacheRedisConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Social only caches chat history. */
@Configuration(proxyBeanMethods = false)
@Import(CacheRedisConfiguration.class)
public class RedisRoles {}
