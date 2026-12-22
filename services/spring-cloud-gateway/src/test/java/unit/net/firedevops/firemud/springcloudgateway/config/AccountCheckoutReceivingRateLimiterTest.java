package net.firedevops.firemud.springcloudgateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.netty.channel.Channel;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.firedevops.firemud.springcloudgateway.controller.AccountCheckoutGatewayController;
import net.firedevops.firemud.springcloudgateway.filter.HeaderTrustFilter;
import net.firedevops.firemud.springcloudgateway.filter.TcpProxyTrustPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.core.annotation.AnnotationAwareOrderComparator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.SslInfo;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.handler.DefaultWebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;
import reactor.netty.http.server.HttpServerRequest;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;
import reactor.test.scheduler.VirtualTimeScheduler;

class AccountCheckoutReceivingRateLimiterTest {
  @ParameterizedTest
  @ValueSource(ints = {2_000, 500})
  void neverCompletingRedisDecisionTimesOutAndCancelsWithoutForwarding(int timeoutMillis) {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var script = tokenBucketScript();
    var cancelled = new AtomicBoolean();
    when(redis.execute(eq(script), anyList(), anyList()))
        .thenReturn(Flux.<List<Long>>never().doOnCancel(() -> cancelled.set(true)));
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("https://localhost/api/account/auth/login")
                .remoteAddress(new java.net.InetSocketAddress("192.0.2.123", 443)));
    var forwarded = new AtomicBoolean();
    var receiving = new AccountCheckoutReceivingProperties();
    receiving.setRateLimitDecisionTimeoutMs(timeoutMillis);
    StepVerifier.withVirtualTime(() ->
            configuredFilter(redis, script, receiving)
                .filter(
                    exchange,
                    ignored -> {
                      forwarded.set(true);
                      return Mono.empty();
                    }))
        .thenAwait(Duration.ofMillis(timeoutMillis - 1L))
        .then(() -> {
          assertThat(cancelled).isFalse();
          assertThat(exchange.getResponse().getStatusCode()).isNull();
        })
        .thenAwait(Duration.ofMillis(1))
        .expectComplete()
        .verify(Duration.ofSeconds(5));
    assertThat(cancelled).isTrue();
    assertThat(forwarded).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(exchange.getResponse().getHeaders().getCacheControl()).contains("no-store");
  }

  @Test
  void coldRedisAcquisitionDoesNotDelayFailClosedAdmission() throws Exception {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var script = tokenBucketScript();
    var acquisitionStarted = new CountDownLatch(1);
    var acquisitionFinished = new CountDownLatch(1);
    var releaseAcquisition =
        new CompletableFuture<Void>().completeOnTimeout(null, 5, TimeUnit.SECONDS);
    var acquisitionThread = new AtomicReference<Thread>();
    when(redis.execute(eq(script), anyList(), anyList()))
        .thenReturn(
            Flux.defer(() -> {
              acquisitionThread.set(Thread.currentThread());
              acquisitionStarted.countDown();
              releaseAcquisition.join();
              acquisitionFinished.countDown();
              return Flux.just(List.of(1L, 38L));
            }));
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("https://localhost/api/account/auth/login"));
    var forwarded = new AtomicBoolean();
    var clock = VirtualTimeScheduler.create();
    try {
      var limiter =
          new AccountCheckoutReceivingRateLimiter(
              redis,
              script,
              new GatewayRateLimiterConfig.DefaultRequestRateLimiterArguments(20, 40L, 2),
              2_000,
              clock);
      var filter =
          AccountCheckoutReceivingConfiguration.receivingRateLimitWebFilter(
              limiter, ignored -> Mono.just("test-client"));
      var reply =
          filter
              .filter(
                  exchange,
                  ignored -> {
                    forwarded.set(true);
                    return Mono.empty();
                  })
              .toFuture();

      assertThat(acquisitionStarted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(acquisitionThread.get()).isNotSameAs(Thread.currentThread());
      clock.advanceTimeBy(Duration.ofMillis(1_999));
      assertThat(reply).isNotDone();
      clock.advanceTimeBy(Duration.ofMillis(1));
      reply.get(5, TimeUnit.SECONDS);
      assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
      assertThat(forwarded).isFalse();

      releaseAcquisition.complete(null);
      assertThat(acquisitionFinished.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(forwarded).isFalse();
    } finally {
      releaseAcquisition.complete(null);
      clock.dispose();
    }
  }

  @Test
  void lateAllowAfterTimeoutCannotForward() {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var script = tokenBucketScript();
    var publisher =
        TestPublisher.<List<Long>>createNoncompliant(TestPublisher.Violation.DEFER_CANCELLATION);
    when(redis.execute(eq(script), anyList(), anyList())).thenReturn(publisher.flux());
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("https://localhost/api/account/auth/login")
                .remoteAddress(new java.net.InetSocketAddress("192.0.2.123", 443)));
    var forwarded = new AtomicBoolean();
    StepVerifier.withVirtualTime(() ->
            configuredFilter(redis, script)
                .filter(
                    exchange,
                    ignored -> {
                      forwarded.set(true);
                      return Mono.empty();
                    }))
        .thenAwait(Duration.ofSeconds(2))
        .expectComplete()
        .verify(Duration.ofSeconds(5));
    publisher.assertCancelled();
    publisher.emit(List.of(1L, 38L));
    assertThat(forwarded).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }

  @ParameterizedTest
  @MethodSource("redisFailures")
  void configuredFilterRefusesReactiveAndSynchronousRedisErrorsWithoutForwarding(
      boolean synchronous, HttpMethod method, String path) {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var script = tokenBucketScript();
    if (synchronous) {
      when(redis.execute(eq(script), anyList(), anyList()))
          .thenThrow(new IllegalStateException("controlled Redis failure"));
    } else {
      when(redis.execute(eq(script), anyList(), anyList()))
          .thenReturn(Flux.error(new IllegalStateException("controlled Redis failure")));
    }

    assertDecision(
        configuredFilter(redis, script), HttpStatus.SERVICE_UNAVAILABLE, false, method, path);

    verify(redis).execute(eq(script), anyList(), anyList());
  }

  static Stream<Arguments> redisFailures() {
    String firstInvoice =
        "/api/account/billing/hosting/subscriptions/927fb6a8-3975-4cba-8145-c2a8f4a9b0d1/first-invoice";
    return Stream.of(false, true)
        .flatMap(synchronous ->
            Stream.of(
                Arguments.of(synchronous, HttpMethod.POST, "/api/account/auth/login"),
                Arguments.of(synchronous, HttpMethod.POST, "/api/account/billing/hosting/webhook"),
                Arguments.of(synchronous, HttpMethod.GET, firstInvoice),
                Arguments.of(synchronous, HttpMethod.HEAD, firstInvoice),
                Arguments.of(synchronous, HttpMethod.POST, firstInvoice + "/reauthenticate"),
                Arguments.of(synchronous, HttpMethod.POST, firstInvoice + "/confirm"),
                Arguments.of(synchronous, HttpMethod.POST, firstInvoice + "/renew")));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedResults")
  @SuppressWarnings({"unchecked", "rawtypes"})
  void configuredFilterRefusesMalformedOrMissingScriptResultsWithoutForwarding(
      String description, Flux<? extends List<?>> result) {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var script = tokenBucketScript();
    when(redis.execute(eq(script), anyList(), anyList())).thenReturn((Flux) result);

    assertDecision(configuredFilter(redis, script), HttpStatus.SERVICE_UNAVAILABLE, false);

    verify(redis).execute(eq(script), anyList(), anyList());
  }

  static Stream<Arguments> malformedResults() {
    return Stream.of(
        Arguments.of("empty publisher", Flux.empty()),
        Arguments.of("empty tuple", Flux.just(List.of())),
        Arguments.of("short tuple", Flux.just(List.of(1L))),
        Arguments.of("extra value", Flux.just(List.of(1L, 10L, 9L))),
        Arguments.of("unknown decision", Flux.just(List.of(2L, 10L))),
        Arguments.of("negative remainder", Flux.just(List.of(1L, -1L))),
        Arguments.of("remainder above capacity", Flux.just(List.of(1L, 41L))),
        Arguments.of("unspent allowed tokens", Flux.just(List.of(1L, 40L))),
        Arguments.of("unexhausted denial", Flux.just(List.of(0L, 20L))),
        Arguments.of("wrong numeric type", Flux.just(List.of(1, 10))),
        Arguments.of("null decision", Flux.just(Arrays.asList(null, 10L))),
        Arguments.of("null remainder", Flux.just(Arrays.asList(1L, null))),
        Arguments.of("multiple replies", Flux.just(List.of(1L, 10L), List.of(0L, 0L))));
  }

  @ParameterizedTest
  @CsvSource({"true,38", "false,0", "false,1"})
  void configuredFilterPreservesTokenBucketArgumentsAndNormalAllowOr429(
      boolean allowed, long remaining) {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var script = tokenBucketScript();
    when(redis.execute(eq(script), anyList(), anyList()))
        .thenReturn(Flux.just(List.of(allowed ? 1L : 0L, remaining)));

    assertDecision(
        configuredFilter(redis, script), allowed ? null : HttpStatus.TOO_MANY_REQUESTS, allowed);

    verify(redis)
        .execute(
            script,
            List.of(
                "request_rate_limiter.{account-checkout-receiving.192.0.2.123}.tokens",
                "request_rate_limiter.{account-checkout-receiving.192.0.2.123}.timestamp"),
            List.of("20", "40", "", "2"));
  }

  @Test
  void configuredFiltersUseTheNativePeerForTheRedisKey() {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var script = tokenBucketScript();
    when(redis.execute(eq(script), anyList(), anyList())).thenReturn(Flux.just(List.of(1L, 38L)));
    var request =
        spy(
            MockServerHttpRequest.post("https://localhost/api/account/auth/login")
                // Only a TLS connection qualifies as a direct Account login.
                .sslInfo(mock(SslInfo.class))
                .remoteAddress(new InetSocketAddress("192.0.2.123", 443))
                .build());
    HttpServerRequest nativeRequest =
        mock(HttpServerRequest.class, withSettings().extraInterfaces(Connection.class));
    Channel channel = mock(Channel.class);
    when(((Connection) nativeRequest).channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("192.0.2.10", 443));
    doReturn(nativeRequest).when(request).getNativeRequest();

    var headerProperties = new GatewayHeaderTrustProperties();
    var trust =
        new HeaderTrustFilter(
            headerProperties,
            new TcpProxyTrustPolicy(
                new GatewayTcpProxyListenerProperties(),
                headerProperties,
                8080,
                java.time.Clock.systemUTC(),
                java.util.Set.of("test")),
            true);
    List<WebFilter> filters =
        new java.util.ArrayList<>(List.of(configuredFilter(redis, script), trust));
    AnnotationAwareOrderComparator.sort(filters);
    var forwarded = new AtomicBoolean();
    new DefaultWebFilterChain(
            exchange -> {
              forwarded.set(true);
              return Mono.empty();
            },
            filters)
        .filter(MockServerWebExchange.from(request))
        .block(Duration.ofSeconds(5));

    assertThat(forwarded).isTrue();
    verify(redis)
        .execute(
            script,
            List.of(
                "request_rate_limiter.{account-checkout-receiving.192.0.2.10}.tokens",
                "request_rate_limiter.{account-checkout-receiving.192.0.2.10}.timestamp"),
            List.of("20", "40", "", "2"));
  }

  @Test
  void configuredFilterLeavesOrdinaryPathsOutsideTheIsolatedLimiter() {
    var redis = mock(ReactiveStringRedisTemplate.class);
    var exchange =
        MockServerWebExchange.from(MockServerHttpRequest.post("https://localhost/api/ordinary"));
    var forwarded = new AtomicBoolean();

    configuredFilter(redis, tokenBucketScript())
        .filter(
            exchange,
            ignored -> {
              forwarded.set(true);
              return Mono.empty();
            })
        .block();

    assertThat(forwarded).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).isNull();
    org.mockito.Mockito.verifyNoInteractions(redis);
  }

  @ParameterizedTest
  @MethodSource("handlerBoundRequests")
  void handlerEquivalentPathsAndImplicitHeadCannotSkipTheLimiter(
      HttpMethod method, String path, int decision) {
    var controller = mock(AccountCheckoutGatewayController.class);
    when(controller.login(any())).thenReturn(Mono.just(ResponseEntity.ok(new byte[0])));
    when(controller.getFirstInvoice(anyString(), any()))
        .thenReturn(Mono.just(ResponseEntity.ok(new byte[0])));
    RateLimiter<?> limiter = mock(RateLimiter.class);
    when(limiter.isAllowed("account-checkout-receiving", "test-client"))
        .thenReturn(
            decision < 0
                ? Mono.error(new IllegalStateException("Redis unavailable"))
                : Mono.just(new RateLimiter.Response(decision > 0, Map.of())));
    var client =
        WebTestClient.bindToController(controller)
            .webFilter(
                AccountCheckoutReceivingConfiguration.receivingRateLimitWebFilter(
                    limiter, ignored -> Mono.just("test-client")))
            .build();

    client
        .method(method)
        .uri(URI.create("https://localhost" + path))
        .exchange()
        .expectStatus()
        .isEqualTo(decision < 0 ? 503 : decision == 0 ? 429 : 200);

    verify(limiter).isAllowed("account-checkout-receiving", "test-client");
    if (decision > 0) {
      if (method == HttpMethod.POST) verify(controller).login(any());
      else verify(controller).getFirstInvoice(anyString(), any());
    } else {
      verify(controller, never()).login(any());
      verify(controller, never()).getFirstInvoice(anyString(), any());
    }
  }

  static Stream<Arguments> handlerBoundRequests() {
    String invoice =
        "/api/account/billing/hosting/subscriptions/927fb6a8-3975-4cba-8145-c2a8f4a9b0d1/first-invoice";
    return Stream.of(-1, 0, 1)
        .flatMap(decision ->
            Stream.of(
                Arguments.of(HttpMethod.POST, "/api/account/auth/%6cogin", decision),
                Arguments.of(HttpMethod.POST, "/api/account/auth/login;x=1", decision),
                Arguments.of(HttpMethod.GET, invoice + ";x=1", decision),
                Arguments.of(HttpMethod.HEAD, invoice, decision),
                Arguments.of(
                    HttpMethod.HEAD,
                    invoice.replace("first-invoice", "%66irst-invoice"),
                    decision)));
  }

  private static WebFilter configuredFilter(
      ReactiveStringRedisTemplate redis, RedisScript<List<Long>> script) {
    return configuredFilter(redis, script, new AccountCheckoutReceivingProperties());
  }

  private static WebFilter configuredFilter(
      ReactiveStringRedisTemplate redis,
      RedisScript<List<Long>> script,
      AccountCheckoutReceivingProperties receiving) {
    var gateway = new GatewayProperties();
    var rateLimit = new FilterDefinition();
    rateLimit.setName("RequestRateLimiter");
    rateLimit.setArgs(
        Map.of(
            "redis-rate-limiter.replenishRate", "20",
            "redis-rate-limiter.burstCapacity", "40",
            "redis-rate-limiter.requestedTokens", "2"));
    gateway.setDefaultFilters(List.of(rateLimit));
    return new AccountCheckoutReceivingConfiguration(new MockEnvironment(), receiving)
        .accountCheckoutReceivingRateLimitWebFilter(
            gateway,
            redis,
            new GatewayRateLimiterConfig().gatewayClientIpKeyResolver(),
            script,
            receiving);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static RedisScript<List<Long>> tokenBucketScript() {
    var script = new DefaultRedisScript<List<Long>>();
    script.setLocation(new ClassPathResource("META-INF/scripts/request_rate_limiter.lua"));
    script.setResultType((Class) List.class);
    return script;
  }

  private static void assertDecision(WebFilter filter, HttpStatus expected, boolean allowed) {
    assertDecision(filter, expected, allowed, HttpMethod.POST, "/api/account/auth/login");
  }

  private static void assertDecision(
      WebFilter filter, HttpStatus expected, boolean allowed, HttpMethod method, String path) {
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.method(method, "https://localhost" + path)
                .remoteAddress(new java.net.InetSocketAddress("192.0.2.123", 443)));
    var forwarded = new AtomicBoolean();

    filter
        .filter(
            exchange,
            ignored -> {
              forwarded.set(true);
              return Mono.empty();
            })
        .block();

    assertThat(forwarded.get()).isEqualTo(allowed);
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(expected);
    if (!allowed) {
      assertThat(exchange.getResponse().getHeaders().getCacheControl()).contains("no-store");
      assertThat(exchange.getResponse().getBodyAsString().block())
          .isEqualTo("{\"status\":\"ERROR\"}");
    }
  }
}
