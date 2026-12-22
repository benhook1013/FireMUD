package net.firedevops.firemud.accountservice.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.lettuce.core.RedisURI;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.accountservice.service.session.LettuceAccountCoordinationPinnedConnectionProvider;
import net.firedevops.firemud.common.config.InstalledPlayCoordinationTls;
import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

/** Controlled configuration proof only; no production credentials or protected mounts are read. */
class AccountGameplayLoginProtectedSourcesConfigurationTest {
  static final String API_PATH = "/etc/firemud/account-jwt-api/binding.json";
  private final AccountGameplayLoginProtectedSourcesConfiguration configuration =
      new AccountGameplayLoginProtectedSourcesConfiguration();

  @Test
  void installedCoordinationTrustUsesPinnedCaOnlyInTheHeldKindScope() throws Exception {
    var ca = LoopbackMtlsTestPki.createInProcess("Coordination Test CA").caCertificate();
    String derBase64 = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(ca.getEncoded());
    byte[] pem =
        ("-----BEGIN CERTIFICATE-----\n" + derBase64 + "\n-----END CERTIFICATE-----\n")
            .getBytes(StandardCharsets.US_ASCII);
    var environment = new MockEnvironment().withProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE", "dev");
    environment.setActiveProfiles("installed-play-kind");
    String configuredUri = "rediss://account_coord_app:password@redis-coord:6380/0";
    var uri =
        AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            configuredUri, 500);
    String encoded = Base64.getEncoder().encodeToString(pem);
    String pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pem));
    var options = InstalledPlayCoordinationTls.options(uri, environment, encoded, pin);
    assertThat(options.orElseThrow().createSslContextBuilder().build()).isNotNull();
    assertThat(uri.isVerifyPeer()).isTrue();
    var previousPort =
        AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            configuredUri.replace(":6380/", ":6379/"), 500);
    assertThatThrownBy(
            () -> InstalledPlayCoordinationTls.options(previousPort, environment, encoded, pin))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();

    var waivers = new StaticListableBeanFactory().getBeanProvider(PreV1GateWaivers.class);
    var pinnedOptions = options.orElseThrow();
    try (var trustOptions = mockStatic(InstalledPlayCoordinationTls.class);
        var dedicatedProvider =
            mockConstruction(
                LettuceAccountCoordinationPinnedConnectionProvider.class,
                (mock, context) -> {
                  assertThat(context.arguments()).hasSize(2);
                  assertThat(context.arguments().get(1)).isSameAs(pinnedOptions);
                  var forwarded = (RedisURI) context.arguments().getFirst();
                  assertThat(forwarded.getHost()).isEqualTo("redis-coord");
                  assertThat(forwarded.isVerifyPeer()).isTrue();
                })) {
      trustOptions
          .when(() ->
              InstalledPlayCoordinationTls.options(
                  any(RedisURI.class), eq(environment), eq(encoded), eq(pin)))
          .thenReturn(options);
      assertThat(
              configuration.accountGameplayLoginCoordinationConnections(
                  configuredUri, 500, encoded, pin, environment, waivers))
          .isSameAs(dedicatedProvider.constructed().getFirst());
    }

    assertThatThrownBy(
            () -> InstalledPlayCoordinationTls.options(uri, environment, encoded, "0".repeat(64)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
    assertThatThrownBy(() -> InstalledPlayCoordinationTls.options(uri, environment, encoded, ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
    var plaintext =
        AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            "redis://account_coord_app:password@redis-coord:6380/0", 500, true);
    assertThatThrownBy(
            () -> InstalledPlayCoordinationTls.options(plaintext, environment, encoded, pin))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
    environment.setActiveProfiles("installed-play-kind", "prod");
    assertThatThrownBy(() -> InstalledPlayCoordinationTls.options(uri, environment, encoded, pin))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
    environment.setActiveProfiles("installed-play-kind");
    assertThatThrownBy(() -> InstalledPlayCoordinationTls.options(uri, environment, "", ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Installed PLAY Coordination CA trust is invalid")
        .hasNoCause();
  }

  @Test
  void installedCoordinationTlsContextTrustsOnlyTheConfiguredCa() throws Exception {
    String host = "redis-coord";
    var serverSpec =
        new LoopbackMtlsTestPki.IdentitySpec(
            "coordination", "spiffe://firemud/ns/dev/sa/redis-coord", true);
    var trusted =
        LoopbackMtlsTestPki.createInProcessForServerAuthority(
            "Pinned Coordination Test CA", host, serverSpec);
    var untrusted =
        LoopbackMtlsTestPki.createInProcessForServerAuthority(
            "Untrusted Coordination Test CA", host, serverSpec);
    String derBase64 =
        Base64.getMimeEncoder(64, new byte[] {'\n'})
            .encodeToString(trusted.caCertificate().getEncoded());
    byte[] pem =
        ("-----BEGIN CERTIFICATE-----\n" + derBase64 + "\n-----END CERTIFICATE-----\n")
            .getBytes(StandardCharsets.US_ASCII);
    var environment = new MockEnvironment().withProperty("FIREMUD_GRPC_WORKLOAD_NAMESPACE", "dev");
    environment.setActiveProfiles("installed-play-kind");
    var uri =
        AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            "rediss://account_coord_app:test-only-password@redis-coord:6380/0", 500);
    var options =
        InstalledPlayCoordinationTls.options(
            uri,
            environment,
            Base64.getEncoder().encodeToString(pem),
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(pem)));
    // Exercise the actual options' trust manager using two in-memory TLS engines, no socket.
    SslContext clientContext =
        options.orElseThrow().createSslContextBuilder().sslProvider(SslProvider.JDK).build();
    finishHandshake(clientContext, trusted, host, uri.getPort());
    assertThatThrownBy(() -> finishHandshake(clientContext, untrusted, host, uri.getPort()))
        .isInstanceOf(SSLException.class);
  }

  private static void finishHandshake(
      SslContext clientContext, LoopbackMtlsTestPki.Pki serverPki, String host, int port)
      throws SSLException {
    var identity = serverPki.identity("coordination");
    var serverContext =
        SslContextBuilder.forServer(
                identity.privateKey(), identity.certificate(), serverPki.caCertificate())
            .sslProvider(SslProvider.JDK)
            .build();
    var client = clientContext.newEngine(UnpooledByteBufAllocator.DEFAULT, host, port);
    var server = serverContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
    var params = client.getSSLParameters();
    params.setEndpointIdentificationAlgorithm("HTTPS");
    client.setSSLParameters(params);
    client.beginHandshake();
    server.beginHandshake();
    ByteBuffer toServer = ByteBuffer.allocate(64 * 1024);
    ByteBuffer toClient = ByteBuffer.allocate(64 * 1024);
    for (int i = 0; i < 256; i++) {
      if (handshakeFinished(client) && handshakeFinished(server)) {
        assertThat(client.getSession().getPeerCertificates()).contains(identity.certificate());
        assertThat(client.isInboundDone()).isFalse();
        assertThat(client.isOutboundDone()).isFalse();
        return;
      }
      handshakeStep(client, toClient, toServer);
      handshakeStep(server, toServer, toClient);
    }
    throw new AssertionError("In-memory Coordination TLS handshake did not settle");
  }

  private static boolean handshakeFinished(SSLEngine engine) {
    return engine.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
  }

  private static void handshakeStep(SSLEngine engine, ByteBuffer incoming, ByteBuffer outgoing)
      throws SSLException {
    switch (engine.getHandshakeStatus()) {
      case NEED_TASK -> {
        for (Runnable task; (task = engine.getDelegatedTask()) != null; ) {
          task.run();
        }
      }
      case NEED_WRAP -> checkHandshakeResult(engine.wrap(ByteBuffer.allocate(0), outgoing));
      case NEED_UNWRAP, NEED_UNWRAP_AGAIN -> {
        if (incoming.position() == 0
            && engine.getHandshakeStatus() != SSLEngineResult.HandshakeStatus.NEED_UNWRAP_AGAIN) {
          return;
        }
        incoming.flip();
        try {
          checkHandshakeResult(engine.unwrap(incoming, ByteBuffer.allocate(64 * 1024)));
        } finally {
          incoming.compact();
        }
      }
      default -> {
        // The peer may still need to finish its handshake.
      }
    }
  }

  private static void checkHandshakeResult(SSLEngineResult result) throws SSLException {
    if (result.getStatus() == SSLEngineResult.Status.CLOSED) {
      throw new SSLException("In-memory TLS engine closed during handshake");
    }
    if (result.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
      throw new AssertionError("Unexpected TLS handshake buffer overflow");
    }
  }

  @Test
  void plaintextCoordinationIsAcceptedOnlyUnderPreV1Waiver() {
    String plaintext = "redis://account_coord_app:test-only-password@redis-coord:6379/0";
    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
            AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
                plaintext, 875))
        .isInstanceOf(IllegalArgumentException.class);

    RedisURI waived =
        AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            plaintext, 875, true);

    assertThat(waived.isSsl()).isFalse();
    assertThat(waived.getHost()).isEqualTo("redis-coord");
  }

  @Test
  void dedicatedUriRetainsExplicitTlsAclDatabaseAndCommandDeadline() {
    RedisURI uri =
        AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
            "rediss://account_coord_app:test-only-password@coordination.example.invalid:6380/0",
            875);

    assertThat(uri.getHost()).isEqualTo("coordination.example.invalid");
    assertThat(uri.getPort()).isEqualTo(6380);
    assertThat(uri.getDatabase()).isZero();
    assertThat(uri.isSsl()).isTrue();
    assertThat(uri.isVerifyPeer()).isTrue();
    var credentials =
        uri.getCredentialsProvider().resolveCredentials().block(Duration.ofSeconds(1));
    assertThat(credentials).isNotNull();
    assertThat(credentials.getUsername()).isEqualTo("account_coord_app");
    assertThat(credentials.getPassword()).containsExactly("test-only-password".toCharArray());
    assertThat(uri.getTimeout()).isEqualTo(Duration.ofMillis(875));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "redis://account_coord_app:secret@coordination.example.invalid:6380/0",
        "rediss://default:secret@coordination.example.invalid:6380/0",
        "rediss://account_coord_app:@coordination.example.invalid:6380/0",
        "rediss://account_coord_app:secret@coordination.example.invalid/0",
        "rediss://account_coord_app:secret@coordination.example.invalid:6380",
        "rediss://account_coord_app:secret@coordination.example.invalid:6380/1",
        "rediss://account_coord_app:secret@coordination.example.invalid:6380/0?verifyPeer=false",
        "rediss://account_coord_app:secret@coordination.example.invalid:6380/0#extra",
        "rediss://account_coord_app:secret%0a@coordination.example.invalid:6380/0",
        "not a URI containing secret"
      })
  void refusesMissingAmbiguousOrWeakerUriWithoutRetainingCredentialCauses(String uri) {
    assertThatThrownBy(() ->
            AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(uri, 500))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Protected Account gameplay LOGIN configuration required")
        .hasNoCause();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1, 60_001})
  void commandDeadlineMustBeExplicitAndBounded(int timeout) {
    assertThatThrownBy(() ->
            AccountGameplayLoginProtectedSourcesConfiguration.requiredCoordinationUri(
                "rediss://account_coord_app:secret@coordination.example.invalid:6380/0", timeout))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
  }

  @Test
  void accountAcknowledgementsCannotUseTheGameSessionSingleNodeException() {
    var ack = configuration.accountGameplayLoginAcknowledgements(1, 2, 750);
    assertThat(ack.requiredLocalAofCount()).isEqualTo(1);
    assertThat(ack.requiredReplicaAofCount()).isEqualTo(2);
    assertThat(ack.timeoutMillis()).isEqualTo(750);
    assertThatThrownBy(() -> configuration.accountGameplayLoginAcknowledgements(1, 0, 750))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> configuration.accountGameplayLoginAcknowledgements(0, 1, 750))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> configuration.accountGameplayLoginAcknowledgements(1, 1, 0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void protectedApiAndMaterializerMustMatchTheConfiguredNamespaceAndIncarnations() {
    var trust = mock(AccountJwtSignerMaterializerTrustBinding.class);
    when(trust.current()).thenReturn(Optional.of(materializerBinding()));
    try (var construction =
        mockConstruction(
            AccountJwtJwksApiBinding.class,
            (api, context) -> when(api.current()).thenReturn(apiBinding("test", "cluster-a")))) {
      assertThat(
              new AccountProtectedJwksSourceConfiguration()
                  .accountPublicJwksApiBinding(trust, API_PATH, "test"))
          .isSameAs(construction.constructed().getFirst());
      assertThatThrownBy(() ->
              new AccountProtectedJwksSourceConfiguration()
                  .accountPublicJwksApiBinding(trust, API_PATH, "other"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasNoCause();
    }
    try (var construction =
        mockConstruction(
            AccountJwtJwksApiBinding.class,
            (api, context) ->
                when(api.current()).thenReturn(apiBinding("test", "other-cluster")))) {
      assertThatThrownBy(() ->
              new AccountProtectedJwksSourceConfiguration()
                  .accountPublicJwksApiBinding(trust, API_PATH, "test"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasNoCause();
      assertThat(construction.constructed()).hasSize(1);
    }
  }

  @Test
  void missingWithdrawnOrAlternateProtectedSourcesNeverProduceAnApiBinding() {
    var trust = mock(AccountJwtSignerMaterializerTrustBinding.class);
    when(trust.current()).thenReturn(Optional.empty());
    try (var construction = mockConstruction(AccountJwtJwksApiBinding.class)) {
      assertThatThrownBy(() ->
              new AccountProtectedJwksSourceConfiguration()
                  .accountPublicJwksApiBinding(trust, API_PATH, "test"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasNoCause();
      assertThat(construction.constructed()).hasSize(1);
    }
    when(trust.current()).thenReturn(Optional.of(materializerBinding()));
    try (var construction =
        mockConstruction(
            AccountJwtJwksApiBinding.class,
            (api, context) ->
                when(api.current())
                    .thenThrow(new AccountJwtJwksApiBinding.BindingRejectedException()))) {
      assertThatThrownBy(() ->
              new AccountProtectedJwksSourceConfiguration()
                  .accountPublicJwksApiBinding(trust, API_PATH, "test"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasNoCause();
      assertThat(construction.constructed()).hasSize(1);
    }
    assertThatThrownBy(() ->
            new AccountProtectedJwksSourceConfiguration()
                .accountPublicJwksApiBinding(trust, "/alternate/binding", "test"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() ->
            new AccountProtectedJwksSourceConfiguration()
                .accountPublicJwksApiBinding(trust, API_PATH, ""))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "relative/keyring", "/run/../other/keyring"})
  void missingRelativeOrUnnormalizedMountSelectorsFail(String path) {
    assertThatThrownBy(() -> AccountGameplayLoginProtectedSourcesConfiguration.requiredMount(path))
        .isInstanceOf(IllegalArgumentException.class)
        .hasNoCause();
  }

  static AccountJwtSignerMaterializerTrustBinding.Binding materializerBinding() {
    String clusterUid = "11111111-1111-4111-8111-111111111111";
    String namespaceUid = "22222222-2222-4222-8222-222222222222";
    String peer = "spiffe://firemud/ns/test/sa/account-jwt-signer-materializer";
    List<String> pins = List.of("a".repeat(64));
    String digest =
        AccountJwtSignerMaterializerTrustBinding.computeBindingDigest(
            "test-revision", "test", "cluster-a", "test", clusterUid, namespaceUid, peer, pins);
    return new AccountJwtSignerMaterializerTrustBinding.Binding(
        "test", "cluster-a", "test", clusterUid, namespaceUid, peer, pins, "test-revision", digest);
  }

  @SuppressFBWarnings(
      value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
      justification =
          "Fixed nonexistent paths identify controlled API metadata in this wiring-only test; no protected mount, token or certificate is read.")
  static AccountJwtJwksApiBinding.ParsedBinding apiBinding(String namespace, String cluster) {
    var trust = materializerBinding();
    return new AccountJwtJwksApiBinding.ParsedBinding(
        "test-api-revision",
        trust.environmentId(),
        cluster,
        URI.create("https://api.example.invalid:6443/"),
        "api.example.invalid",
        Path.of("/not-read-by-configuration-test/serving-ca.pem"),
        "b".repeat(64),
        Path.of("/not-read-by-configuration-test/token"),
        namespace,
        trust.expectedClusterIncarnationUid(),
        trust.expectedNamespaceUid(),
        "system:serviceaccount:" + namespace + ":account-service",
        "c".repeat(64));
  }
}
