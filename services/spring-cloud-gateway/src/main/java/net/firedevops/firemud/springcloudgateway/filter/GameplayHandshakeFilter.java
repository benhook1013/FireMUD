package net.firedevops.firemud.springcloudgateway.filter;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.runtime.RuntimeLoggingContext;
import net.firedevops.firemud.common.security.JwtClaims;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission;
import net.firedevops.firemud.springcloudgateway.connecttoken.FirstPartyConnectAdmission.RefusedException;
import net.firedevops.firemud.springcloudgateway.websocket.GameplayWebSocketObservability;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.server.PathContainer;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Preserves trusted TCP Proxy handshakes. A browser is admitted only with one unused connect token
 * (ADR 0029), and only where {@link FirstPartyConnectAdmission} is installed; everywhere else it is
 * refused.
 */
@Component
public final class GameplayHandshakeFilter implements WebFilter, Ordered {
  private static final Logger logger = LoggerFactory.getLogger(GameplayHandshakeFilter.class);

  static final String HANDSHAKE_ERROR_CLASS_HEADER = "X-Firemud-Handshake-Error-Class";
  static final String CONNECTION_MODE_HEADER = "X-Firemud-Connection-Mode";
  static final String CONNECT_TOKEN_HEADER = "X-Firemud-Connect-Token";
  static final String CONNECT_TOKEN_COOKIE = "Firemud-Connect-Token";
  static final String CONNECT_CONTEXT_HEADER = "X-Firemud-Connect-Context";
  static final String TRANSPORT_SESSION_HEADER = "X-Firemud-Transport-Session-Id";
  static final String WORLD_SLUG_HEADER = "X-World-Slug";
  static final String REALM_SLUG_HEADER = "X-Realm-Slug";
  static final String POINTER_VERSION_HEADER = "X-Pointer-Version";
  static final String GAME_INSTANCE_ID_HEADER = "X-Game-Instance-Id";
  static final String TENANT_ID_HEADER = "X-Tenant-Id";
  static final String PROXY_CONNECTION_ID_HEADER = "X-Proxy-Connection-Id";
  static final String CONNECTION_MODE_TRUSTED_TCP_PROXY = "trusted_tcp_proxy";
  static final String CONNECTION_MODE_FIRST_PARTY_WEB = "first_party_web";
  static final String CSRF_HEADER = "X-CSRF-Token";
  static final String CONNECT_PATH = "/ws/game";

  /**
   * A browser can send nothing of its own with a WebSocket except the subprotocols it offers. The
   * play page offers this one, which Gateway selects, and then the request id of its token.
   */
  public static final String PLAY_SUB_PROTOCOL = "firemud.play";

  static final String REVOKE_PATH = "/ws/game/connect-token/revoke";
  static final String CONNECT_TOKEN_REJECTED = "CONNECT_TOKEN_REJECTED";
  static final String HANDSHAKE_ERROR_REASON_HEADER = "X-Firemud-Handshake-Error-Reason";
  static final String CONNECT_TOKEN_UNSUPPORTED_CARRIER_OR_ROUTE = "unsupported_carrier_or_route";
  static final String CONNECT_TOKEN_INVALID_CONTENT = "invalid_token_content";
  static final String CONNECT_TOKEN_EXPIRED = "CONNECT_TOKEN_EXPIRED";
  static final String CONNECT_TOKEN_REPLAYED = "CONNECT_TOKEN_REPLAYED";
  static final String POLICY_DENY = "POLICY_DENY";
  static final String CONNECT_TOKEN_MISSING = "CONNECT_TOKEN_MISSING";
  static final String CONNECT_SCOPE_MISMATCH = "CONNECT_SCOPE_MISMATCH";
  static final String CONNECT_REPLAY_PROTECTION_UNAVAILABLE =
      "CONNECT_REPLAY_PROTECTION_UNAVAILABLE";

  private final RuntimeIdentity runtimeIdentity;
  private final GameplayWebSocketObservability gameplayWebSocketObservability;
  private final FirstPartyConnectAdmission firstPartyAdmission;

  @Autowired
  public GameplayHandshakeFilter(
      RuntimeIdentity runtimeIdentity,
      GameplayWebSocketObservability gameplayWebSocketObservability,
      ObjectProvider<FirstPartyConnectAdmission> firstPartyAdmission) {
    this(runtimeIdentity, gameplayWebSocketObservability, firstPartyAdmission.getIfAvailable());
  }

  public GameplayHandshakeFilter(
      RuntimeIdentity runtimeIdentity,
      GameplayWebSocketObservability gameplayWebSocketObservability) {
    this(runtimeIdentity, gameplayWebSocketObservability, (FirstPartyConnectAdmission) null);
  }

  GameplayHandshakeFilter(
      RuntimeIdentity runtimeIdentity,
      GameplayWebSocketObservability gameplayWebSocketObservability,
      @Nullable FirstPartyConnectAdmission firstPartyAdmission) {
    this.firstPartyAdmission = firstPartyAdmission;
    this.runtimeIdentity =
        Objects.requireNonNull(runtimeIdentity, "runtimeIdentity must not be null");
    this.gameplayWebSocketObservability =
        Objects.requireNonNull(
            gameplayWebSocketObservability, "gameplayWebSocketObservability must not be null");
  }

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
    PathContainer path = exchange.getRequest().getPath().pathWithinApplication();
    GameplayRouteClassifier.Classification route = GameplayRouteClassifier.classify(path);
    if (!route.gameplayRoute()) {
      return chain.filter(exchange);
    }
    if (route.matrixParameter()) {
      return reject(
          exchange,
          CONNECT_TOKEN_REJECTED,
          CONNECT_TOKEN_UNSUPPORTED_CARRIER_OR_ROUTE,
          "connect token rejected");
    }

    if (isTrustedTcpProxy(exchange)) {
      if (!trustedProxyRoutingBundleIsCoherent(exchange)) {
        return reject(exchange, CONNECT_SCOPE_MISMATCH, "connect scope mismatch");
      }
      return chain.filter(
          mutate(
              exchange,
              headers -> {
                headers.remove(CONNECT_TOKEN_HEADER);
                removeConnectTokenCookie(headers);
                headers.remove(CONNECT_CONTEXT_HEADER);
                headers.remove(CONNECTION_MODE_HEADER);
                headers.remove(TRANSPORT_SESSION_HEADER);
                headers.remove(HANDSHAKE_ERROR_CLASS_HEADER);
                headers.remove(HANDSHAKE_ERROR_REASON_HEADER);
                headers.set(CONNECTION_MODE_HEADER, CONNECTION_MODE_TRUSTED_TCP_PROXY);
              }));
    }

    if (exchange.getRequest().getHeaders().getFirst(CONNECT_TOKEN_HEADER) != null) {
      return rejectCarrier(exchange);
    }
    if (firstPartyAdmission != null
        && REVOKE_PATH.equals(path.value())
        && HttpMethod.POST.equals(exchange.getRequest().getMethod())) {
      return revoke(exchange);
    }
    List<String> connectTokens = connectTokenCookies(exchange.getRequest().getHeaders());
    if (connectTokens.size() > 1) {
      return rejectCarrier(exchange);
    }
    if (connectTokens.isEmpty() || !StringUtils.hasText(connectTokens.get(0))) {
      return reject(exchange, CONNECT_TOKEN_MISSING, "connect token required");
    }
    if (firstPartyAdmission == null) {
      return reject(
          exchange, CONNECT_REPLAY_PROTECTION_UNAVAILABLE, "connect replay protection unavailable");
    }
    return admitFirstParty(exchange, chain, path, connectTokens.get(0));
  }

  /**
   * Everything that can refuse without the token is checked first, so a bad request spends none.
   */
  private Mono<Void> admitFirstParty(
      ServerWebExchange exchange, WebFilterChain chain, PathContainer path, String connectToken) {
    if (!CONNECT_PATH.equals(path.value()) || !isWebSocketUpgrade(exchange)) {
      return rejectCarrier(exchange);
    }
    String clientAddress = exchange.getAttribute(HeaderTrustFilter.VERIFIED_CLIENT_IP_ATTRIBUTE);
    if (!hasAllowedOrigin(exchange) || clientAddress == null) {
      return reject(exchange, POLICY_DENY, "origin not allowed");
    }
    List<String> offered = offeredSubProtocols(exchange.getRequest().getHeaders());
    if (offered.size() != 2 || !PLAY_SUB_PROTOCOL.equals(offered.get(0))) {
      return rejectCarrier(exchange);
    }
    return Mono.fromCallable(
            () -> firstPartyAdmission.admit(connectToken, offered.get(1), clientAddress))
        .subscribeOn(Schedulers.boundedElastic())
        .map(context -> Optional.of(firstPartyExchange(exchange, context)))
        .onErrorResume(
            RefusedException.class,
            refused -> reject(exchange, refused.refusal()).thenReturn(Optional.empty()))
        .flatMap(admitted -> admitted.map(chain::filter).orElseGet(Mono::empty));
  }

  private ServerWebExchange firstPartyExchange(ServerWebExchange exchange, String context) {
    return mutate(
        exchange,
        headers -> {
          removeConnectTokenCookie(headers);
          for (String owned :
              List.of(
                  WORLD_SLUG_HEADER,
                  REALM_SLUG_HEADER,
                  POINTER_VERSION_HEADER,
                  GAME_INSTANCE_ID_HEADER,
                  TENANT_ID_HEADER,
                  TRANSPORT_SESSION_HEADER,
                  HANDSHAKE_ERROR_CLASS_HEADER,
                  HANDSHAKE_ERROR_REASON_HEADER)) {
            headers.remove(owned);
          }
          headers.set(CONNECTION_MODE_HEADER, CONNECTION_MODE_FIRST_PARTY_WEB);
          headers.set(CONNECT_CONTEXT_HEADER, context);
        });
  }

  private Mono<Void> reject(ServerWebExchange exchange, FirstPartyConnectAdmission.Refusal why) {
    return switch (why) {
      case INVALID_TOKEN ->
          reject(
              exchange,
              CONNECT_TOKEN_REJECTED,
              CONNECT_TOKEN_INVALID_CONTENT,
              "connect token rejected");
      case OTHER_PAGE ->
          reject(
              exchange,
              CONNECT_TOKEN_REJECTED,
              CONNECT_TOKEN_INVALID_CONTENT,
              "connect token belongs to another page");
      case EXPIRED -> reject(exchange, CONNECT_TOKEN_EXPIRED, "connect token expired");
      case REPLAYED -> reject(exchange, CONNECT_TOKEN_REPLAYED, "connect token already used");
      case RETRY_LATER ->
          reject(
              exchange,
              CONNECT_REPLAY_PROTECTION_UNAVAILABLE,
              "connect replay protection unavailable");
    };
  }

  private Mono<Void> rejectCarrier(ServerWebExchange exchange) {
    return reject(
        exchange,
        CONNECT_TOKEN_REJECTED,
        CONNECT_TOKEN_UNSUPPORTED_CARRIER_OR_ROUTE,
        "connect token rejected");
  }

  /** Browser logout before connecting. Safe to repeat, and to call without a cookie. */
  private Mono<Void> revoke(ServerWebExchange exchange) {
    List<String> csrf = exchange.getRequest().getHeaders().getOrEmpty(CSRF_HEADER);
    if (!hasAllowedOrigin(exchange) || csrf.size() != 1 || !StringUtils.hasText(csrf.get(0))) {
      return reject(exchange, POLICY_DENY, "origin or anti-CSRF proof not allowed");
    }
    List<String> connectTokens = connectTokenCookies(exchange.getRequest().getHeaders());
    if (connectTokens.size() > 1) {
      return rejectCarrier(exchange);
    }
    if (connectTokens.isEmpty() || !StringUtils.hasText(connectTokens.get(0))) {
      return revoked(exchange);
    }
    return Mono.fromCallable(() -> firstPartyAdmission.revoke(connectTokens.get(0), csrf.get(0)))
        .subscribeOn(Schedulers.boundedElastic())
        .flatMap(proved ->
            proved
                ? revoked(exchange)
                : reject(exchange, POLICY_DENY, "origin or anti-CSRF proof not allowed"))
        .onErrorResume(RefusedException.class, refused -> reject(exchange, refused.refusal()));
  }

  private static Mono<Void> revoked(ServerWebExchange exchange) {
    var response = exchange.getResponse();
    response.setStatusCode(HttpStatus.NO_CONTENT);
    response.getHeaders().setCacheControl("no-store");
    response.addCookie(
        ResponseCookie.from(CONNECT_TOKEN_COOKIE, "")
            .httpOnly(true)
            .secure(true)
            .sameSite("Strict")
            .path(CONNECT_PATH)
            .maxAge(0)
            .build());
    return response.setComplete();
  }

  private boolean hasAllowedOrigin(ServerWebExchange exchange) {
    List<String> origins = exchange.getRequest().getHeaders().getOrEmpty(HttpHeaders.ORIGIN);
    return origins.size() == 1 && firstPartyAdmission.allowsOrigin(origins.get(0));
  }

  private static boolean isWebSocketUpgrade(ServerWebExchange exchange) {
    HttpHeaders headers = exchange.getRequest().getHeaders();
    return HttpMethod.GET.equals(exchange.getRequest().getMethod())
        && "websocket".equalsIgnoreCase(headers.getUpgrade())
        && headers.getConnection().stream().anyMatch("upgrade"::equalsIgnoreCase)
        && "13".equals(headers.getFirst("Sec-WebSocket-Version"))
        && StringUtils.hasText(headers.getFirst("Sec-WebSocket-Key"));
  }

  private static List<String> offeredSubProtocols(HttpHeaders headers) {
    return headers.getOrEmpty("Sec-WebSocket-Protocol").stream()
        .flatMap(header -> Arrays.stream(header.split(",", -1)))
        .map(String::trim)
        .toList();
  }

  /** Every value sent under the exact cookie name, including duplicates a parser would drop. */
  private static List<String> connectTokenCookies(HttpHeaders headers) {
    return headers.getOrEmpty(HttpHeaders.COOKIE).stream()
        .flatMap(header -> Arrays.stream(header.split(";")))
        .map(String::trim)
        .filter(pair -> {
          int equals = pair.indexOf('=');
          return CONNECT_TOKEN_COOKIE.equals(equals < 0 ? pair : pair.substring(0, equals).trim());
        })
        .map(pair -> pair.indexOf('=') < 0 ? "" : pair.substring(pair.indexOf('=') + 1).trim())
        .toList();
  }

  private boolean isTrustedTcpProxy(ServerWebExchange exchange) {
    return StringUtils.hasText(
        exchange.getRequest().getHeaders().getFirst(PROXY_CONNECTION_ID_HEADER));
  }

  private boolean trustedProxyRoutingBundleIsCoherent(ServerWebExchange exchange) {
    try {
      validateRuntimeRoutingBundleFromHeaders(exchange);
      parseTrustedTcpProxyIdentityFromHeaders(exchange);
      return true;
    } catch (RuntimeException ex) {
      return false;
    }
  }

  private static void validateRuntimeRoutingBundleFromHeaders(ServerWebExchange exchange) {
    validateRuntimeRoutingBundle(
        exchange.getRequest().getHeaders().getFirst(WORLD_SLUG_HEADER),
        exchange.getRequest().getHeaders().getFirst(REALM_SLUG_HEADER),
        exchange.getRequest().getHeaders().getFirst(POINTER_VERSION_HEADER),
        true);
  }

  private static void parseTrustedTcpProxyIdentityFromHeaders(ServerWebExchange exchange) {
    TrustedTcpProxyIdentity.validateIncoming(
        exchange.getRequest().getHeaders().getFirst(TENANT_ID_HEADER),
        exchange.getRequest().getHeaders().getFirst(GAME_INSTANCE_ID_HEADER));
  }

  private static void validateRuntimeRoutingBundle(
      String worldSlug, String realmSlug, String pointerVersion, boolean allowMissing) {
    boolean hasWorld = StringUtils.hasText(worldSlug);
    boolean hasRealm = StringUtils.hasText(realmSlug);
    boolean hasPointer = StringUtils.hasText(pointerVersion);
    boolean hasFullBundle = hasWorld && hasRealm && hasPointer;
    if (!hasFullBundle) {
      if (allowMissing && !hasWorld && !hasRealm && !hasPointer) {
        return;
      }
      throw new IllegalArgumentException("Malformed gameplay routing bundle");
    }
    JwtClaims.requireLong(pointerVersion, POINTER_VERSION_HEADER, false);
  }

  private ServerWebExchange mutate(
      ServerWebExchange exchange,
      java.util.function.Consumer<org.springframework.http.HttpHeaders> op) {
    return exchange.mutate().request(request -> request.headers(op)).build();
  }

  private static void removeConnectTokenCookie(HttpHeaders headers) {
    List<String> cookieHeaders = headers.get(HttpHeaders.COOKIE);
    if (cookieHeaders != null) {
      cookieHeaders = List.copyOf(cookieHeaders);
    }
    headers.remove(HttpHeaders.COOKIE);
    if (cookieHeaders == null) {
      return;
    }
    for (String cookieHeader : cookieHeaders) {
      String filteredCookieHeader = removeConnectTokenCookie(cookieHeader);
      if (filteredCookieHeader != null) {
        headers.add(HttpHeaders.COOKIE, filteredCookieHeader);
      }
    }
  }

  @Nullable
  private static String removeConnectTokenCookie(String cookieHeader) {
    StringBuilder filtered = new StringBuilder(cookieHeader.length());
    for (String cookiePair : cookieHeader.split(";")) {
      String trimmedPair = cookiePair.trim();
      int equalsIndex = trimmedPair.indexOf('=');
      if (equalsIndex > 0
          && CONNECT_TOKEN_COOKIE.equals(trimmedPair.substring(0, equalsIndex).trim())) {
        continue;
      }
      if (trimmedPair.isEmpty()) {
        continue;
      }
      if (filtered.length() > 0) {
        filtered.append("; ");
      }
      filtered.append(trimmedPair);
    }
    return filtered.length() == 0 ? null : filtered.toString();
  }

  RuntimeLoggingContext openLoggingContext(ServerWebExchange exchange) {
    String correlationId =
        firstNonBlank(
            exchange.getRequest().getHeaders().getFirst(TRANSPORT_SESSION_HEADER),
            exchange.getRequest().getId());
    return RuntimeLoggingContext.open(runtimeIdentity, correlationId);
  }

  private void logRejectedHandshake(
      ServerWebExchange exchange, String errorClass, String reason, String message) {
    try (RuntimeLoggingContext ignored = openLoggingContext(exchange)) {
      if (reason == null) {
        logger.warn(
            "Gameplay handshake rejected route={} status={} errorClass={} message={}",
            GameplayWebSocketObservability.GAMEPLAY_ROUTE,
            HttpStatus.FORBIDDEN.value(),
            errorClass,
            message);
      } else {
        logger.warn(
            "Gameplay handshake rejected route={} status={} errorClass={} reason={} message={}",
            GameplayWebSocketObservability.GAMEPLAY_ROUTE,
            HttpStatus.FORBIDDEN.value(),
            errorClass,
            reason,
            message);
      }
    }
  }

  private Mono<Void> reject(ServerWebExchange exchange, String errorClass, String message) {
    return reject(exchange, errorClass, null, message);
  }

  private Mono<Void> reject(
      ServerWebExchange exchange, String errorClass, String reason, String message) {
    gameplayWebSocketObservability.recordHandshakeRejection(
        HttpStatus.FORBIDDEN.value(), errorClass);
    logRejectedHandshake(exchange, errorClass, reason, message);
    exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
    exchange.getResponse().getHeaders().set(HANDSHAKE_ERROR_CLASS_HEADER, errorClass);
    if (CONNECT_TOKEN_REJECTED.equals(errorClass)) {
      exchange.getResponse().getHeaders().set(HANDSHAKE_ERROR_REASON_HEADER, reason);
    } else {
      exchange.getResponse().getHeaders().remove(HANDSHAKE_ERROR_REASON_HEADER);
    }
    return exchange.getResponse().setComplete();
  }

  @Override
  public int getOrder() {
    return -3;
  }

  private static String firstNonBlank(String primary, String fallback) {
    return StringUtils.hasText(primary) ? primary : fallback;
  }
}
