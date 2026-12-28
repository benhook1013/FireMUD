package net.firedevops.firemud.springcloudgateway.websocket;

import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import javax.net.ssl.SSLParameters;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.TlsCertificateWatcher;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

/** Dedicated Gateway-to-Game Session mTLS transport using the existing workload TLS material. */
public final class AuthenticatedGameplayWebSocketClient implements AutoCloseable {
  /** Game Session's separate ingress for browser players; the same peers as the TCP one. */
  public static final String FIRST_PARTY_PATH = "/ws/game/web";

  public static final String TCP_READINESS_PATH = "/internal/gameplay/tcp/readiness";
  // The installed test owner holds the complete readiness exchange for up to 20 seconds.
  private static final Duration TCP_READINESS_TIMEOUT = Duration.ofSeconds(22);

  private final CommonGrpcClientProperties tls;
  private final String expectedPeer;
  private final String expectedClient;
  private final URI upstream;
  private final URI firstPartyUpstream;
  private final URI readinessUpstream;
  private final Object publicationLock = new Object();
  private final Runnable beforePublish;
  private volatile Clients clients;
  private TlsCertificateWatcher watcher;
  private boolean closed;

  public AuthenticatedGameplayWebSocketClient(
      CommonGrpcClientProperties properties, String namespace, String upstreamUrl) {
    this(properties, namespace, upstreamUrl, () -> {});
  }

  AuthenticatedGameplayWebSocketClient(
      CommonGrpcClientProperties properties,
      String namespace,
      String upstreamUrl,
      Runnable beforePublish) {
    this.beforePublish = beforePublish;
    tls = properties.copy();
    FileBackedGrpcMtlsPolicy.require(
        tls,
        "Authenticated gameplay WebSocket",
        "Workload TLS material required",
        "Authenticated gameplay requires mutual TLS");
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Exact gameplay workload namespace required");
    upstream = URI.create(upstreamUrl);
    if (!"wss".equals(upstream.getScheme())
        || upstream.getHost() == null
        || upstream.getUserInfo() != null
        || upstream.getQuery() != null
        || upstream.getFragment() != null
        || !"/ws/game/tcp".equals(upstream.getPath()))
      throw new IllegalArgumentException("Dedicated authenticated gameplay wss endpoint required");
    firstPartyUpstream = URI.create("wss://" + upstream.getRawAuthority() + FIRST_PARTY_PATH);
    readinessUpstream = URI.create("https://" + upstream.getRawAuthority() + TCP_READINESS_PATH);
    expectedPeer = "spiffe://firemud/ns/" + namespace + "/sa/game-session-service";
    expectedClient = "spiffe://firemud/ns/" + namespace + "/sa/spring-cloud-gateway";
  }

  public void initialize() throws IOException {
    reload();
    if (isClosed()) return;
    TlsCertificateWatcher newWatcher =
        TlsCertificateWatcher.createAndStart(
            List.of(
                Path.of(tls.getCertChain()),
                Path.of(tls.getPrivateKey()),
                Path.of(tls.getCaCert())),
            () -> {
              try {
                reload();
              } catch (IOException failure) {
                throw new IllegalStateException(
                    "Authenticated gameplay TLS reload failed", failure);
              }
            });
    boolean discardWatcher;
    synchronized (publicationLock) {
      discardWatcher = closed;
      if (!discardWatcher) watcher = newWatcher;
    }
    if (discardWatcher) newWatcher.close();
  }

  void reload() throws IOException {
    if (isClosed()) return;
    try (var input = java.nio.file.Files.newInputStream(Path.of(tls.getCertChain()))) {
      var certificate =
          (java.security.cert.X509Certificate)
              java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(input);
      certificate.checkValidity();
      if (certificate.getExtendedKeyUsage() == null
          || !certificate.getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.2")
          || GrpcPeerIdentity.fromCertificate(certificate)
              .filter(peer -> expectedClient.equals(peer.uri()))
              .isEmpty())
        throw new IllegalArgumentException("Exact Gateway workload client identity required");
    } catch (java.security.cert.CertificateException invalid) {
      throw new IOException("Invalid Gateway workload TLS certificate", invalid);
    }
    var context =
        SslContextBuilder.forClient()
            .keyManager(Path.of(tls.getCertChain()).toFile(), Path.of(tls.getPrivateKey()).toFile())
            .trustManager(Path.of(tls.getCaCert()).toFile())
            .protocols("TLSv1.3", "TLSv1.2")
            .build();
    HttpClient http =
        HttpClient.newConnection()
            .secure(spec ->
                spec.sslContext(context)
                    .handlerConfigurator(handler -> {
                      SSLParameters parameters = handler.engine().getSSLParameters();
                      parameters.setEndpointIdentificationAlgorithm("HTTPS");
                      handler.engine().setSSLParameters(parameters);
                    }))
            .doOnRequest((request, connection) -> {
              SslHandler handler = connection.channel().pipeline().get(SslHandler.class);
              if (handler == null
                  || GrpcPeerIdentity.fromSslSession(handler.engine().getSession())
                      .filter(identity -> expectedPeer.equals(identity.uri()))
                      .isEmpty())
                throw new IllegalStateException("Authenticated Game Session peer required");
            });
    var newClients = new Clients(new ReactorNettyWebSocketClient(http), http);
    beforePublish.run();
    synchronized (publicationLock) {
      if (!closed) clients = newClients;
    }
  }

  private boolean isClosed() {
    synchronized (publicationLock) {
      return closed;
    }
  }

  public Mono<Void> execute(HttpHeaders headers, WebSocketHandler handler) {
    return execute(upstream, headers, handler);
  }

  /** One browser connection; its signed connect context is never offered twice. */
  public Mono<Void> executeFirstParty(HttpHeaders headers, WebSocketHandler handler) {
    return execute(firstPartyUpstream, headers, handler);
  }

  private Mono<Void> execute(URI target, HttpHeaders headers, WebSocketHandler handler) {
    return Mono.defer(() -> {
      Clients current = clients;
      if (current == null) {
        return Mono.error(new IllegalStateException("Authenticated gameplay client unavailable"));
      }
      return current.webSocket().execute(target, headers, handler);
    });
  }

  public Mono<Boolean> checkTcpReadiness() {
    return Mono.defer(() -> {
      Clients current = clients;
      if (current == null) return Mono.just(false);
      return current
          .http()
          .get()
          .uri(readinessUpstream.toASCIIString())
          .response()
          .timeout(TCP_READINESS_TIMEOUT)
          .map(response -> response.status().code() == 204 && clients == current)
          .onErrorReturn(false);
    });
  }

  public URI upstream() {
    return upstream;
  }

  @Override
  public void close() throws IOException {
    TlsCertificateWatcher currentWatcher;
    synchronized (publicationLock) {
      if (closed) return;
      closed = true;
      clients = null;
      currentWatcher = watcher;
      watcher = null;
    }
    if (currentWatcher != null) currentWatcher.close();
  }

  private record Clients(ReactorNettyWebSocketClient webSocket, HttpClient http) {}
}
