package net.firedevops.firemud.springcloudgateway.config;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.util.NumberUtils;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** Canonical low-cardinality key resolution for gateway-wide request rate limiting. */
@Configuration
public class GatewayRateLimiterConfig {
  private static final String X_FORWARDED_FOR = "X-Forwarded-For";
  private static final String UNKNOWN_CLIENT_KEY = "unknown-client";
  private static final String RATE_LIMITER_FILTER = "RequestRateLimiter";
  private static final ConfigurationPropertyName REPLENISH_RATE =
      ConfigurationPropertyName.of("redis-rate-limiter.replenish-rate");
  private static final ConfigurationPropertyName BURST_CAPACITY =
      ConfigurationPropertyName.of("redis-rate-limiter.burst-capacity");
  private static final ConfigurationPropertyName REQUESTED_TOKENS =
      ConfigurationPropertyName.of("redis-rate-limiter.requested-tokens");
  private static final Set<ConfigurationPropertyName> LIMITER_ARGUMENTS =
      Set.of(REPLENISH_RATE, BURST_CAPACITY, REQUESTED_TOKENS);
  // Spring Cloud Gateway's Redis Lua limiter rejects values above the exact integer range.
  private static final long REDIS_MAX_EXACT_BURST = 9_007_199_254_740_991L;
  // Cap persisted bucket lifetime to a positive signed 32-bit number of seconds.
  private static final int MAX_BUCKET_TTL_SECONDS = Integer.MAX_VALUE;

  @Bean
  KeyResolver gatewayClientIpKeyResolver() {
    return exchange -> Mono.just(resolveClientKey(exchange));
  }

  static DefaultRequestRateLimiterArguments defaultRequestRateLimiterArguments(
      GatewayProperties properties) {
    if (properties == null) throw invalidRateLimiterConfiguration();
    List<FilterDefinition> filters = properties.getDefaultFilters();
    if (filters == null) throw invalidRateLimiterConfiguration();
    List<FilterDefinition> matches =
        filters.stream().filter(filter -> RATE_LIMITER_FILTER.equals(filter.getName())).toList();
    if (matches.size() != 1) throw invalidRateLimiterConfiguration();
    Map<String, String> raw = matches.getFirst().getArgs();
    if (raw == null) throw invalidRateLimiterConfiguration();
    Map<ConfigurationPropertyName, String> args = new HashMap<>();
    for (var argument : raw.entrySet()) {
      if (argument.getKey() == null || argument.getValue() == null) {
        throw invalidRateLimiterConfiguration();
      }
      var name = ConfigurationPropertyName.adapt(argument.getKey(), '.');
      if (!LIMITER_ARGUMENTS.contains(name)
          || args.putIfAbsent(name, argument.getValue()) != null) {
        throw invalidRateLimiterConfiguration();
      }
    }
    int replenishRate = parsePositiveInt(args.get(REPLENISH_RATE));
    long burstCapacity = parsePositiveLong(args.getOrDefault(BURST_CAPACITY, "1"));
    int requestedTokens = parsePositiveInt(args.getOrDefault(REQUESTED_TOKENS, "1"));
    boolean explicitBurstCapacity = args.containsKey(BURST_CAPACITY);
    if ((explicitBurstCapacity && burstCapacity < replenishRate)
        || requestedTokens > burstCapacity
        || burstCapacity > REDIS_MAX_EXACT_BURST) {
      throw invalidRateLimiterConfiguration();
    }
    // Match the installed Lua script: zero TTL skips persisting the bucket.
    double ttlSeconds = Math.floor(((double) burstCapacity / replenishRate) * 2);
    if (ttlSeconds < 1 || ttlSeconds > MAX_BUCKET_TTL_SECONDS) {
      throw invalidRateLimiterConfiguration();
    }
    return new DefaultRequestRateLimiterArguments(
        replenishRate, burstCapacity, requestedTokens, explicitBurstCapacity);
  }

  private static int parsePositiveInt(String value) {
    try {
      // Match Spring's standard String-to-number conversion used by Gateway binding.
      int parsed = NumberUtils.parseNumber(value, Integer.class);
      if (parsed <= 0) throw invalidRateLimiterConfiguration();
      return parsed;
    } catch (IllegalArgumentException malformed) {
      throw invalidRateLimiterConfiguration();
    }
  }

  private static long parsePositiveLong(String value) {
    try {
      long parsed = NumberUtils.parseNumber(value, Long.class);
      if (parsed <= 0L) throw invalidRateLimiterConfiguration();
      return parsed;
    } catch (IllegalArgumentException malformed) {
      throw invalidRateLimiterConfiguration();
    }
  }

  private static IllegalStateException invalidRateLimiterConfiguration() {
    return new IllegalStateException("Canonical Gateway rate-limit configuration is required");
  }

  record DefaultRequestRateLimiterArguments(
      int replenishRate, long burstCapacity, int requestedTokens, boolean explicitBurstCapacity) {
    DefaultRequestRateLimiterArguments(int replenishRate, long burstCapacity, int requestedTokens) {
      this(replenishRate, burstCapacity, requestedTokens, true);
    }
  }

  private String resolveClientKey(ServerWebExchange exchange) {
    String clientIp = exchange.getRequest().getHeaders().getFirst("X-Client-IP");
    if (clientIp != null && !clientIp.isBlank()) {
      return clientIp.trim();
    }

    clientIp = firstForwardedFor(exchange.getRequest().getHeaders());
    if (clientIp != null) {
      return clientIp;
    }

    InetSocketAddress remoteAddress = exchange.getRequest().getRemoteAddress();
    if (remoteAddress != null && remoteAddress.getAddress() != null) {
      return remoteAddress.getAddress().getHostAddress();
    }
    return UNKNOWN_CLIENT_KEY;
  }

  private String firstForwardedFor(HttpHeaders headers) {
    String xff = headers.getFirst(X_FORWARDED_FOR);
    if (xff == null || xff.isBlank()) {
      return null;
    }
    String[] segments = xff.split(",");
    if (segments.length == 0) {
      return null;
    }
    String candidate = segments[0].trim();
    return candidate.isEmpty() ? null : candidate;
  }
}
