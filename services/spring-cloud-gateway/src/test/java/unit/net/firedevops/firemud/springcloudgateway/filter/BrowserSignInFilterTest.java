package net.firedevops.firemud.springcloudgateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.protobuf.Any;
import io.grpc.Channel;
import io.grpc.Status;
import io.grpc.protobuf.StatusProto;
import java.time.Duration;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.account.v1.BrowserBootstrap;
import net.firedevops.firemud.account.v1.BrowserSignInRefusal;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapResponse;
import net.firedevops.firemud.common.ResultStatus;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.cloud.gateway.filter.AdaptCachedBodyGlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

class BrowserSignInFilterTest {
  private static final String BODY =
      """
      {"accountIdentifier":"player","secret":"test-secret"}
      """;
  private final Channel channel = mock(Channel.class);
  private final BrowserSignInFilter filter =
      new BrowserSignInFilter(channel, (exchange, chain) -> chain.filter(exchange));

  @Test
  void limitsTimeBeforeAnyRetryFilterCanCacheTheBody() {
    assertThat(filter.getOrder()).isLessThan(new AdaptCachedBodyGlobalFilter().getOrder());
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/auth/player-bootstrap")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Flux.never()));
    selectRoute(exchange, "account-auth-player-bootstrap");
    VerifiedHttpClientOrigin.retain(exchange, "192.0.2.2");
    StepVerifier.withVirtualTime(() ->
            filter.filter(
                exchange,
                ignored -> {
                  throw new AssertionError("Unexpected HTTP forwarding");
                }))
        .thenAwait(Duration.ofSeconds(6))
        .expectComplete()
        .verify(Duration.ofSeconds(3));
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.REQUEST_TIMEOUT);
    verifyNoInteractions(channel);
  }

  @Test
  void doesNotForwardTheOtherCredentialRoute() {
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/auth/login").body(BODY));
    selectRoute(exchange, "account-auth-login");
    filter
        .filter(
            exchange,
            ignored -> {
              throw new AssertionError("Unexpected HTTP forwarding");
            })
        .block(Duration.ofSeconds(2));
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    verifyNoInteractions(channel);
  }

  @Test
  void refusesMissingProofAndBadBodiesBeforeCallingAccount() {
    post(false, BODY, 503);
    post(true, "", 400);
    post(true, BODY + BODY, 400);
    post(true, " ".repeat(8193), 413);
    post(true, BODY.replace("test-secret", "short"), 400);
    post(true, BODY.replace("test-secret", "s".repeat(101)), 400);
    post(true, BODY.replace("player", "p".repeat(255)), 400);
    post(true, BODY.replace("}", ",\"secret\":\"another\"}"), 400);
    post(true, BODY.replace("}", ",\"address\":\"192.0.2.1\"}"), 400);
    verifyNoInteractions(channel);
  }

  @Test
  void refusesIncompleteResponsesAndHidesTheTokenInDiagnostics() {
    assertThat(
            BrowserSignInFilter.translate(IssuePlayerBootstrapResponse.getDefaultInstance())
                .status()
                .value())
        .isEqualTo(503);
    var reply =
        IssuePlayerBootstrapResponse.newBuilder()
            .setBootstrap(BrowserBootstrap.newBuilder().setBootstrapToken("private-token"));
    assertThat(BrowserSignInFilter.translate(reply.build()).status().value()).isEqualTo(503);
    reply
        .getBootstrapBuilder()
        .setAccountId("b891828a-cb22-4759-81de-ad8d77879fe1")
        .setIssuedAt("2026-12-01T00:00:00Z")
        .setExpiresAt("2026-12-01T00:05:00Z");
    var accepted = BrowserSignInFilter.translate(reply.build());
    assertThat(accepted.status()).isEqualTo(HttpStatus.OK);
    assertThat(accepted.body().status()).isEqualTo(ResultStatus.SUCCESS);
    assertThat(accepted.body().error()).isNull();
    assertThat(accepted.body().data()).isNotNull();

    // The browser must receive the bearer even though diagnostics redact it.
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/auth/player-bootstrap").build());
    accepted.write(exchange).block(Duration.ofSeconds(2));
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(exchange.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    var body =
        JsonMapper.builder()
            .build()
            .readTree(exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(2)));
    assertThat(body.path("status").asText()).isEqualTo("SUCCESS");
    var data = body.path("data");
    assertThat(data.path("accountId").asText()).isEqualTo("b891828a-cb22-4759-81de-ad8d77879fe1");
    assertThat(data.path("bootstrapToken").asText()).isEqualTo("private-token");
    assertThat(data.path("issuedAt").asText()).isEqualTo("2026-12-01T00:00:00Z");
    assertThat(data.path("expiresAt").asText()).isEqualTo("2026-12-01T00:05:00Z");

    assertThat(accepted.toString()).doesNotContain("private-token");
    assertThat(accepted.body().data().toString()).doesNotContain("private-token");
  }

  @Test
  void mapsAbuseTransportUnavailableToTheExistingBoundedHttpError() {
    var detail =
        Any.pack(
            ErrorDetail.newBuilder()
                .setCode(AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE)
                .setMessage("private diagnostic")
                .build());
    var status =
        com.google.rpc.Status.newBuilder()
            .setCode(Status.Code.UNAVAILABLE.value())
            .setMessage("private diagnostic")
            .addDetails(detail)
            .build();
    var reply = BrowserSignInFilter.translateFailure(StatusProto.toStatusRuntimeException(status));
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/auth/player-bootstrap").build());
    reply.write(exchange).block(Duration.ofSeconds(2));
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    var body = exchange.getResponse().getBodyAsString().block(Duration.ofSeconds(2));
    assertThat(body)
        .contains(
            AuthenticationErrorCodes.ABUSE_CONTROL_UNAVAILABLE, "Authentication is unavailable")
        .doesNotContain("private diagnostic");

    var generic = BrowserSignInFilter.translateFailure(Status.UNAVAILABLE.asRuntimeException());
    assertThat(generic.body().error().code()).isEqualTo(AuthenticationErrorCodes.UNAVAILABLE);
    var inconsistent =
        BrowserSignInFilter.translateFailure(
            StatusProto.toStatusRuntimeException(
                status.toBuilder().setCode(Status.Code.INTERNAL.value()).build()));
    assertThat(inconsistent.body().error().code()).isEqualTo(AuthenticationErrorCodes.UNAVAILABLE);
    var typed =
        BrowserSignInFilter.translate(
            IssuePlayerBootstrapResponse.newBuilder()
                .setRefusal(BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_INVALID_CREDENTIALS)
                .build());
    assertThat(typed.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
  }

  @ParameterizedTest
  @CsvSource({"1,1", "1000,1", "1501,2", "2000,2", "9007199254740991,9007199254741"})
  void browserThrottleReturnsRoundedUpRetryAfter(long millis, String seconds) {
    assertRetryHeader(throttleReply().addRetryAfterMillis(millis).build(), seconds);
  }

  @Test
  void throttleWithoutMetadataFailsClosed() {
    assertUnavailableWithoutRetryHeader(throttleReply().build());
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, -1L, 9_007_199_254_740_992L, Long.MAX_VALUE})
  void invalidRetryIntervalsFailClosed(long millis) {
    assertUnavailableWithoutRetryHeader(throttleReply().addRetryAfterMillis(millis).build());
  }

  @Test
  void duplicateOrMisplacedRetryMetadataFailsClosed() {
    assertUnavailableWithoutRetryHeader(
        throttleReply().addRetryAfterMillis(1_000L).addRetryAfterMillis(2_000L).build());
    assertUnavailableWithoutRetryHeader(
        IssuePlayerBootstrapResponse.newBuilder()
            .setRefusal(BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_INVALID_CREDENTIALS)
            .addRetryAfterMillis(2_000L)
            .build());
    assertUnavailableWithoutRetryHeader(
        IssuePlayerBootstrapResponse.newBuilder()
            .setBootstrap(
                BrowserBootstrap.newBuilder()
                    .setAccountId("account")
                    .setBootstrapToken("token")
                    .setIssuedAt("issued")
                    .setExpiresAt("expires"))
            .addRetryAfterMillis(2_000L)
            .build());
  }

  private static IssuePlayerBootstrapResponse.Builder throttleReply() {
    return IssuePlayerBootstrapResponse.newBuilder()
        .setRefusal(BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_RETRY_LATER);
  }

  private static void assertRetryHeader(IssuePlayerBootstrapResponse response, String seconds) {
    var reply = BrowserSignInFilter.translate(response);
    assertThat(reply.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    assertThat(reply.body().error().code()).isEqualTo(AuthenticationErrorCodes.RETRY_LATER);
    assertThat(writeReply(reply).getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo(seconds);
  }

  private static void assertUnavailableWithoutRetryHeader(IssuePlayerBootstrapResponse response) {
    var reply = BrowserSignInFilter.translate(response);
    assertThat(reply.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(reply.body().error().code()).isEqualTo(AuthenticationErrorCodes.UNAVAILABLE);
    assertThat(writeReply(reply).getFirst(HttpHeaders.RETRY_AFTER)).isNull();
  }

  private static HttpHeaders writeReply(BrowserSignInFilter.Reply reply) {
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/auth/player-bootstrap").build());
    reply.write(exchange).block(Duration.ofSeconds(2));
    return exchange.getResponse().getHeaders();
  }

  private void post(boolean verified, String body, int status) {
    var exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/auth/player-bootstrap")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Client-IP", "192.0.2.9")
                .body(body));
    selectRoute(exchange, "account-auth-player-bootstrap");
    if (verified) VerifiedHttpClientOrigin.retain(exchange, "192.0.2.2");
    filter
        .filter(
            exchange,
            ignored -> {
              throw new AssertionError("Unexpected HTTP forwarding");
            })
        .block(Duration.ofSeconds(2));
    var response = exchange.getResponse();
    assertThat(response.getStatusCode()).isNotNull();
    assertThat(response.getStatusCode().value()).isEqualTo(status);
    assertThat(response.getBodyAsString().block(Duration.ofSeconds(2)))
        .doesNotContain("test-secret");
  }

  private static void selectRoute(MockServerWebExchange exchange, String id) {
    var route =
        Route.async().id(id).uri("http://account-service:8080").predicate(ignored -> true).build();
    exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route);
  }
}
