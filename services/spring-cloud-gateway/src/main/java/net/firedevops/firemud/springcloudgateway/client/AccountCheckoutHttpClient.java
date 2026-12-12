package net.firedevops.firemud.springcloudgateway.client;

import io.netty.channel.ChannelOption;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.springcloudgateway.config.AccountCheckoutReceivingProperties;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.client.HttpClientRequest;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Narrow no-retry HTTPS proxy for Account's first-invoice and Stripe webhook routes. */
public final class AccountCheckoutHttpClient {
  public static final int MAX_SUBSCRIPTION_REQUEST_BYTES = 128 * 1024;
  public static final int MAX_WEBHOOK_REQUEST_BYTES = 256 * 1024;
  public static final int MAX_RESPONSE_BYTES = 256 * 1024;

  private static final Pattern SUBSCRIPTION_PATH =
      Pattern.compile(
          "/billing/hosting/subscriptions/"
              + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
              + "/first-invoice(?:/(?:reauthenticate|confirm|renew))?");
  private static final Pattern INVOICE_AMOUNT = Pattern.compile("[1-9][0-9]*");
  private static final Pattern INVOICE_CURRENCY = Pattern.compile("[a-z]{3}");
  private static final Pattern INVOICE_TUPLE_DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
  private static final int MAX_ERROR_RESPONSE_BYTES = 1024;
  private static final Set<String> OWNER_STATES =
      Set.of(
          "AWAITING_PAYMENT",
          "COMMITTED",
          "CANCELED",
          "RECONCILING",
          "OPERATOR_RECONCILIATION_REQUIRED");
  private static final Set<String> NON_SCA_HANDOFF_STATES =
      Set.of(
          "processing",
          "succeeded",
          "requires_confirmation",
          "requires_payment_method",
          "AUTHORIZED_NOT_CONFIRMED");
  private static final JsonMapper ERROR_JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final String WEBHOOK_PATH = "/billing/hosting/webhook";
  private static final Duration TOTAL_TIMEOUT_CEILING = Duration.ofSeconds(60);

  private final WebClient webClient;
  private final URI accountBaseUri;
  private final int connectTimeoutMs;
  private final int responseTimeoutMs;
  private final int confirmationResponseTimeoutMs;

  private AccountCheckoutHttpClient(
      WebClient webClient,
      URI accountBaseUri,
      int connectTimeoutMs,
      int responseTimeoutMs,
      int confirmationResponseTimeoutMs) {
    this.webClient = Objects.requireNonNull(webClient);
    this.accountBaseUri = Objects.requireNonNull(accountBaseUri);
    this.connectTimeoutMs = connectTimeoutMs;
    this.responseTimeoutMs = responseTimeoutMs;
    this.confirmationResponseTimeoutMs = confirmationResponseTimeoutMs;
  }

  /** Builds a client that verifies the configured Account CA, host, and workload identity. */
  public static AccountCheckoutHttpClient create(AccountCheckoutReceivingProperties properties) {
    Objects.requireNonNull(properties);
    properties.validateEnabledConfiguration();
    try {
      SslContext sslContext =
          SslContextBuilder.forClient()
              .sslProvider(SslProvider.JDK)
              .trustManager(
                  accountTrustManager(
                      Path.of(properties.getAccountCaCertPath()),
                      properties.getWorkloadNamespace()))
              .build();
      HttpClient httpClient =
          HttpClient.newConnection()
              .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, properties.getConnectTimeoutMs())
              .responseTimeout(Duration.ofMillis(properties.getResponseTimeoutMs()))
              .disableRetry(true)
              .followRedirect(false)
              .secure(ssl ->
                  ssl.sslContext(sslContext)
                      .handshakeTimeout(Duration.ofMillis(properties.getResponseTimeoutMs()))
                      .handlerConfigurator(sslHandler -> {
                        SSLParameters parameters = sslHandler.engine().getSSLParameters();
                        parameters.setEndpointIdentificationAlgorithm("HTTPS");
                        sslHandler.engine().setSSLParameters(parameters);
                      }));
      var strategies =
          org.springframework.web.reactive.function.client.ExchangeStrategies.builder()
              .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(MAX_RESPONSE_BYTES))
              .build();
      WebClient webClient =
          WebClient.builder()
              .clientConnector(new ReactorClientHttpConnector(httpClient))
              .exchangeStrategies(strategies)
              .build();
      return new AccountCheckoutHttpClient(
          webClient,
          properties.accountHttpsBaseUri(),
          properties.getConnectTimeoutMs(),
          properties.getResponseTimeoutMs(),
          properties.getConfirmationResponseTimeoutMs());
    } catch (Exception invalidTls) {
      throw new IllegalStateException(
          "Checkout receiving could not initialize verified Account HTTPS", invalidTls);
    }
  }

  private static X509ExtendedTrustManager accountTrustManager(Path caPath, String namespace)
      throws GeneralSecurityException, IOException {
    var anchors = KeyStore.getInstance(KeyStore.getDefaultType());
    anchors.load(null, null);
    try (var input = Files.newInputStream(caPath)) {
      int index = 0;
      for (var certificate : CertificateFactory.getInstance("X.509").generateCertificates(input)) {
        anchors.setCertificateEntry("account-ca-" + index++, certificate);
      }
      if (index == 0) {
        throw new CertificateException("Account HTTPS has no configured trust anchors");
      }
    }
    var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    factory.init(anchors);
    for (var manager : factory.getTrustManagers()) {
      if (manager instanceof X509ExtendedTrustManager delegate) {
        return new AccountWorkloadTrustManager(delegate, namespace);
      }
    }
    throw new CertificateException("Account HTTPS requires an extended X.509 trust manager");
  }

  private static final class AccountWorkloadTrustManager extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager delegate;
    private final String namespace;

    private AccountWorkloadTrustManager(X509ExtendedTrustManager delegate, String namespace) {
      this.delegate = delegate;
      this.namespace = namespace;
    }

    private void checkAccount(X509Certificate[] chain) throws CertificateException {
      if (chain == null
          || chain.length == 0
          || GrpcPeerIdentity.fromCertificate(chain[0])
              .filter(peer -> peer.isInNamespace(namespace) && peer.isService("account-service"))
              .isEmpty()) {
        throw new CertificateException(
            "Account HTTPS peer workload identity could not be verified");
      }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine)
        throws CertificateException {
      delegate.checkServerTrusted(chain, type, engine);
      checkAccount(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket)
        throws CertificateException {
      delegate.checkServerTrusted(chain, type, socket);
      checkAccount(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String type)
        throws CertificateException {
      delegate.checkServerTrusted(chain, type);
      checkAccount(chain);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine)
        throws CertificateException {
      delegate.checkClientTrusted(chain, type, engine);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket)
        throws CertificateException {
      delegate.checkClientTrusted(chain, type, socket);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String type)
        throws CertificateException {
      delegate.checkClientTrusted(chain, type);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return delegate.getAcceptedIssuers();
    }
  }

  /**
   * Forwards one explicitly allowlisted method/path and only the caller headers required by that
   * operation. Webhook bytes remain byte-for-byte unchanged.
   */
  public Mono<ForwardedResponse> forward(
      HttpMethod method, String accountPath, HttpHeaders inboundHeaders, byte[] body) {
    Objects.requireNonNull(method);
    Objects.requireNonNull(inboundHeaders);
    Objects.requireNonNull(body);
    boolean webhook = isWebhook(method, accountPath);
    if (!webhook && !isSubscriptionRoute(method, accountPath)) {
      return Mono.just(ForwardedResponse.gatewayError());
    }
    int requestLimit = webhook ? MAX_WEBHOOK_REQUEST_BYTES : MAX_SUBSCRIPTION_REQUEST_BYTES;
    if (body.length > requestLimit) return Mono.just(ForwardedResponse.payloadTooLarge());
    if ((HttpMethod.GET.equals(method) && body.length != 0)
        || (HttpMethod.POST.equals(method) && body.length == 0))
      return Mono.just(ForwardedResponse.badRequest());

    boolean post = HttpMethod.POST.equals(method);
    String contentType = post ? oneHeader(inboundHeaders, HttpHeaders.CONTENT_TYPE) : null;
    if (post && !isJsonContentType(contentType)) {
      return Mono.just(ForwardedResponse.badRequest());
    }
    String authorization = webhook ? null : oneHeader(inboundHeaders, HttpHeaders.AUTHORIZATION);
    String stripeSignature = webhook ? oneHeader(inboundHeaders, "Stripe-Signature") : null;
    if (!webhook && !validAuthorization(authorization)) {
      return Mono.just(ForwardedResponse.unauthorized());
    }
    if (webhook && !validStripeSignature(stripeSignature)) {
      return Mono.just(ForwardedResponse.badRequest());
    }

    URI target = accountBaseUri.resolve(accountPath);
    // Completion routes may perform multiple bounded owner-side provider reads.
    boolean completion = webhook || isConfirmationRoute(method, accountPath);
    int responseBudget = completion ? confirmationResponseTimeoutMs : responseTimeoutMs;
    // The response budget does not cover the TCP and TLS setup that happens
    // first, even on ordinary reads. Keep the separate hard overall ceiling.
    long handshakeBudget = responseTimeoutMs;
    Duration totalTimeout =
        Duration.ofMillis(
            Math.min(
                TOTAL_TIMEOUT_CEILING.toMillis(),
                (long) connectTimeoutMs + handshakeBudget + responseBudget));
    var outbound =
        webClient
            .method(method)
            .uri(target)
            .httpRequest(request -> {
              if (completion) {
                HttpClientRequest nativeRequest = request.getNativeRequest();
                nativeRequest.responseTimeout(Duration.ofMillis(responseBudget));
              }
            })
            .headers(outgoing -> {
              if (contentType != null) outgoing.set(HttpHeaders.CONTENT_TYPE, contentType);
              if (authorization != null) outgoing.set(HttpHeaders.AUTHORIZATION, authorization);
              if (stripeSignature != null) outgoing.set("Stripe-Signature", stripeSignature);
            });
    return (post ? outbound.bodyValue(body) : outbound)
        .exchangeToMono(response ->
            readResponse(
                method,
                accountPath,
                response.statusCode(),
                response.headers().asHttpHeaders(),
                response.bodyToMono(byte[].class)))
        .timeout(totalTimeout)
        .onErrorResume(ignored -> Mono.just(ForwardedResponse.gatewayError()));
  }

  private Mono<ForwardedResponse> readResponse(
      HttpMethod method,
      String path,
      HttpStatusCode status,
      HttpHeaders headers,
      Mono<byte[]> responseBody) {
    if (!status.is2xxSuccessful()) {
      HttpStatusCode safeStatus = downstreamErrorStatus(method, path, status);
      var empty = new ForwardedResponse(safeStatus, null, new byte[0]);
      return responseBody
          .map(body -> closedErrorResponse(method, path, status, safeStatus, headers, body))
          .onErrorReturn(
              HttpMethod.POST.equals(method)
                      && path.endsWith("/reauthenticate")
                      && status.value() == HttpStatus.UNAUTHORIZED.value()
                  ? ForwardedResponse.gatewayError()
                  : empty)
          .defaultIfEmpty(empty);
    }
    String contentType = oneHeader(headers, HttpHeaders.CONTENT_TYPE);
    if (isWebhook(method, path)) {
      if (status.value() != HttpStatus.OK.value() || !isJsonContentType(contentType)) {
        return Mono.just(ForwardedResponse.gatewayError());
      }
      return responseBody
          .map(AccountCheckoutHttpClient::terminalWebhookResponse)
          .defaultIfEmpty(ForwardedResponse.gatewayError());
    }
    if (status.value() != HttpStatus.OK.value() || !isJsonContentType(contentType)) {
      return Mono.just(ForwardedResponse.gatewayError());
    }
    return responseBody
        .map(body ->
            ownerResult(method, path, body)
                ? new ForwardedResponse(status, contentType, body)
                : ForwardedResponse.gatewayError())
        .defaultIfEmpty(ForwardedResponse.gatewayError());
  }

  static HttpStatusCode downstreamErrorStatus(
      HttpMethod method, String path, HttpStatusCode status) {
    if (status.value() == HttpStatus.SERVICE_UNAVAILABLE.value()) return status;
    // An exact subscription operation has no route-missing result. This can
    // indicate that the Account listener has not registered checkout receiving.
    if (status.is3xxRedirection()
        || status.is5xxServerError()
        || (status.value() == HttpStatus.NOT_FOUND.value() && isSubscriptionRoute(method, path))) {
      return HttpStatus.BAD_GATEWAY;
    }
    return status;
  }

  // Confirm the route's result discriminator and handoff boundary; Account
  // still owns payment, expiry and reconciliation decisions. No retry can
  // follow a missing result because the upstream operation may have committed.
  private static boolean ownerResult(HttpMethod method, String path, byte[] body) {
    if (body.length == 0) return false;
    try {
      JsonNode result = ERROR_JSON.readTree(body);
      if (result == null || !result.isObject()) return false;
      if (HttpMethod.GET.equals(method)) {
        return ownerInvoice(path, result);
      }
      if (path.endsWith("/reauthenticate")) {
        String evidence = result.path("evidenceId").textValue();
        if (result.size() != 1 || evidence == null) return false;
        UUID id = UUID.fromString(evidence);
        return !id.equals(new UUID(0L, 0L)) && id.toString().equalsIgnoreCase(evidence);
      }
      String status = result.path("status").textValue();
      JsonNode clientSecret = result.get("clientSecret");
      if (result.size() != (clientSecret == null ? 1 : 2) || status == null) return false;
      if ("requires_action".equals(status)) {
        return clientSecret != null
            && clientSecret.isTextual()
            && !clientSecret.textValue().isBlank();
      }
      return NON_SCA_HANDOFF_STATES.contains(status)
          && (clientSecret == null || clientSecret.isNull());
    } catch (RuntimeException invalid) {
      return false;
    }
  }

  // Match the closed Account OwnerView contract for every state. Recovery references
  // are required members, but null is valid when there is no corresponding operation.
  private static boolean ownerInvoice(String path, JsonNode result) {
    String state = result.path("state").textValue();
    String subscription = result.path("subscriptionId").textValue();
    JsonNode rowVersion = result.path("expectedRowVersion");
    JsonNode authorizationVersion = result.path("authorizationVersion");
    if (result.size() != 13
        || state == null
        || !OWNER_STATES.contains(state)
        || subscription == null
        || !path.equals("/billing/hosting/subscriptions/" + subscription + "/first-invoice")
        || !result.path("invoiceId").isTextual()
        || !result.path("paymentIntentId").isTextual()
        || !invoiceUuid(result.path("paymentInstrumentId"), false)
        || !invoiceTextMatches(result.path("amount"), INVOICE_AMOUNT)
        || !invoiceTextMatches(result.path("currency"), INVOICE_CURRENCY)
        || !invoiceTextMatches(result.path("tupleDigest"), INVOICE_TUPLE_DIGEST)
        || !rowVersion.isIntegralNumber()
        || !rowVersion.canConvertToLong()
        || rowVersion.longValue() < 1
        || !authorizationVersion.isIntegralNumber()
        || !authorizationVersion.canConvertToLong()
        || authorizationVersion.longValue() < 0
        || !invoiceUuid(result.path("confirmationRequestId"), true)
        || !invoiceUuid(result.path("preRowOriginalRequestId"), true)
        || !result.path("expiresAt").isTextual()) {
      return false;
    }
    OffsetDateTime.parse(result.path("expiresAt").textValue());
    return true;
  }

  private static boolean invoiceTextMatches(JsonNode node, Pattern pattern) {
    return node.isTextual() && pattern.matcher(node.textValue()).matches();
  }

  private static boolean invoiceUuid(JsonNode node, boolean nullable) {
    return nullable && node.isNull()
        || node.isTextual()
            && UUID.fromString(node.textValue()).toString().equalsIgnoreCase(node.textValue());
  }

  private static ForwardedResponse terminalWebhookResponse(byte[] body) {
    if (body.length == 0 || body.length > MAX_ERROR_RESPONSE_BYTES) {
      return ForwardedResponse.gatewayError();
    }
    try {
      JsonNode completion = ERROR_JSON.readTree(body);
      if (completion == null || !completion.isObject()) return ForwardedResponse.gatewayError();
      String state = completion.path("state").textValue();
      if (!"COMMITTED".equals(state)
          && !"CANCELED".equals(state)
          && !"IGNORED".equals(state)
          && !"OPERATOR_RECONCILIATION_REQUIRED".equals(state)) {
        return ForwardedResponse.gatewayError();
      }
      byte[] safeBody =
          ("{\"state\":\"" + state + "\"}").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      return new ForwardedResponse(HttpStatus.OK, MediaType.APPLICATION_JSON_VALUE, safeBody);
    } catch (RuntimeException malformed) {
      return ForwardedResponse.gatewayError();
    }
  }

  private static ForwardedResponse closedErrorResponse(
      HttpMethod method,
      String path,
      HttpStatusCode upstreamStatus,
      HttpStatusCode safeStatus,
      HttpHeaders headers,
      byte[] body) {
    var empty = new ForwardedResponse(safeStatus, null, new byte[0]);
    var invalid =
        HttpMethod.POST.equals(method)
                && path.endsWith("/reauthenticate")
                && upstreamStatus.value() == HttpStatus.UNAUTHORIZED.value()
                && body.length != 0
            ? ForwardedResponse.gatewayError()
            : empty;
    if (!isSubscriptionRoute(method, path)
        || body.length == 0
        || body.length > MAX_ERROR_RESPONSE_BYTES
        || !isJsonContentType(oneHeader(headers, HttpHeaders.CONTENT_TYPE))) return invalid;
    ForwardedResponse credentialDenial =
        reauthenticationCredentialDenial(method, path, upstreamStatus, body);
    if (credentialDenial != null) return credentialDenial;
    boolean confirmation = isConfirmationRoute(method, path);
    String expected =
        switch (upstreamStatus.value()) {
          case 400 -> "FIRST_INVOICE_INVALID_REQUEST";
          case 401 -> "AUTH_SESSION_REVOKED";
          case 409 -> "FIRST_INVOICE_EVIDENCE_REFUSED";
          case 502 -> confirmation ? "FIRST_INVOICE_PROVIDER_UNCERTAIN" : null;
          case 503 -> "AUTH_UNAVAILABLE";
          default -> null;
        };
    if (expected == null) return invalid;
    try {
      JsonNode root = ERROR_JSON.readTree(body);
      if (root == null
          || !root.isObject()
          || root.size() != 1
          || !root.has("code")
          || !root.get("code").isTextual()
          || !expected.equals(root.get("code").textValue())) return invalid;
      byte[] safeBody =
          ("{\"code\":\"" + expected + "\"}").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      return new ForwardedResponse(safeStatus, MediaType.APPLICATION_JSON_VALUE, safeBody);
    } catch (RuntimeException malformed) {
      return invalid;
    }
  }

  private static ForwardedResponse reauthenticationCredentialDenial(
      HttpMethod method, String path, HttpStatusCode upstreamStatus, byte[] body) {
    if (!HttpMethod.POST.equals(method)
        || !path.endsWith("/reauthenticate")
        || upstreamStatus.value() != HttpStatus.UNAUTHORIZED.value()) return null;
    try {
      JsonNode root = ERROR_JSON.readTree(body);
      if (root == null
          || !root.isObject()
          || root.size() != 3
          || !root.path("status").isTextual()
          || !"ERROR".equals(root.path("status").textValue())
          || !root.path("data").isNull()) return null;
      JsonNode error = root.get("error");
      if (error == null
          || !error.isObject()
          || error.size() != 2
          || !error.path("code").isTextual()
          || !error.path("message").isTextual()
          || error.path("message").textValue().isBlank()) return null;
      String code = error.path("code").textValue();
      if (!"AUTH_INVALID_CREDENTIALS".equals(code) && !"INVALID_CREDENTIALS".equals(code))
        return null;
      byte[] safeBody =
          ("{\"status\":\"ERROR\",\"data\":null,\"error\":{\"code\":\""
                  + code
                  + "\",\"message\":\"Invalid credentials\"}}")
              .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      return new ForwardedResponse(
          HttpStatus.UNAUTHORIZED, MediaType.APPLICATION_JSON_VALUE, safeBody);
    } catch (RuntimeException invalid) {
      return null;
    }
  }

  private static boolean isConfirmationRoute(HttpMethod method, String path) {
    return HttpMethod.POST.equals(method) && (path.endsWith("/confirm") || path.endsWith("/renew"));
  }

  private static boolean isWebhook(HttpMethod method, String path) {
    return HttpMethod.POST.equals(method) && WEBHOOK_PATH.equals(path);
  }

  private static boolean isSubscriptionRoute(HttpMethod method, String path) {
    if (path == null || !SUBSCRIPTION_PATH.matcher(path).matches()) return false;
    boolean base = path.endsWith("/first-invoice");
    return (base && HttpMethod.GET.equals(method)) || (!base && HttpMethod.POST.equals(method));
  }

  private static boolean isJsonContentType(String contentType) {
    if (contentType == null) return false;
    try {
      MediaType parsed = MediaType.parseMediaType(contentType);
      return MediaType.APPLICATION_JSON.equalsTypeAndSubtype(parsed);
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  private static String oneHeader(HttpHeaders headers, String name) {
    List<String> values = headers.get(name);
    if (values == null || values.isEmpty()) return null;
    if (values.size() != 1 || values.getFirst() == null || values.getFirst().isBlank()) {
      return "";
    }
    return values.getFirst();
  }

  private static boolean validAuthorization(String authorization) {
    return authorization != null
        && authorization.length() <= 16_400
        && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
        && authorization.length() > "Bearer ".length()
        && !authorization.contains("\r")
        && !authorization.contains("\n");
  }

  private static boolean validStripeSignature(String signature) {
    return signature != null
        && !signature.isBlank()
        && signature.length() <= 4_096
        && !signature.contains("\r")
        && !signature.contains("\n");
  }

  /** Raw successful response data is transient and deliberately hidden from diagnostics. */
  public record ForwardedResponse(HttpStatusCode status, String contentType, byte[] body) {
    public ForwardedResponse {
      Objects.requireNonNull(status);
      body = body == null ? new byte[0] : body.clone();
    }

    @Override
    public byte[] body() {
      return body.clone();
    }

    @Override
    public String toString() {
      return "CheckoutUpstreamResponse[status=" + status.value() + ", body=redacted]";
    }

    private static ForwardedResponse unauthorized() {
      return new ForwardedResponse(
          HttpStatus.UNAUTHORIZED, MediaType.APPLICATION_JSON_VALUE, new byte[0]);
    }

    private static ForwardedResponse badRequest() {
      return new ForwardedResponse(
          HttpStatus.BAD_REQUEST, MediaType.APPLICATION_JSON_VALUE, new byte[0]);
    }

    private static ForwardedResponse gatewayError() {
      return new ForwardedResponse(
          HttpStatus.BAD_GATEWAY, MediaType.APPLICATION_JSON_VALUE, new byte[0]);
    }

    private static ForwardedResponse payloadTooLarge() {
      return new ForwardedResponse(
          HttpStatus.PAYLOAD_TOO_LARGE, MediaType.APPLICATION_JSON_VALUE, new byte[0]);
    }
  }
}
