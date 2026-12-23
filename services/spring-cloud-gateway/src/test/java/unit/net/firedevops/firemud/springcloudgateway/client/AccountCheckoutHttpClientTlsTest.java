package net.firedevops.firemud.springcloudgateway.client;

import static org.assertj.core.api.Assertions.assertThat;

import io.netty.handler.ssl.SslContextBuilder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.firedevops.firemud.springcloudgateway.config.AccountCheckoutReceivingProperties;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/** Real loopback HTTPS proofs with test-only PKI, not a live Account or Stripe endpoint. */
class AccountCheckoutHttpClientTlsTest {
  private static final String ACCOUNT_WORKLOAD =
      "spiffe://firemud/ns/checkout-test/sa/account-service";
  private static final String SUBSCRIPTION_ID = "d0deddf3-d96d-456d-b85e-f025fa2e6ee3";
  private static final String SUBSCRIPTION_PATH =
      "/billing/hosting/subscriptions/" + SUBSCRIPTION_ID + "/first-invoice";
  private static final String WEBHOOK_PATH = "/billing/hosting/webhook";
  private static final String OWNER_INVOICE =
      """
      {
        "subscriptionId":"__SUBSCRIPTION_ID__",
        "invoiceId":"in_fixture",
        "paymentIntentId":"pi_fixture",
        "paymentInstrumentId":"e40c6b26-93d2-4e8a-94f5-5f243717720a",
        "amount":"500",
        "currency":"nzd",
        "tupleDigest":"sha256:__TUPLE_DIGEST__",
        "expectedRowVersion":1,
        "state":"AWAITING_PAYMENT",
        "expiresAt":"2026-12-11T01:00:00Z",
        "confirmationRequestId":null,
        "preRowOriginalRequestId":null,
        "authorizationVersion":0
      }
      """
          .replace("__SUBSCRIPTION_ID__", SUBSCRIPTION_ID)
          .replace("__TUPLE_DIGEST__", "0".repeat(64));
  private static final byte[] JSON_RESPONSE = OWNER_INVOICE.getBytes(StandardCharsets.UTF_8);

  @TempDir static Path temporaryDirectory;
  private static LoopbackMtlsTestPki.Pki pki;
  private static LoopbackMtlsTestPki.Identity serverIdentity;
  private DisposableServer server;
  private AccountCheckoutHttpClient client;

  @BeforeAll
  static void createPki() throws Exception {
    pki =
        LoopbackMtlsTestPki.create(
            temporaryDirectory,
            "Checkout HTTPS test CA",
            new LoopbackMtlsTestPki.IdentitySpec("account-server", ACCOUNT_WORKLOAD, true),
            new LoopbackMtlsTestPki.IdentitySpec(
                "other-workload",
                "spiffe://firemud/ns/checkout-test/sa/entity-management-service",
                true));
    serverIdentity = pki.identity("account-server");
  }

  @AfterEach
  void stopTransport() {
    if (client != null) client = null;
    if (server != null) {
      server.disposeNow(Duration.ofSeconds(2));
      server = null;
    }
  }

  @Test
  void classifiesUnregisteredSubscriptionCheckoutWithoutChangingKnownAccountStatuses() {
    String path =
        "/billing/hosting/subscriptions/22222222-2222-4222-8222-222222222222/first-invoice/confirm";
    assertThat(
            AccountCheckoutHttpClient.downstreamErrorStatus(
                HttpMethod.POST, path, HttpStatus.NOT_FOUND))
        .isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(
            AccountCheckoutHttpClient.downstreamErrorStatus(
                HttpMethod.POST, path, HttpStatus.CONFLICT))
        .isEqualTo(HttpStatus.CONFLICT);
    assertThat(
            AccountCheckoutHttpClient.downstreamErrorStatus(
                HttpMethod.POST, path, HttpStatus.SERVICE_UNAVAILABLE))
        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }

  @Test
  void forwardsOnlyNecessaryCheckoutHeadersAndUsesVerifiedHttps() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests = startServer(200, JSON_RESPONSE, captured);
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.AUTHORIZATION, "bearer caller-jwt");
    headers.set("X-Forwarded-Proto", "https");
    headers.set("X-Firemud-Account-Id", "spoofed-account");
    headers.set("Cookie", "session=private");

    var response =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, headers, new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.OK);
    assertThat(response.body()).isEqualTo(JSON_RESPONSE);
    assertThat(requests).hasValue(1);
    assertThat(captured.get().method()).isEqualTo("GET");
    assertThat(captured.get().path()).isEqualTo(SUBSCRIPTION_PATH);
    assertThat(captured.get().authorization()).isEqualTo("bearer caller-jwt");
    assertThat(captured.get().forwardedProto()).isNull();
    assertThat(captured.get().accountIdentity()).isNull();
    assertThat(captured.get().cookie()).isNull();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void confirmationUsesItsOwnFiniteResponseBudget(boolean shortBudget) throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    byte[] completed =
        "{\"status\":\"requires_action\",\"clientSecret\":\"controlled browser handoff\"}"
            .getBytes(StandardCharsets.UTF_8);
    AtomicInteger requests =
        startServer(
            200,
            completed,
            captured,
            "application/json",
            "127.0.0.1",
            Duration.ofMillis(shortBudget ? 1800 : 5500));
    client = newClient(pki.caCertificate(), server.port(), "127.0.0.1", shortBudget ? 600 : 20_000);
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    var result =
        client
            .forward(
                HttpMethod.POST, SUBSCRIPTION_PATH + "/confirm", headers, new byte[] {'{', '}'})
            .block(Duration.ofSeconds(10));

    assertThat(result).isNotNull();
    assertThat(result.status()).isEqualTo(shortBudget ? HttpStatus.BAD_GATEWAY : HttpStatus.OK);
    assertThat(result.body()).isEqualTo(shortBudget ? new byte[0] : completed);
    assertThat(requests).hasValue(1);
  }

  @Test
  void bodylessInvoiceReadIgnoresAndDoesNotForwardContentType() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests = startServer(200, JSON_RESPONSE, captured);
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);

    var response =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, headers, new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.OK);
    assertThat(requests).hasValue(1);
    assertThat(captured.get().contentType()).isNull();
    assertThat(captured.get().body()).isEmpty();
  }

  @Test
  void refusesNonConcreteUpstreamJsonMediaType() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests = startServer(200, JSON_RESPONSE, captured, "application/*");
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.AUTHORIZATION, "Bearer caller-jwt");

    var response =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, headers, new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(requests).hasValue(1);
  }

  @Test
  void refusesMissingOrInvalidOwnerBearerAsUnauthorizedWithoutContactingAccount() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests = startServer(200, JSON_RESPONSE, captured);
    client = newClient(pki.caCertificate(), server.port());
    for (String authorization :
        new String[] {
          null,
          "",
          "Basic caller",
          "Bearer ",
          "Bearer " + "x".repeat(16_400),
          "Bearer caller\r\ninjected"
        }) {
      HttpHeaders headers = new HttpHeaders();
      if (authorization != null) headers.set(HttpHeaders.AUTHORIZATION, authorization);
      var response =
          client
              .forward(HttpMethod.GET, SUBSCRIPTION_PATH, headers, new byte[0])
              .block(Duration.ofSeconds(8));
      assertThat(response).isNotNull();
      assertThat(response.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
      assertThat(response.body()).isEmpty();
    }
    HttpHeaders duplicateAuthorization = authorizationHeaders();
    duplicateAuthorization.add(HttpHeaders.AUTHORIZATION, "Bearer second-caller");
    var duplicateResponse =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, duplicateAuthorization, new byte[0])
            .block(Duration.ofSeconds(8));
    assertThat(duplicateResponse).isNotNull();
    assertThat(duplicateResponse.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
    assertThat(duplicateResponse.body()).isEmpty();
    assertThat(requests).hasValue(0);
    assertThat(captured.get()).isNull();
  }

  @Test
  void keepsMalformedBodyAndWebhookSignatureAsBadRequestWithoutContactingAccount()
      throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests = startServer(200, JSON_RESPONSE, captured);
    client = newClient(pki.caCertificate(), server.port());
    var bodyResponse =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, authorizationHeaders(), new byte[] {1})
            .block(Duration.ofSeconds(8));
    assertThat(bodyResponse).isNotNull();
    assertThat(bodyResponse.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(bodyResponse.body()).isEmpty();

    HttpHeaders webhookHeaders = new HttpHeaders();
    webhookHeaders.setContentType(MediaType.APPLICATION_JSON);
    byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
    var missingSignature =
        client
            .forward(HttpMethod.POST, WEBHOOK_PATH, webhookHeaders, payload)
            .block(Duration.ofSeconds(8));
    assertThat(missingSignature).isNotNull();
    assertThat(missingSignature.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(missingSignature.body()).isEmpty();
    webhookHeaders.set("Stripe-Signature", "signature\r\ninjected");
    var malformedSignature =
        client
            .forward(HttpMethod.POST, WEBHOOK_PATH, webhookHeaders, payload)
            .block(Duration.ofSeconds(8));
    assertThat(malformedSignature).isNotNull();
    assertThat(malformedSignature.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(malformedSignature.body()).isEmpty();
    for (var signatures :
        java.util.List.of(
            java.util.List.of(""),
            java.util.List.of(" \t"),
            java.util.List.of("t=123,v1=synthetic", "t=124,v1=synthetic"))) {
      webhookHeaders.put("Stripe-Signature", signatures);
      var rejected =
          client
              .forward(HttpMethod.POST, WEBHOOK_PATH, webhookHeaders, payload)
              .block(Duration.ofSeconds(8));
      assertThat(rejected).isNotNull();
      assertThat(rejected.status()).isEqualTo(HttpStatus.BAD_REQUEST);
      assertThat(rejected.body()).isEmpty();
    }
    assertThat(requests).hasValue(0);
    assertThat(captured.get()).isNull();
  }

  @Test
  void preservesWebhookBytesAndForwardsOnlyContentTypeAndStripeSignature() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests =
        startServer(
            200,
            "{\"state\":\"COMMITTED\",\"internalNote\":\"synthetic-only\"}"
                .getBytes(StandardCharsets.UTF_8),
            captured);
    client = newClient(pki.caCertificate(), server.port());
    byte[] rawPayload = "{\n  \"id\": \"evt_123\"\n}\n".getBytes(StandardCharsets.UTF_8);
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set("Stripe-Signature", "t=123,v1=signature");
    headers.set(HttpHeaders.AUTHORIZATION, "Bearer must-not-pass");
    headers.set("X-Forwarded-For", "203.0.113.9");

    var response =
        client
            .forward(HttpMethod.POST, WEBHOOK_PATH, headers, rawPayload)
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.OK);
    assertThat(response.body())
        .isEqualTo("{\"state\":\"COMMITTED\"}".getBytes(StandardCharsets.UTF_8));
    assertThat(requests).hasValue(1);
    assertThat(captured.get().body()).isEqualTo(rawPayload);
    assertThat(captured.get().contentType()).startsWith("application/json");
    assertThat(captured.get().stripeSignature()).isEqualTo("t=123,v1=signature");
    assertThat(captured.get().authorization()).isNull();
    assertThat(captured.get().forwardedFor()).isNull();
  }

  @Test
  void rejectsUntrustedAccountCertificateBeforeSendingARequest() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests = startServer(200, JSON_RESPONSE, captured);
    Path otherDirectory = Files.createDirectories(temporaryDirectory.resolve("other-ca"));
    var otherPki =
        LoopbackMtlsTestPki.create(
            otherDirectory,
            "Untrusted checkout HTTPS CA",
            new LoopbackMtlsTestPki.IdentitySpec("untrusted-server", ACCOUNT_WORKLOAD, true));
    client = newClient(otherPki.caCertificate(), server.port());

    var response =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, authorizationHeaders(), new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(requests).hasValue(0);
    assertThat(captured.get()).isNull();
  }

  @Test
  void verifiesWorkloadIdentityEvenWhenTheCaAndHostnameMatch() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests =
        startServer(
            200,
            JSON_RESPONSE,
            captured,
            MediaType.APPLICATION_JSON_VALUE,
            "127.0.0.1",
            Duration.ZERO,
            pki.identity("other-workload"));
    client = newClient(pki.caCertificate(), server.port());

    var response =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, authorizationHeaders(), new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(requests).hasValue(0);
  }

  @Test
  void rejectsTrustedCertificateForDifferentConfiguredHttpsEndpoint() throws Exception {
    // The fixture certificate names localhost and 127.0.0.1, not this second loopback IP.
    String otherLoopback = "127.0.0.2";
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests =
        startServer(200, JSON_RESPONSE, captured, MediaType.APPLICATION_JSON_VALUE, otherLoopback);
    client = newClient(pki.caCertificate(), server.port(), otherLoopback);

    var response =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, authorizationHeaders(), new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(requests).hasValue(0);
    assertThat(captured.get()).isNull();
  }

  @Test
  void refusesRedirectsAndOverLimitResponsesWithoutFollowingOrReturningTheirBody()
      throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests = startRedirectingServer(captured);
    client = newClient(pki.caCertificate(), server.port());

    var redirectResponse =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, authorizationHeaders(), new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(redirectResponse).isNotNull();
    assertThat(redirectResponse.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(requests).hasValue(1);
    assertThat(redirectResponse.body()).isEmpty();

    client = null;
    server.disposeNow(Duration.ofSeconds(2));
    server = null;
    captured.set(null);
    String validJson = new String(JSON_RESPONSE, StandardCharsets.UTF_8);
    byte[] justAboveLimit =
        (validJson
                + " "
                    .repeat(
                        AccountCheckoutHttpClient.MAX_RESPONSE_BYTES + 1 - JSON_RESPONSE.length))
            .getBytes(StandardCharsets.UTF_8);
    AtomicInteger oversizedRequests = startServer(200, justAboveLimit, captured);
    client = newClient(pki.caCertificate(), server.port());
    var oversizedResponse =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, authorizationHeaders(), new byte[0])
            .block(Duration.ofSeconds(8));

    assertThat(oversizedResponse).isNotNull();
    assertThat(oversizedResponse.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(oversizedResponse.body()).isEmpty();
    assertThat(oversizedRequests).hasValue(1);
  }

  @Test
  void doesNotRetryAnUncertainCheckoutPostAfterTheAccountConnectionResets() throws Exception {
    AtomicInteger requests = startResettingServer();
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    byte[] body = "{\"confirm\":true}".getBytes(StandardCharsets.UTF_8);

    var response =
        client
            .forward(HttpMethod.POST, SUBSCRIPTION_PATH + "/confirm", headers, body)
            .block(Duration.ofSeconds(8));

    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(requests).hasValue(1);
  }

  @ParameterizedTest
  @MethodSource("contractedErrors")
  void preservesOnlyContractedOwnerErrorCodesWithoutRetry(
      HttpMethod method, String suffix, int status, String code) throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    String body = "{ \"code\": \"" + code + "\" }";
    AtomicInteger requests = startServer(status, body.getBytes(StandardCharsets.UTF_8), captured);
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    var result =
        client
            .forward(
                method,
                SUBSCRIPTION_PATH + suffix,
                headers,
                HttpMethod.GET.equals(method) ? new byte[0] : "{}".getBytes(StandardCharsets.UTF_8))
            .block(Duration.ofSeconds(8));
    assertThat(result).isNotNull();
    assertThat(result.status().value()).isEqualTo(status);
    assertThat(result.contentType()).isEqualTo(MediaType.APPLICATION_JSON_VALUE);
    assertThat(new String(result.body(), StandardCharsets.UTF_8))
        .isEqualTo("{\"code\":\"" + code + "\"}");
    assertThat(requests).hasValue(1);
  }

  private static Stream<Arguments> contractedErrors() {
    return Stream.of(
        Arguments.of(HttpMethod.POST, "/reauthenticate", 400, "FIRST_INVOICE_INVALID_REQUEST"),
        Arguments.of(HttpMethod.GET, "", 401, "AUTH_SESSION_REVOKED"),
        Arguments.of(HttpMethod.POST, "/reauthenticate", 401, "AUTH_SESSION_REVOKED"),
        Arguments.of(HttpMethod.POST, "/confirm", 409, "FIRST_INVOICE_EVIDENCE_REFUSED"),
        Arguments.of(HttpMethod.POST, "/confirm", 502, "FIRST_INVOICE_PROVIDER_UNCERTAIN"),
        Arguments.of(HttpMethod.POST, "/renew", 502, "FIRST_INVOICE_PROVIDER_UNCERTAIN"),
        Arguments.of(HttpMethod.GET, "", 503, "AUTH_UNAVAILABLE"));
  }

  @ParameterizedTest
  @MethodSource("reauthenticationCredentialDenials")
  void preservesOnlyKnownCredentialCodesFromBoundedReauthenticationErrors(String code)
      throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    String body =
        "{\"status\":\"ERROR\",\"data\":null,\"error\":{\"code\":\""
            + code
            + "\",\"message\":\"private account detail\"}}";
    AtomicInteger requests = startServer(401, body.getBytes(StandardCharsets.UTF_8), captured);
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);

    var result =
        client
            .forward(
                HttpMethod.POST,
                SUBSCRIPTION_PATH + "/reauthenticate",
                headers,
                "{}".getBytes(StandardCharsets.UTF_8))
            .block(Duration.ofSeconds(8));

    assertThat(result).isNotNull();
    assertThat(result.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
    assertThat(result.contentType()).isEqualTo(MediaType.APPLICATION_JSON_VALUE);
    assertThat(new String(result.body(), StandardCharsets.UTF_8))
        .isEqualTo(
            "{\"status\":\"ERROR\",\"data\":null,\"error\":{\"code\":\""
                + code
                + "\",\"message\":\"Invalid credentials\"}}");
    assertThat(new String(result.body(), StandardCharsets.UTF_8))
        .doesNotContain("private account detail");
    assertThat(requests).hasValue(1);
  }

  @Test
  void lostReauthenticationDenialBodyIsTemporaryRatherThanBearerRejection() throws Exception {
    Path cert = writeCertificate(temporaryDirectory.resolve("account-server.crt"));
    Path key = writePrivateKey(temporaryDirectory.resolve("account-server.key"));
    var sslContext = SslContextBuilder.forServer(cert.toFile(), key.toFile()).build();
    server =
        HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .secure(spec -> spec.sslContext(sslContext))
            .handle((request, response) ->
                request
                    .receive()
                    .then(
                        response
                            .status(401)
                            .header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                            .header(HttpHeaders.CONTENT_LENGTH, "64")
                            .header(HttpHeaders.CONNECTION, "close")
                            .sendString(Mono.just("{"))
                            .then()))
            .bindNow(Duration.ofSeconds(5));
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);

    var result =
        client
            .forward(
                HttpMethod.POST,
                SUBSCRIPTION_PATH + "/reauthenticate",
                headers,
                "{}".getBytes(StandardCharsets.UTF_8))
            .block(Duration.ofSeconds(8));

    assertThat(result).isNotNull();
    assertThat(result.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(result.body()).isEmpty();
  }

  private static Stream<Arguments> reauthenticationCredentialDenials() {
    return Stream.of(Arguments.of("AUTH_INVALID_CREDENTIALS"), Arguments.of("INVALID_CREDENTIALS"));
  }

  @ParameterizedTest
  @MethodSource("uncontractedCredentialDenials")
  void stripsCredentialDenialsOutsideExactReauthenticationErrorShape(String suffix, String body)
      throws Exception {
    AtomicInteger requests =
        startServer(401, body.getBytes(StandardCharsets.UTF_8), new AtomicReference<>());
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);

    var result =
        client
            .forward(
                HttpMethod.POST,
                SUBSCRIPTION_PATH + suffix,
                headers,
                "{}".getBytes(StandardCharsets.UTF_8))
            .block(Duration.ofSeconds(8));

    assertThat(result).isNotNull();
    assertThat(result.status())
        .isEqualTo(
            "/reauthenticate".equals(suffix) ? HttpStatus.BAD_GATEWAY : HttpStatus.UNAUTHORIZED);
    assertThat(result.body()).isEmpty();
    assertThat(requests).hasValue(1);
  }

  private static Stream<Arguments> uncontractedCredentialDenials() {
    String validShape =
        "{\"status\":\"ERROR\",\"data\":null,\"error\":{\"code\":\"INVALID_CREDENTIALS\",\"message\":\"Invalid credentials\"}}";
    return Stream.of(
        Arguments.of("/confirm", validShape),
        Arguments.of(
            "/reauthenticate",
            "{\"status\":\"ERROR\",\"data\":null,\"error\":{\"code\":\"AUTH_SESSION_REVOKED\",\"message\":\"Invalid credentials\"}}"),
        Arguments.of(
            "/reauthenticate",
            "{\"status\":\"ERROR\",\"data\":null,\"error\":{\"code\":\"INVALID_CREDENTIALS\",\"message\":\"Invalid credentials\",\"extra\":\"private\"}}"),
        Arguments.of("/reauthenticate", validShape + " ".repeat(1024)));
  }

  @ParameterizedTest
  @MethodSource("ownerResultResponses")
  void checksExactOwnerResultWithoutRetry(
      HttpMethod method, String suffix, int upstreamStatus, String rawBody, int expectedStatus)
      throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    byte[] body = rawBody.getBytes(StandardCharsets.UTF_8);
    AtomicInteger requests = startServer(upstreamStatus, body, captured);
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = authorizationHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    var response =
        client
            .forward(
                method,
                SUBSCRIPTION_PATH + suffix,
                headers,
                method == HttpMethod.GET ? new byte[0] : "{}".getBytes(StandardCharsets.UTF_8))
            .block(Duration.ofSeconds(8));
    assertThat(response).isNotNull();
    assertThat(response.status().value()).isEqualTo(expectedStatus);
    assertThat(response.body()).isEqualTo(expectedStatus == 200 ? body : new byte[0]);
    assertThat(requests).hasValue(1);
  }

  private static Stream<Arguments> ownerResultResponses() {
    return Stream.of(
        Arguments.of(HttpMethod.POST, "/confirm", 200, "", 502),
        Arguments.of(HttpMethod.POST, "/confirm", 200, " ", 502),
        Arguments.of(HttpMethod.POST, "/confirm", 200, "{}", 502),
        Arguments.of(HttpMethod.POST, "/confirm", 204, "", 502),
        Arguments.of(HttpMethod.POST, "/confirm", 205, "", 502),
        Arguments.of(HttpMethod.POST, "/confirm", 200, "{\"clientSecret\":null}", 502),
        Arguments.of(HttpMethod.POST, "/confirm", 200, "{\"status\":\"requires_action\"}", 502),
        Arguments.of(
            HttpMethod.POST,
            "/renew",
            200,
            "{\"status\":\"AUTHORIZED_NOT_CONFIRMED\",\"clientSecret\":\"unusable fixture\"}",
            502),
        Arguments.of(
            HttpMethod.POST,
            "/renew",
            200,
            "{\"status\":\"AUTHORIZED_NOT_CONFIRMED\",\"clientSecret\":null}",
            200),
        Arguments.of(
            HttpMethod.POST,
            "/confirm",
            200,
            "{\"status\":\"requires_action\",\"clientSecret\":\"fixture browser handoff\"}",
            200),
        Arguments.of(HttpMethod.POST, "/reauthenticate", 200, "{\"evidenceId\":null}", 502),
        Arguments.of(
            HttpMethod.POST,
            "/reauthenticate",
            200,
            "{\"evidenceId\":\"e40c6b26-93d2-4e8a-94f5-5f243717720a\"}",
            200),
        Arguments.of(
            HttpMethod.GET, "", 200, "{\"subscriptionId\":\"" + SUBSCRIPTION_ID + "\"}", 502),
        Arguments.of(
            HttpMethod.GET, "", 200, OWNER_INVOICE.replace("AWAITING_PAYMENT", "RECONCILING"), 200),
        Arguments.of(
            HttpMethod.GET, "", 200, OWNER_INVOICE.replace("AWAITING_PAYMENT", "COMMITTED"), 200),
        Arguments.of(
            HttpMethod.GET, "", 200, OWNER_INVOICE.replace("\"amount\":\"500\",", ""), 502));
  }

  @ParameterizedTest
  @MethodSource("nonterminalSuccessfulWebhookResponses")
  void refusesUnexpectedWebhookSuccessWithoutRetry(int status, String rawBody) throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests =
        startServer(status, rawBody.getBytes(StandardCharsets.UTF_8), captured);
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set("Stripe-Signature", "t=123,v1=signature");
    var response =
        client
            .forward(HttpMethod.POST, WEBHOOK_PATH, headers, "{}".getBytes(StandardCharsets.UTF_8))
            .block(Duration.ofSeconds(8));
    assertThat(response).isNotNull();
    assertThat(response.status()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(response.body()).isEmpty();
    assertThat(requests).hasValue(1);
  }

  private static Stream<Arguments> nonterminalSuccessfulWebhookResponses() {
    return Stream.of(
        Arguments.of(202, "{\"state\":\"COMMITTED\"}"),
        Arguments.of(204, ""),
        Arguments.of(200, ""),
        Arguments.of(200, "{\"state\":\"RECONCILING\"}"),
        Arguments.of(200, "{\"status\":\"OK\"}"));
  }

  @Test
  void preservesReconcilingWebhook503WithoutForwardingPrivateOutcomeOrRetrying() throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests =
        startServer(
            503,
            "{\"state\":\"RECONCILING\",\"private\":\"never-forward\"}"
                .getBytes(StandardCharsets.UTF_8),
            captured);
    client = newClient(pki.caCertificate(), server.port());
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set("Stripe-Signature", "t=123,v1=signature");
    var result =
        client
            .forward(HttpMethod.POST, WEBHOOK_PATH, headers, "{}".getBytes(StandardCharsets.UTF_8))
            .block(Duration.ofSeconds(8));
    assertThat(result).isNotNull();
    assertThat(result.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(result.body()).isEmpty();
    assertThat(requests).hasValue(1);
  }

  @ParameterizedTest
  @MethodSource("untrustedErrors")
  void stripsUncontractedOrMalformedErrorBodies(int upstreamStatus, String body, int publicStatus)
      throws Exception {
    var captured = new AtomicReference<CapturedRequest>();
    AtomicInteger requests =
        startServer(upstreamStatus, body.getBytes(StandardCharsets.UTF_8), captured);
    client = newClient(pki.caCertificate(), server.port());
    var result =
        client
            .forward(HttpMethod.GET, SUBSCRIPTION_PATH, authorizationHeaders(), new byte[0])
            .block(Duration.ofSeconds(8));
    assertThat(result).isNotNull();
    assertThat(result.status().value()).isEqualTo(publicStatus);
    assertThat(result.body()).isEmpty();
    assertThat(requests).hasValue(1);
  }

  private static Stream<Arguments> untrustedErrors() {
    return Stream.of(
        Arguments.of(503, "{broken", 503),
        Arguments.of(503, "{\"code\":\"AUTH_UNAVAILABLE\",\"secret\":\"private\"}", 503),
        Arguments.of(503, "{\"code\":\"arbitrary-data\"}", 503),
        Arguments.of(409, "{\"code\":\"AUTH_UNAVAILABLE\"}", 409),
        Arguments.of(503, "{\"code\":\"AUTH_UNAVAILABLE\",\"code\":\"AUTH_UNAVAILABLE\"}", 503),
        Arguments.of(503, "{\"code\":\"AUTH_UNAVAILABLE\"} {}", 503),
        Arguments.of(503, "{\"code\":42}", 503),
        Arguments.of(503, "{\"code\":\"AUTH_UNAVAILABLE\"}" + " ".repeat(2048), 503),
        Arguments.of(502, "{\"code\":\"FIRST_INVOICE_PROVIDER_UNCERTAIN\"}", 502),
        Arguments.of(500, "{\"code\":\"AUTH_UNAVAILABLE\"}", 502));
  }

  private AtomicInteger startServer(
      int status, byte[] responseBody, AtomicReference<CapturedRequest> captured) throws Exception {
    return startServer(status, responseBody, captured, "application/json");
  }

  private AtomicInteger startServer(
      int status,
      byte[] responseBody,
      AtomicReference<CapturedRequest> captured,
      String contentType)
      throws Exception {
    return startServer(status, responseBody, captured, contentType, "127.0.0.1");
  }

  private AtomicInteger startServer(
      int status,
      byte[] responseBody,
      AtomicReference<CapturedRequest> captured,
      String contentType,
      String host)
      throws Exception {
    return startServer(status, responseBody, captured, contentType, host, Duration.ZERO);
  }

  private AtomicInteger startServer(
      int status,
      byte[] responseBody,
      AtomicReference<CapturedRequest> captured,
      String contentType,
      String host,
      Duration delay)
      throws Exception {
    return startServer(status, responseBody, captured, contentType, host, delay, serverIdentity);
  }

  private AtomicInteger startServer(
      int status,
      byte[] responseBody,
      AtomicReference<CapturedRequest> captured,
      String contentType,
      String host,
      Duration delay,
      LoopbackMtlsTestPki.Identity identity)
      throws Exception {
    Path cert =
        writeCertificate(temporaryDirectory.resolve("account-server.crt"), identity.certificate());
    Path key =
        Files.writeString(
            temporaryDirectory.resolve("account-server.key"),
            pem("PRIVATE KEY", identity.privateKey().getEncoded()));
    var sslContext = SslContextBuilder.forServer(cert.toFile(), key.toFile()).build();
    AtomicInteger requests = new AtomicInteger();
    server =
        HttpServer.create()
            .host(host)
            .port(0)
            .secure(spec -> spec.sslContext(sslContext))
            .handle((request, response) ->
                request
                    .receive()
                    .aggregate()
                    .asByteArray()
                    .defaultIfEmpty(new byte[0])
                    .flatMap(body -> {
                      requests.incrementAndGet();
                      captured.set(capture(request, body));
                      return response
                          .status(status)
                          .header(HttpHeaders.CONTENT_TYPE, contentType)
                          .sendByteArray(
                              delay.isZero()
                                  ? Mono.just(responseBody)
                                  : Mono.delay(delay).thenReturn(responseBody))
                          .then();
                    }))
            .bindNow(Duration.ofSeconds(5));
    return requests;
  }

  private AtomicInteger startRedirectingServer(AtomicReference<CapturedRequest> captured)
      throws Exception {
    Path cert = writeCertificate(temporaryDirectory.resolve("account-server.crt"));
    Path key = writePrivateKey(temporaryDirectory.resolve("account-server.key"));
    var sslContext = SslContextBuilder.forServer(cert.toFile(), key.toFile()).build();
    AtomicInteger requests = new AtomicInteger();
    server =
        HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .secure(spec -> spec.sslContext(sslContext))
            .handle((request, response) ->
                request
                    .receive()
                    .aggregate()
                    .asByteArray()
                    .defaultIfEmpty(new byte[0])
                    .flatMap(body -> {
                      requests.incrementAndGet();
                      captured.set(capture(request, body));
                      return response
                          .status(302)
                          .header(HttpHeaders.LOCATION, "/other-location")
                          .send()
                          .then();
                    }))
            .bindNow(Duration.ofSeconds(5));
    return requests;
  }

  private AtomicInteger startResettingServer() throws Exception {
    Path cert = writeCertificate(temporaryDirectory.resolve("account-server-reset.crt"));
    Path key = writePrivateKey(temporaryDirectory.resolve("account-server-reset.key"));
    var sslContext = SslContextBuilder.forServer(cert.toFile(), key.toFile()).build();
    AtomicInteger requests = new AtomicInteger();
    server =
        HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .secure(spec -> spec.sslContext(sslContext))
            .handle((request, response) ->
                request
                    .receive()
                    .aggregate()
                    .asByteArray()
                    .defaultIfEmpty(new byte[0])
                    .flatMap(ignored -> {
                      requests.incrementAndGet();
                      response.withConnection(connection -> connection.channel().close());
                      return Mono.<Void>never();
                    }))
            .bindNow(Duration.ofSeconds(5));
    return requests;
  }

  private AccountCheckoutHttpClient newClient(
      java.security.cert.X509Certificate caCertificate, int port) throws Exception {
    return newClient(caCertificate, port, "127.0.0.1");
  }

  private AccountCheckoutHttpClient newClient(
      java.security.cert.X509Certificate caCertificate, int port, String host) throws Exception {
    return newClient(caCertificate, port, host, 20_000);
  }

  private AccountCheckoutHttpClient newClient(
      java.security.cert.X509Certificate caCertificate,
      int port,
      String host,
      int confirmationResponseTimeoutMs)
      throws Exception {
    Path ca =
        writeCertificate(temporaryDirectory.resolve("client-ca-" + port + ".crt"), caCertificate);
    var properties = new AccountCheckoutReceivingProperties();
    properties.setEnabled(true);
    properties.setWorkloadNamespace("checkout-test");
    properties.setAccountHttpsBaseUrl("https://" + host + ":" + port);
    properties.setAccountCaCertPath(ca.toString());
    properties.setConfirmationResponseTimeoutMs(confirmationResponseTimeoutMs);
    return AccountCheckoutHttpClient.create(properties);
  }

  private static HttpHeaders authorizationHeaders() {
    HttpHeaders headers = new HttpHeaders();
    headers.set(HttpHeaders.AUTHORIZATION, "Bearer caller-jwt");
    return headers;
  }

  private static CapturedRequest capture(
      reactor.netty.http.server.HttpServerRequest request, byte[] body) {
    var headers = request.requestHeaders();
    return new CapturedRequest(
        request.method().name(),
        request.uri(),
        headers.get(HttpHeaders.AUTHORIZATION),
        headers.get(HttpHeaders.CONTENT_TYPE),
        headers.get("Stripe-Signature"),
        headers.get("X-Forwarded-Proto"),
        headers.get("X-Forwarded-For"),
        headers.get("X-Firemud-Account-Id"),
        headers.get("Cookie"),
        body.clone());
  }

  private Path writeCertificate(Path path) throws Exception {
    return writeCertificate(path, serverIdentity.certificate());
  }

  private static Path writeCertificate(Path path, java.security.cert.X509Certificate certificate)
      throws Exception {
    return Files.writeString(path, pem("CERTIFICATE", certificate.getEncoded()));
  }

  private Path writePrivateKey(Path path) throws Exception {
    return Files.writeString(path, pem("PRIVATE KEY", serverIdentity.privateKey().getEncoded()));
  }

  private static String pem(String label, byte[] value) {
    String encoded = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(value);
    return "-----BEGIN " + label + "-----\n" + encoded + "\n-----END " + label + "-----\n";
  }

  private record CapturedRequest(
      String method,
      String path,
      String authorization,
      String contentType,
      String stripeSignature,
      String forwardedProto,
      String forwardedFor,
      String accountIdentity,
      String cookie,
      byte[] body) {}
}
