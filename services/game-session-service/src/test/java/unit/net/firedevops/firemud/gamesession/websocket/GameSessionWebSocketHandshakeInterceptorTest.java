package net.firedevops.firemud.gamesession.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.firedevops.firemud.account.v1.GameplayLoginTransportClass;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.Capability;
import net.firedevops.firemud.gamesession.command.text.ObservedDirectTextTransport;
import net.firedevops.firemud.gamesession.data.RunOwnedCanonicalLaunchPreparationOwner;
import net.firedevops.firemud.gamesession.data.RunOwnedInitialAdmissionLaunchEvidence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class GameSessionWebSocketHandshakeInterceptorTest {

  private final GameSessionWebSocketHandshakeInterceptor interceptor =
      new GameSessionWebSocketHandshakeInterceptor();

  @Test
  void environmentConstructorRefusesFixtureUnlessExplicitlyEnabled() throws Exception {
    byte[] leaf = {1, 2, 3};
    @SuppressWarnings("unchecked")
    ObjectProvider<RunOwnedCanonicalLaunchPreparationOwner> fixture = mock(ObjectProvider.class);
    var configured =
        new GameSessionWebSocketHandshakeInterceptor(
            true, 8444, "test", certificateDigest(leaf), new MockEnvironment(), fixture);
    var attributes = new HashMap<String, Object>();
    var response = new MockHttpServletResponse();

    assertThat(
            fixtureHandshake(configured, fixtureWebSocketRequest(8444, leaf), attributes, response))
        .isFalse();
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(attributes).doesNotContainKey(AuthenticatedDirectTextIngress.ATTRIBUTE);
    verifyNoInteractions(fixture);
  }

  @TempDir Path bindingDirectory;

  private final List<DosFileAttributeView> readOnlyDosBindings = new ArrayList<>();

  @AfterEach
  void clearDosReadOnlyBindings() throws Exception {
    for (var binding : readOnlyDosBindings) {
      binding.setReadOnly(false);
    }
  }

  @Test
  void installedFixtureRequiresExactCurrentRunBindingAndMutualTlsLeaf() throws Exception {
    byte[] leaf = {1, 2, 3};
    String pin = certificateDigest(leaf);
    var fixture = installedFixture();
    var binding = writeBinding("active", "project", "claim", pin);
    var configured =
        new GameSessionWebSocketHandshakeInterceptor(
            true, 8444, "dev", pin, installedEnvironment(), fixture, binding);
    assertFixtureAccepted(configured, leaf);

    setBindingReadOnly(binding, false);
    try {
      assertFixtureRefused(configured, fixtureWebSocketRequest(8444, leaf));
    } finally {
      setBindingReadOnly(binding, true);
    }
    assertFixtureAccepted(configured, leaf);

    var preparation = fixture.getObject();
    var activeEvidence = preparation.loadFixedVerifiedEvidence();

    when(preparation.loadFixedVerifiedEvidence())
        .thenThrow(new IllegalStateException("synthetic evidence unavailable"))
        .thenReturn(activeEvidence);
    assertFixtureRefused(configured, fixtureWebSocketRequest(8444, leaf));
    var recoveredAttributes = new HashMap<String, Object>();
    assertThat(
            fixtureHandshake(
                configured,
                fixtureWebSocketRequest(8444, leaf),
                recoveredAttributes,
                new MockHttpServletResponse()))
        .isTrue();
    assertThat(recoveredAttributes.get(AuthenticatedDirectTextIngress.ATTRIBUTE))
        .isInstanceOf(AuthenticatedDirectTextIngress.class);

    assertFixtureRefused(configured, fixtureWebSocketRequest(8444, new byte[] {6}));
    assertFixtureRefused(configured, fixtureWebSocketRequest(8080, leaf));
    var noClientCertificate = fixtureWebSocketRequest(8444, leaf);
    noClientCertificate.removeAttribute("jakarta.servlet.request.X509Certificate");
    assertFixtureRefused(configured, noClientCertificate);

    var activeCapability = activeEvidence.fixtureCapability();
    when(activeCapability.runId()).thenReturn("next-synthetic-run");
    assertFixtureRefused(configured, fixtureWebSocketRequest(8444, leaf));
    when(activeCapability.runId()).thenReturn("active");
    assertFixtureAccepted(configured, leaf);

    for (var invalid :
        List.of(
            bindingDirectory.resolve("absent"),
            writeBinding("stale", "project", "claim", pin),
            writeBinding("active", "stale", "claim", pin),
            writeBinding("active", "project", "stale", pin),
            writeBinding("active", "project", "claim", pin, "{}\n"),
            writeBinding("active", "project", "claim", certificateDigest(new byte[] {6})))) {
      assertFixtureRefused(
          new GameSessionWebSocketHandshakeInterceptor(
              true, 8444, "dev", pin, installedEnvironment(), fixture, invalid),
          fixtureWebSocketRequest(8444, leaf));
    }
  }

  @Test
  void installedFixtureRefusesDisabledListenerWrongScopeMissingPinAndProduction() throws Exception {
    byte[] leaf = {1, 2, 3};
    String pin = certificateDigest(leaf);
    @SuppressWarnings("unchecked")
    ObjectProvider<RunOwnedCanonicalLaunchPreparationOwner> fixture = mock(ObjectProvider.class);
    var binding = writeBinding("active", "project", "claim", pin);
    var production = installedEnvironment();
    production.addActiveProfile("production");
    var prod = installedEnvironment();
    prod.addActiveProfile("prod");
    var waived = installedEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "true");
    for (var configured :
        List.of(
            new GameSessionWebSocketHandshakeInterceptor(
                false, 8444, "dev", pin, installedEnvironment(), fixture, binding),
            new GameSessionWebSocketHandshakeInterceptor(
                true, 8444, "test", pin, installedEnvironment(), fixture, binding),
            new GameSessionWebSocketHandshakeInterceptor(
                true, 8444, "dev", "", installedEnvironment(), fixture, binding),
            new GameSessionWebSocketHandshakeInterceptor(
                true, 8444, "dev", pin, production, fixture, binding),
            new GameSessionWebSocketHandshakeInterceptor(
                true, 8444, "dev", pin, prod, fixture, binding),
            new GameSessionWebSocketHandshakeInterceptor(
                true, 8444, "dev", pin, waived, fixture, binding))) {
      assertFixtureRefused(configured, fixtureWebSocketRequest(8444, leaf));
    }
    verifyNoInteractions(fixture);
  }

  private static void assertFixtureAccepted(
      GameSessionWebSocketHandshakeInterceptor configured, byte[] leaf) throws Exception {
    var attributes = new HashMap<String, Object>();
    assertThat(
            fixtureHandshake(
                configured,
                fixtureWebSocketRequest(8444, leaf),
                attributes,
                new MockHttpServletResponse()))
        .isTrue();
    assertThat(attributes.get(AuthenticatedDirectTextIngress.ATTRIBUTE))
        .isInstanceOf(AuthenticatedDirectTextIngress.class);
  }

  private static MockEnvironment installedEnvironment() {
    var environment = new MockEnvironment();
    environment.setActiveProfiles("installed-play-kind");
    return environment;
  }

  private static ObjectProvider<RunOwnedCanonicalLaunchPreparationOwner> installedFixture() {
    @SuppressWarnings("unchecked")
    ObjectProvider<RunOwnedCanonicalLaunchPreparationOwner> fixture = mock(ObjectProvider.class);
    var preparation = mock(RunOwnedCanonicalLaunchPreparationOwner.class);
    var evidence = mock(RunOwnedInitialAdmissionLaunchEvidence.class);
    var capability = mock(Capability.class);
    when(fixture.getObject()).thenReturn(preparation);
    when(preparation.loadFixedVerifiedEvidence()).thenReturn(evidence);
    when(evidence.fixtureCapability()).thenReturn(capability);
    when(capability.runId()).thenReturn("active");
    when(capability.composeProjectName()).thenReturn("project");
    when(capability.claimDigest()).thenReturn("claim");
    return fixture;
  }

  private Path writeBinding(String run, String project, String claim, String pin) throws Exception {
    return writeBinding(run, project, claim, pin, "");
  }

  private Path writeBinding(String run, String project, String claim, String pin, String trailing)
      throws Exception {
    var binding = Files.createTempFile(bindingDirectory, "binding-", ".json");
    Files.writeString(
        binding,
        """
        {"runId":"%s","composeProjectName":"%s","claimDigest":"%s","fixtureWebSocketCertificateSha256":"%s"}%n\
        """
                .formatted(run, project, claim, pin)
            + trailing);
    var dos = Files.getFileAttributeView(binding, DosFileAttributeView.class);
    if (Files.getFileAttributeView(binding, PosixFileAttributeView.class) == null && dos != null) {
      readOnlyDosBindings.add(dos);
    }
    setBindingReadOnly(binding, true);
    return binding;
  }

  private static void setBindingReadOnly(Path binding, boolean readOnly) throws Exception {
    var posix = Files.getFileAttributeView(binding, PosixFileAttributeView.class);
    if (posix != null) {
      posix.setPermissions(PosixFilePermissions.fromString(readOnly ? "r--r--r--" : "rw-r--r--"));
    } else {
      var dos = Files.getFileAttributeView(binding, DosFileAttributeView.class);
      assumeTrue(dos != null, "The binding fixture needs a read-only file attribute view");
      dos.setReadOnly(readOnly);
    }
  }

  private static void assertFixtureRefused(
      GameSessionWebSocketHandshakeInterceptor configured, MockHttpServletRequest request) {
    var attributes = new HashMap<String, Object>();
    var response = new MockHttpServletResponse();

    assertThat(fixtureHandshake(configured, request, attributes, response)).isFalse();
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(attributes).doesNotContainKey(AuthenticatedDirectTextIngress.ATTRIBUTE);
  }

  @Test
  void claimedFixtureWebSocketUsesItsOwnPinnedCertificateAndServerCoordinates() throws Exception {
    byte[] leaf = {1, 2, 3};
    @SuppressWarnings("unchecked")
    ObjectProvider<RunOwnedCanonicalLaunchPreparationOwner> fixture = mock(ObjectProvider.class);
    var preparation = mock(RunOwnedCanonicalLaunchPreparationOwner.class);
    var evidence = mock(RunOwnedInitialAdmissionLaunchEvidence.class);
    when(fixture.getObject()).thenReturn(preparation);
    when(preparation.loadFixedVerifiedEvidence()).thenReturn(evidence);
    var environment = new MockEnvironment().withProperty(PreV1GateWaivers.PROPERTY, "true");
    var configured =
        new GameSessionWebSocketHandshakeInterceptor(
            true, 8444, "test", certificateDigest(leaf), environment, fixture);
    var request = fixtureWebSocketRequest(8444, leaf);
    request.addHeader(GameSessionWebSocketHandshakeInterceptor.TRANSPORT_SESSION_HEADER, "12345");
    request.addHeader(GameSessionWebSocketHandshakeInterceptor.CONNECT_CONTEXT_HEADER, "untrusted");
    request.addHeader("X-Client-IP", "203.0.113.7");
    var attributes = new HashMap<String, Object>();

    assertThat(fixtureHandshake(configured, request, attributes, new MockHttpServletResponse()))
        .isTrue();

    verify(preparation).loadFixedVerifiedEvidence();
    verify(evidence).requireVerifiedFixture();
    var ingress =
        (AuthenticatedDirectTextIngress) attributes.get(AuthenticatedDirectTextIngress.ATTRIBUTE);
    assertThat(ingress.loginTransport())
        .isEqualTo(
            GameplayLoginTransportClass.GAMEPLAY_LOGIN_TRANSPORT_CLASS_RUN_OWNED_FIXTURE_WEBSOCKET);
    assertThat(ingress.clientAddress()).isEqualTo("127.0.0.1");
    assertThat(ingress.transport().transportSessionId()).isNotEqualTo("12345");
    assertThat(attributes)
        .doesNotContainKey(GameSessionWebSocketHandshakeInterceptor.CONNECT_CONTEXT_ATTR);
  }

  @Test
  void fixtureWebSocketRefusesUnpinnedLeafAndOrdinaryConnectorBeforeReadingFixture()
      throws Exception {
    byte[] leaf = {1, 2, 3};
    Runnable verifyFixture = mock(Runnable.class);
    var configured =
        new GameSessionWebSocketHandshakeInterceptor(
            true, 8444, "test", certificateDigest(leaf), verifyFixture);
    for (var request :
        List.of(
            fixtureWebSocketRequest(8080, leaf), fixtureWebSocketRequest(8444, new byte[] {6}))) {
      var attributes = new HashMap<String, Object>();
      var response = new MockHttpServletResponse();
      assertThat(fixtureHandshake(configured, request, attributes, response)).isFalse();
      assertThat(response.getStatus()).isEqualTo(403);
      assertThat(attributes).doesNotContainKey(AuthenticatedDirectTextIngress.ATTRIBUTE);
    }
    verifyNoInteractions(verifyFixture);
  }

  @Test
  void fixtureWebSocketRefusesWhenRunOwnedLaunchEvidenceIsUnavailable() throws Exception {
    byte[] leaf = {1, 2, 3};
    var configured =
        new GameSessionWebSocketHandshakeInterceptor(
            true,
            8444,
            "test",
            certificateDigest(leaf),
            () -> {
              throw new IllegalStateException("unavailable");
            });
    var attributes = new HashMap<String, Object>();
    var response = new MockHttpServletResponse();

    assertThat(
            fixtureHandshake(configured, fixtureWebSocketRequest(8444, leaf), attributes, response))
        .isFalse();
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(attributes).doesNotContainKey(AuthenticatedDirectTextIngress.ATTRIBUTE);
  }

  private static boolean fixtureHandshake(
      GameSessionWebSocketHandshakeInterceptor configured,
      MockHttpServletRequest request,
      Map<String, Object> attributes,
      MockHttpServletResponse response) {
    return configured.beforeHandshake(
        new ServletServerHttpRequest(request),
        new ServletServerHttpResponse(response),
        null,
        attributes);
  }

  private static MockHttpServletRequest fixtureWebSocketRequest(int port, byte[] leaf)
      throws Exception {
    var request =
        new MockHttpServletRequest("GET", AuthenticatedDirectTextIngress.FIXTURE_WEBSOCKET_PATH);
    request.setSecure(true);
    request.setLocalPort(port);
    request.setRemoteAddr("127.0.0.1");
    var certificate = mock(X509Certificate.class);
    when(certificate.getExtendedKeyUsage()).thenReturn(List.of("1.3.6.1.5.5.7.3.2"));
    when(certificate.getEncoded()).thenReturn(leaf);
    request.setAttribute(
        "jakarta.servlet.request.X509Certificate", new X509Certificate[] {certificate});
    return request;
  }

  private static String certificateDigest(byte[] leaf) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(leaf));
  }

  @Test
  void explicitNumericTransportSessionIdIsPreserved() {
    Map<String, Object> attributes = handshakeAttributes("12345");

    assertThat(attributes.get(GameSessionWebSocketHandshakeInterceptor.SESSION_ID_ATTR))
        .isEqualTo("12345");
  }

  @Test
  void explicitOpaqueTransportSessionIdIsNormalizedToStableNumericSessionId() {
    Map<String, Object> first = handshakeAttributes("web-session-alpha");
    Map<String, Object> second = handshakeAttributes("web-session-alpha");

    String firstSessionId =
        (String) first.get(GameSessionWebSocketHandshakeInterceptor.SESSION_ID_ATTR);
    String secondSessionId =
        (String) second.get(GameSessionWebSocketHandshakeInterceptor.SESSION_ID_ATTR);

    assertThat(firstSessionId).matches("\\d+");
    assertThat(secondSessionId).isEqualTo(firstSessionId);
  }

  private Map<String, Object> handshakeAttributes(String transportSessionId) {
    MockHttpServletRequest servletRequest = new MockHttpServletRequest("GET", "/ws/game");
    servletRequest.addHeader(
        GameSessionWebSocketHandshakeInterceptor.TRANSPORT_SESSION_HEADER, transportSessionId);
    ServletServerHttpRequest request = new ServletServerHttpRequest(servletRequest);
    ServerHttpResponse response = new ServletServerHttpResponse(new MockHttpServletResponse());
    Map<String, Object> attributes = new HashMap<>();

    interceptor.beforeHandshake(request, response, null, attributes);
    return attributes;
  }

  @Test
  void firstPartyHandoffDoesNotTreatRawRoutingHeadersAsLogicalAuthority() {
    MockHttpServletRequest servlet = new MockHttpServletRequest("GET", "/ws/game");
    servlet.addHeader(GameSessionWebSocketHandshakeInterceptor.TRANSPORT_SESSION_HEADER, "12345");
    servlet.addHeader(
        GameSessionWebSocketHandshakeInterceptor.CONNECT_CONTEXT_HEADER, "signed-context");
    servlet.addHeader(GameSessionWebSocketHandshakeInterceptor.TENANT_HEADER, "999");
    servlet.addHeader(GameSessionWebSocketHandshakeInterceptor.GAME_INSTANCE_HEADER, "888");
    servlet.addHeader(GameSessionWebSocketHandshakeInterceptor.WORLD_SLUG_HEADER, "untrusted");
    servlet.addHeader(GameSessionWebSocketHandshakeInterceptor.REALM_SLUG_HEADER, "untrusted");
    servlet.addHeader(GameSessionWebSocketHandshakeInterceptor.POINTER_VERSION_HEADER, "777");
    Map<String, Object> attributes = new HashMap<>();
    interceptor.beforeHandshake(
        new ServletServerHttpRequest(servlet),
        new ServletServerHttpResponse(new MockHttpServletResponse()),
        null,
        attributes);
    assertThat(attributes)
        .containsEntry(
            GameSessionWebSocketHandshakeInterceptor.CONNECTION_MODE_ATTR, "first_party_web");
    assertThat(attributes)
        .doesNotContainKeys(
            GameSessionWebSocketHandshakeInterceptor.TENANT_ID_ATTR,
            GameSessionWebSocketHandshakeInterceptor.BOOTSTRAP_GAME_INSTANCE_ATTR,
            GameSessionWebSocketHandshakeInterceptor.WORLD_SLUG_ATTR,
            GameSessionWebSocketHandshakeInterceptor.REALM_SLUG_ATTR,
            GameSessionWebSocketHandshakeInterceptor.POINTER_VERSION_ATTR);
  }

  @Test
  void preservesCanonicalProxyConnectionIdOnlyForAuthenticatedGatewayOnDedicatedListener()
      throws Exception {
    String proxyConnectionId = "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814";
    MockHttpServletRequest servlet =
        authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    Map<String, Object> attributes = new HashMap<>();

    boolean accepted =
        new GameSessionWebSocketHandshakeInterceptor(true, 8444, "test")
            .beforeHandshake(
                new ServletServerHttpRequest(servlet),
                new ServletServerHttpResponse(new MockHttpServletResponse()),
                null,
                attributes);

    assertThat(accepted).isTrue();
    assertThat(attributes.get(AuthenticatedDirectTextIngress.ATTRIBUTE))
        .isInstanceOf(AuthenticatedDirectTextIngress.class);

    ObservedDirectTextTransport observed =
        (ObservedDirectTextTransport)
            attributes.get(
                GameSessionWebSocketHandshakeInterceptor.OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR);
    assertThat(observed.proxyConnectionId()).isEqualTo(UUID.fromString(proxyConnectionId));
    assertThat(observed.transportSessionId())
        .isEqualTo(attributes.get(GameSessionWebSocketHandshakeInterceptor.SESSION_ID_ATTR));
    assertThat(observed.transportSessionId()).matches("\\d+");
    assertThat(observed.transportSessionId()).isNotEqualTo(proxyConnectionId);
  }

  @Test
  void canonicalizesLiteralIpv6WithoutAddressResolution() throws Exception {
    var request = authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    request.removeHeader("X-Client-IP");
    request.addHeader("X-Client-IP", "2001:db8::7");
    Map<String, Object> attributes = new HashMap<>();
    assertThat(
            new GameSessionWebSocketHandshakeInterceptor(true, 8444, "test")
                .beforeHandshake(
                    new ServletServerHttpRequest(request),
                    new ServletServerHttpResponse(new MockHttpServletResponse()),
                    null,
                    attributes))
        .isTrue();
    var ingress =
        (AuthenticatedDirectTextIngress) attributes.get(AuthenticatedDirectTextIngress.ATTRIBUTE);
    assertThat(ingress.clientAddress()).isEqualTo("2001:db8:0:0:0:0:0:7");
  }

  @Test
  void rejectsSpoofedHeadersWrongWorkloadsNamespacesAndPublicListener() throws Exception {
    for (String peer :
        List.of(
            "spiffe://firemud/ns/test/sa/account-service",
            "spiffe://firemud/ns/other/sa/spring-cloud-gateway")) {
      var request = authenticatedRequest(peer);
      assertRejected(request);
    }
    var plain = authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    plain.setSecure(false);
    assertRejected(plain);
    var publicPort = authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    publicPort.setLocalPort(8080);
    assertRejected(publicPort);
    var duplicate = authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    duplicate.addHeader("X-Client-IP", "198.51.100.9");
    assertRejected(duplicate);
    var duplicateMode = authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    duplicateMode.addHeader("X-Firemud-Connection-Mode", "first_party_web");
    assertRejected(duplicateMode);
    var transportOverride =
        authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    transportOverride.addHeader(
        GameSessionWebSocketHandshakeInterceptor.TRANSPORT_SESSION_HEADER, "999999");
    assertRejected(transportOverride);
  }

  @Test
  void rejectsMissingCertificateClientAuthEkuAndSpiffeSan() throws Exception {
    var missingCertificate =
        authenticatedRequest("spiffe://firemud/ns/test/sa/spring-cloud-gateway");
    missingCertificate.removeAttribute("jakarta.servlet.request.X509Certificate");
    assertRejected(missingCertificate);

    assertRejected(
        authenticatedRequest(
            List.of(List.of(6, "spiffe://firemud/ns/test/sa/spring-cloud-gateway")),
            "1.3.6.1.5.5.7.3.1"));
    assertRejected(authenticatedRequest(List.of(), "1.3.6.1.5.5.7.3.2"));
  }

  private void assertRejected(MockHttpServletRequest request) {
    var attributes = new HashMap<String, Object>();
    var response = new MockHttpServletResponse();
    assertThat(
            new GameSessionWebSocketHandshakeInterceptor(true, 8444, "test")
                .beforeHandshake(
                    new ServletServerHttpRequest(request),
                    new ServletServerHttpResponse(response),
                    null,
                    attributes))
        .isFalse();
    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(attributes)
        .doesNotContainKeys(
            AuthenticatedDirectTextIngress.ATTRIBUTE,
            GameSessionWebSocketHandshakeInterceptor.OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR);
  }

  private static MockHttpServletRequest authenticatedRequest(String peer) throws Exception {
    return authenticatedRequest(List.of(List.of(6, peer)), "1.3.6.1.5.5.7.3.2");
  }

  private static MockHttpServletRequest authenticatedRequest(
      List<List<?>> subjectAlternativeNames, String keyUsage) throws Exception {
    var request = new MockHttpServletRequest("GET", "/ws/game/tcp");
    request.setSecure(true);
    request.setLocalPort(8444);
    var certificate = mock(X509Certificate.class);
    when(certificate.getExtendedKeyUsage()).thenReturn(List.of(keyUsage));
    when(certificate.getSubjectAlternativeNames()).thenReturn(subjectAlternativeNames);
    request.setAttribute(
        "jakarta.servlet.request.X509Certificate", new X509Certificate[] {certificate});
    request.addHeader("X-Client-IP", "203.0.113.7");
    request.addHeader("X-Firemud-Connection-Mode", "trusted_tcp_proxy");
    request.addHeader("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814");
    return request;
  }

  @Test
  void omitsObservationForMalformedProxyIdOrNonProxyMode() {
    assertNoObservation("trusted_tcp_proxy", "not-a-uuid");
    assertNoObservation("first_party_web", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814");
    assertNoObservation("trusted_tcp_proxy", "9FB38C88-2F1D-42AA-8E0B-7EB69CAF8814");
    assertNoObservation("trusted_tcp_proxy", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814", true);
  }

  private void assertNoObservation(String mode, String proxyConnectionId) {
    assertNoObservation(mode, proxyConnectionId, false);
  }

  private void assertNoObservation(
      String mode, String proxyConnectionId, boolean includeConnectContext) {
    MockHttpServletRequest servlet = new MockHttpServletRequest("GET", "/ws/game");
    servlet.addHeader(GameSessionWebSocketHandshakeInterceptor.CONNECTION_MODE_HEADER, mode);
    servlet.addHeader(
        GameSessionWebSocketHandshakeInterceptor.PROXY_CONNECTION_HEADER, proxyConnectionId);
    if (includeConnectContext) {
      servlet.addHeader(
          GameSessionWebSocketHandshakeInterceptor.CONNECT_CONTEXT_HEADER, "untrusted-context");
    }
    Map<String, Object> attributes = new HashMap<>();

    interceptor.beforeHandshake(
        new ServletServerHttpRequest(servlet),
        new ServletServerHttpResponse(new MockHttpServletResponse()),
        null,
        attributes);

    assertThat(attributes)
        .doesNotContainKey(
            GameSessionWebSocketHandshakeInterceptor.OBSERVED_DIRECT_TEXT_TRANSPORT_ATTR);
  }
}
