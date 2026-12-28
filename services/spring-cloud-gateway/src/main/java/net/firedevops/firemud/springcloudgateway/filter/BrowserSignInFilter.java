package net.firedevops.firemud.springcloudgateway.filter;

import com.google.protobuf.InvalidProtocolBufferException;
import io.grpc.Channel;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.AccountBrowserSignInServiceGrpc;
import net.firedevops.firemud.account.v1.AccountBrowserSignInServiceGrpc.AccountBrowserSignInServiceBlockingStub;
import net.firedevops.firemud.account.v1.BrowserSignInRefusal;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapRequest;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapResponse;
import net.firedevops.firemud.common.ApiResponse;
import net.firedevops.firemud.common.ErrorDetail;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import org.springframework.cloud.gateway.filter.GatewayFilter;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Terminates the existing POST route after its edge rate limit and before HTTP forwarding. */
public final class BrowserSignInFilter implements GlobalFilter, Ordered {
  private static final String ACCOUNT =
      "spiffe://firemud/ns/" + FirstWalkWorkload.NAMESPACE + "/sa/account-service";
  private static final int MAX_BYTES = 8 * 1024;
  private static final Duration BODY_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(5);
  private static final long MAX_RETRY_MILLIS = 9_007_199_254_740_991L;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private final AccountBrowserSignInServiceBlockingStub account;
  private final GatewayFilter rateLimit;

  public BrowserSignInFilter(Channel channel, GatewayFilter rateLimit) {
    this.rateLimit = Objects.requireNonNull(rateLimit);
    account =
        AccountBrowserSignInServiceGrpc.newBlockingStub(channel)
            .withMaxOutboundMessageSize(MAX_BYTES)
            .withMaxInboundMessageSize(20 * 1024)
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(ACCOUNT))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(ACCOUNT));
  }

  @Override
  public int getOrder() {
    // Even a GET-only Retry rule makes AdaptCachedBodyGlobalFilter buffer the entire POST.
    // Run the route's rate limit ourselves, then read the bounded body exactly once.
    return Ordered.HIGHEST_PRECEDENCE + 1;
  }

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
    Route route = exchange.getRequiredAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
    if ("account-auth-login".equals(route.getId())) {
      return error(HttpStatus.FORBIDDEN, "PERMISSION_DENIED", "Forbidden").write(exchange);
    }
    if (!"account-auth-player-bootstrap".equals(route.getId())) return chain.filter(exchange);
    var origin = VerifiedHttpClientOrigin.from(exchange);
    if (origin == null) return unavailable().write(exchange);
    return rateLimit.filter(exchange, allowed -> bootstrap(allowed, origin));
  }

  private Mono<Void> bootstrap(ServerWebExchange exchange, VerifiedHttpClientOrigin origin) {
    var headers = exchange.getRequest().getHeaders();
    if (!isJson(headers)) {
      return error(
              HttpStatus.UNSUPPORTED_MEDIA_TYPE,
              "UNSUPPORTED_MEDIA_TYPE",
              "Request media type is not supported")
          .write(exchange);
    }
    if (headers.getContentLength() > MAX_BYTES) return oversized().write(exchange);
    return DataBufferUtils.join(exchange.getRequest().getBody(), MAX_BYTES)
        .map(BrowserSignInFilter::readAndRelease)
        .timeout(BODY_TIMEOUT)
        .defaultIfEmpty(new byte[0])
        .flatMap(body -> signIn(origin, body))
        .onErrorReturn(DataBufferLimitException.class, oversized())
        .onErrorReturn(
            TimeoutException.class,
            error(HttpStatus.REQUEST_TIMEOUT, "REQUEST_TIMEOUT", "Request body timed out"))
        .flatMap(reply -> reply.write(exchange));
  }

  private static boolean isJson(HttpHeaders headers) {
    try {
      return headers.getOrEmpty(HttpHeaders.CONTENT_TYPE).size() == 1
          && MediaType.APPLICATION_JSON.includes(headers.getContentType());
    } catch (InvalidMediaTypeException malformed) {
      return false;
    }
  }

  private Mono<Reply> signIn(VerifiedHttpClientOrigin origin, byte[] body) {
    final IssuePlayerBootstrapRequest request;
    try {
      var json = JSON.readTree(body);
      if (json == null
          || !json.isObject()
          || json.size() != 2
          || !json.path("accountIdentifier").isString()
          || !json.path("secret").isString()) {
        return Mono.just(invalid());
      }
      String name = json.get("accountIdentifier").stringValue();
      String secret = json.get("secret").stringValue();
      if (name.isBlank()
          || name.length() > 254
          || secret.isBlank()
          || secret.length() < 6
          || secret.length() > 100
          || !StandardCharsets.UTF_8.newEncoder().canEncode(name)
          || !StandardCharsets.UTF_8.newEncoder().canEncode(secret)) {
        return Mono.just(invalid());
      }
      request =
          IssuePlayerBootstrapRequest.newBuilder()
              .addAccountIdentifier(name)
              .addSecret(secret)
              .addCanonicalClientAddress(origin.sourceContext().canonicalClientAddress())
              .build();
    } catch (JacksonException malformed) {
      return Mono.just(invalid());
    }
    var deadline = Deadline.after(CALL_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
    return Mono.fromCallable(() -> account.withDeadline(deadline).issuePlayerBootstrap(request))
        .subscribeOn(Schedulers.boundedElastic())
        .timeout(CALL_TIMEOUT)
        .map(BrowserSignInFilter::translate)
        .onErrorResume(failure -> Mono.just(translateFailure(failure)));
  }

  private static byte[] readAndRelease(DataBuffer buffer) {
    try {
      if (buffer.readableByteCount() > MAX_BYTES)
        throw new DataBufferLimitException("Body too large");
      byte[] body = new byte[buffer.readableByteCount()];
      buffer.read(body);
      return body;
    } finally {
      DataBufferUtils.release(buffer);
    }
  }

  static Reply translate(IssuePlayerBootstrapResponse response) {
    if (!response.getUnknownFields().asMap().isEmpty()) return unavailable();
    boolean retryLater =
        response.hasRefusal()
            && response.getRefusal() == BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_RETRY_LATER;
    if (response.getRetryAfterMillisCount() != (retryLater ? 1 : 0)) return unavailable();
    if (response.hasBootstrap()) {
      var data = response.getBootstrap();
      if (!data.getUnknownFields().asMap().isEmpty()
          || data.getAccountId().isBlank()
          || data.getBootstrapToken().isBlank()
          || data.getIssuedAt().isBlank()
          || data.getExpiresAt().isBlank()) return unavailable();
      return new Reply(
          HttpStatus.OK,
          ApiResponse.success(
              new Bootstrap(
                  data.getAccountId(),
                  data.getBootstrapToken(),
                  data.getIssuedAt(),
                  data.getExpiresAt())),
          null);
    }
    return switch (response.getRefusal()) {
      case BROWSER_SIGN_IN_REFUSAL_INVALID_CREDENTIALS ->
          error(
              HttpStatus.UNAUTHORIZED,
              AuthenticationErrorCodes.INVALID_CREDENTIALS,
              "Invalid credentials");
      case BROWSER_SIGN_IN_REFUSAL_ACCOUNT_LOCKED ->
          error(
              HttpStatus.UNAUTHORIZED,
              AuthenticationErrorCodes.ACCOUNT_LOCKED,
              "Account is locked");
      case BROWSER_SIGN_IN_REFUSAL_RETRY_LATER -> retryLater(response);
      case BROWSER_SIGN_IN_REFUSAL_ABUSE_CONTROL_UNAVAILABLE ->
          error(
              HttpStatus.SERVICE_UNAVAILABLE,
              AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE,
              "Authentication is unavailable");
      default -> unavailable();
    };
  }

  private static Reply retryLater(IssuePlayerBootstrapResponse response) {
    long millis = response.getRetryAfterMillis(0);
    if (millis < 1 || millis > MAX_RETRY_MILLIS) return unavailable();
    return new Reply(
        HttpStatus.TOO_MANY_REQUESTS,
        ApiResponse.error(
            new ErrorDetail(
                AuthenticationErrorCodes.RETRY_LATER, "Authentication must be retried later")),
        Math.ceilDiv(millis, 1_000L));
  }

  /** A transport failure remains a failure; only the known bounded code selects its HTTP detail. */
  static Reply translateFailure(Throwable failure) {
    if (Status.fromThrowable(failure).getCode() == Status.Code.UNAVAILABLE) {
      try {
        var status = StatusProto.fromThrowable(failure);
        if (status != null && status.getSerializedSize() <= 1024 && status.getDetailsCount() == 1) {
          var detail =
              status.getDetails(0).unpack(net.firedevops.firemud.shared.v1.ErrorDetail.class);
          if (AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE.equals(detail.getCode())) {
            return error(
                HttpStatus.SERVICE_UNAVAILABLE,
                AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE,
                "Authentication is unavailable");
          }
        }
      } catch (InvalidProtocolBufferException | IllegalArgumentException malformed) {
        // Malformed remote details receive only the generic local unavailability response.
      }
    }
    return unavailable();
  }

  private static Reply invalid() {
    return error(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "Request body is malformed");
  }

  private static Reply oversized() {
    return error(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "Request body is too large");
  }

  private static Reply unavailable() {
    return error(
        HttpStatus.SERVICE_UNAVAILABLE,
        AuthenticationErrorCodes.UNAVAILABLE,
        "Account authority is unavailable");
  }

  private static Reply error(HttpStatus status, String code, String message) {
    return new Reply(status, ApiResponse.error(new ErrorDetail(code, message)), null);
  }

  private record Bootstrap(
      String accountId, String bootstrapToken, String issuedAt, String expiresAt) {
    @Override
    public String toString() {
      return "Bootstrap[redacted]";
    }
  }

  record Reply(HttpStatus status, ApiResponse<?> body, Long retryAfterSeconds) {
    Mono<Void> write(ServerWebExchange exchange) {
      var response = exchange.getResponse();
      response.setStatusCode(status);
      response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
      response.getHeaders().setCacheControl("no-store");
      if (retryAfterSeconds != null) {
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
      }
      return response.writeWith(
          Mono.just(response.bufferFactory().wrap(JSON.writeValueAsBytes(body))));
    }
  }
}
