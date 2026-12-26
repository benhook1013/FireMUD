package net.firedevops.firemud.common.firstwalk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerTransportFilter;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.ClientCalls;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509ExtendedKeyManager;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.LoggingInterceptor;
import net.firedevops.firemud.common.grpc.MetricsInterceptor;
import net.firedevops.firemud.common.grpc.TracingInterceptor;
import net.firedevops.firemud.test.FirstWalkTestInstall;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.worldmanagement.v1.PingRequest;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/** Real TLS handshakes with a private listener's own credentials before and after a renewal. */
class FirstWalkWorkloadKeysTest {
  private static final String WORLD = "world-management-service";
  private static final String RENEWED = WORLD + "#renewed";
  private static final String RENEWED_AGAIN = WORLD + "#renewed-again";
  private static final String SERVER_ONLY = WORLD + "#server-only";
  private static final String LOCALHOST_ONLY = WORLD + "#localhost-only";
  private static final String STRANGER = "account-service";
  private static final String CALLER = "game-session-service";
  @TempDir Path temporary;
  private LoopbackMtlsTestPki.Pki pki;
  private FirstWalkTestInstall install;
  private Server server;
  private final List<X509Certificate> callers = new CopyOnWriteArrayList<>();

  @BeforeEach
  void mount() throws Exception {
    pki =
        LoopbackMtlsTestPki.createWorkloadsInProcess(
            "first-walk-renewal-ca",
            "playable-dev",
            WORLD,
            RENEWED,
            RENEWED_AGAIN,
            SERVER_ONLY,
            LOCALHOST_ONLY,
            STRANGER,
            CALLER);
    install = FirstWalkTestInstall.create(temporary, pki, WORLD);
  }

  @AfterEach
  void stop() {
    if (server != null) server.shutdownNow();
  }

  @Test
  void aRunningListenerPresentsARenewedPairAndNeverAnUnusableOne() throws Exception {
    listen(require());
    assertThat(presented()).isEqualTo(certificate(WORLD));

    // Another workload's pair, then a certificate whose key has not arrived yet.
    mountPair(STRANGER, STRANGER);
    assertThat(presented()).isEqualTo(certificate(WORLD));
    mountPair(RENEWED, WORLD);
    assertThat(presented()).isEqualTo(certificate(WORLD));
    // The same pair also opens this workload's own channels, so a listener's use is not enough.
    mountPair(SERVER_ONLY, SERVER_ONLY);
    assertThat(presented()).isEqualTo(certificate(WORLD));
    // Its callers know the workload by its name inside the cluster.
    mountPair(LOCALHOST_ONLY, LOCALHOST_ONLY);
    assertThat(presented()).isEqualTo(certificate(WORLD));

    mountPair(RENEWED, RENEWED);
    assertThat(presented()).isEqualTo(certificate(RENEWED));
    Files.delete(Path.of(install.tls().getCertChain()));
    assertThat(presented()).isEqualTo(certificate(RENEWED));
  }

  @Test
  void anExistingChannelPresentsTheRenewedPairOnItsNextConnection() throws Exception {
    var workload = require();
    listen(workload);
    // A publication listener makes its own factory and copies its settings; neither may lose this.
    var channel =
        new GrpcChannelFactory()
            .buildChannelWithoutRetries(
                "localhost:" + server.getPort(), 1, workload.tls().copy(), true);
    try {
      assertThat(ping(channel)).isEqualTo(Status.Code.UNIMPLEMENTED);
      mountPair(RENEWED, RENEWED);
      // A restarted listener knows no earlier TLS session, so the channel shows its pair again.
      int port = server.getPort();
      server.shutdownNow().awaitTermination();
      listen(workload, port);
      channel.enterIdle();
      assertThat(ping(channel)).isEqualTo(Status.Code.UNIMPLEMENTED);
    } finally {
      channel.shutdownNow();
    }
    // The channel may also have reconnected by itself before it was made idle.
    assertThat(callers)
        .startsWith(certificate(WORLD))
        .containsOnlyOnce(certificate(WORLD))
        .containsOnly(certificate(WORLD), certificate(RENEWED));
  }

  /** TLS chooses an alias first and asks for its key and certificate later. */
  @Test
  void aHandshakeKeepsThePairItChoseHoweverManyRenewalsFollow() throws Exception {
    var keys = (X509ExtendedKeyManager) require().keys().getKeyManagers()[0];
    var chosen = keys.chooseEngineServerAlias("RSA", null, null);
    mountPair(RENEWED, RENEWED);
    var renewed = keys.chooseEngineServerAlias("RSA", null, null);
    assertThat(renewed).isNotEqualTo(chosen);
    mountPair(RENEWED_AGAIN, RENEWED_AGAIN);
    assertThat(keys.chooseEngineServerAlias("RSA", null, null)).isNotIn(chosen, renewed);

    assertThat(keys.getCertificateChain(chosen)).containsExactly(certificate(WORLD));
    assertThat(keys.getPrivateKey(chosen)).isEqualTo(pki.identity(WORLD).privateKey());
    assertThat(keys.getCertificateChain(renewed)).containsExactly(certificate(RENEWED));

    mountPair(WORLD, WORLD);
    assertThat(keys.chooseEngineServerAlias("RSA", null, null)).isEqualTo(chosen);
  }

  @Test
  void refusesToStartWithAnotherPairsKey() throws Exception {
    mountPair(WORLD, RENEWED);
    assertThatThrownBy(this::require).hasMessageContaining("do not match this service");
  }

  private void listen(FirstWalkWorkload workload) throws Exception {
    listen(workload, 0);
  }

  private void listen(FirstWalkWorkload workload, int port) throws Exception {
    server =
        Grpc.newServerBuilderForPort(
                port,
                TlsServerCredentials.newBuilder()
                    .keyManager(workload.keys().getKeyManagers())
                    .trustManager(workload.trust().getTrustManagers())
                    .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE)
                    .build())
            .addTransportFilter(
                new ServerTransportFilter() {
                  @Override
                  public Attributes transportReady(Attributes attributes) {
                    try {
                      callers.add(
                          (X509Certificate)
                              attributes.get(Grpc.TRANSPORT_ATTR_SSL_SESSION)
                                  .getPeerCertificates()[0]);
                    } catch (SSLPeerUnverifiedException missing) {
                      throw new IllegalStateException(missing);
                    }
                    return attributes;
                  }
                })
            .build()
            .start();
  }

  private void mountPair(String certificate, String key) throws Exception {
    var tls = install.tls();
    copy(pki.clientProperties(temporary, pki.identity(key)).getPrivateKey(), tls.getPrivateKey());
    copy(
        pki.clientProperties(temporary, pki.identity(certificate)).getCertChain(),
        tls.getCertChain());
  }

  private static void copy(String from, String to) throws Exception {
    Files.copy(Path.of(from), Path.of(to), StandardCopyOption.REPLACE_EXISTING);
  }

  private X509Certificate certificate(String alias) {
    return pki.identity(alias).certificate();
  }

  /** The certificate the listener presents to one new connection. */
  private X509Certificate presented() throws Exception {
    var context = SSLContext.getInstance("TLS");
    context.init(
        pki.keyManagerFactory(pki.identity(CALLER)).getKeyManagers(),
        pki.trustManagerFactory().getTrustManagers(),
        null);
    try (var socket =
        (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", server.getPort())) {
      var parameters = socket.getSSLParameters();
      parameters.setApplicationProtocols(new String[] {"h2"});
      socket.setSSLParameters(parameters);
      socket.setSoTimeout(10_000);
      socket.startHandshake();
      return (X509Certificate) socket.getSession().getPeerCertificates()[0];
    }
  }

  /** The listener has no services, so only a completed handshake answers UNIMPLEMENTED. */
  private static Status.Code ping(ManagedChannel channel) {
    try {
      ClientCalls.blockingUnaryCall(
          channel,
          WorldManagementServiceGrpc.getPingMethod(),
          CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS),
          PingRequest.getDefaultInstance());
      return Status.Code.OK;
    } catch (StatusRuntimeException refused) {
      return refused.getStatus().getCode();
    }
  }

  private FirstWalkWorkload require() {
    var environment = new MockEnvironment();
    for (var property : install.properties()) {
      var pair = property.split("=", 2);
      environment.setProperty(pair[0], pair[1]);
    }
    return FirstWalkWorkload.require(
        environment,
        WORLD,
        install.tls(),
        mock(LoggingInterceptor.class),
        mock(MetricsInterceptor.class),
        mock(TracingInterceptor.class));
  }
}
