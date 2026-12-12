package net.firedevops.firemud.springcloudgateway.filter;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.IllformedLocaleException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import net.firedevops.firemud.common.security.GameplayRoutingBundleValidator;
import net.firedevops.firemud.springcloudgateway.config.GatewayHeaderTrustProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;
import reactor.netty.Connection;

/**
 * Canonicalizes and de-spoofs gateway-owned identity headers.
 *
 * <p>Target-state invariants are documented in {@code
 * design/architecture/system-architecture-gateway.md} (Header Trust Model). This filter is the
 * gateway enforcement point for those invariants.
 */
@Component
public final class HeaderTrustFilter implements WebFilter, Ordered {
  private static final Logger LOG = LoggerFactory.getLogger(HeaderTrustFilter.class);
  private static final String HDR_FIREMUD_PREFIX = "X-Firemud-";
  private static final String HDR_CONNECT_TOKEN = "X-Firemud-Connect-Token";
  private static final String HDR_CLIENT_IP = "X-Client-IP";
  private static final String HDR_GAME_INSTANCE_ID = "X-Game-Instance-Id";
  private static final String HDR_TENANT_ID = "X-Tenant-Id";
  private static final String HDR_WORLD_SLUG = "X-World-Slug";
  private static final String HDR_REALM_SLUG = "X-Realm-Slug";
  private static final String HDR_POINTER_VERSION = "X-Pointer-Version";

  private static final String HDR_PROXY_CLIENT_IP = "X-Proxy-Client-IP";
  private static final String HDR_PROXY_CONNECTION_ID = "X-Proxy-Connection-Id";
  private static final String HDR_PROXY_GAME_INSTANCE_ID = "X-Proxy-Game-Instance-Id";
  private static final String HDR_PROXY_TENANT_ID = "X-Proxy-Tenant-Id";
  private static final String HDR_FIREMUD_LOCALE = "X-Firemud-Locale";
  private static final PathPattern ACCOUNT_LOGIN_PATH =
      PathPatternParser.defaultInstance.parse("/api/account/auth/login");

  public static final String VERIFIED_CLIENT_IP_ATTRIBUTE =
      HeaderTrustFilter.class.getName() + ".verifiedClientIp";
  private static final int MAX_FORWARDING_BYTES = 8192;
  private static final int MAX_FORWARDING_HOPS = 64;

  private final CidrSet trustedForwardedProxies;
  private final GatewayHeaderTrustProperties.ForwardedClientIp.SourceHeader sourceHeader;
  private final TcpProxyTrustPolicy tcpProxyTrustPolicy;
  private final boolean isolatedCheckoutLogin;

  @Autowired
  public HeaderTrustFilter(
      GatewayHeaderTrustProperties properties,
      TcpProxyTrustPolicy tcpProxyTrustPolicy,
      org.springframework.core.env.Environment environment) {
    this(
        properties,
        tcpProxyTrustPolicy,
        environment.acceptsProfiles(
                org.springframework.core.env.Profiles.of("isolated-checkout-receiving"))
            && environment.getProperty(
                "firemud.account.checkout-receiving.enabled", Boolean.class, false));
  }

  public HeaderTrustFilter(
      GatewayHeaderTrustProperties properties, TcpProxyTrustPolicy tcpProxyTrustPolicy) {
    this(properties, tcpProxyTrustPolicy, false);
  }

  public HeaderTrustFilter(
      GatewayHeaderTrustProperties properties,
      TcpProxyTrustPolicy tcpProxyTrustPolicy,
      boolean isolatedCheckoutLogin) {
    Objects.requireNonNull(properties);
    this.isolatedCheckoutLogin = isolatedCheckoutLogin;
    this.tcpProxyTrustPolicy = Objects.requireNonNull(tcpProxyTrustPolicy);
    this.trustedForwardedProxies =
        new CidrSet(properties.getForwardedClientIp().getTrustedProxyCidrs());
    this.sourceHeader = properties.getForwardedClientIp().getSourceHeader();
  }

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    VerifiedHttpClientOrigin.clear(exchange);
    PathContainer path = exchange.getRequest().getPath().pathWithinApplication();
    boolean isGameplayRoute = GameplayRouteClassifier.classify(path).gameplayRoute();
    boolean isSessionRoute = isGameplayRoute || GameplayRouteClassifier.sessionApiRoute(path);
    boolean dedicatedTcpProxyListener = tcpProxyTrustPolicy.isDedicatedListenerRequest(exchange);
    boolean directAccountLogin =
        isolatedCheckoutLogin && isDirectAccountLogin(exchange, dedicatedTcpProxyListener);
    InetAddress remoteAddress =
        directAccountLogin
            ? socketPeerInetAddress(exchange.getRequest())
            : remoteInetAddress(exchange);
    boolean trustedTcpProxy = tcpProxyTrustPolicy.isTrusted(exchange, remoteAddress);

    if (!trustedTcpProxy
        && (dedicatedTcpProxyListener
            || (isSessionRoute && presentsProxyHeaders(exchange.getRequest().getHeaders())))) {
      exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
      return exchange.getResponse().setComplete();
    }

    String incomingProxyClientIp = exchange.getRequest().getHeaders().getFirst(HDR_PROXY_CLIENT_IP);
    String canonicalClientIp;
    if (directAccountLogin) {
      canonicalClientIp = canonicalSocketPeer(remoteAddress);
      if (canonicalClientIp == null) {
        LOG.debug("Refusing isolated Account login: direct socket origin not qualified");
        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        return exchange.getResponse().setComplete();
      }
    } else if (trustedTcpProxy && isSessionRoute) {
      canonicalClientIp = CidrBlock.normalizeIpLiteral(incomingProxyClientIp);
    } else {
      canonicalClientIp =
          deriveClientIpFromForwardedHeaders(exchange.getRequest().getHeaders(), remoteAddress);
    }

    if (trustedTcpProxy && isSessionRoute && canonicalClientIp == null) {
      LOG.debug("Rejecting session route: missing or invalid trusted proxy client IP");
      exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
      return exchange.getResponse().setComplete();
    }

    if (!dedicatedTcpProxyListener && !isGameplayRoute) {
      VerifiedHttpClientOrigin.retain(exchange, canonicalClientIp);
    }

    String incomingProxyConnectionId =
        trustedTcpProxy
            ? exchange.getRequest().getHeaders().getFirst(HDR_PROXY_CONNECTION_ID)
            : null;
    String incomingProxyGameInstanceId =
        trustedTcpProxy && isSessionRoute
            ? exchange.getRequest().getHeaders().getFirst(HDR_PROXY_GAME_INSTANCE_ID)
            : null;
    String incomingProxyTenantId =
        trustedTcpProxy && isSessionRoute
            ? exchange.getRequest().getHeaders().getFirst(HDR_PROXY_TENANT_ID)
            : null;
    RoutingBundle incomingRoutingBundle = null;

    if (trustedTcpProxy && isSessionRoute) {
      try {
        incomingRoutingBundle = validateRoutingBundle(exchange.getRequest().getHeaders());
        TrustedTcpProxyIdentity.validateIncoming(
            incomingProxyTenantId, incomingProxyGameInstanceId);
      } catch (RuntimeException ex) {
        LOG.debug("Rejecting session route: invalid trusted proxy routing or identity", ex);
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        return exchange.getResponse().setComplete();
      }
    }
    final RoutingBundle canonicalRoutingBundle = incomingRoutingBundle;
    final String canonicalLocale = canonicalLocale(exchange.getRequest().getHeaders());

    if (trustedTcpProxy && isGameplayRoute && tcpProxyTrustPolicy.requiresClientCertificate()) {
      try {
        VerifiedTcpProxyOrigin.retain(exchange, canonicalClientIp, incomingProxyConnectionId);
      } catch (RuntimeException malformed) {
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        return exchange.getResponse().setComplete();
      }
    }

    if (canonicalClientIp == null) {
      exchange.getAttributes().remove(VERIFIED_CLIENT_IP_ATTRIBUTE);
    } else {
      exchange.getAttributes().put(VERIFIED_CLIENT_IP_ATTRIBUTE, canonicalClientIp);
    }

    ServerWebExchange mutated =
        exchange
            .mutate()
            .request(request ->
                request.headers(headers -> {
                  stripGatewayOwnedHeaders(headers, isGameplayRoute);

                  if (canonicalLocale != null) {
                    headers.set(HDR_FIREMUD_LOCALE, canonicalLocale);
                  }

                  if (canonicalClientIp != null) {
                    headers.set(HDR_CLIENT_IP, canonicalClientIp);
                  }

                  if (trustedTcpProxy) {
                    if (incomingProxyConnectionId != null && !incomingProxyConnectionId.isBlank()) {
                      headers.set(HDR_PROXY_CONNECTION_ID, incomingProxyConnectionId);
                    }
                    if (incomingProxyGameInstanceId != null
                        && !incomingProxyGameInstanceId.isBlank()) {
                      headers.set(HDR_GAME_INSTANCE_ID, incomingProxyGameInstanceId);
                    }
                    if (incomingProxyTenantId != null && !incomingProxyTenantId.isBlank()) {
                      headers.set(HDR_TENANT_ID, incomingProxyTenantId);
                    }
                    if (isSessionRoute) {
                      if (canonicalRoutingBundle != null) {
                        headers.set(HDR_WORLD_SLUG, canonicalRoutingBundle.worldSlug());
                        headers.set(HDR_REALM_SLUG, canonicalRoutingBundle.realmSlug());
                        headers.set(HDR_POINTER_VERSION, canonicalRoutingBundle.pointerVersion());
                      }
                    }
                  }
                }))
            .build();

    return chain.filter(mutated);
  }

  private static boolean isDirectAccountLogin(
      ServerWebExchange exchange, boolean dedicatedTcpProxyListener) {
    return !dedicatedTcpProxyListener
        && HttpMethod.POST.equals(exchange.getRequest().getMethod())
        && ACCOUNT_LOGIN_PATH.matches(exchange.getRequest().getPath().pathWithinApplication())
        // Use the TLS connection, not the URI scheme exposed by request decorators.
        && exchange.getRequest().getSslInfo() != null;
  }

  private static String canonicalSocketPeer(InetAddress remoteAddress) {
    if (remoteAddress == null) {
      return null;
    }
    try {
      // The peer bytes come from the socket. Interface scope is local metadata.
      return CidrBlock.normalizeIpLiteral(
          InetAddress.getByAddress(remoteAddress.getAddress()).getHostAddress());
    } catch (UnknownHostException invalidAddress) {
      return null;
    }
  }

  private static RoutingBundle validateRoutingBundle(HttpHeaders headers) {
    boolean hasWorld = headers.get(HDR_WORLD_SLUG) != null;
    boolean hasRealm = headers.get(HDR_REALM_SLUG) != null;
    boolean hasPointer = headers.get(HDR_POINTER_VERSION) != null;
    if (!hasWorld && !hasRealm && !hasPointer) {
      return null;
    }
    if (!hasWorld || !hasRealm || !hasPointer) {
      throw new IllegalArgumentException("Malformed trusted proxy routing bundle");
    }

    String worldSlug = singleHeaderValue(headers, HDR_WORLD_SLUG);
    String realmSlug = singleHeaderValue(headers, HDR_REALM_SLUG);
    String pointerVersion = singleHeaderValue(headers, HDR_POINTER_VERSION);
    String canonicalWorldSlug =
        GameplayRoutingBundleValidator.requireCanonicalSlug(worldSlug, HDR_WORLD_SLUG);
    String canonicalRealmSlug =
        GameplayRoutingBundleValidator.requireCanonicalSlug(realmSlug, HDR_REALM_SLUG);
    String canonicalPointerVersion =
        GameplayRoutingBundleValidator.requireCanonicalPointerVersion(
            pointerVersion, HDR_POINTER_VERSION);
    return new RoutingBundle(canonicalWorldSlug, canonicalRealmSlug, canonicalPointerVersion);
  }

  private record RoutingBundle(String worldSlug, String realmSlug, String pointerVersion) {}

  private static String singleHeaderValue(HttpHeaders headers, String headerName) {
    List<String> values = headers.get(headerName);
    if (values == null || values.size() != 1 || values.get(0) == null) {
      throw new IllegalArgumentException("Malformed trusted proxy header: " + headerName);
    }
    return values.get(0);
  }

  private static boolean presentsProxyHeaders(HttpHeaders headers) {
    return headers.getFirst(HDR_PROXY_CLIENT_IP) != null
        || headers.getFirst(HDR_PROXY_CONNECTION_ID) != null
        || headers.getFirst(HDR_PROXY_GAME_INSTANCE_ID) != null
        || headers.getFirst(HDR_PROXY_TENANT_ID) != null;
  }

  private static String canonicalLocale(HttpHeaders headers) {
    List<String> values = headers.get(HDR_FIREMUD_LOCALE);
    if (values == null || values.size() != 1) {
      return null;
    }
    String raw = values.get(0);
    if (raw == null
        || raw.isBlank()
        || raw.indexOf('_') >= 0
        || raw.chars().anyMatch(Character::isISOControl)) {
      return null;
    }
    try {
      Locale locale = new Locale.Builder().setLanguageTag(raw).build();
      String canonical = locale.toLanguageTag();
      return locale.getLanguage().isEmpty() || "und".equals(canonical) ? null : canonical;
    } catch (IllformedLocaleException ex) {
      return null;
    }
  }

  private void stripGatewayOwnedHeaders(
      HttpHeaders headers, boolean preserveGameplayConnectTokenCarrier) {
    List.copyOf(headers.headerNames()).stream()
        .filter(
            name -> name.regionMatches(true, 0, HDR_FIREMUD_PREFIX, 0, HDR_FIREMUD_PREFIX.length()))
        .filter(name ->
            !preserveGameplayConnectTokenCarrier || !name.equalsIgnoreCase(HDR_CONNECT_TOKEN))
        .forEach(headers::remove);

    headers.remove(HDR_CLIENT_IP);
    headers.remove(HDR_GAME_INSTANCE_ID);
    headers.remove(HDR_TENANT_ID);
    headers.remove(HDR_WORLD_SLUG);
    headers.remove(HDR_REALM_SLUG);
    headers.remove(HDR_POINTER_VERSION);

    headers.remove(HDR_PROXY_CLIENT_IP);
    headers.remove(HDR_PROXY_CONNECTION_ID);
    headers.remove(HDR_PROXY_GAME_INSTANCE_ID);
    headers.remove(HDR_PROXY_TENANT_ID);

    // All gateway-owned Firemud headers are removed above, except the migration connect-token
    // carrier on gameplay routes. A validated canonical presentation locale is restored by the
    // caller after this stripping step.
  }

  private String deriveClientIpFromForwardedHeaders(
      HttpHeaders headers, InetAddress remoteAddress) {
    if (remoteAddress == null) return null;
    String peer = remoteAddress.getHostAddress();
    int scope = peer.indexOf('%');
    if (scope >= 0) peer = peer.substring(0, scope);
    if (!trustedForwardedProxies.contains(remoteAddress)) return peer;

    // An ingress must own this one chain. Never fall back to an alternate
    // header that the same ingress may have passed through unchanged.
    boolean forwarded =
        sourceHeader == GatewayHeaderTrustProperties.ForwardedClientIp.SourceHeader.FORWARDED;
    List<String> lines = headers.get(forwarded ? "Forwarded" : "X-Forwarded-For");
    if (lines == null || lines.size() > MAX_FORWARDING_HOPS) return peer;
    int length = 0;
    for (String line : lines) {
      if (line.length() > MAX_FORWARDING_BYTES - length) return peer;
      length += line.length();
    }
    List<String> hops = splitForwarding(String.join(",", lines), ',', MAX_FORWARDING_HOPS);
    if (hops == null) return peer;
    for (int i = hops.size() - 1; i >= 0; i--) {
      String value = forwarded ? forwardedAddress(hops.get(i)) : hops.get(i);
      InetAddress candidate = CidrBlock.ipLiteralAddress(value);
      // Never skip across a boundary we could not establish.
      if (candidate == null) return peer;
      if (!trustedForwardedProxies.contains(candidate)) return candidate.getHostAddress();
    }
    return peer;
  }

  private static List<String> splitForwarding(String value, char delimiter, int limit) {
    var parts = new ArrayList<String>();
    int start = 0;
    boolean quoted = false;
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '\\' && quoted) {
        i++;
      } else if (c == '"') {
        quoted = !quoted;
      } else if (!quoted && c == delimiter) {
        if (parts.size() + 1 == limit) return null;
        parts.add(value.substring(start, i));
        start = i + 1;
      }
    }
    if (quoted) return null;
    parts.add(value.substring(start));
    return parts;
  }

  private static String forwardedAddress(String element) {
    var parameters = splitForwarding(element, ';', 16);
    if (parameters == null) return null;
    String found = null;
    for (String parameter : parameters) {
      String trimmed = parameter.trim();
      int equals = trimmed.indexOf('=');
      if (equals <= 0 || !trimmed.substring(0, equals).trim().equalsIgnoreCase("for")) continue;
      if (found != null) return null;
      String raw = trimmed.substring(equals + 1).trim();
      if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
        raw = raw.substring(1, raw.length() - 1);
      }
      if (raw.startsWith("[")) {
        int end = raw.indexOf(']');
        if (end < 0 || !validForwardedPort(raw.substring(end + 1))) return null;
        raw = raw.substring(1, end);
      } else {
        int colon = raw.indexOf(':');
        if (colon > 0 && colon == raw.lastIndexOf(':')) {
          if (!validForwardedPort(raw.substring(colon))) return null;
          raw = raw.substring(0, colon);
        }
      }
      found = raw;
    }
    return found;
  }

  private static boolean validForwardedPort(String suffix) {
    if (suffix.isEmpty()) return true;
    return suffix.matches(":[0-9]{1,5}") && Integer.parseInt(suffix.substring(1)) <= 65535;
  }

  private InetAddress remoteInetAddress(ServerWebExchange exchange) {
    InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
    return remote != null ? remote.getAddress() : null;
  }

  static InetAddress socketPeerInetAddress(ServerHttpRequest request) {
    try {
      Object nativeRequest = ServerHttpRequestDecorator.getNativeRequest(request);
      if (!(nativeRequest instanceof Connection connection)) return null;
      SocketAddress socketPeer = connection.channel().remoteAddress();
      return socketPeer instanceof InetSocketAddress address ? address.getAddress() : null;
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  @Override
  public int getOrder() {
    return -4;
  }
}
