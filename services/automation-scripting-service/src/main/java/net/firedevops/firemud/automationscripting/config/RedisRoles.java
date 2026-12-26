package net.firedevops.firemud.automationscripting.config;

import net.firedevops.firemud.common.config.CacheRedisConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Automation's queue pointers, quotas and capacity leases are all rebuildable cache state. */
@Configuration(proxyBeanMethods = false)
@Import(CacheRedisConfiguration.class)
public class RedisRoles {}
