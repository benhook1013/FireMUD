package net.firedevops.firemud.springcloudgateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.grpc.Channel;
import java.time.Duration;
import net.firedevops.firemud.account.v1.BrowserBootstrap;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapResponse;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.AdaptCachedBodyGlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;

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
    assertThat(BrowserSignInFilter.translate(reply.build()).toString())
        .doesNotContain("private-token");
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
