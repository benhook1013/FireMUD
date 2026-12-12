package net.firedevops.firemud.springcloudgateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.netty.channel.Channel;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.springcloudgateway.config.GatewayHeaderTrustProperties;
import net.firedevops.firemud.springcloudgateway.config.GatewayTcpProxyListenerProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.server.reactive.AbstractServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.SslInfo;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.server.adapter.DefaultServerWebExchange;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;
import org.springframework.web.server.i18n.AcceptHeaderLocaleContextResolver;
import org.springframework.web.server.session.DefaultWebSessionManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;
import reactor.netty.http.server.HttpServerRequest;

class HeaderTrustFilterTest {
  private static final Clock TCP_PROXY_CERTIFICATE_CLOCK = tcpProxyCertificateClock();

  private static final String TCP_PROXY_URI = "spiffe://firemud/ns/firemud/sa/tcp-proxy-service";

  @Test
  void stripsSpoofedClientIpHeader() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/")
            .header("X-Client-IP", "203.0.113.10")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .build();

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Client-IP"))
        .isEqualTo("1.2.3.4");
  }

  @Test
  void directHttpsLoginFailsClosedWhenNativeSocketPeerIsUnavailable() {
    GatewayHeaderTrustProperties properties = new GatewayHeaderTrustProperties();
    properties.getForwardedClientIp().setTrustedProxyCidrs(List.of("192.0.2.0/24"));
    var request =
        MockServerHttpRequest.post("https://localhost/api/account/auth/login")
            .sslInfo(mock(SslInfo.class))
            .remoteAddress(new InetSocketAddress("192.0.2.10", 443))
            .header("X-Client-IP", "203.0.113.10")
            .header("Forwarded", "for=198.51.100.10;proto=https")
            .header("X-Forwarded-For", "198.51.100.20, 198.51.100.30")
            .header("X-Real-IP", "198.51.100.40")
            .header("X-Proxy-Client-IP", "198.51.100.50")
            .build();
    var original = MockServerWebExchange.from(request);
    AtomicReference<ServerWebExchange> delegated = new AtomicReference<>();
    isolatedLoginFilter(properties)
        .filter(
            original,
            candidate -> {
              delegated.set(candidate);
              return Mono.empty();
            })
        .block();
    assertThat(delegated.get()).isNull();
    assertThat(original.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(original.getResponse().getHeaders().getCacheControl()).isEqualTo("no-store");
    assertThat(VerifiedHttpClientOrigin.from(original)).isNull();
  }

  @Test
  void readsRawSocketPeerAfterFrameworkForwardedHeaderTransformation() {
    InetSocketAddress socketPeer = new InetSocketAddress("192.0.2.10", 443);
    InetSocketAddress forwardedPeer = new InetSocketAddress("198.51.100.10", 443);
    HttpServerRequest nativeRequest =
        mock(HttpServerRequest.class, withSettings().extraInterfaces(Connection.class));
    Connection nativeConnection = (Connection) nativeRequest;
    Channel channel = mock(Channel.class);
    when(nativeConnection.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(socketPeer);
    // Reactor Netty's NATIVE strategy exposes the parsed peer through HttpServerRequest as well.
    when(nativeRequest.remoteAddress()).thenReturn(forwardedPeer);

    HttpHeaders headers = new HttpHeaders();
    headers.set("Forwarded", "for=198.51.100.10;proto=https");
    headers.set("X-Forwarded-For", "203.0.113.20");
    headers.set("X-Client-IP", "203.0.113.30");
    headers.set("X-Real-IP", "203.0.113.40");
    headers.set("X-Proxy-Client-IP", "203.0.113.50");
    GatewayHeaderTrustProperties properties = new GatewayHeaderTrustProperties();
    properties.getForwardedClientIp().setTrustedProxyCidrs(List.of("192.0.2.0/24"));
    var request =
        new NativeSocketServerHttpRequest(
            URI.create("http://localhost/api/account/auth/login"),
            headers,
            socketPeer,
            mock(SslInfo.class),
            nativeRequest);
    var transformed = new ForwardedHeaderTransformer().apply(request);

    assertThat(transformed.getURI().getScheme()).isEqualTo("https");
    assertThat(transformed.getRemoteAddress().getHostString())
        .isEqualTo(forwardedPeer.getHostString());
    assertThat(transformed.getRemoteAddress().getPort()).isEqualTo(forwardedPeer.getPort());
    assertThat(
            ((HttpServerRequest) ServerHttpRequestDecorator.getNativeRequest(transformed))
                .remoteAddress())
        .isEqualTo(forwardedPeer);
    var originalExchange =
        new DefaultServerWebExchange(
            transformed,
            new MockServerHttpResponse(),
            new DefaultWebSessionManager(),
            ServerCodecConfigurer.create(),
            new AcceptHeaderLocaleContextResolver());
    var canonical = filterThroughChain(isolatedLoginFilter(properties), originalExchange);
    var origin = VerifiedHttpClientOrigin.from(canonical);

    assertThat(canonical.getRequest().getHeaders().getFirst("X-Client-IP")).isEqualTo("192.0.2.10");
    assertThat(origin).isNotNull();
    assertThat(origin.sourceContext().canonicalClientAddress()).isEqualTo("192.0.2.10");
    assertThat((String) canonical.getAttribute(HeaderTrustFilter.VERIFIED_CLIENT_IP_ATTRIBUTE))
        .isEqualTo("192.0.2.10");
  }

  @Test
  void retainsPrivateHttpOriginIndependentlyOfMutableHeadersAndRedactsIt() {
    var request =
        MockServerHttpRequest.post("/api/account/auth/login")
            .remoteAddress(new InetSocketAddress("192.0.2.10", 443))
            .header("X-Client-IP", "198.51.100.20")
            .build();
    var original = MockServerWebExchange.from(request);
    assertThat(VerifiedHttpClientOrigin.from(original)).isNull();
    var canonical = filterThroughChain(legacyFilter(new GatewayHeaderTrustProperties()), original);
    var changed =
        canonical
            .mutate()
            .request(
                builder -> builder.headers(headers -> headers.set("X-Client-IP", "203.0.113.1")))
            .build();
    var origin = VerifiedHttpClientOrigin.from(changed);
    assertThat(origin).isNotNull();
    assertThat(origin.sourceContext().canonicalClientAddress()).isEqualTo("192.0.2.10");
    assertThat(origin.toString()).doesNotContain("192.0.2.10");
  }

  @Test
  void stripsSpoofedRoutingBundleFromPublicGameplayIngress() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .header("X-Game-Instance-Id", "spoofed-game-instance")
            .header("X-Tenant-Id", "spoofed-tenant")
            .header("X-World-Slug", "spoofed-world")
            .header("X-Realm-Slug", "spoofed-realm")
            .header("X-Pointer-Version", "999")
            .build();

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-World-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Realm-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Pointer-Version")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Game-Instance-Id")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Tenant-Id")).isNull();
  }

  @Test
  void treatsMatrixParameterGameplayPathsAsSessionRoutes() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    for (String path : new String[] {"/ws/game;probe", "/ws;probe/game", "/ws/game;probe/child"}) {
      MockServerHttpRequest request =
          MockServerHttpRequest.get(path)
              .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
              .header("X-Proxy-Client-IP", "203.0.113.99")
              .build();
      MockServerWebExchange exchange = MockServerWebExchange.from(request);
      AtomicReference<ServerWebExchange> delegated = new AtomicReference<>();

      filter
          .filter(
              exchange,
              candidate -> {
                delegated.set(candidate);
                return Mono.empty();
              })
          .block();

      assertThat(delegated.get()).as("path=%s", path).isNull();
      assertThat(exchange.getResponse().getStatusCode())
          .as("path=%s", path)
          .isEqualTo(HttpStatus.FORBIDDEN);
    }
  }

  @Test
  void treatsMatrixParameterSessionApiPathsAsSessionRoutes() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());
    MockServerHttpRequest request =
        MockServerHttpRequest.get("/api/session;v=1/ping")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .header("X-Proxy-Client-IP", "203.0.113.99")
            .build();
    MockServerWebExchange exchange = MockServerWebExchange.from(request);

    assertForbiddenWithoutDelegation(filter, exchange, "matrix-parameter session API path");
  }

  @Test
  void stripsSpoofedGatewayOwnedAdmissionContextButPreservesMigrationCarrierAndLocale() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .header("X-Firemud-Connection-Mode", "trusted_tcp_proxy")
            .header("X-Firemud-Connect-Context", "spoofed-context")
            .header("X-Firemud-Transport-Session-Id", "spoofed-session")
            .header("X-Firemud-Handshake-Error-Class", "POLICY_DENY")
            .header("X-Firemud-Unknown-Admission-Header", "spoofed")
            .header("X-Firemud-Connect-Token", "token-carrier")
            .header("X-Firemud-Locale", "EN-nz")
            .build();

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Connection-Mode"))
        .isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Context"))
        .isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Transport-Session-Id"))
        .isNull();
    assertThat(
            mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Handshake-Error-Class"))
        .isNull();
    assertThat(
            mutatedExchange
                .getRequest()
                .getHeaders()
                .getFirst("X-Firemud-Unknown-Admission-Header"))
        .isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Token"))
        .isEqualTo("token-carrier");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Locale"))
        .isEqualTo("en-NZ");
  }

  @Test
  void dropsInvalidRepeatedOrControlCharacterLocales() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    for (String invalidLocale : List.of("", " ", "en_US", "en--NZ", "en\u0000NZ")) {
      MockServerHttpRequest request =
          MockServerHttpRequest.get("/")
              .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
              .header("X-Firemud-Locale", invalidLocale)
              .build();

      ServerWebExchange mutatedExchange =
          filterThroughChain(filter, MockServerWebExchange.from(request));

      assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Locale"))
          .as("locale=%s", invalidLocale)
          .isNull();
    }

    MockServerHttpRequest repeatedRequest =
        MockServerHttpRequest.get("/")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .header("X-Firemud-Locale", "en-NZ", "fr-FR")
            .build();

    ServerWebExchange repeatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(repeatedRequest));

    assertThat(repeatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Locale")).isNull();
  }

  @Test
  void stripsGatewayOwnedFiremudHeadersOutsideGameplayAndPreservesConnectTokenCarrier() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    MockServerHttpRequest publicApiRequest =
        MockServerHttpRequest.get("/api/session/ping")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .header("X-Firemud-Connection-Mode", "trusted_tcp_proxy")
            .header("X-Firemud-Connect-Context", "spoofed-context")
            .header("X-Firemud-Connect-Token", "spoofed-token")
            .header("X-Firemud-Transport-Session-Id", "9001")
            .build();
    ServerWebExchange publicApiExchange =
        filterThroughChain(filter, MockServerWebExchange.from(publicApiRequest));

    assertThat(publicApiExchange.getRequest().getHeaders().getFirst("X-Firemud-Connection-Mode"))
        .isNull();
    assertThat(publicApiExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Context"))
        .isNull();
    assertThat(publicApiExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Token"))
        .isNull();
    assertThat(
            publicApiExchange.getRequest().getHeaders().getFirst("X-Firemud-Transport-Session-Id"))
        .isNull();

    MockServerHttpRequest gameplayRequest =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .header("X-Firemud-Connection-Mode", "trusted_tcp_proxy")
            .header("X-Firemud-Connect-Context", "spoofed-context")
            .header("X-Firemud-Connect-Token", "carrier-token")
            .header("X-Firemud-Transport-Session-Id", "9001")
            .build();
    ServerWebExchange gameplayExchange =
        filterThroughChain(filter, MockServerWebExchange.from(gameplayRequest));

    assertThat(gameplayExchange.getRequest().getHeaders().getFirst("X-Firemud-Connection-Mode"))
        .isNull();
    assertThat(gameplayExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Context"))
        .isNull();
    assertThat(gameplayExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Token"))
        .isEqualTo("carrier-token");
    assertThat(
            gameplayExchange.getRequest().getHeaders().getFirst("X-Firemud-Transport-Session-Id"))
        .isNull();
  }

  @Test
  void stripsConnectTokenCarrierFromNonGameplayRoutes() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    for (String path : new String[] {"/api/account/profile", "/ws/gameXYZ"}) {
      MockServerHttpRequest request =
          MockServerHttpRequest.get(path)
              .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
              .header("X-Firemud-Connect-Token", "token-carrier")
              .build();

      ServerWebExchange mutatedExchange =
          filterThroughChain(filter, MockServerWebExchange.from(request));

      assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Token"))
          .as("path=%s", path)
          .isNull();
    }
  }

  @ParameterizedTest
  @EnumSource(GatewayHeaderTrustProperties.ForwardedClientIp.SourceHeader.class)
  void derivesClientIpFromConfiguredProxyChain(
      GatewayHeaderTrustProperties.ForwardedClientIp.SourceHeader sourceHeader) {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getForwardedClientIp().setSourceHeader(sourceHeader);
    props.getForwardedClientIp().setTrustedProxyCidrs(List.of("192.0.2.0/24"));
    HeaderTrustFilter filter = legacyFilter(props);
    var builder =
        MockServerHttpRequest.get("/").remoteAddress(new InetSocketAddress("192.0.2.1", 0));
    if (sourceHeader == GatewayHeaderTrustProperties.ForwardedClientIp.SourceHeader.FORWARDED) {
      builder.header("Forwarded", "for=198.51.100.7", "for=203.0.113.8", "for=192.0.2.10");
    } else {
      builder.header("X-Forwarded-For", "198.51.100.7", "203.0.113.8", "192.0.2.10");
    }

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(builder.build()));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Client-IP"))
        .isEqualTo("203.0.113.8");
    assertThat(
            (String) mutatedExchange.getAttribute(HeaderTrustFilter.VERIFIED_CLIENT_IP_ATTRIBUTE))
        .isEqualTo("203.0.113.8");
  }

  @Test
  void directLoginUsesCanonicalBytesFromAScopedIpv6SocketPeer() throws Exception {
    var scoped = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::10").getAddress(), 3);
    var socketPeer = new InetSocketAddress(scoped, 443);
    HttpServerRequest nativeRequest =
        mock(HttpServerRequest.class, withSettings().extraInterfaces(Connection.class));
    Channel channel = mock(Channel.class);
    when(((Connection) nativeRequest).channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(socketPeer);
    var request =
        new NativeSocketServerHttpRequest(
            URI.create("https://localhost/api/account/auth/login"),
            new HttpHeaders(),
            socketPeer,
            mock(SslInfo.class),
            nativeRequest);
    var exchange =
        new DefaultServerWebExchange(
            request,
            new MockServerHttpResponse(),
            new DefaultWebSessionManager(),
            ServerCodecConfigurer.create(),
            new AcceptHeaderLocaleContextResolver());

    var canonical =
        filterThroughChain(isolatedLoginFilter(new GatewayHeaderTrustProperties()), exchange);
    var origin = VerifiedHttpClientOrigin.from(canonical);
    assertThat(origin).isNotNull();
    assertThat(origin.sourceContext().canonicalClientAddress()).isEqualTo("fe80:0:0:0:0:0:0:10");
    assertThat(canonical.getRequest().getHeaders().getFirst("X-Client-IP"))
        .isEqualTo("fe80:0:0:0:0:0:0:10");
  }

  @Test
  void directLoginOverrideIsLimitedToExactPostHttpsRoute() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getForwardedClientIp().setTrustedProxyCidrs(List.of("192.0.2.0/24"));
    props
        .getForwardedClientIp()
        .setSourceHeader(GatewayHeaderTrustProperties.ForwardedClientIp.SourceHeader.FORWARDED);
    HeaderTrustFilter filter = isolatedLoginFilter(props);

    for (MockServerHttpRequest request :
        List.of(
            MockServerHttpRequest.get("https://localhost/api/account/auth/login")
                .sslInfo(mock(SslInfo.class))
                .remoteAddress(new InetSocketAddress("192.0.2.10", 443))
                .header("Forwarded", "for=198.51.100.10")
                .build(),
            MockServerHttpRequest.post("https://localhost/api/account/auth/login/extra")
                .sslInfo(mock(SslInfo.class))
                .remoteAddress(new InetSocketAddress("192.0.2.10", 443))
                .header("Forwarded", "for=198.51.100.10")
                .build(),
            MockServerHttpRequest.post("https://localhost/api/account/profile")
                .sslInfo(mock(SslInfo.class))
                .remoteAddress(new InetSocketAddress("192.0.2.10", 443))
                .header("Forwarded", "for=198.51.100.10")
                .build())) {
      ServerWebExchange canonical = filterThroughChain(filter, MockServerWebExchange.from(request));
      assertThat(canonical.getRequest().getHeaders().getFirst("X-Client-IP"))
          .isEqualTo("198.51.100.10");
    }

    var insecureLogin =
        MockServerHttpRequest.post("http://localhost/api/account/auth/login")
            .remoteAddress(new InetSocketAddress("192.0.2.10", 443))
            .header("Forwarded", "for=198.51.100.10")
            .build();
    ServerWebExchange canonicalInsecure =
        filterThroughChain(filter, MockServerWebExchange.from(insecureLogin));
    assertThat(canonicalInsecure.getRequest().getHeaders().getFirst("X-Client-IP"))
        .isEqualTo("198.51.100.10");
  }

  @Test
  void doesNotTrustForwardedHeadersWhenRemoteIsNotTrusted() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getForwardedClientIp().setTrustedProxyCidrs(List.of("5.6.7.8/32"));
    HeaderTrustFilter filter = legacyFilter(props);

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/")
            .header("X-Forwarded-For", "198.51.100.7")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .build();

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Client-IP"))
        .isEqualTo("1.2.3.4");
  }

  @Test
  void promotesTcpProxyHeadersWhenInsecureTrustEnabledAndRemoteMatches() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    props.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(props);

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Client-IP", "203.0.113.99")
            .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
            .header("X-Proxy-Game-Instance-Id", "42")
            .header("X-Proxy-Tenant-Id", "7")
            .header("X-Game-Instance-Id", "spoofed-game-instance")
            .header("X-Tenant-Id", "spoofed-tenant")
            .header("X-World-Slug", "demo")
            .header("X-Realm-Slug", "production")
            .header("X-Pointer-Version", "17")
            .header("X-Firemud-Connection-Mode", "first_party_web")
            .header("X-Firemud-Connect-Context", "spoofed-context")
            .header("X-Firemud-Connect-Token", "carrier-token")
            .header("X-Firemud-Transport-Session-Id", "9001")
            .build();

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Client-IP"))
        .isEqualTo("203.0.113.99");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Proxy-Connection-Id"))
        .isEqualTo("9fb38c88-2f1d-42aa-8e0b-7eb69caf8814");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Game-Instance-Id"))
        .isEqualTo("42");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Tenant-Id")).isEqualTo("7");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-World-Slug"))
        .isEqualTo("demo");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Realm-Slug"))
        .isEqualTo("production");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Pointer-Version"))
        .isEqualTo("17");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Proxy-Game-Instance-Id"))
        .isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Proxy-Tenant-Id")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Connection-Mode"))
        .isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Context"))
        .isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Connect-Token"))
        .isEqualTo("carrier-token");
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Firemud-Transport-Session-Id"))
        .isNull();
  }

  @Test
  void promotesProxyHeadersOnlyOnAuthenticatedDedicatedTlsListener() throws Exception {
    GatewayHeaderTrustProperties headerProperties = new GatewayHeaderTrustProperties();
    GatewayTcpProxyListenerProperties listenerProperties = certificateListenerProperties();
    TcpProxyTrustPolicy policy =
        new TcpProxyTrustPolicy(
            listenerProperties,
            headerProperties,
            8080,
            TCP_PROXY_CERTIFICATE_CLOCK,
            Set.of("test"));
    HeaderTrustFilter filter = new HeaderTrustFilter(headerProperties, policy);
    SslInfo authenticatedPeer = authenticatedTcpProxyPeer();

    MockServerHttpRequest trustedRequest =
        MockServerHttpRequest.get("/ws/game/test")
            .localAddress(new InetSocketAddress("127.0.0.1", 8443))
            .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
            .sslInfo(authenticatedPeer)
            .header("X-Proxy-Client-IP", "203.0.113.99")
            .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
            .build();

    ServerWebExchange promoted =
        filterThroughChain(filter, MockServerWebExchange.from(trustedRequest));
    assertThat(promoted.getRequest().getHeaders().getFirst("X-Client-IP"))
        .isEqualTo("203.0.113.99");
    assertThat(promoted.getRequest().getHeaders().getFirst("X-Proxy-Connection-Id"))
        .isEqualTo("9fb38c88-2f1d-42aa-8e0b-7eb69caf8814");
    var socket =
        org.mockito.Mockito.mock(org.springframework.web.reactive.socket.WebSocketSession.class);
    org.mockito.Mockito.when(socket.getAttributes()).thenReturn(new java.util.HashMap<>());
    var origin = new java.util.concurrent.atomic.AtomicReference<VerifiedTcpProxyOrigin>();
    VerifiedTcpProxyOrigin.bind(
            promoted,
            upgraded -> {
              origin.set(VerifiedTcpProxyOrigin.from(upgraded));
              return Mono.empty();
            })
        .handle(socket)
        .block();
    assertThat(origin.get()).isNotNull();
    assertThat(origin.get().clientAddress()).isEqualTo("203.0.113.99");
    assertThat(origin.get().proxyConnectionId().toString())
        .isEqualTo("9fb38c88-2f1d-42aa-8e0b-7eb69caf8814");

    MockServerHttpRequest untrustedListenerRequest =
        MockServerHttpRequest.get("/ws/game/test")
            .localAddress(new InetSocketAddress("127.0.0.1", 8080))
            .remoteAddress(new InetSocketAddress("192.0.2.1", 50001))
            .sslInfo(authenticatedPeer)
            .header("X-Proxy-Client-IP", "203.0.113.99")
            .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
            .build();
    MockServerWebExchange untrustedListenerExchange =
        MockServerWebExchange.from(untrustedListenerRequest);
    filter.filter(untrustedListenerExchange, ignored -> Mono.empty()).block();
    assertThat(untrustedListenerExchange.getResponse().getStatusCode())
        .isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void accountLoginDoesNotReceiveDirectSourceProofOnDedicatedTcpProxyListener() throws Exception {
    GatewayHeaderTrustProperties headerProperties = new GatewayHeaderTrustProperties();
    TcpProxyTrustPolicy policy =
        new TcpProxyTrustPolicy(
            certificateListenerProperties(),
            headerProperties,
            8080,
            TCP_PROXY_CERTIFICATE_CLOCK,
            Set.of("test"));
    HeaderTrustFilter filter = new HeaderTrustFilter(headerProperties, policy, true);
    var request =
        MockServerHttpRequest.post("https://localhost/api/account/auth/login")
            .localAddress(new InetSocketAddress("127.0.0.1", 8443))
            .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
            .sslInfo(authenticatedTcpProxyPeer())
            .header("Forwarded", "for=198.51.100.10")
            .header("X-Forwarded-For", "198.51.100.20")
            .header("X-Real-IP", "198.51.100.30")
            .build();

    ServerWebExchange canonical = filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(VerifiedHttpClientOrigin.from(canonical)).isNull();
    assertThat(canonical.getRequest().getHeaders().getFirst("X-Client-IP")).isEqualTo("127.0.0.1");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectsUntrustedAccountLoginOnDedicatedTcpProxyListener(boolean receivingEnabled)
      throws Exception {
    GatewayHeaderTrustProperties headerProperties = new GatewayHeaderTrustProperties();
    TcpProxyTrustPolicy policy =
        new TcpProxyTrustPolicy(
            certificateListenerProperties(),
            headerProperties,
            8080,
            TCP_PROXY_CERTIFICATE_CLOCK,
            Set.of("test"));
    HeaderTrustFilter filter = new HeaderTrustFilter(headerProperties, policy, receivingEnabled);
    var request =
        MockServerHttpRequest.post("https://localhost/api/account/auth/login")
            .localAddress(new InetSocketAddress("127.0.0.1", 8443))
            .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
            .sslInfo(mock(SslInfo.class))
            .header("Forwarded", "for=198.51.100.10")
            .build();
    var exchange = MockServerWebExchange.from(request);
    AtomicReference<ServerWebExchange> delegated = new AtomicReference<>();

    filter
        .filter(
            exchange,
            candidate -> {
              delegated.set(candidate);
              return Mono.empty();
            })
        .block();

    assertThat(delegated.get()).isNull();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(VerifiedHttpClientOrigin.from(exchange)).isNull();
  }

  @Test
  void rejectsAuthenticatedSessionWhenProxyClientIpIsMissingOrMalformed() throws Exception {
    GatewayHeaderTrustProperties headerProperties = new GatewayHeaderTrustProperties();
    GatewayTcpProxyListenerProperties listenerProperties = certificateListenerProperties();
    TcpProxyTrustPolicy policy =
        new TcpProxyTrustPolicy(
            listenerProperties,
            headerProperties,
            8080,
            TCP_PROXY_CERTIFICATE_CLOCK,
            Set.of("test"));
    HeaderTrustFilter filter = new HeaderTrustFilter(headerProperties, policy);
    SslInfo authenticatedPeer = authenticatedTcpProxyPeer();

    for (String clientIp : new String[] {null, "not-an-ip"}) {
      MockServerHttpRequest.BaseBuilder<?> requestBuilder =
          MockServerHttpRequest.get("/ws/game/test")
              .localAddress(new InetSocketAddress("127.0.0.1", 8443))
              .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
              .sslInfo(authenticatedPeer)
              .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814");
      if (clientIp != null) {
        requestBuilder.header("X-Proxy-Client-IP", clientIp);
      }
      MockServerWebExchange exchange = MockServerWebExchange.from(requestBuilder.build());
      assertForbiddenWithoutDelegation(filter, exchange, "clientIp=" + clientIp);
    }
  }

  @Test
  void rejectsNonCanonicalProxyConnectionIdsOnAuthenticatedListener() throws Exception {
    GatewayHeaderTrustProperties headerProperties = new GatewayHeaderTrustProperties();
    GatewayTcpProxyListenerProperties listenerProperties = certificateListenerProperties();
    TcpProxyTrustPolicy policy =
        new TcpProxyTrustPolicy(
            listenerProperties,
            headerProperties,
            8080,
            TCP_PROXY_CERTIFICATE_CLOCK,
            Set.of("test"));
    HeaderTrustFilter filter = new HeaderTrustFilter(headerProperties, policy);
    SslInfo authenticatedPeer = authenticatedTcpProxyPeer();

    for (String connectionId :
        new String[] {
          null,
          "opaque",
          "9FB38C88-2F1D-42AA-8E0B-7EB69CAF8814",
          "9fb38c88-2f1d-12aa-8e0b-7eb69caf8814",
          "9fb38c88-2f1d-42aa-ce0b-7eb69caf8814"
        }) {
      MockServerHttpRequest.BaseBuilder<?> requestBuilder =
          MockServerHttpRequest.get("/ws/game/test")
              .localAddress(new InetSocketAddress("127.0.0.1", 8443))
              .remoteAddress(new InetSocketAddress("127.0.0.1", 50000))
              .sslInfo(authenticatedPeer)
              .header("X-Proxy-Client-IP", "203.0.113.99");
      if (connectionId != null) {
        requestBuilder.header("X-Proxy-Connection-Id", connectionId);
      }
      MockServerWebExchange exchange = MockServerWebExchange.from(requestBuilder.build());
      assertForbiddenWithoutDelegation(filter, exchange, "connectionId=" + connectionId);
    }
  }

  @Test
  void rejectsLegacyTrustedProxyWhenProxyClientIpIsMissingOrMalformed() {
    GatewayHeaderTrustProperties properties = new GatewayHeaderTrustProperties();
    properties.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    properties.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(properties);

    for (String clientIp : new String[] {null, "not-an-ip"}) {
      MockServerHttpRequest.BaseBuilder<?> requestBuilder =
          MockServerHttpRequest.get("/ws/game/test")
              .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
              .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
              .header("X-Proxy-Game-Instance-Id", "42")
              .header("X-Proxy-Tenant-Id", "7");
      if (clientIp != null) {
        requestBuilder.header("X-Proxy-Client-IP", clientIp);
      }
      MockServerWebExchange exchange = MockServerWebExchange.from(requestBuilder.build());
      assertForbiddenWithoutDelegation(filter, exchange, "clientIp=" + clientIp);
    }
  }

  @Test
  void rejectsLegacyTrustedProxySessionWithoutAnyProxyHeaders() {
    GatewayHeaderTrustProperties properties = new GatewayHeaderTrustProperties();
    properties.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    properties.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(properties);

    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            MockServerHttpRequest.get("/ws/game/test")
                .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
                .build());
    assertForbiddenWithoutDelegation(filter, exchange, "missing proxy headers");
  }

  @Test
  void doesNotEmitLegacySessionId() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    props.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(props);

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Client-IP", "203.0.113.99")
            .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
            .header("X-Proxy-Game-Instance-Id", "42")
            .header("X-Proxy-Tenant-Id", "7")
            .build();

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Game-Instance-Id"))
        .isEqualTo("42");
  }

  @Test
  void rejectsSessionRouteWhenTrustedProxyTenantIdIsMalformed() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    props.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(props);

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
            .header("X-Proxy-Game-Instance-Id", "42")
            .header("X-Proxy-Tenant-Id", "bad-id")
            .build();

    ServerWebExchange exchange = MockServerWebExchange.from(request);
    filter.filter(exchange, e -> Mono.empty()).block();

    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(exchange.getRequest().getHeaders().getFirst("X-Game-Instance-Id")).isNull();
  }

  @Test
  void rejectsSessionRouteWhenTrustedProxyGameInstanceIdIsNonPositive() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    props.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(props);

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
            .header("X-Proxy-Game-Instance-Id", "0")
            .header("X-Proxy-Tenant-Id", "1")
            .build();

    ServerWebExchange exchange = MockServerWebExchange.from(request);
    filter.filter(exchange, e -> Mono.empty()).block();

    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(exchange.getRequest().getHeaders().getFirst("X-Tenant-Id")).isNull();
  }

  @Test
  void rejectsSessionRouteWhenTrustedProxyIdentityIsPartial() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    props.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(props);

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814")
            .header("X-Proxy-Tenant-Id", "1")
            .build();

    ServerWebExchange exchange = MockServerWebExchange.from(request);
    filter.filter(exchange, e -> Mono.empty()).block();

    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void rejectsSessionRouteWhenProxyHeadersPresentButUpstreamNotTrusted() {
    HeaderTrustFilter filter = legacyFilter(new GatewayHeaderTrustProperties());

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("1.2.3.4", 0))
            .header("X-Proxy-Client-IP", "203.0.113.99")
            .build();

    MockServerWebExchange exchange = MockServerWebExchange.from(request);
    AtomicReference<ServerWebExchange> ref = new AtomicReference<>();
    WebFilterChain chain =
        e -> {
          ref.set(e);
          return Mono.empty();
        };

    filter.filter(exchange, chain).block();

    assertThat(ref.get()).isNull();
    assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
  }

  @Test
  void doesNotPromoteTcpProxyHeadersOutsideSessionRoutes() {
    GatewayHeaderTrustProperties props = new GatewayHeaderTrustProperties();
    props.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    props.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    HeaderTrustFilter filter = legacyFilter(props);

    MockServerHttpRequest request =
        MockServerHttpRequest.get("/api/account/profile")
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Client-IP", "203.0.113.99")
            .header("X-Proxy-Game-Instance-Id", "42")
            .header("X-Proxy-Tenant-Id", "7")
            .header("X-World-Slug", "demo")
            .header("X-Realm-Slug", "production")
            .header("X-Pointer-Version", "17")
            .build();

    ServerWebExchange mutatedExchange =
        filterThroughChain(filter, MockServerWebExchange.from(request));

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Game-Instance-Id")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Tenant-Id")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-World-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Realm-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Pointer-Version")).isNull();
  }

  @Test
  void acceptsAbsentRoutingBundleFromTrustedTcpProxy() {
    ServerWebExchange mutatedExchange = filterTrustedTcpProxyRoutingBundle();

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-World-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Realm-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Pointer-Version")).isNull();
  }

  @Test
  void acceptsAbsentRoutingBundleFromTrustedTcpProxyApiRoute() {
    ServerWebExchange mutatedExchange =
        filterTrustedTcpProxyRoutingBundleForRoute("/api/session/ping", null, null, null);

    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-World-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Realm-Slug")).isNull();
    assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Pointer-Version")).isNull();
  }

  @Test
  void promotesValidFullRoutingBundleOnTrustedSessionAndApiRoutes() {
    for (String path : new String[] {"/ws/game/test", "/api/session/ping"}) {
      ServerWebExchange mutatedExchange =
          filterTrustedTcpProxyRoutingBundleForRoute(path, "demo-world", "production-realm", "17");

      assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-World-Slug"))
          .as(routingBundleDescription(path, "demo-world", "production-realm", "17"))
          .isEqualTo("demo-world");
      assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Realm-Slug"))
          .as(routingBundleDescription(path, "demo-world", "production-realm", "17"))
          .isEqualTo("production-realm");
      assertThat(mutatedExchange.getRequest().getHeaders().getFirst("X-Pointer-Version"))
          .as(routingBundleDescription(path, "demo-world", "production-realm", "17"))
          .isEqualTo("17");
    }
  }

  @Test
  void rejectsInvalidRoutingBundleOnTrustedSessionAndApiRoutes() {
    String[][] invalidBundles = {
      {"demo-world", null, "17"},
      {" ", "production-realm", "17"},
      {"demo_world", "production-realm", "17"},
      {"demo-world", "production-realm", "not-a-number"},
      {"demo-world", "production-realm", "0"},
      {"demo-world", "production-realm", "-1"}
    };

    for (String path : new String[] {"/ws/game/test", "/api/session/ping"}) {
      for (String[] bundle : invalidBundles) {
        assertThatRejectedRoutingBundle(path, bundle[0], bundle[1], bundle[2]);
      }
    }
  }

  @Test
  void enforcesCanonicalRoutingBundleBoundariesOnTrustedSessionAndApiRoutes() {
    String maxLengthSlug = "a".repeat(120);

    for (String path : new String[] {"/ws/game/test", "/api/session/ping"}) {
      ServerWebExchange promoted =
          filterTrustedTcpProxyRoutingBundleForRoute(path, maxLengthSlug, "production-realm", "17");
      assertThat(promoted.getRequest().getHeaders().getFirst("X-World-Slug"))
          .isEqualTo(maxLengthSlug);

      assertThatRejectedRoutingBundle(path, maxLengthSlug + "a", "production-realm", "17");
      assertThatRejectedRoutingBundle(path, "demo-world", "production-realm", "017");
      assertThatRejectedRoutingBundle(
          path, "demo-world", "production-realm", "9223372036854775808");
    }
  }

  @Test
  void rejectsDuplicateTrustedRoutingHeaderOnSessionAndApiRoutes() {
    for (String path : new String[] {"/ws/game/test", "/api/session/ping"}) {
      HeaderTrustFilter filter = legacyTrustedProxyFilter();

      MockServerHttpRequest request =
          MockServerHttpRequest.get(path)
              .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
              .header("X-Proxy-Client-IP", "203.0.113.99")
              .header("X-World-Slug", "demo-world")
              .header("X-World-Slug", "other-world")
              .header("X-Realm-Slug", "production-realm")
              .header("X-Pointer-Version", "17")
              .build();
      MockServerWebExchange exchange = MockServerWebExchange.from(request);
      assertForbiddenWithoutDelegation(filter, exchange, "path=" + path);
    }
  }

  private void assertThatRejectedRoutingBundle(
      String path, String worldSlug, String realmSlug, String pointerVersion) {
    HeaderTrustFilter filter = legacyTrustedProxyFilter();

    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            trustedTcpProxyRoutingBundleRequest(path, worldSlug, realmSlug, pointerVersion)
                .build());
    String description = routingBundleDescription(path, worldSlug, realmSlug, pointerVersion);
    assertForbiddenWithoutDelegation(filter, exchange, description);
  }

  private void assertForbiddenWithoutDelegation(
      HeaderTrustFilter filter, MockServerWebExchange exchange, String description) {
    AtomicReference<ServerWebExchange> delegated = new AtomicReference<>();
    filter
        .filter(
            exchange,
            candidate -> {
              delegated.set(candidate);
              return Mono.empty();
            })
        .block();
    assertThat(delegated.get()).as(description).isNull();
    assertThat(exchange.getResponse().getStatusCode())
        .as(description)
        .isEqualTo(HttpStatus.FORBIDDEN);
  }

  private ServerWebExchange filterTrustedTcpProxyRoutingBundle() {
    HeaderTrustFilter filter = legacyTrustedProxyFilter();

    MockServerHttpRequest.BaseBuilder<?> requestBuilder =
        MockServerHttpRequest.get("/ws/game/test")
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Client-IP", "203.0.113.99");
    return filterThroughChain(filter, MockServerWebExchange.from(requestBuilder.build()));
  }

  private ServerWebExchange filterTrustedTcpProxyRoutingBundleForRoute(
      String path, String worldSlug, String realmSlug, String pointerVersion) {
    HeaderTrustFilter filter = legacyTrustedProxyFilter();

    MockServerWebExchange exchange =
        MockServerWebExchange.from(
            trustedTcpProxyRoutingBundleRequest(path, worldSlug, realmSlug, pointerVersion)
                .build());
    return filterThroughChain(filter, exchange);
  }

  private MockServerHttpRequest.BaseBuilder<?> trustedTcpProxyRoutingBundleRequest(
      String path, String worldSlug, String realmSlug, String pointerVersion) {
    MockServerHttpRequest.BaseBuilder<?> requestBuilder =
        MockServerHttpRequest.get(path)
            .remoteAddress(new InetSocketAddress("10.1.2.3", 0))
            .header("X-Proxy-Client-IP", "203.0.113.99");
    if (worldSlug != null) {
      requestBuilder.header("X-World-Slug", worldSlug);
    }
    if (realmSlug != null) {
      requestBuilder.header("X-Realm-Slug", realmSlug);
    }
    if (pointerVersion != null) {
      requestBuilder.header("X-Pointer-Version", pointerVersion);
    }
    return requestBuilder;
  }

  private static String routingBundleDescription(
      String path, String worldSlug, String realmSlug, String pointerVersion) {
    return "routing bundle path=%s worldSlug=%s realmSlug=%s pointerVersion=%s"
        .formatted(path, worldSlug, realmSlug, pointerVersion);
  }

  private ServerWebExchange filterThroughChain(
      HeaderTrustFilter filter, ServerWebExchange exchange) {
    AtomicReference<ServerWebExchange> ref = new AtomicReference<>();
    WebFilterChain chain =
        e -> {
          ref.set(e);
          return Mono.empty();
        };
    filter.filter(exchange, chain).block();
    return ref.get();
  }

  private static HeaderTrustFilter legacyTrustedProxyFilter() {
    GatewayHeaderTrustProperties properties = new GatewayHeaderTrustProperties();
    properties.getTcpProxy().setAllowInsecureHeadersFromTrustedCidrs(true);
    properties.getTcpProxy().setInsecureTrustedCidrs(List.of("10.0.0.0/8"));
    return legacyFilter(properties);
  }

  private static HeaderTrustFilter isolatedLoginFilter(GatewayHeaderTrustProperties properties) {
    var environment =
        new org.springframework.mock.env.MockEnvironment()
            .withProperty("firemud.account.checkout-receiving.enabled", "true");
    environment.setActiveProfiles("isolated-checkout-receiving");
    return new HeaderTrustFilter(
        properties,
        new TcpProxyTrustPolicy(
            new GatewayTcpProxyListenerProperties(),
            properties,
            8080,
            Clock.systemUTC(),
            Set.of("test")),
        environment);
  }

  static HeaderTrustFilter legacyFilter(GatewayHeaderTrustProperties properties) {
    return new HeaderTrustFilter(
        properties,
        new TcpProxyTrustPolicy(
            new GatewayTcpProxyListenerProperties(),
            properties,
            8080,
            Clock.systemUTC(),
            Set.of("test")));
  }

  private static final class NativeSocketServerHttpRequest extends AbstractServerHttpRequest {
    private final InetSocketAddress remoteAddress;
    private final SslInfo sslInfo;
    private final Object nativeRequest;

    private NativeSocketServerHttpRequest(
        URI uri,
        HttpHeaders headers,
        InetSocketAddress remoteAddress,
        SslInfo sslInfo,
        Object nativeRequest) {
      super(HttpMethod.POST, uri, "", headers);
      this.remoteAddress = remoteAddress;
      this.sslInfo = sslInfo;
      this.nativeRequest = nativeRequest;
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
      return remoteAddress;
    }

    @Override
    protected SslInfo initSslInfo() {
      return sslInfo;
    }

    @Override
    protected MultiValueMap<String, HttpCookie> initCookies() {
      return new LinkedMultiValueMap<>();
    }

    @Override
    public Flux<DataBuffer> getBody() {
      return Flux.empty();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getNativeRequest() {
      return (T) nativeRequest;
    }
  }

  private static GatewayTcpProxyListenerProperties certificateListenerProperties() {
    GatewayTcpProxyListenerProperties properties = new GatewayTcpProxyListenerProperties();
    properties.setEnabled(true);
    properties.setPort(8443);
    properties.setCertificateChainPath("server.crt");
    properties.setPrivateKeyPath("server.key");
    properties.setTrustedClientCaPath("client-ca.crt");
    properties.setEnvironment("production");
    properties.setTrustProfile("production_uri");
    properties.getProductionUri().setUriSan(TCP_PROXY_URI);
    return properties;
  }

  private static SslInfo authenticatedTcpProxyPeer() throws Exception {
    SslInfo sslInfo = mock(SslInfo.class);
    when(sslInfo.getPeerCertificates())
        .thenReturn(new X509Certificate[] {loadTcpProxyCertificate()});
    return sslInfo;
  }

  private static Clock tcpProxyCertificateClock() {
    try {
      X509Certificate certificate = loadTcpProxyCertificate();
      long notBefore = certificate.getNotBefore().getTime();
      long notAfter = certificate.getNotAfter().getTime();
      long midpoint = notBefore + (notAfter - notBefore) / 2;
      return Clock.fixed(Instant.ofEpochMilli(midpoint), ZoneOffset.UTC);
    } catch (Exception exception) {
      throw new ExceptionInInitializerError(exception);
    }
  }

  private static X509Certificate loadTcpProxyCertificate() throws Exception {
    try (InputStream certificateStream =
        Objects.requireNonNull(
            HeaderTrustFilterTest.class.getResourceAsStream("/certs/tcp-proxy-client.pem"),
            "missing TCP Proxy client certificate fixture")) {
      return (X509Certificate)
          CertificateFactory.getInstance("X.509").generateCertificate(certificateStream);
    }
  }
}
