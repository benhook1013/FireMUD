package net.firedevops.firemud.springcloudgateway.filter;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

class PublicInternalRouteBlockFilterTest {
  private final PublicInternalRouteBlockFilter filter = new PublicInternalRouteBlockFilter();

  @Test
  void blocksInternalSubtreeUnderPublicApiFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/account/internal/runtime/tenants/7/entitlements")
                .build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksInternalSubtreeUnderPublicDesignFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/design/internal/runtime/engine").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksInternalSubtreeUnderPublicAdminFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/admin/internal/tenants/7/clients").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksInternalSubtreeUnderPublicSocialFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/social/internal/friends/123").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksInternalSubtreeUnderPublicSessionFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/session/internal/control").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksInternalSubtreeWithMatrixParametersOnRouteSegments() {
    assertBlockedPath("/api;version=1/account;version=1/internal;version=1/runtime");
  }

  @Test
  void blocksBareInternalAndActuatorRoots() {
    assertBlockedPath("/api/account/internal");
    assertBlockedPath("/api/account/actuator");
  }

  @Test
  void blocksBareInternalAndActuatorRootsWithTrailingSeparators() {
    assertBlockedPath("/api/account/internal/");
    assertBlockedPath("/api/account/actuator/");
    assertBlockedPath("/api;version=1/account;version=1/internal;version=1/");
    assertBlockedPath("/api//account///actuator//");
  }

  @Test
  void blocksActuatorSubtreeWithMatrixParametersOnRouteSegments() {
    assertBlockedPath("/api;version=1/account;version=1/actuator;version=1/health");
  }

  @Test
  void blocksInternalSubtreeWithRepeatedSeparators() {
    assertBlockedPath("/api//account///internal//runtime");
  }

  @Test
  void blocksInternalSubtreeWithEncodedCanonicalSegments() {
    assertBlockedPath("/%61pi/%61ccount/%69nternal/runtime");
  }

  @Test
  void blocksInternalSubtreeWhenGatewayHasContextPath() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/gateway/api/account/internal/runtime")
                .contextPath("/gateway")
                .build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksActuatorSubtreeUnderPublicAccountFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/account/actuator/health").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksActuatorSubtreeUnderPublicDesignFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/design/actuator/health").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksActuatorSubtreeUnderPublicAdminFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(MockServerHttpRequest.get("/api/admin/actuator/health").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksActuatorSubtreeUnderPublicSocialFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/social/actuator/health").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksActuatorSubtreeUnderPublicSessionFamily() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/session/actuator/settings/effective").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksUnavailableExternalAccountLinkRoute() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/accounts/42/external").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksExternalAccountRouteWithMatrixParameterOnAccountId() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/accounts/42;provider=steam/external").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksExternalAccountRouteWithMatrixParameterOnExternalSegment() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/accounts/42/external;provider=steam").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksExternalAccountRouteWithMatrixParametersOnEverySegment() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post(
                    "/api;probe/account;probe/accounts;probe/42;probe/external;probe")
                .build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksExternalAccountRouteWithDuplicateSeparatorBeforeAccountId() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/accounts//42/external").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksExternalAccountRouteWithDuplicateSeparatorBeforeExternal() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/accounts/42//external").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void blocksExternalAccountRouteWithTrailingSeparator() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/accounts/42/external/").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void allowsExternalAccountRouteWithAdditionalSegment() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.post("/api/account/accounts/42/external/extra").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).isNull();
  }

  @Test
  void allowsSupportedAccountSiblingRoute() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/api/account/accounts/42/export").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).isNull();
  }

  @Test
  void allowsInternalNamedSubtreeOutsidePublicApiPrefix() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/private/account/internal/status").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).isNull();
  }

  @Test
  void allowsNormalPublicApiRoute() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(MockServerHttpRequest.get("/api/account/auth/login").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).isNull();
  }

  @Test
  void blocksPublicBootstrapJoinRoute() {
    assertBlockedPost("/api/account/auth/bootstrap/join");
  }

  @Test
  void opensLogoutOnlyBesideTheFirstWalkBrowserConnection() {
    String path = "/api/account/auth/logout";
    assertBlockedPost(path);
    assertBlockedPost("/api/account/auth/%256Cogout;probe=true");
    assertThat(passes(new PublicInternalRouteBlockFilter(true, false), path)).isFalse();
    assertThat(passes(new PublicInternalRouteBlockFilter(false, true), path)).isFalse();
    assertThat(passes(new PublicInternalRouteBlockFilter(true, true), path)).isTrue();
  }

  @Test
  void opensJoinOnlyBesideTheFirstWalkBrowserConnection() {
    String join = "/api/account/auth/bootstrap/join";
    assertThat(passes(new PublicInternalRouteBlockFilter(true, false), join)).isFalse();
    assertThat(passes(new PublicInternalRouteBlockFilter(false, true), join)).isFalse();
    var browser = new PublicInternalRouteBlockFilter(true, true);
    assertThat(passes(browser, join)).isTrue();
    assertThat(passes(browser, "/api/account/internal/join")).isFalse();
  }

  private boolean passes(PublicInternalRouteBlockFilter filter, String path) {
    AtomicBoolean chainCalled = new AtomicBoolean(false);
    filter
        .filter(
            MockServerWebExchange.from(MockServerHttpRequest.post(path).build()),
            chain(chainCalled))
        .block();
    return chainCalled.get();
  }

  @Test
  void blocksPublicBootstrapJoinRouteAfterPathCanonicalization() {
    assertBlockedPost("/api/account//auth/bootstrap/join/");
    assertBlockedPost("/api/account/auth/bootstrap/join;probe=true");
    assertBlockedPost("/api/account/auth/bootstrap/../bootstrap/join");
    assertBlockedPost("/api%252Faccount/auth/bootstrap/join");
    assertBlockedPost("/api/account/auth/bootstrap/%256Aoin");
  }

  @Test
  void blocksBootstrapJoinWhenMalformedSuffixFollowsSuccessfullyDecodedSegment() {
    assertBlockedPost("/api/account/auth/bootstrap/%6Aoin;x=%25ZZ");
  }

  @Test
  void handlesMalformedPercentEncodingRemainingAfterMaximumDecodePasses() {
    assertAllowed(HttpMethod.POST, "/api/account/auth/bootstrap/%2525252525252525");
  }

  @Test
  void allowsOtherAccountAuthRoutesAndNonPostJoinPath() {
    assertAllowed(HttpMethod.POST, "/api/account/auth/player-bootstrap");
    assertAllowed(HttpMethod.POST, "/api/account/auth/connect-token");
    assertAllowed(HttpMethod.GET, "/api/account/auth/bootstrap/join");
  }

  @Test
  void allowsSiblingPathsOfBlockedServiceLocalRoots() {
    assertAllowedPath("/api/account/internalized/runtime");
    assertAllowedPath("/api/account/actuatorial/health");
  }

  @Test
  void allowsGameplayWebSocketPath() {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(MockServerHttpRequest.get("/ws/game/connect").build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).isNull();
  }

  private WebFilterChain chain(AtomicBoolean chainCalled) {
    return exchange -> {
      chainCalled.set(true);
      return Mono.empty();
    };
  }

  private void assertBlockedPost(String path) {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(MockServerHttpRequest.post(path).build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).as(path).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).as(path).isEqualTo(HttpStatus.NOT_FOUND);
  }

  private void assertBlockedPath(String path) {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.method(HttpMethod.GET, URI.create(path)).build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).as(path).isFalse();
    assertThat(exchange.getResponse().getStatusCode()).as(path).isEqualTo(HttpStatus.NOT_FOUND);
  }

  private void assertAllowed(HttpMethod method, String path) {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(MockServerHttpRequest.method(method, path).build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).as(path).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).as(path).isNull();
  }

  private void assertAllowedPath(String path) {
    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.method(HttpMethod.GET, URI.create(path)).build());
    AtomicBoolean chainCalled = new AtomicBoolean(false);

    filter.filter(exchange, chain(chainCalled)).block();

    assertThat(chainCalled).as(path).isTrue();
    assertThat(exchange.getResponse().getStatusCode()).as(path).isNull();
  }
}
