package integration.net.firedevops.firemud.springcloudgateway.connecttoken;

import static integration.net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenTestSupport.KEY_ID;
import static integration.net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenTestSupport.grantGateway;
import static integration.net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenTestSupport.redis;
import static integration.net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenTestSupport.token;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.account.v1.AccountBrowserSignInServiceGrpc;
import net.firedevops.firemud.account.v1.BrowserSignInRefusal;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapRequest;
import net.firedevops.firemud.account.v1.IssuePlayerBootstrapResponse;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.redis.contracts.GatewayConnectTokenReplayContract;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.ContextClaims;
import net.firedevops.firemud.springcloudgateway.SpringCloudGatewayApplication;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenAdmissionMonitor;
import net.firedevops.firemud.springcloudgateway.connecttoken.ConnectTokenReplayOwner;
import net.firedevops.firemud.springcloudgateway.connecttoken.GatewayCoordinationConnections;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.NoGrpcServerTestConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.cloud.gateway.filter.ratelimit.RateLimiter;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * A real browser-style socket through the whole running Gateway, its real Redis and its mTLS link.
 * Stand-ins answer Game Session commands and record the origin Account receives for sign-in.
 */
@Testcontainers(disabledWithoutDocker = true)
class BrowserGameplaySocketIntegrationTest {
  private static final String IDENTITY = "spiffe://firemud/ns/playable-dev/sa/";
  private static final String[] PAGE = {"firemud.play", "request-1"};
  private static final String ORIGIN = "https://play.example.test";
  private static final String PASSWORD = "gateway-coordination-test-password";
  private static final Network NETWORK = Network.newNetwork();
  private static final GenericContainer<?> PRIMARY =
      redis(NETWORK).withNetworkAliases("browser-primary").withExposedPorts(6379);
  private static final GenericContainer<?> REPLICA =
      redis(NETWORK, "--replicaof", "browser-primary", "6379").dependsOn(PRIMARY);
  private static final Queue<ContextClaims> PLAYERS = new ConcurrentLinkedQueue<>();
  private static final Queue<String> PEERS = new ConcurrentLinkedQueue<>();
  private static final Queue<String> SIGN_INS = new ConcurrentLinkedQueue<>();
  private static final Queue<String> COOKIES = new ConcurrentLinkedQueue<>();

  @TempDir static Path directory;
  private static LoopbackMtlsTestPki.Pki pki;
  private static KeyPair accountKeys;
  private static KeyPair gatewayKeys;
  private static DisposableServer gameSession;
  private static Server account;
  private static ConfigurableApplicationContext gateway;
  private static int port;
  private static long fence;

  @BeforeAll
  static void start() throws Exception {
    PRIMARY.start();
    REPLICA.start();
    var administrator = RedisClient.create(uri(null));
    try (var connection = administrator.connect()) {
      grantGateway(connection, PASSWORD);
    } finally {
      administrator.shutdown();
    }
    var generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(3072);
    accountKeys = generator.generateKeyPair();
    gatewayKeys = generator.generateKeyPair();
    pki =
        LoopbackMtlsTestPki.createInProcess(
            "browser-workload-ca",
            identity("account", "account-service", true),
            identity("game-session", "game-session-service", true),
            identity("gateway-listener", "spring-cloud-gateway", true),
            identity("gateway-bridge", "spring-cloud-gateway", false));
    account = startAccount();
    gameSession = startGameSession();
    gateway =
        startGateway(
            pki.clientProperties(directory, pki.identity("gateway-listener")),
            pki.clientProperties(directory, pki.identity("gateway-bridge")));
    port = Objects.requireNonNull(((WebServerApplicationContext) gateway).getWebServer()).getPort();
    // The quarantine every new Redis starts with; nobody may connect before an operator ends it.
    var replay = gateway.getBean(ConnectTokenReplayOwner.class);
    var started = replay.observe();
    fence = started.replayAdmissionFence();
    assertThat(refusal(ORIGIN, token(accountKeys, fence, 0)))
        .isEqualTo("403 CONNECT_REPLAY_PROTECTION_UNAVAILABLE");
    Thread.sleep(Math.max(0L, started.quarantineUntilMillis() - System.currentTimeMillis()) + 500L);
    replay.reopen(fence, UUID.randomUUID());
  }

  @AfterAll
  static void stop() {
    if (gateway != null) gateway.close();
    if (gameSession != null) gameSession.disposeNow();
    if (account != null) account.shutdownNow();
    REPLICA.stop();
    PRIMARY.stop();
    NETWORK.close();
  }

  @Test
  void bootstrapUsesTheSocketPeerDespitePublicAddressHeaders() throws Exception {
    var request =
        HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/account/auth/player-bootstrap"))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/json")
            .header("X-Client-IP", "192.0.2.1")
            .header("X-Forwarded-For", "192.0.2.2")
            .header("X-Proxy-Client-IP", "192.0.2.3")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    """
                    {"accountIdentifier":"browser@example.test","secret":"temporary-test-secret"}
                    """))
            .build();
    try (var client = HttpClient.newHttpClient()) {
      var reply = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertThat(reply.statusCode()).isEqualTo(503);
      assertThat(reply.body())
          .contains("AUTH_ABUSE_CONTROL_UNAVAILABLE")
          .doesNotContain("temporary-test-secret");
      assertThat(reply.headers().firstValue("Cache-Control")).contains("no-store");
      assertThat(reply.headers().firstValue("X-Test-Rate-Limit-Key")).contains("127.0.0.1");
      assertThat(SIGN_INS).containsExactly(IDENTITY + "spring-cloud-gateway 127.0.0.1");
    }
  }

  private static Server startAccount() throws Exception {
    var listener = pki.identity("account");
    var tls =
        GrpcSslContexts.configure(
                io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder.forServer(
                    listener.privateKey(), listener.certificate()))
            .trustManager(pki.caCertificate())
            .clientAuth(io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth.REQUIRE)
            .build();
    var service =
        new AccountBrowserSignInServiceGrpc.AccountBrowserSignInServiceImplBase() {
          @Override
          public void issuePlayerBootstrap(
              IssuePlayerBootstrapRequest request,
              StreamObserver<IssuePlayerBootstrapResponse> response) {
            SIGN_INS.add(
                GrpcPeerIdentity.current().uri() + " " + request.getCanonicalClientAddress(0));
            response.onNext(
                IssuePlayerBootstrapResponse.newBuilder()
                    .setRefusal(
                        BrowserSignInRefusal.BROWSER_SIGN_IN_REFUSAL_ABUSE_CONTROL_UNAVAILABLE)
                    .build());
            response.onCompleted();
          }
        };
    return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
        .sslContext(tls)
        .addService(ServerInterceptors.intercept(service, new GrpcPeerIdentityInterceptor()))
        .build()
        .start();
  }

  @Test
  void playsOverOneSocketAndTheTokenOpensNoSecondOne() throws Exception {
    String token = token(accountKeys, fence, 0);
    var answers = new LinkedBlockingQueue<String>();
    try (var client = HttpClient.newHttpClient()) {
      var socket =
          open(client, ORIGIN, "theme=dark; Firemud-Connect-Token=" + token, answers, PAGE);
      try {
        // Without this answer a browser closes the socket itself.
        assertThat(socket.getSubprotocol()).isEqualTo("firemud.play");
        for (var command : List.of("LOGIN", "PLAY small-world", "LOOK", "MOVE north")) {
          socket.sendText(command, true).join();
          assertThat(answers.poll(10, TimeUnit.SECONDS)).isEqualTo("answered " + command);
        }
        assertThat(refusal(ORIGIN, token)).isEqualTo("403 CONNECT_TOKEN_REPLAYED");
        // Using the token again does not disturb the player it already let in.
        socket.sendText("LOOK", true).join();
        assertThat(answers.poll(10, TimeUnit.SECONDS)).isEqualTo("answered LOOK");
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").join();
        assertThat(answers.poll(10, TimeUnit.SECONDS)).isEqualTo("closed 1000");
      } finally {
        // An open socket would keep the client from closing, and hide a failed check.
        socket.abort();
      }
    }
    assertThat(PEERS).isNotEmpty().allMatch((IDENTITY + "spring-cloud-gateway")::equals);
    assertThat(PLAYERS).hasSize(1);
    var player = PLAYERS.element();
    assertThat(player.canonicalClientAddress()).isEqualTo("127.0.0.1");
    assertThat(player.replayAdmissionFence()).isEqualTo(Long.toString(fence));
    assertThat(COOKIES).noneMatch(cookie -> cookie.contains("Firemud-Connect-Token"));
  }

  @Test
  void refusesWithoutSpendingTheToken() throws Exception {
    String token = token(accountKeys, fence, 0);
    assertThat(refusal(null, token)).isEqualTo("403 POLICY_DENY");
    assertThat(refusal("https://evil.example.test", token)).isEqualTo("403 POLICY_DENY");
    assertThat(refusal(ORIGIN, token + "; Firemud-Connect-Token=" + token))
        .isEqualTo("403 CONNECT_TOKEN_REJECTED");
    // Another tab of the same browser holds the cookie, but not this page's request id.
    assertThat(refusal(ORIGIN, token, "firemud.play", "request-2"))
        .isEqualTo("403 CONNECT_TOKEN_REJECTED");
    assertThat(refusal(ORIGIN, token, "firemud.play")).isEqualTo("403 CONNECT_TOKEN_REJECTED");
    assertThat(refusal(ORIGIN, token, "request-1")).isEqualTo("403 CONNECT_TOKEN_REJECTED");
    assertThat(refusal(ORIGIN, "guess")).isEqualTo("403 CONNECT_TOKEN_REJECTED");
    assertThat(refusal(ORIGIN, token(accountKeys, fence, 60)))
        .isEqualTo("403 CONNECT_TOKEN_EXPIRED");

    // Logging out before connecting: only the page that asked for the token may, and it sticks.
    assertThat(revoke(token, "someone-else").statusCode()).isEqualTo(403);
    assertThat(tokenMarkers(token)).isZero();
    var revoked = revoke(token, "request-1");
    assertThat(revoked.statusCode()).isEqualTo(204);
    assertThat(revoked.headers().firstValue("Set-Cookie").orElseThrow())
        .contains(
            "Firemud-Connect-Token=;",
            "Max-Age=0",
            "Path=/ws/game",
            "HTTPOnly",
            "Secure",
            "SameSite=Strict");
    assertThat(tokenMarkers(token)).isOne();
    assertThat(refusal(ORIGIN, token)).isEqualTo("403 CONNECT_TOKEN_REPLAYED");
  }

  /** How many of the token's two markers, spent and denied, Redis holds. */
  private static long tokenMarkers(String token) {
    var jti =
        UUID.fromString(
            GameplayConnectToken.verify(
                    token,
                    ignored -> (RSAPublicKey) accountKeys.getPublic(),
                    System.currentTimeMillis(),
                    0)
                .source()
                .connectTokenJti());
    var administrator = RedisClient.create(uri(null));
    try (var connection = administrator.connect()) {
      return connection
          .sync()
          .exists(
              GatewayConnectTokenReplayContract.replayKey(jti),
              GatewayConnectTokenReplayContract.denyKey(jti));
    } finally {
      administrator.shutdown();
    }
  }

  private static HttpResponse<Void> revoke(String token, String csrf) throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      return client.send(
          HttpRequest.newBuilder(
                  URI.create("http://localhost:" + port + "/ws/game/connect-token/revoke"))
              .header("Origin", ORIGIN)
              .header("X-CSRF-Token", csrf)
              .header("Cookie", "Firemud-Connect-Token=" + token)
              .POST(HttpRequest.BodyPublishers.noBody())
              .build(),
          HttpResponse.BodyHandlers.discarding());
    }
  }

  private static String refusal(String origin, String token) {
    return refusal(origin, token, PAGE);
  }

  private static String refusal(String origin, String token, String... offered) {
    try (var client = HttpClient.newHttpClient()) {
      var refused =
          catchThrowable(() ->
              open(
                      client,
                      origin,
                      "Firemud-Connect-Token=" + token,
                      new LinkedBlockingQueue<>(),
                      offered)
                  // Closing the client waits for open sockets, which would hide the failure.
                  .abort());
      assertThat(refused).hasCauseInstanceOf(WebSocketHandshakeException.class);
      var response = ((WebSocketHandshakeException) refused.getCause()).getResponse();
      return response.statusCode()
          + " "
          + response.headers().firstValue("X-Firemud-Handshake-Error-Class").orElse("");
    }
  }

  private static WebSocket open(
      HttpClient client, String origin, String cookies, Queue<String> answers, String... offered)
      throws Exception {
    var builder =
        client
            .newWebSocketBuilder()
            .subprotocols(offered[0], Arrays.copyOfRange(offered, 1, offered.length))
            .connectTimeout(Duration.ofSeconds(10))
            .header("Cookie", cookies);
    if (origin != null) builder.header("Origin", origin);
    return builder
        .buildAsync(
            URI.create("ws://localhost:" + port + "/ws/game"),
            new WebSocket.Listener() {
              private final StringBuilder message = new StringBuilder();

              @Override
              public CompletionStage<?> onText(WebSocket socket, CharSequence text, boolean last) {
                message.append(text);
                if (last) {
                  answers.add(message.toString());
                  message.setLength(0);
                }
                socket.request(1);
                return null;
              }

              @Override
              public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
                answers.add("closed " + code);
                return null;
              }
            })
        .get(20, TimeUnit.SECONDS);
  }

  private static DisposableServer startGameSession() throws Exception {
    var tls =
        SslContextBuilder.forServer(pki.keyManagerFactory(pki.identity("game-session")))
            .trustManager(pki.trustManagerFactory())
            .clientAuth(ClientAuth.REQUIRE)
            .build();
    return HttpServer.create()
        .host("127.0.0.1")
        .port(0)
        .secure(spec -> spec.sslContext(tls))
        .route(routes ->
            routes.ws(
                "/ws/game/web",
                (inbound, outbound) -> {
                  inbound.withConnection(connection ->
                      PEERS.add(
                          GrpcPeerIdentity.fromSslSession(
                                  connection
                                      .channel()
                                      .pipeline()
                                      .get(SslHandler.class)
                                      .engine()
                                      .getSession())
                              .orElseThrow()
                              .uri()));
                  COOKIES.addAll(inbound.headers().getAll("Cookie"));
                  PLAYERS.add(
                      GatewayFirstPartyConnectContextEnvelope.verify(
                              inbound.headers().get("X-Firemud-Connect-Context"),
                              ignored -> (RSAPublicKey) gatewayKeys.getPublic(),
                              System.currentTimeMillis(),
                              0)
                          .claims());
                  return outbound.sendString(
                      Flux.from(inbound.receive().asString())
                          .map(command -> "answered " + command));
                }))
        .bindNow();
  }

  private static ConfigurableApplicationContext startGateway(
      CommonGrpcClientProperties listener, CommonGrpcClientProperties bridge) throws Exception {
    var application =
        new SpringApplication(
            SpringCloudGatewayApplication.class,
            NoGrpcServerTestConfiguration.class,
            LoopbackAddresses.class);
    application.setWebApplicationType(WebApplicationType.REACTIVE);
    return application.run(
        "--server.port=0",
        "--spring.main.allow-bean-definition-overriding=true",
        "--spring.flyway.enabled=false",
        "--spring.cloud.discovery.enabled=false",
        "--firemud.database.enabled=false",
        "--firemud.auth.jwt-secret=test-secret-for-first-walk-gateway-only",
        "--firemud.first-walk.enabled=true",
        "--firemud.first-walk.browser.enabled=true",
        "--firemud.gateway.header-trust.forwarded-client-ip.trusted-proxy-cidrs[0]=10.0.0.0/8",
        "--firemud.services.account-service=localhost:" + account.getPort(),
        "--firemud.grpc.workload-namespace=playable-dev",
        "--spring.grpc.server.port=0",
        "--FIREMUD_GRPC_CERT_CHAIN_PATH=" + listener.getCertChain(),
        "--FIREMUD_GRPC_PRIVATE_KEY_PATH=" + listener.getPrivateKey(),
        "--FIREMUD_GRPC_CA_CERT_PATH=" + listener.getCaCert(),
        "--firemud.gateway.replay-domain=" + GatewayConnectTokenReplayContract.REPLAY_DOMAIN,
        "--firemud.gateway.gameplay.bridge.authenticated-upstream-url=wss://localhost:"
            + gameSession.port()
            + "/ws/game/tcp",
        "--firemud.gateway.gameplay.bridge.tls.cert-chain=" + bridge.getCertChain(),
        "--firemud.gateway.gameplay.bridge.tls.private-key=" + bridge.getPrivateKey(),
        "--firemud.gateway.gameplay.bridge.tls.ca-cert=" + bridge.getCaCert(),
        "--firemud.gateway.header-trust.tcp-proxy.allow-insecure-headers-from-trusted-cidrs=false",
        "--firemud.gateway.tcp-proxy-listener.enabled=true",
        "--firemud.gateway.tcp-proxy-listener.port=" + freePort(),
        "--firemud.gateway.tcp-proxy-listener.certificate-chain-path=" + listener.getCertChain(),
        "--firemud.gateway.tcp-proxy-listener.private-key-path=" + listener.getPrivateKey(),
        "--firemud.gateway.tcp-proxy-listener.trusted-client-ca-path=" + listener.getCaCert(),
        "--firemud.gateway.tcp-proxy-listener.environment=dev-demo-cluster",
        "--firemud.gateway.tcp-proxy-listener.trust-profile=production_uri",
        "--firemud.gateway.tcp-proxy-listener.production-uri.uri-san="
            + IDENTITY
            + "tcp-proxy-service",
        "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration,org.springframework.cloud.gateway.config.GatewayClassPathWarningAutoConfiguration,org.springframework.boot.grpc.server.autoconfigure.GrpcServerAutoConfiguration,org.springframework.boot.grpc.server.autoconfigure.GrpcServerFactoryAutoConfiguration,org.springframework.boot.grpc.server.autoconfigure.health.GrpcServerHealthAutoConfiguration");
  }

  private static RedisURI uri(String password) {
    var uri =
        RedisURI.Builder.redis(PRIMARY.getHost(), PRIMARY.getMappedPort(6379))
            .withTimeout(Duration.ofSeconds(5));
    return password == null
        ? uri.build()
        : uri.withAuthentication(GatewayConnectTokenReplayContract.PRINCIPAL, password).build();
  }

  private static LoopbackMtlsTestPki.IdentitySpec identity(
      String alias, String service, boolean server) {
    return new LoopbackMtlsTestPki.IdentitySpec(alias, IDENTITY + service, server);
  }

  private static int freePort() throws Exception {
    try (var socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    }
  }

  /** The cluster addresses and mounted files a test machine does not have. */
  @TestConfiguration(proxyBeanMethods = false)
  static class LoopbackAddresses {
    @Bean
    FirstWalkWorkload firstWalkWorkload() throws Exception {
      var workload = mock(FirstWalkWorkload.class);
      when(workload.tls())
          .thenReturn(pki.clientProperties(directory, pki.identity("gateway-bridge")));
      when(workload.setting("browser.origins")).thenReturn(ORIGIN);
      when(workload.file(eq("connect-context-signing"), anyString(), anyInt()))
          .thenReturn(
              ("-----BEGIN PRIVATE KEY-----\n"
                      + Base64.getMimeEncoder(64, new byte[] {'\n'})
                          .encodeToString(gatewayKeys.getPrivate().getEncoded())
                      + "\n-----END PRIVATE KEY-----\n")
                  .getBytes(StandardCharsets.US_ASCII));
      when(workload.keys()).thenReturn(pki.keyManagerFactory(pki.identity("gateway-listener")));
      when(workload.operatorTrust()).thenReturn(pki.trustManagerFactory());
      return workload;
    }

    @Bean(destroyMethod = "close")
    GatewayCoordinationConnections gatewayCoordinationConnections() {
      return new GatewayCoordinationConnections(uri(PASSWORD), SslOptions.create());
    }

    // The credential limit runs against Redis in Account's integration test. Observe the
    // separate edge limiter's route and key here without a second Redis installation.
    @Bean
    @Primary
    RateLimiter<?> browserEdgeLimit() {
      var limit = mock(RateLimiter.class);
      when(limit.isAllowed(eq("account-auth-player-bootstrap"), anyString()))
          .thenAnswer(call ->
              Mono.just(
                  new RateLimiter.Response(
                      true, Map.of("X-Test-Rate-Limit-Key", call.<String>getArgument(1)))));
      return limit;
    }

    @Bean
    ConnectTokenAdmissionMonitor connectTokenAdmissionMonitor() {
      var monitor = mock(ConnectTokenAdmissionMonitor.class);
      when(monitor.accountKey(KEY_ID)).thenReturn((RSAPublicKey) accountKeys.getPublic());
      return monitor;
    }
  }
}
