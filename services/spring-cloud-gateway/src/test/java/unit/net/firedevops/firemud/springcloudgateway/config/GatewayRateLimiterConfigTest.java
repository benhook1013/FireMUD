package net.firedevops.firemud.springcloudgateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import net.firedevops.firemud.springcloudgateway.filter.HeaderTrustFilter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class GatewayRateLimiterConfigTest {
  private static final String X_FORWARDED_FOR = "X-Forwarded-For";

  @Test
  void prefersGatewayVerifiedClientIp() {
    KeyResolver resolver = new GatewayRateLimiterConfig().gatewayClientIpKeyResolver();
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/account/auth/player-bootstrap")
                .header("X-Client-IP", "203.0.113.42")
                .header(X_FORWARDED_FOR, "203.0.113.99")
                .remoteAddress(new InetSocketAddress("192.0.2.20", 1234))
                .build());

    exchange.getAttributes().put(HeaderTrustFilter.VERIFIED_CLIENT_IP_ATTRIBUTE, "198.51.100.10");
    String key = resolver.resolve(exchange).block();

    assertThat(key).isEqualTo("198.51.100.10");
  }

  @Test
  void fallsBackToSocketPeerWhenClientIdentityWasNotVerified() {
    KeyResolver resolver = new GatewayRateLimiterConfig().gatewayClientIpKeyResolver();
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/account/auth/player-bootstrap")
                .header(X_FORWARDED_FOR, "203.0.113.77, 10.0.0.1")
                .header("X-Client-IP", "203.0.113.42")
                .remoteAddress(new InetSocketAddress("192.0.2.20", 1234))
                .build());

    String key = resolver.resolve(exchange).block();

    assertThat(key).isEqualTo("192.0.2.20");
  }

  @Test
  void ignoresForwardedHeaderWithoutTransportAddress() {
    KeyResolver resolver = new GatewayRateLimiterConfig().gatewayClientIpKeyResolver();
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/account/auth/verify-email")
                .header(X_FORWARDED_FOR, "203.0.113.77")
                .build());
    assertThat(resolver.resolve(exchange).block()).isEqualTo("unknown-client");
  }

  @Test
  void readsOnlyTheCanonicalBoundedRequestRateLimiterDefaults() {
    GatewayProperties properties = new GatewayProperties();
    FilterDefinition limiter = new FilterDefinition("RequestRateLimiter");
    limiter.setArgs(
        Map.of(
            "redis-rate-limiter.replenishRate", "20",
            "redis-rate-limiter.burstCapacity", "40"));
    properties.setDefaultFilters(List.of(limiter));

    var arguments = GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties);

    assertThat(arguments.replenishRate()).isEqualTo(20);
    assertThat(arguments.burstCapacity()).isEqualTo(40L);
    assertThat(arguments.requestedTokens()).isEqualTo(1);
  }

  @Test
  void usesSpringBurstDefaultWhenOmitted() {
    var raw = Map.of("redis-rate-limiter.replenishRate", "2");
    var spring =
        new Binder(new MapConfigurationPropertySource(raw))
            .bind("redis-rate-limiter", Bindable.of(RedisRateLimiter.Config.class))
            .get();
    GatewayProperties properties = new GatewayProperties();
    FilterDefinition limiter = new FilterDefinition("RequestRateLimiter");
    limiter.setArgs(raw);
    properties.setDefaultFilters(List.of(limiter));

    var arguments = GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties);
    assertThat(arguments.burstCapacity()).isEqualTo(spring.getBurstCapacity()).isEqualTo(1L);
    assertThat(arguments.explicitBurstCapacity()).isFalse();
    assertThat(arguments.requestedTokens()).isEqualTo(spring.getRequestedTokens()).isEqualTo(1);
  }

  @Test
  void preservesConfiguredRequestedTokensWhenPresent() {
    GatewayProperties properties = new GatewayProperties();
    FilterDefinition limiter = limiter("20", "40");
    limiter.getArgs().put("redis-rate-limiter.requestedTokens", "2");
    properties.setDefaultFilters(List.of(limiter));

    var arguments = GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties);

    assertThat(arguments.requestedTokens()).isEqualTo(2);
  }

  @Test
  void matchesSpringNumericBindingForWhitespaceInQuotedOverrides() {
    var raw =
        Map.of(
            "redis-rate-limiter.replenish-rate", " 20 ",
            "redis-rate-limiter.burst-capacity", " 40 ",
            "redis-rate-limiter.requested-tokens", " 2 ");
    var spring =
        new Binder(new MapConfigurationPropertySource(raw))
            .bind("redis-rate-limiter", Bindable.of(RedisRateLimiter.Config.class))
            .get();
    GatewayProperties properties = new GatewayProperties();
    FilterDefinition limiter = new FilterDefinition("RequestRateLimiter");
    limiter.setArgs(new java.util.HashMap<>(raw));
    properties.setDefaultFilters(List.of(limiter));

    var receiving = GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties);

    assertThat(receiving.replenishRate()).isEqualTo(spring.getReplenishRate()).isEqualTo(20);
    assertThat(receiving.burstCapacity()).isEqualTo(spring.getBurstCapacity()).isEqualTo(40);
    assertThat(receiving.requestedTokens()).isEqualTo(spring.getRequestedTokens()).isEqualTo(2);
  }

  @Test
  void requiresTheExactGatewayFilterFactoryName() {
    GatewayProperties properties = new GatewayProperties();
    var limiter = limiter("20", "40");
    limiter.setName("requestratelimiter");
    properties.setDefaultFilters(List.of(limiter));

    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void readsSpringRelaxedNamesButRefusesDuplicateAliases() {
    GatewayProperties properties = new GatewayProperties();
    var limiter = new FilterDefinition("RequestRateLimiter");
    limiter.setArgs(
        new java.util.HashMap<>(
            Map.of(
                "redis-rate-limiter.replenish-rate", "20",
                "redis-rate-limiter.burst-capacity", "40",
                "redis-rate-limiter.requested-tokens", "2")));
    properties.setDefaultFilters(List.of(limiter));

    var arguments = GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties);
    assertThat(arguments.replenishRate()).isEqualTo(20);
    assertThat(arguments.burstCapacity()).isEqualTo(40L);
    assertThat(arguments.requestedTokens()).isEqualTo(2);

    limiter.getArgs().put("redis-rate-limiter.requestedTokens", "3");
    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void rejectsRequestedTokensAboveBurstAndAllowsEqualityAtSupportedBounds() {
    GatewayProperties oversizedRequest = new GatewayProperties();
    FilterDefinition oversizedLimiter = limiter("20", "40");
    oversizedLimiter.getArgs().put("redis-rate-limiter.requestedTokens", "41");
    oversizedRequest.setDefaultFilters(List.of(oversizedLimiter));

    GatewayProperties equalityAtMaximumBounds = new GatewayProperties();
    FilterDefinition maximumLimiter =
        limiter(Integer.toString(Integer.MAX_VALUE), Long.toString(9_007_199_254_740_991L));
    maximumLimiter
        .getArgs()
        .put("redis-rate-limiter.requestedTokens", Integer.toString(Integer.MAX_VALUE));
    equalityAtMaximumBounds.setDefaultFilters(List.of(maximumLimiter));

    GatewayProperties equality = new GatewayProperties();
    FilterDefinition equalityLimiter = limiter("20", "40");
    equalityLimiter.getArgs().put("redis-rate-limiter.requestedTokens", "40");
    equality.setDefaultFilters(List.of(equalityLimiter));

    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(oversizedRequest))
        .isInstanceOf(IllegalStateException.class);
    var arguments =
        GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(equalityAtMaximumBounds);
    assertThat(arguments.replenishRate()).isEqualTo(Integer.MAX_VALUE);
    assertThat(arguments.burstCapacity()).isEqualTo(9_007_199_254_740_991L);
    assertThat(arguments.requestedTokens()).isEqualTo(Integer.MAX_VALUE);
    GatewayProperties beyondRedisRange = new GatewayProperties();
    beyondRedisRange.setDefaultFilters(
        List.of(limiter(Integer.toString(Integer.MAX_VALUE), "9007199254740992")));
    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(beyondRedisRange))
        .isInstanceOf(IllegalStateException.class);
    assertThat(
            GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(equality).requestedTokens())
        .isEqualTo(40);
  }

  @Test
  void requiresPositiveAndBoundedRedisBucketLifetime() {
    GatewayProperties properties = new GatewayProperties();
    properties.setDefaultFilters(List.of(limiter("3", "1")));
    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties))
        .isInstanceOf(IllegalStateException.class);
    properties.setDefaultFilters(List.of(limiter("2", "2147483648")));
    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties))
        .isInstanceOf(IllegalStateException.class);

    properties.setDefaultFilters(List.of(limiter("2", "1")));
    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties))
        .isInstanceOf(IllegalStateException.class);
    properties.setDefaultFilters(List.of(limiter("1", "1")));
    assertThat(
            GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties).burstCapacity())
        .isEqualTo(1);
    properties.setDefaultFilters(List.of(limiter("2", Integer.toString(Integer.MAX_VALUE))));
    assertThat(
            GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(properties).burstCapacity())
        .isEqualTo(Integer.MAX_VALUE);
  }

  @Test
  void rejectsMissingDuplicateOrNonpositiveDefaultRateLimiterConfiguration() {
    GatewayProperties missing = new GatewayProperties();
    missing.setDefaultFilters(List.of());

    GatewayProperties duplicate = new GatewayProperties();
    duplicate.setDefaultFilters(List.of(limiter("20", "40"), limiter("10", "20")));

    GatewayProperties malformed = new GatewayProperties();
    malformed.setDefaultFilters(List.of(limiter("0", "40")));

    GatewayProperties unsupported = new GatewayProperties();
    FilterDefinition unsupportedLimiter = limiter("20", "40");
    unsupportedLimiter.getArgs().put("key-resolver", "customKeyResolver");
    unsupported.setDefaultFilters(List.of(unsupportedLimiter));

    assertThatThrownBy(() -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(missing))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(duplicate))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(malformed))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> GatewayRateLimiterConfig.defaultRequestRateLimiterArguments(unsupported))
        .isInstanceOf(IllegalStateException.class);
  }

  private static FilterDefinition limiter(String replenishRate, String burstCapacity) {
    FilterDefinition limiter = new FilterDefinition("RequestRateLimiter");
    limiter.setArgs(
        new java.util.HashMap<>(
            Map.of(
                "redis-rate-limiter.replenishRate", replenishRate,
                "redis-rate-limiter.burstCapacity", burstCapacity)));
    return limiter;
  }
}
