package net.firedevops.firemud.springcloudgateway.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.Authenticated;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.Request;
import net.firedevops.firemud.springcloudgateway.client.AccountCheckoutHttpClient;
import net.firedevops.firemud.springcloudgateway.client.AccountControlUiAuthenticationClient;
import net.firedevops.firemud.springcloudgateway.config.AccountCheckoutReceivingProperties;
import net.firedevops.firemud.springcloudgateway.config.GatewayHeaderTrustProperties;
import net.firedevops.firemud.springcloudgateway.config.GatewayTcpProxyListenerProperties;
import net.firedevops.firemud.springcloudgateway.filter.HeaderTrustFilter;
import net.firedevops.firemud.springcloudgateway.filter.TcpProxyTrustPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.core.io.buffer.PooledDataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.SslInfo;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;
import reactor.netty.http.server.HttpServerRequest;
import reactor.test.StepVerifier;

class AccountCheckoutGatewayControllerTest {
  private static final UUID REQUEST_ID = UUID.fromString("1ca7f2e5-1362-4ac8-9312-38bbf73bc33f");
  private static final UUID CALLER_CONTEXT_ID =
      UUID.fromString("af64ad5f-e9ee-48a1-9b5d-6fb28845ff71");
  private static final UUID ACCOUNT_ID = UUID.fromString("56f945f8-b85e-45e1-8254-69569203fc67");
  private static final UUID SUBSCRIPTION_ID =
      UUID.fromString("927fb6a8-3975-4cba-8145-c2a8f4a9b0d1");
  private static final String SECRET = "do-not-reflect-primary-secret";
  private static final String TOKEN = "header.payload.signature";

  @Test
  void sharedAbuseRefusalsAreNoStoreAndRoundRetryHeaderUpWithoutCredentialRetry() {
    for (var outcome :
        java.util.List.of(
            AccountControlUiAuthenticationGrpcCodec.Outcome.RETRY_LATER,
            AccountControlUiAuthenticationGrpcCodec.Outcome.ABUSE_UNAVAILABLE)) {
      var auth = mock(AccountControlUiAuthenticationClient.class);
      var controller =
          new AccountCheckoutGatewayController(
              auth, mock(AccountCheckoutHttpClient.class), properties());
      when(auth.login(any(), any()))
          .thenReturn(new AccountControlUiAuthenticationGrpcCodec.Result(outcome, null, 1501L));
      var response =
          controller.login(secureExchange("/api/account/auth/login", loginJson())).block();
      assertThat(response.getStatusCode())
          .isEqualTo(
              outcome == AccountControlUiAuthenticationGrpcCodec.Outcome.RETRY_LATER
                  ? HttpStatus.TOO_MANY_REQUESTS
                  : HttpStatus.SERVICE_UNAVAILABLE);
      assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2");
      assertThat(response.getHeaders().getCacheControl()).contains("no-store");
      String expectedStatus =
          outcome == AccountControlUiAuthenticationGrpcCodec.Outcome.RETRY_LATER
              ? "AUTH_RETRY_LATER"
              : "AUTH_ABUSE_CONTROL_UNAVAILABLE";
      assertThat(new String(response.getBody(), StandardCharsets.UTF_8))
          .contains("\"status\":\"" + expectedStatus + "\"")
          .doesNotContain(SECRET, TOKEN, ACCOUNT_ID.toString());
      verify(auth).login(any(), any());
    }
  }

  @Test
  void unavailableWithoutRetryDelayIsNoStoreAndOmitsRetryHeader() {
    var auth = mock(AccountControlUiAuthenticationClient.class);
    var controller =
        new AccountCheckoutGatewayController(
            auth, mock(AccountCheckoutHttpClient.class), properties());
    when(auth.login(any(), any()))
        .thenReturn(
            new AccountControlUiAuthenticationGrpcCodec.Result(
                AccountControlUiAuthenticationGrpcCodec.Outcome.ABUSE_UNAVAILABLE, null, null));
    var response = controller.login(secureExchange("/api/account/auth/login", loginJson())).block();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(new String(response.getBody(), StandardCharsets.UTF_8))
        .contains("\"status\":\"AUTH_ABUSE_CONTROL_UNAVAILABLE\"")
        .doesNotContain(SECRET, TOKEN, ACCOUNT_ID.toString());
    verify(auth).login(any(), any());
  }

  @Test
  void loginRequiresActualTlsAndReturnsNoStoreSuccessWithoutEchoingSecret() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var properties = properties();
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties);
    properties.setWorkloadNamespace("changed-after-controller-construction");
    when(authClient.login(any(), any()))
        .thenReturn(
            new AccountControlUiAuthenticationGrpcCodec.Result(
                AccountControlUiAuthenticationGrpcCodec.Outcome.SUCCESS,
                new Authenticated(ACCOUNT_ID, TOKEN, 1_900_000_000L)));
    String body =
        loginJson()
            .replace(
                REQUEST_ID.toString(), REQUEST_ID.toString().toUpperCase(java.util.Locale.ROOT))
            .replace(
                CALLER_CONTEXT_ID.toString(),
                CALLER_CONTEXT_ID.toString().toUpperCase(java.util.Locale.ROOT));

    var response = controller.login(secureExchange("/api/account/auth/login", body)).block();

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(response.getHeaders().getFirst(HttpHeaders.PRAGMA)).isEqualTo("no-cache");
    assertThat(new String(response.getBody(), StandardCharsets.UTF_8))
        .contains("\"status\":\"SUCCESS\"")
        .contains("\"accountId\":\"" + ACCOUNT_ID + "\"")
        .contains("\"authToken\":\"" + TOKEN + "\"")
        .contains("\"expiresAt\":\"2030-03-17T17:46:40Z\"")
        .doesNotContain(SECRET);
    var requestCaptor = org.mockito.ArgumentCaptor.forClass(Request.class);
    verify(authClient).login(requestCaptor.capture(), any());
    assertThat(requestCaptor.getValue().requestId()).isEqualTo(REQUEST_ID);
    assertThat(requestCaptor.getValue().callerContextId()).isEqualTo(CALLER_CONTEXT_ID);
    assertThat(requestCaptor.getValue().callerNamespace()).isEqualTo("checkout-test");
    assertThat(requestCaptor.getValue().secret()).isEqualTo(SECRET);
    assertThat(requestCaptor.getValue().sourceContext().canonicalClientAddress())
        .isEqualTo("192.0.2.10");
    assertThat(requestCaptor.getValue().toString()).doesNotContain(SECRET);
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void directTlsLoginFailsClosedWhenOnlyExchangeRemoteAddressIsAvailable() {
    for (boolean trustedForwarder : new boolean[] {false, true}) {
      var authClient = mock(AccountControlUiAuthenticationClient.class);
      var checkoutClient = mock(AccountCheckoutHttpClient.class);
      var headers = new GatewayHeaderTrustProperties();
      if (trustedForwarder)
        headers.getForwardedClientIp().setTrustedProxyCidrs(java.util.List.of("192.0.2.0/24"));
      var request =
          MockServerHttpRequest.post("https://localhost/api/account/auth/login")
              .sslInfo(mock(SslInfo.class))
              .remoteAddress(new java.net.InetSocketAddress("192.0.2.10", 443))
              .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
              .header("X-Client-IP", "203.0.113.99")
              .header("X-Forwarded-For", "198.51.100.20")
              .header("X-Proxy-Client-IP", "203.0.113.98")
              .body(loginJson());
      assertRefusedByHeaderTrustFilter(MockServerWebExchange.from(request), headers);
      verify(authClient, never()).login(any(), any());
      verifyNoCheckoutCalls(checkoutClient);
    }
  }

  @Test
  void absentFilterProofOrUnresolvedPeerRefusesBeforeCredentialForwarding() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    var request =
        MockServerHttpRequest.post("https://localhost/api/account/auth/login")
            .sslInfo(mock(SslInfo.class))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header("X-Client-IP", "192.0.2.10")
            .header("X-Forwarded-For", "192.0.2.10")
            .body(loginJson());
    var response = controller.login(MockServerWebExchange.from(request)).block();
    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");

    assertRefusedByHeaderTrustFilter(
        MockServerWebExchange.from(request), new GatewayHeaderTrustProperties());
    verify(authClient, never()).login(any(), any());
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void rejectsForwardedProtoAsSubstituteForARealTlsSession() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    var request =
        MockServerHttpRequest.post("/api/account/auth/login")
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header("X-Forwarded-Proto", "https")
            .body(loginJson());

    var response = controller.login(MockServerWebExchange.from(request)).block();

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    verify(authClient, never()).login(any(), any());
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void mapsRetainedRequestInputConflictsToSafeHttpConflict() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    when(authClient.login(any(), any()))
        .thenThrow(new AccountControlUiAuthenticationClient.AuthenticationConflictException());

    var response = controller.login(secureExchange("/api/account/auth/login", loginJson())).block();

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(new String(response.getBody(), StandardCharsets.UTF_8))
        .contains("\"status\":\"CONFLICT\"")
        .doesNotContain(SECRET);
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void mapsLoginRpcTimeoutToUnavailableInsteadOfRequestBodyTimeout() throws Exception {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    var unavailableType =
        AccountControlUiAuthenticationClient.AuthenticationUnavailableException.class;
    var unavailableConstructor = unavailableType.getDeclaredConstructor();
    unavailableConstructor.setAccessible(true);
    when(authClient.login(any(), any())).thenThrow(unavailableConstructor.newInstance());

    var response = controller.login(secureExchange("/api/account/auth/login", loginJson())).block();

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    verify(authClient).login(any(), any());
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void mapsExpiredLoginResponseTimerToNoStoreUnavailable() throws Exception {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    var enteredRpc = new CountDownLatch(1);
    var releaseRpc = new CountDownLatch(1);
    when(authClient.login(any(), any()))
        .thenAnswer(invocation -> {
          enteredRpc.countDown();
          if (!releaseRpc.await(15, TimeUnit.SECONDS)) {
            throw new AssertionError("Test did not release the blocked login RPC");
          }
          return null;
        });

    try {
      StepVerifier.create(controller.login(secureExchange("/api/account/auth/login", loginJson())))
          .assertNext(response -> {
            assertThat(enteredRpc.getCount()).isZero();
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(response.getHeaders().getCacheControl()).contains("no-store");
            assertThat(new String(response.getBody(), StandardCharsets.UTF_8))
                .isEqualTo("{\"status\":\"ERROR\"}");
          })
          .expectComplete()
          .verify(AccountControlUiAuthenticationClient.LOGIN_CALL_BUDGET.plusSeconds(5));
    } finally {
      releaseRpc.countDown();
    }
    verify(authClient).login(any(), any());
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void redactsCredentialAndTokenFromTransientLoginRecordDiagnostics() throws Exception {
    Class<?> dataType =
        Class.forName(AccountCheckoutGatewayController.class.getName() + "$LoginData");
    var dataConstructor = dataType.getDeclaredConstructor(String.class, String.class, String.class);
    dataConstructor.setAccessible(true);
    Object data = dataConstructor.newInstance(ACCOUNT_ID.toString(), TOKEN, "2030-03-17T17:46:40Z");

    Class<?> successType =
        Class.forName(AccountCheckoutGatewayController.class.getName() + "$LoginSuccess");
    var successConstructor = successType.getDeclaredConstructor(String.class, dataType);
    successConstructor.setAccessible(true);
    Object success = successConstructor.newInstance("SUCCESS", data);

    assertThat(data.toString()).doesNotContain(TOKEN);
    assertThat(success.toString()).doesNotContain(TOKEN).doesNotContain(SECRET);
  }

  @Test
  void rejectsDuplicateUnknownAndOversizedLoginJsonWithoutCallingAccount() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    for (String body :
        new String[] {
          loginJson()
              .replace("\"secret\":", "\"secret\":\"first\",\"secret\":")
              .replace("\"do-not-reflect-primary-secret\"", "\"second\""),
          loginJson().replace("\"secret\":", "\"unexpected\":true,\"secret\":")
        }) {
      var response = controller.login(secureExchange("/api/account/auth/login", body)).block();
      assertThat(response).isNotNull();
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
      assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).doesNotContain(SECRET);
    }

    var oversized =
        controller
            .login(secureExchange("/api/account/auth/login", "x".repeat(8 * 1024 + 1)))
            .block();

    assertThat(oversized).isNotNull();
    assertThat(oversized.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
    verify(authClient, never()).login(any(), any());
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void refusesNonStringLoginFieldsBeforeAccount() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    String body = loginJson().replace("\"" + SECRET + "\"", "123");

    var response = controller.login(secureExchange("/api/account/auth/login", body)).block();

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    verify(authClient, never()).login(any(), any());
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void neverForwardsHeadAsAnAccountGet() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    var head =
        MockServerHttpRequest.method(
                HttpMethod.HEAD,
                URI.create(
                    "https://localhost/api/account/billing/hosting/subscriptions/"
                        + SUBSCRIPTION_ID
                        + "/first-invoice"))
            .sslInfo(mock(SslInfo.class))
            .header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)
            .build();

    var response =
        controller
            .getFirstInvoice(SUBSCRIPTION_ID.toString(), MockServerWebExchange.from(head))
            .block();
    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
    verifyNoCheckoutCalls(checkoutClient);
  }

  @Test
  void stalledChunkedWebhookBodyTimesOutCancelsAndReleasesWithoutForwarding() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    var stalledBuffer =
        new NettyDataBufferFactory(ByteBufAllocator.DEFAULT)
            .wrap(Unpooled.copiedBuffer("{", StandardCharsets.UTF_8));
    var sourceCancelled = new AtomicBoolean();
    Flux<DataBuffer> stalledBody =
        Flux.concat(Mono.just(stalledBuffer), Flux.<DataBuffer>never())
            .doOnCancel(() -> sourceCancelled.set(true));
    var request =
        MockServerHttpRequest.post("https://localhost/api/account/billing/hosting/webhook")
            .sslInfo(mock(SslInfo.class))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header("Stripe-Signature", "t=123,v1=signature")
            .body(stalledBody);
    var exchange = MockServerWebExchange.from(request);

    StepVerifier.withVirtualTime(() -> controller.receiveStripeWebhook(exchange))
        .thenAwait(Duration.ofSeconds(5))
        .assertNext(response -> {
          assertThat(response.getStatusCode()).isEqualTo(HttpStatus.REQUEST_TIMEOUT);
          assertThat(response.getHeaders().getCacheControl()).contains("no-store");
          assertThat(new String(response.getBody(), StandardCharsets.UTF_8))
              .isEqualTo("{\"status\":\"ERROR\"}");
        })
        .expectComplete()
        .verify(Duration.ofSeconds(5));

    assertThat(sourceCancelled).isTrue();
    assertThat(((PooledDataBuffer) stalledBuffer).isAllocated()).isFalse();
    verifyNoCheckoutCalls(checkoutClient);
    verify(authClient, never()).login(any(), any());
  }

  @Test
  void forwardsOnlyExactCheckoutRoutesAndSetsNoStoreOnProxyResponses() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    byte[] payload = "{\"acceptCharge\":true}".getBytes(StandardCharsets.UTF_8);
    when(checkoutClient.forward(
            eq(HttpMethod.POST),
            eq("/billing/hosting/subscriptions/" + SUBSCRIPTION_ID + "/first-invoice/confirm"),
            any(),
            any()))
        .thenReturn(
            Mono.just(
                new AccountCheckoutHttpClient.ForwardedResponse(
                    HttpStatus.OK, MediaType.APPLICATION_JSON_VALUE, payload)));
    String publicId = SUBSCRIPTION_ID.toString().toUpperCase(java.util.Locale.ROOT);
    var request =
        MockServerHttpRequest.method(
                HttpMethod.POST,
                URI.create(
                    "https://localhost/api/account/billing/hosting/subscriptions/"
                        + publicId
                        + "/first-invoice/confirm"))
            .sslInfo(mock(SslInfo.class))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header(HttpHeaders.AUTHORIZATION, "Bearer caller-token")
            .body(new String(payload, StandardCharsets.UTF_8));

    var response =
        controller.confirmFirstInvoice(publicId, MockServerWebExchange.from(request)).block();

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    assertThat(response.getBody()).isEqualTo(payload);
    var forwardedHeaders = org.mockito.ArgumentCaptor.forClass(HttpHeaders.class);
    var forwardedBody = org.mockito.ArgumentCaptor.forClass(byte[].class);
    verify(checkoutClient)
        .forward(
            eq(HttpMethod.POST),
            eq("/billing/hosting/subscriptions/" + SUBSCRIPTION_ID + "/first-invoice/confirm"),
            forwardedHeaders.capture(),
            forwardedBody.capture());
    assertThat(forwardedHeaders.getValue().getFirst(HttpHeaders.AUTHORIZATION))
        .isEqualTo("Bearer caller-token");
    assertThat(forwardedBody.getValue()).containsExactly(payload);
    verify(authClient, never()).login(any(), any());
  }

  @Test
  void webhookForwardsRawBytesAndOnlyMapsItsDedicatedPostRoute() {
    var authClient = mock(AccountControlUiAuthenticationClient.class);
    var checkoutClient = mock(AccountCheckoutHttpClient.class);
    var controller = new AccountCheckoutGatewayController(authClient, checkoutClient, properties());
    byte[] payload = "  { \n  \"id\" : \"evt_raw\" \t\n}  \n".getBytes(StandardCharsets.UTF_8);
    byte[] outcome = "{\"state\":\"COMMITTED\"}".getBytes(StandardCharsets.UTF_8);
    when(checkoutClient.forward(eq(HttpMethod.POST), eq("/billing/hosting/webhook"), any(), any()))
        .thenReturn(
            Mono.just(
                new AccountCheckoutHttpClient.ForwardedResponse(
                    HttpStatus.OK, MediaType.APPLICATION_JSON_VALUE, outcome)));
    var pooled = new NettyDataBufferFactory(ByteBufAllocator.DEFAULT);
    int split = payload.length / 2;
    var first = pooled.wrap(Unpooled.copiedBuffer(payload, 0, split));
    var second = pooled.wrap(Unpooled.copiedBuffer(payload, split, payload.length - split));
    var request =
        MockServerHttpRequest.method(
                HttpMethod.POST,
                URI.create("https://localhost/api/account/billing/hosting/webhook"))
            .sslInfo(mock(SslInfo.class))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .header("Stripe-Signature", "t=123,v1=signature")
            .body(Flux.just(first, second));

    var response = controller.receiveStripeWebhook(MockServerWebExchange.from(request)).block();

    assertThat(response).isNotNull();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).containsExactly(outcome);
    assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    var forwardedHeaders = org.mockito.ArgumentCaptor.forClass(HttpHeaders.class);
    var forwardedBody = org.mockito.ArgumentCaptor.forClass(byte[].class);
    verify(checkoutClient)
        .forward(
            eq(HttpMethod.POST),
            eq("/billing/hosting/webhook"),
            forwardedHeaders.capture(),
            forwardedBody.capture());
    assertThat(forwardedBody.getValue()).containsExactly(payload);
    assertThat(first.isAllocated()).isFalse();
    assertThat(second.isAllocated()).isFalse();
    assertThat(forwardedHeaders.getValue().get("Stripe-Signature"))
        .containsExactly("t=123,v1=signature");
    verify(authClient, never()).login(any(), any());
  }

  @Test
  void exposesOnlyTheExplicitMethodAndPathAnnotations() {
    var controller = AccountCheckoutGatewayController.class;
    var prefix = controller.getAnnotation(RequestMapping.class);
    assertThat(prefix.value()).containsExactly("/api/account");
    assertThat(prefix.method()).isEmpty();

    var routes =
        Arrays.stream(controller.getDeclaredMethods())
            .map(method -> AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class))
            .filter(Objects::nonNull)
            .map(mapping -> {
              assertThat(mapping.method()).hasSize(1);
              assertThat(mapping.path()).hasSize(1);
              return mapping.method()[0].name() + " " + mapping.path()[0];
            })
            .toList();
    assertThat(routes)
        .containsExactlyInAnyOrder(
            "POST /auth/login",
            "GET /billing/hosting/subscriptions/{subscriptionId}/first-invoice",
            "POST /billing/hosting/subscriptions/{subscriptionId}/first-invoice/reauthenticate",
            "POST /billing/hosting/subscriptions/{subscriptionId}/first-invoice/confirm",
            "POST /billing/hosting/subscriptions/{subscriptionId}/first-invoice/renew",
            "POST /billing/hosting/webhook");
  }

  private static AccountCheckoutReceivingProperties properties() {
    var properties = new AccountCheckoutReceivingProperties();
    properties.setEnabled(true);
    properties.setWorkloadNamespace("checkout-test");
    return properties;
  }

  private static String loginJson() {
    return "{\"requestId\":\""
        + REQUEST_ID
        + "\",\"callerContextId\":\""
        + CALLER_CONTEXT_ID
        + "\",\"email\":\"operator@example.test\",\"secret\":\""
        + SECRET
        + "\"}";
  }

  private static ServerWebExchange secureExchange(String path, String body) {
    var request =
        MockServerHttpRequest.method(HttpMethod.POST, URI.create("https://localhost" + path))
            .sslInfo(mock(SslInfo.class))
            .remoteAddress(new InetSocketAddress("192.0.2.10", 443))
            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
            .body(body);
    return canonicalized(
        MockServerWebExchange.from(withNativeSocketPeer(request)),
        new GatewayHeaderTrustProperties());
  }

  private static MockServerHttpRequest withNativeSocketPeer(MockServerHttpRequest request) {
    HttpServerRequest nativeRequest =
        mock(HttpServerRequest.class, withSettings().extraInterfaces(Connection.class));
    Connection nativeConnection = (Connection) nativeRequest;
    Channel channel = mock(Channel.class);
    when(nativeConnection.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("192.0.2.10", 443));
    MockServerHttpRequest requestWithNativePeer = spy(request);
    doReturn(nativeRequest).when(requestWithNativePeer).getNativeRequest();
    return requestWithNativePeer;
  }

  private static ServerWebExchange canonicalized(
      ServerWebExchange exchange, GatewayHeaderTrustProperties properties) {
    var filter =
        new HeaderTrustFilter(
            properties,
            new TcpProxyTrustPolicy(
                new GatewayTcpProxyListenerProperties(),
                properties,
                8080,
                java.time.Clock.systemUTC(),
                java.util.Set.of("test")),
            true);
    var result = new java.util.concurrent.atomic.AtomicReference<ServerWebExchange>();
    filter
        .filter(
            exchange,
            canonical -> {
              result.set(canonical);
              return Mono.empty();
            })
        .block();
    return result.get();
  }

  private static void assertRefusedByHeaderTrustFilter(
      ServerWebExchange exchange, GatewayHeaderTrustProperties properties) {
    assertThat(canonicalized(exchange, properties)).isNull();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(exchange.getResponse().getHeaders().getCacheControl()).contains("no-store");
  }

  private static void verifyNoCheckoutCalls(AccountCheckoutHttpClient checkoutClient) {
    verify(checkoutClient, never()).forward(any(), any(), any(), any());
  }
}
