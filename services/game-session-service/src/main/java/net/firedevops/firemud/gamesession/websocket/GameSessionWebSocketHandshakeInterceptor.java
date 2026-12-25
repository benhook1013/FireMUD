package net.firedevops.firemud.gamesession.websocket;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.VerifiedContext;
import net.firedevops.firemud.common.smoke.RunOwnedFixtureImmutableFileReader;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.Capability;
import net.firedevops.firemud.gamesession.data.RunOwnedCanonicalLaunchPreparationOwner;
import net.firedevops.firemud.gamesession.service.FirstPartyConnectContextService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Copies required request headers into stable WebSocket session attributes during upgrade. */
@Component
public class GameSessionWebSocketHandshakeInterceptor implements HandshakeInterceptor {
  private static final Path INSTALLED_FIXTURE_BINDING = installedFixtureBindingPath();

  @SuppressFBWarnings(
      value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
      justification = "The installed fixture mount is fixed and is not configurable by clients")
  private static Path installedFixtureBindingPath() {
    return Path.of("/app/run-owned-fixture-websocket-binding.json");
  }

  private static final int MAX_BINDING_BYTES = 1024;
  private static final JsonMapper BINDING_JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();

  private final boolean authenticatedListenerEnabled;
  private final int authenticatedPort;
  private final String namespace;
  private final String fixtureWebSocketCertificateSha256;
  private final Runnable verifyFixture;
  private Function<String, Optional<VerifiedContext>> connectContexts = token -> Optional.empty();

  /** Without it, every browser connection is refused. */
  @Autowired
  void firstPartyConnectContexts(ObjectProvider<FirstPartyConnectContextService> contexts) {
    connectContexts =
        token ->
            Optional.ofNullable(contexts.getIfAvailable()).flatMap(owner -> owner.verify(token));
  }

  public GameSessionWebSocketHandshakeInterceptor() {
    this(false, 8444, "");
  }

  public GameSessionWebSocketHandshakeInterceptor(boolean enabled, int port, String namespace) {
    this(enabled, port, namespace, "", () -> {});
  }

  @Autowired
  GameSessionWebSocketHandshakeInterceptor(
      @Value("${firemud.gameplay.authenticated-listener.enabled:false}") boolean enabled,
      @Value("${firemud.gameplay.authenticated-listener.port:8444}") int port,
      @Value("${firemud.grpc.workload-namespace:}") String namespace,
      @Value("${FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256:}")
          String fixtureCertificateSha256,
      Environment environment,
      ObjectProvider<RunOwnedCanonicalLaunchPreparationOwner> fixture) {
    this(
        enabled,
        port,
        namespace,
        fixtureCertificateSha256,
        environment,
        fixture,
        INSTALLED_FIXTURE_BINDING);
  }

  GameSessionWebSocketHandshakeInterceptor(
      boolean enabled,
      int port,
      String namespace,
      String fixtureCertificateSha256,
      Environment environment,
      ObjectProvider<RunOwnedCanonicalLaunchPreparationOwner> fixture,
      Path installedBinding) {
    boolean waiverEnabled = PreV1GateWaivers.from(environment).enabled();
    boolean installed = environment.matchesProfiles("installed-play-kind");
    boolean nonProduction = environment.matchesProfiles("!prod & !production");
    boolean installedFixture =
        installed
            && !waiverEnabled
            && RunOwnedInitialAdmissionFixtureWireCodec.SOURCE_TARGET_NAMESPACE.equals(namespace);
    authenticatedListenerEnabled = enabled;
    authenticatedPort = port;
    this.namespace = namespace;
    fixtureWebSocketCertificateSha256 =
        nonProduction && (installedFixture || !installed && waiverEnabled)
            ? fixtureCertificateSha256
            : "";
    verifyFixture =
        () -> {
          var evidence = fixture.getObject().loadFixedVerifiedEvidence();
          if (installedFixture) {
            requireInstalledBinding(
                installedBinding, evidence.fixtureCapability(), fixtureCertificateSha256);
          } else {
            evidence.requireVerifiedFixture();
          }
        };
  }

  private static void requireInstalledBinding(
      Path bindingFile, Capability capability, String certificateSha256) {
    byte[] bytes =
        RunOwnedFixtureImmutableFileReader.readBoundedImmutableFile(
            bindingFile,
            MAX_BINDING_BYTES,
            GameSessionWebSocketHandshakeInterceptor::fixtureUnavailable);
    var binding = BINDING_JSON.readTree(bytes);
    if (!binding.isObject()
        || binding.size() != 4
        || !fieldMatches(binding, "runId", capability.runId())
        || !fieldMatches(binding, "composeProjectName", capability.composeProjectName())
        || !fieldMatches(binding, "claimDigest", capability.claimDigest())
        || !fieldMatches(binding, "fixtureWebSocketCertificateSha256", certificateSha256)) {
      throw fixtureUnavailable();
    }
  }

  private static boolean fieldMatches(JsonNode binding, String field, String expected) {
    var value = binding.path(field);
    return value.isTextual() && expected.equals(value.asString());
  }

  private static IllegalArgumentException fixtureUnavailable() {
    return new IllegalArgumentException("Fixture WebSocket unavailable");
  }

  GameSessionWebSocketHandshakeInterceptor(
      boolean enabled,
      int port,
      String namespace,
      String fixtureCertificateSha256,
      Runnable verifyFixture) {
    authenticatedListenerEnabled = enabled;
    authenticatedPort = port;
    this.namespace = namespace;
    this.fixtureWebSocketCertificateSha256 = fixtureCertificateSha256;
    this.verifyFixture = verifyFixture;
  }

  static final String GAME_INSTANCE_HEADER = "X-Game-Instance-Id";
  static final String PROXY_CONNECTION_HEADER = "X-Proxy-Connection-Id";
  static final String TENANT_HEADER = "X-Tenant-Id";
  static final String WORLD_SLUG_HEADER = "X-World-Slug";
  static final String REALM_SLUG_HEADER = "X-Realm-Slug";
  static final String POINTER_VERSION_HEADER = "X-Pointer-Version";
  static final String SOLO_TICK_HEADER = "X-Requires-Solo-Tick";
  static final String CONNECTION_MODE_HEADER = "X-Firemud-Connection-Mode";
  static final String CONNECT_CONTEXT_HEADER = "X-Firemud-Connect-Context";
  static final String TRANSPORT_SESSION_HEADER = "X-Firemud-Transport-Session-Id";
  static final String LOCALE_HEADER = "X-Firemud-Locale";
  static final String ACCEPT_LANGUAGE_HEADER = "Accept-Language";
  static final String SESSION_ID_ATTR = "firemud.websocket.sessionId";
  static final String OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR =
      "firemud.websocket.observedDirectTextTransport";
  static final String BOOTSTRAP_GAME_INSTANCE_ATTR = "firemud.websocket.bootstrapGameInstanceId";
  static final String TENANT_ID_ATTR = "firemud.websocket.tenantId";
  static final String WORLD_SLUG_ATTR = "firemud.websocket.worldSlug";
  static final String REALM_SLUG_ATTR = "firemud.websocket.realmSlug";
  static final String POINTER_VERSION_ATTR = "firemud.websocket.pointerVersion";
  static final String SOLO_TICK_ATTR = "firemud.websocket.requiresSoloTick";
  static final String CONNECTION_MODE_ATTR = "firemud.websocket.connectionMode";
  static final String CONNECT_CONTEXT_ATTR = "firemud.websocket.connectContext";
  static final String LOCALE_ATTR = "firemud.websocket.localeTag";

  @Override
  public boolean beforeHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Map<String, Object> attributes) {
    attributes.remove(AuthenticatedDirectTextIngress.ATTRIBUTE);
    attributes.remove(OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR);
    if (AuthenticatedDirectTextIngress.FIXTURE_WEBSOCKET_PATH.equals(request.getURI().getPath())) {
      return authenticateFixtureWebSocket(request, response, attributes);
    }
    if (AuthenticatedDirectTextIngress.WEB_PATH.equals(request.getURI().getPath())) {
      return authenticateFirstPartyWeb(request, response, attributes);
    }
    String bootstrapGameInstanceId = request.getHeaders().getFirst(GAME_INSTANCE_HEADER);
    String sessionId =
        deriveTransportSessionId(
            request.getHeaders().getFirst(TRANSPORT_SESSION_HEADER),
            request.getHeaders().getFirst(PROXY_CONNECTION_HEADER),
            bootstrapGameInstanceId,
            request.getHeaders().getFirst(CONNECT_CONTEXT_HEADER));
    attributes.put(SESSION_ID_ATTR, sessionId);
    boolean tcp = "trusted_tcp_proxy".equals(request.getHeaders().getFirst(CONNECTION_MODE_HEADER));
    if (tcp || AuthenticatedDirectTextIngress.TCP_PATH.equals(request.getURI().getPath())) {
      try {
        if (!authenticatedListenerEnabled)
          throw new IllegalArgumentException("Listener unavailable");
        var ingress =
            AuthenticatedDirectTextIngress.authenticate(
                request, authenticatedPort, namespace, sessionId);
        attributes.put(AuthenticatedDirectTextIngress.ATTRIBUTE, ingress);
        attributes.put(OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR, ingress.transport());
      } catch (IllegalArgumentException unavailable) {
        response.setStatusCode(HttpStatus.FORBIDDEN);
        return false;
      }
    }
    boolean firstParty =
        "first_party_web".equals(request.getHeaders().getFirst(CONNECTION_MODE_HEADER))
            || StringUtils.hasText(request.getHeaders().getFirst(CONNECT_CONTEXT_HEADER));
    if (firstParty) {
      attributes.put(CONNECTION_MODE_ATTR, "first_party_web");
      attributes.put(CONNECT_CONTEXT_ATTR, request.getHeaders().getFirst(CONNECT_CONTEXT_HEADER));
      attributes.put(
          LOCALE_ATTR,
          resolveLocaleTag(
              request.getHeaders().getFirst(LOCALE_HEADER),
              request.getHeaders().getFirst(ACCEPT_LANGUAGE_HEADER)));
      return true;
    }
    attributes.put(BOOTSTRAP_GAME_INSTANCE_ATTR, bootstrapGameInstanceId);
    attributes.put(TENANT_ID_ATTR, request.getHeaders().getFirst(TENANT_HEADER));
    attributes.put(WORLD_SLUG_ATTR, request.getHeaders().getFirst(WORLD_SLUG_HEADER));
    attributes.put(REALM_SLUG_ATTR, request.getHeaders().getFirst(REALM_SLUG_HEADER));
    attributes.put(POINTER_VERSION_ATTR, request.getHeaders().getFirst(POINTER_VERSION_HEADER));
    attributes.put(SOLO_TICK_ATTR, request.getHeaders().getFirst(SOLO_TICK_HEADER));
    attributes.put(CONNECTION_MODE_ATTR, request.getHeaders().getFirst(CONNECTION_MODE_HEADER));
    attributes.put(CONNECT_CONTEXT_ATTR, request.getHeaders().getFirst(CONNECT_CONTEXT_HEADER));
    attributes.put(
        LOCALE_ATTR,
        resolveLocaleTag(
            request.getHeaders().getFirst(LOCALE_HEADER),
            request.getHeaders().getFirst(ACCEPT_LANGUAGE_HEADER)));
    return true;
  }

  private boolean authenticateFirstPartyWeb(
      ServerHttpRequest request, ServerHttpResponse response, Map<String, Object> attributes) {
    try {
      if (!authenticatedListenerEnabled) throw new IllegalArgumentException("Listener unavailable");
      UUID connectionId = UUID.randomUUID();
      String sessionId = Long.toString(stablePositiveLong(connectionId.toString()));
      var ingress =
          AuthenticatedDirectTextIngress.authenticateFirstPartyWeb(
              request, authenticatedPort, namespace, sessionId, connectionId, connectContexts);
      attributes.put(SESSION_ID_ATTR, sessionId);
      attributes.put(AuthenticatedDirectTextIngress.ATTRIBUTE, ingress);
      attributes.put(OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR, ingress.transport());
      return true;
    } catch (RuntimeException refused) {
      response.setStatusCode(HttpStatus.FORBIDDEN);
      return false;
    }
  }

  private boolean authenticateFixtureWebSocket(
      ServerHttpRequest request, ServerHttpResponse response, Map<String, Object> attributes) {
    try {
      if (!authenticatedListenerEnabled
          || !fixtureWebSocketCertificateSha256.matches("[0-9a-f]{64}")
          || !(request instanceof ServletServerHttpRequest servlet)) {
        throw fixtureUnavailable();
      }
      UUID connectionId = UUID.randomUUID();
      String sessionId = Long.toString(stablePositiveLong(connectionId.toString()));
      var ingress =
          AuthenticatedDirectTextIngress.authenticateFixtureWebSocket(
              servlet,
              authenticatedPort,
              fixtureWebSocketCertificateSha256,
              sessionId,
              connectionId);
      verifyFixture.run();
      attributes.put(SESSION_ID_ATTR, sessionId);
      attributes.put(AuthenticatedDirectTextIngress.ATTRIBUTE, ingress);
      attributes.put(OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR, ingress.transport());
      return true;
    } catch (RuntimeException failure) {
      response.setStatusCode(HttpStatus.FORBIDDEN);
      return false;
    }
  }

  @Override
  public void afterHandshake(
      ServerHttpRequest request,
      ServerHttpResponse response,
      WebSocketHandler wsHandler,
      Exception exception) {}

  private String deriveTransportSessionId(
      String transportSessionId,
      String proxyConnectionId,
      String bootstrapGameInstanceId,
      String connectContext) {
    if (transportSessionId != null && !transportSessionId.isBlank()) {
      return normalizeSessionId(transportSessionId);
    }
    if (proxyConnectionId != null && !proxyConnectionId.isBlank()) {
      return Long.toUnsignedString(stablePositiveLong(proxyConnectionId));
    }
    if (connectContext != null && !connectContext.isBlank()) {
      return Long.toUnsignedString(stablePositiveLong(connectContext));
    }
    return bootstrapGameInstanceId;
  }

  private String normalizeSessionId(String candidate) {
    String trimmed = candidate.trim();
    if (trimmed.chars().allMatch(Character::isDigit)) {
      return trimmed;
    }
    return Long.toUnsignedString(stablePositiveLong(trimmed));
  }

  private long stablePositiveLong(String value) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      long candidate = ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
      return candidate == Long.MIN_VALUE ? 0L : Math.abs(candidate);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private String resolveLocaleTag(String localeHeader, String acceptLanguageHeader) {
    String explicit = normalizeLocaleTag(localeHeader);
    if (explicit != null) {
      return explicit;
    }
    if (!StringUtils.hasText(acceptLanguageHeader)) {
      return null;
    }
    String firstLanguageRange = acceptLanguageHeader.split(",")[0];
    String candidate = firstLanguageRange.split(";")[0].trim();
    return normalizeLocaleTag(candidate);
  }

  private String normalizeLocaleTag(String localeTag) {
    if (!StringUtils.hasText(localeTag)) {
      return null;
    }
    String normalized = Locale.forLanguageTag(localeTag.trim()).toLanguageTag();
    return "und".equals(normalized) ? null : normalized;
  }
}
