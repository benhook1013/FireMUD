package net.firedevops.firemud.accountservice.config;

import net.firedevops.firemud.common.config.CoordinationRedisConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** Account keeps its session projections in Coordination Redis and uses no cache client here. */
@Configuration(proxyBeanMethods = false)
@Import(CoordinationRedisConfiguration.class)
public class RedisRoles {}
