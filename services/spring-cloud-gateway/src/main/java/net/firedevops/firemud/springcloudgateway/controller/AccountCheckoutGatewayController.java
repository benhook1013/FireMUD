package net.firedevops.firemud.springcloudgateway.controller;

import io.grpc.Deadline;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.Authenticated;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.Request;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.springcloudgateway.client.AccountCheckoutHttpClient;
import net.firedevops.firemud.springcloudgateway.client.AccountCheckoutHttpClient.ForwardedResponse;
import net.firedevops.firemud.springcloudgateway.client.AccountControlUiAuthenticationClient;
import net.firedevops.firemud.springcloudgateway.config.AccountCheckoutReceivingProperties;
import net.firedevops.firemud.springcloudgateway.filter.VerifiedHttpClientOrigin;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Exact checkout/login receiving allowlist; this controller does not define broad Gateway routes.
 */
@RestController
@RequestMapping("/api/account")
@Profile("isolated-checkout-receiving")
@ConditionalOnProperty(
    prefix = "firemud.account.checkout-receiving",
    name = "enabled",
    havingValue = "true")
public final class AccountCheckoutGatewayController {
  private static final int MAX_LOGIN_BODY_BYTES = 8 * 1024;
  private static final Duration REQUEST_BODY_TIMEOUT = Duration.ofSeconds(5);
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final AccountControlUiAuthenticationClient authenticationClient;
  private final AccountCheckoutHttpClient checkoutHttpClient;
  private final String workloadNamespace;

  public AccountCheckoutGatewayController(
      AccountControlUiAuthenticationClient authenticationClient,
      AccountCheckoutHttpClient checkoutHttpClient,
      AccountCheckoutReceivingProperties properties) {
    this.authenticationClient = Objects.requireNonNull(authenticationClient);
    this.checkoutHttpClient = Objects.requireNonNull(checkoutHttpClient);
    String configuredNamespace = Objects.requireNonNull(properties).getWorkloadNamespace();
    if (!GrpcPeerIdentity.isValidNamespace(configuredNamespace)) {
      throw new IllegalArgumentException("Checkout Gateway namespace must be canonical");
    }
    this.workloadNamespace = configuredNamespace;
  }

  /** Public Control-UI login. The credential body is transient and errors never include it. */
  @PostMapping("/auth/login")
  public Mono<ResponseEntity<byte[]>> login(ServerWebExchange exchange) {
    if (!isSecureRequest(exchange) || hasQuery(exchange)) {
      return Mono.just(jsonResponse(HttpStatus.BAD_REQUEST, errorJson("ERROR")));
    }
    String contentType = oneHeader(exchange.getRequest().getHeaders(), HttpHeaders.CONTENT_TYPE);
    if (!isJsonContentType(contentType)) {
      return Mono.just(jsonResponse(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorJson("ERROR")));
    }
    VerifiedHttpClientOrigin origin = VerifiedHttpClientOrigin.from(exchange);
    if (origin == null) {
      return Mono.just(jsonResponse(HttpStatus.SERVICE_UNAVAILABLE, errorJson("ERROR")));
    }
    return boundedBody(exchange, MAX_LOGIN_BODY_BYTES)
        .flatMap(body -> {
          final LoginBody input;
          final Request request;
          try {
            var node = JSON.readTree(body);
            if (node == null
                || !node.isObject()
                || !node.path("requestId").isTextual()
                || !node.path("callerContextId").isTextual()
                || !node.path("email").isTextual()
                || !node.path("secret").isTextual()) {
              throw new IllegalArgumentException("Login requires exact string fields");
            }
            input = JSON.treeToValue(node, LoginBody.class);
            request =
                new Request(
                    parseUuid(input.requestId()),
                    parseUuid(input.callerContextId()),
                    workloadNamespace,
                    input.email(),
                    input.secret(),
                    origin.sourceContext());
          } catch (JacksonException | IllegalArgumentException malformed) {
            return Mono.just(jsonResponse(HttpStatus.BAD_REQUEST, errorJson("ERROR")));
          }
          Duration budget = AccountControlUiAuthenticationClient.LOGIN_CALL_BUDGET;
          Deadline deadline = Deadline.after(budget.toNanos(), TimeUnit.NANOSECONDS);
          return Mono.fromCallable(() -> authenticationClient.login(request, deadline))
              .subscribeOn(Schedulers.boundedElastic())
              .timeout(budget)
              .map(result -> {
                if (result.outcome() == AccountControlUiAuthenticationGrpcCodec.Outcome.DENIED) {
                  return jsonResponse(HttpStatus.UNAUTHORIZED, errorJson("DENIED"));
                }
                if (result.outcome() == AccountControlUiAuthenticationGrpcCodec.Outcome.RETRY_LATER
                    || result.outcome()
                        == AccountControlUiAuthenticationGrpcCodec.Outcome.ABUSE_UNAVAILABLE) {
                  boolean retry =
                      result.outcome()
                          == AccountControlUiAuthenticationGrpcCodec.Outcome.RETRY_LATER;
                  var builder =
                      ResponseEntity.status(
                              retry ? HttpStatus.TOO_MANY_REQUESTS : HttpStatus.SERVICE_UNAVAILABLE)
                          .cacheControl(CacheControl.noStore())
                          .header(HttpHeaders.PRAGMA, "no-cache")
                          .header(HttpHeaders.EXPIRES, "0")
                          .contentType(MediaType.APPLICATION_JSON);
                  if (result.retryAfterMillis() != null) {
                    long millis = result.retryAfterMillis();
                    builder.header(
                        HttpHeaders.RETRY_AFTER,
                        Long.toString(millis / 1000 + (millis % 1000 == 0 ? 0 : 1)));
                  }
                  return builder.body(
                      errorJson(retry ? "AUTH_RETRY_LATER" : "AUTH_ABUSE_CONTROL_UNAVAILABLE"));
                }
                Authenticated authenticated = result.authenticated();
                LoginSuccess success =
                    new LoginSuccess(
                        "SUCCESS",
                        new LoginData(
                            authenticated.accountId().toString(),
                            authenticated.authToken(),
                            Instant.ofEpochSecond(authenticated.expiresAtEpochSeconds())
                                .toString()));
                try {
                  return jsonResponse(HttpStatus.OK, JSON.writeValueAsBytes(success));
                } catch (JacksonException serializationFailure) {
                  return jsonResponse(HttpStatus.BAD_GATEWAY, errorJson("ERROR"));
                }
              })
              .onErrorResume(
                  AccountControlUiAuthenticationClient.AuthenticationInvalidRequestException.class,
                  invalid -> Mono.just(jsonResponse(HttpStatus.BAD_REQUEST, errorJson("ERROR"))))
              .onErrorResume(
                  AccountControlUiAuthenticationClient.AuthenticationConflictException.class,
                  conflict -> Mono.just(jsonResponse(HttpStatus.CONFLICT, errorJson("CONFLICT"))))
              .onErrorResume(
                  failure ->
                      failure instanceof TimeoutException
                          || failure instanceof RejectedExecutionException,
                  unavailable ->
                      Mono.just(jsonResponse(HttpStatus.SERVICE_UNAVAILABLE, errorJson("ERROR"))))
              .onErrorResume(
                  AccountControlUiAuthenticationClient.AuthenticationUnavailableException.class,
                  unavailable ->
                      Mono.just(jsonResponse(HttpStatus.SERVICE_UNAVAILABLE, errorJson("ERROR"))))
              .onErrorResume(
                  IllegalStateException.class,
                  invalid -> Mono.just(jsonResponse(HttpStatus.BAD_GATEWAY, errorJson("ERROR"))));
        })
        .onErrorResume(
            DataBufferLimitException.class,
            oversized -> Mono.just(jsonResponse(HttpStatus.PAYLOAD_TOO_LARGE, errorJson("ERROR"))))
        .onErrorResume(
            RequestBodyTimeoutException.class,
            timedOut -> Mono.just(jsonResponse(HttpStatus.REQUEST_TIMEOUT, errorJson("ERROR"))));
  }

  @GetMapping("/billing/hosting/subscriptions/{subscriptionId}/first-invoice")
  public Mono<ResponseEntity<byte[]>> getFirstInvoice(
      @PathVariable String subscriptionId, ServerWebExchange exchange) {
    if (!HttpMethod.GET.equals(exchange.getRequest().getMethod())) {
      var response = jsonResponse(HttpStatus.METHOD_NOT_ALLOWED, errorJson("ERROR"));
      var headers = new HttpHeaders();
      headers.putAll(response.getHeaders());
      headers.setAllow(java.util.Set.of(HttpMethod.GET));
      return Mono.just(new ResponseEntity<>(response.getBody(), headers, response.getStatusCode()));
    }
    UUID subscription = fullUuidOrNull(subscriptionId);
    if (!isSecureRequest(exchange) || hasQuery(exchange) || subscription == null) {
      return Mono.just(jsonResponse(HttpStatus.BAD_REQUEST, errorJson("ERROR")));
    }
    return forward(exchange, HttpMethod.GET, firstInvoicePath(subscription));
  }

  @PostMapping("/billing/hosting/subscriptions/{subscriptionId}/first-invoice/reauthenticate")
  public Mono<ResponseEntity<byte[]>> reauthenticateFirstInvoice(
      @PathVariable String subscriptionId, ServerWebExchange exchange) {
    return postSubscriptionAction(subscriptionId, exchange, "reauthenticate");
  }

  @PostMapping("/billing/hosting/subscriptions/{subscriptionId}/first-invoice/confirm")
  public Mono<ResponseEntity<byte[]>> confirmFirstInvoice(
      @PathVariable String subscriptionId, ServerWebExchange exchange) {
    return postSubscriptionAction(subscriptionId, exchange, "confirm");
  }

  @PostMapping("/billing/hosting/subscriptions/{subscriptionId}/first-invoice/renew")
  public Mono<ResponseEntity<byte[]>> renewFirstInvoice(
      @PathVariable String subscriptionId, ServerWebExchange exchange) {
    return postSubscriptionAction(subscriptionId, exchange, "renew");
  }

  @PostMapping("/billing/hosting/webhook")
  public Mono<ResponseEntity<byte[]>> receiveStripeWebhook(ServerWebExchange exchange) {
    if (!isSecureRequest(exchange) || hasQuery(exchange)) {
      return Mono.just(jsonResponse(HttpStatus.BAD_REQUEST, errorJson("ERROR")));
    }
    String contentType = oneHeader(exchange.getRequest().getHeaders(), HttpHeaders.CONTENT_TYPE);
    String signature = oneHeader(exchange.getRequest().getHeaders(), "Stripe-Signature");
    if (!isJsonContentType(contentType) || signature == null || signature.isBlank()) {
      return Mono.just(jsonResponse(HttpStatus.BAD_REQUEST, errorJson("ERROR")));
    }
    return boundedBody(exchange, AccountCheckoutHttpClient.MAX_WEBHOOK_REQUEST_BYTES)
        .flatMap(body -> forwardBytes(exchange, HttpMethod.POST, "/billing/hosting/webhook", body))
        .onErrorResume(
            DataBufferLimitException.class,
            oversized -> Mono.just(jsonResponse(HttpStatus.PAYLOAD_TOO_LARGE, errorJson("ERROR"))))
        .onErrorResume(
            RequestBodyTimeoutException.class,
            timedOut -> Mono.just(jsonResponse(HttpStatus.REQUEST_TIMEOUT, errorJson("ERROR"))));
  }

  private Mono<ResponseEntity<byte[]>> postSubscriptionAction(
      String subscriptionId, ServerWebExchange exchange, String action) {
    UUID subscription = fullUuidOrNull(subscriptionId);
    if (!isSecureRequest(exchange) || hasQuery(exchange) || subscription == null) {
      return Mono.just(jsonResponse(HttpStatus.BAD_REQUEST, errorJson("ERROR")));
    }
    String contentType = oneHeader(exchange.getRequest().getHeaders(), HttpHeaders.CONTENT_TYPE);
    if (!isJsonContentType(contentType)) {
      return Mono.just(jsonResponse(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorJson("ERROR")));
    }
    String path = firstInvoicePath(subscription) + "/" + action;
    return forward(exchange, HttpMethod.POST, path);
  }

  private Mono<ResponseEntity<byte[]>> forward(
      ServerWebExchange exchange, HttpMethod method, String path) {
    String contentType = oneHeader(exchange.getRequest().getHeaders(), HttpHeaders.CONTENT_TYPE);
    if (HttpMethod.POST.equals(method) && !isJsonContentType(contentType)) {
      return Mono.just(jsonResponse(HttpStatus.UNSUPPORTED_MEDIA_TYPE, errorJson("ERROR")));
    }
    return boundedBody(exchange, AccountCheckoutHttpClient.MAX_SUBSCRIPTION_REQUEST_BYTES)
        .flatMap(body -> forwardBytes(exchange, method, path, body))
        .onErrorResume(
            DataBufferLimitException.class,
            oversized -> Mono.just(jsonResponse(HttpStatus.PAYLOAD_TOO_LARGE, errorJson("ERROR"))))
        .onErrorResume(
            RequestBodyTimeoutException.class,
            timedOut -> Mono.just(jsonResponse(HttpStatus.REQUEST_TIMEOUT, errorJson("ERROR"))));
  }

  private Mono<ResponseEntity<byte[]>> forwardBytes(
      ServerWebExchange exchange, HttpMethod method, String path, byte[] body) {
    return checkoutHttpClient
        .forward(method, path, exchange.getRequest().getHeaders(), body)
        .map(response -> response(response));
  }

  private static Mono<byte[]> boundedBody(ServerWebExchange exchange, int maximumBytes) {
    long contentLength = exchange.getRequest().getHeaders().getContentLength();
    if (contentLength > maximumBytes) {
      return Mono.error(new DataBufferLimitException("Request body exceeds the route limit"));
    }
    return DataBufferUtils.join(exchange.getRequest().getBody(), maximumBytes)
        // Transfer ownership to ordinary bytes before a timeout can drop a late value.
        .map(AccountCheckoutGatewayController::readAndRelease)
        .timeout(
            REQUEST_BODY_TIMEOUT, Mono.defer(() -> Mono.error(new RequestBodyTimeoutException())))
        .defaultIfEmpty(new byte[0]);
  }

  private static final class RequestBodyTimeoutException extends RuntimeException {
    private RequestBodyTimeoutException() {
      super("Request body exceeded its deadline");
    }
  }

  private static byte[] readAndRelease(DataBuffer buffer) {
    try {
      byte[] bytes = new byte[buffer.readableByteCount()];
      buffer.read(bytes);
      return bytes;
    } finally {
      DataBufferUtils.release(buffer);
    }
  }

  private static boolean isSecureRequest(ServerWebExchange exchange) {
    return exchange.getRequest().getSslInfo() != null
        && "https".equalsIgnoreCase(exchange.getRequest().getURI().getScheme());
  }

  private static boolean hasQuery(ServerWebExchange exchange) {
    return exchange.getRequest().getURI().getRawQuery() != null;
  }

  private static String oneHeader(HttpHeaders headers, String name) {
    var values = headers.get(name);
    if (values == null || values.isEmpty()) return null;
    if (values.size() != 1 || values.getFirst() == null || values.getFirst().isBlank()) return "";
    return values.getFirst();
  }

  private static boolean isJsonContentType(String contentType) {
    if (contentType == null || contentType.isBlank()) return false;
    try {
      MediaType parsed = MediaType.parseMediaType(contentType);
      return "application".equalsIgnoreCase(parsed.getType())
          && "json".equalsIgnoreCase(parsed.getSubtype());
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  private static UUID parseUuid(String value) {
    UUID parsed = fullUuidOrNull(value);
    if (parsed == null) throw new IllegalArgumentException("Full non-nil UUID required");
    return parsed;
  }

  private static UUID fullUuidOrNull(String value) {
    if (value == null) return null;
    try {
      UUID parsed = UUID.fromString(value);
      // UUID.fromString also normalizes shortened groups, which are not a public spelling.
      return !parsed.equals(new UUID(0L, 0L)) && parsed.toString().equalsIgnoreCase(value)
          ? parsed
          : null;
    } catch (IllegalArgumentException malformed) {
      return null;
    }
  }

  private static String firstInvoicePath(UUID subscriptionId) {
    return "/billing/hosting/subscriptions/" + subscriptionId + "/first-invoice";
  }

  private static ResponseEntity<byte[]> response(ForwardedResponse upstream) {
    HttpStatusCode status = upstream.status();
    byte[] body = upstream.body();
    String contentType = upstream.contentType();
    return ResponseEntity.status(status)
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.PRAGMA, "no-cache")
        .header(HttpHeaders.EXPIRES, "0")
        .contentType(
            contentType == null
                ? MediaType.APPLICATION_JSON
                : MediaType.parseMediaType(contentType))
        .body(body);
  }

  private static ResponseEntity<byte[]> jsonResponse(HttpStatus status, byte[] body) {
    return ResponseEntity.status(status)
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.PRAGMA, "no-cache")
        .header(HttpHeaders.EXPIRES, "0")
        .contentType(MediaType.APPLICATION_JSON)
        .body(body);
  }

  private static byte[] errorJson(String status) {
    return ("{\"status\":\"" + status + "\"}").getBytes(StandardCharsets.UTF_8);
  }

  private record LoginBody(String requestId, String callerContextId, String email, String secret) {
    @Override
    public String toString() {
      return "ControlUiLoginBody[redacted]";
    }
  }

  private record LoginSuccess(String status, LoginData data) {
    @Override
    public String toString() {
      return "ControlUiLoginSuccess[redacted]";
    }
  }

  private record LoginData(String accountId, String authToken, String expiresAt) {
    @Override
    public String toString() {
      return "ControlUiLoginData[redacted]";
    }
  }
}
