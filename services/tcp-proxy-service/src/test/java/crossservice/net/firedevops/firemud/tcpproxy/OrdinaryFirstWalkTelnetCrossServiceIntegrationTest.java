package net.firedevops.firemud.tcpproxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.springcloudgateway.SpringCloudGatewayApplication;
import net.firedevops.firemud.tcpproxy.telnet.TelnetServer;
import net.firedevops.firemud.tcpproxy.testsupport.GameplayTelnetDriver;
import net.firedevops.firemud.test.HttpTestSupport;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.NoGrpcServerTestConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Flux;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * The real TCP Proxy and the real Gateway in first-walk mode, joined over their private mTLS links
 * to a stand-in Game Session. Only the exact in-cluster addresses, which cannot resolve here and
 * have their own startup tests, are replaced by loopback.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = TcpProxyServiceApplication.class)
@Import(NoGrpcServerTestConfiguration.class)
@DirtiesContext
class OrdinaryFirstWalkTelnetCrossServiceIntegrationTest {
  private static final Duration WAIT = Duration.ofSeconds(30);
  private static final String IDENTITY = "spiffe://firemud/ns/playable-dev/sa/";
  private static final Queue<String> COMMANDS = new ConcurrentLinkedQueue<>();
  private static final Queue<String> PEERS = new ConcurrentLinkedQueue<>();
  private static final Queue<String> FIXED_WORLDS = new ConcurrentLinkedQueue<>();

  @TempDir static Path directory;
  private static DisposableServer gameSession;
  private static ConfigurableApplicationContext gateway;
  private static int publicPort;

  @MockitoBean(name = "firstWalkWorkload")
  private FirstWalkWorkload firstWalkWorkload;

  @LocalServerPort private int port;
  @Autowired private TelnetServer telnetServer;

  @DynamicPropertySource
  static void start(DynamicPropertyRegistry registry) throws Exception {
    var pki =
        LoopbackMtlsTestPki.createInProcess(
            "first-walk-workload-ca",
            identity("game-session", "game-session-service", true),
            identity("gateway-listener", "spring-cloud-gateway", true),
            identity("gateway-bridge", "spring-cloud-gateway", false),
            identity("proxy-websocket", "tcp-proxy-service", false),
            identity("proxy-grpc", "tcp-proxy-service", true));
    gameSession = startGameSession(pki);
    int listenerPort = freePort();
    gateway =
        startGateway(
            listenerPort,
            pki.clientProperties(directory, pki.identity("gateway-listener")),
            pki.clientProperties(directory, pki.identity("gateway-bridge")));
    publicPort =
        Objects.requireNonNull(((WebServerApplicationContext) gateway).getWebServer()).getPort();
    var websocket = pki.clientProperties(directory, pki.identity("proxy-websocket"));
    var grpc = pki.clientProperties(directory, pki.identity("proxy-grpc"));
    registry.add("firemud.first-walk.enabled", () -> "true");
    registry.add("TCP_PROXY_PORT", () -> "0");
    registry.add("management.endpoint.health.show-components", () -> "always");
    registry.add("GATEWAY_WS_URL", () -> "wss://localhost:" + listenerPort + "/ws/game");
    registry.add("FIREMUD_GATEWAY_WS_CLIENT_CERT_CHAIN_PATH", websocket::getCertChain);
    registry.add("FIREMUD_GATEWAY_WS_CLIENT_PRIVATE_KEY_PATH", websocket::getPrivateKey);
    registry.add("FIREMUD_GATEWAY_WS_CA_CERT_PATH", websocket::getCaCert);
    registry.add("FIREMUD_GRPC_CERT_CHAIN_PATH", grpc::getCertChain);
    registry.add("FIREMUD_GRPC_PRIVATE_KEY_PATH", grpc::getPrivateKey);
    registry.add("FIREMUD_GRPC_CA_CERT_PATH", grpc::getCaCert);
  }

  @AfterAll
  static void stop() {
    if (gateway != null) {
      gateway.close();
    }
    if (gameSession != null) {
      gameSession.disposeNow();
    }
  }

  @Test
  void carriesEveryFirstWalkCommandToGameSessionAndItsAnswerBack() throws Exception {
    HttpTestSupport.awaitReadiness("http://localhost:" + port + "/actuator/health/firstWalk", WAIT);
    var commands =
        new String[] {
          "LOGIN walker@example.invalid test-password",
          "WORLDS",
          "REALMS small-world",
          "JOIN small-world",
          "PLAY small-world",
          "LOOK",
          "MOVE north",
          "LOGOUT"
        };
    try (var telnet = GameplayTelnetDriver.connect("localhost", telnetServer.getPort(), WAIT)) {
      for (var command : commands) {
        telnet.sendLine(command);
        telnet.readLineContaining("answered " + command.split(" ")[0]);
      }
    }
    assertThat(COMMANDS).containsExactly(commands);
    assertThat(PEERS).isNotEmpty().allMatch((IDENTITY + "spring-cloud-gateway")::equals);
    assertThat(FIXED_WORLDS).isEmpty();
  }

  /** ADR 0029: the browser socket needs a connect token, which nothing issues yet. */
  @Test
  void keepsThePublicBrowserWebSocketClosed() {
    assertThat(publicHandshake()).isEqualTo("403 CONNECT_TOKEN_MISSING");
    assertThat(publicHandshake("X-Proxy-Connection-Id", "9fb38c88-2f1d-42aa-8e0b-7eb69caf8814"))
        .startsWith("403");
    assertThat(publicHandshake("X-Firemud-Connect-Token", "guess")).startsWith("403");
    assertThat(publicHandshake("Cookie", "Firemud-Connect-Token=guess")).startsWith("403");
  }

  private static String publicHandshake(String... headers) {
    try (var client = HttpClient.newHttpClient()) {
      var builder = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10));
      for (int index = 0; index < headers.length; index += 2) {
        builder.header(headers[index], headers[index + 1]);
      }
      var refused =
          catchThrowable(() ->
              builder
                  .buildAsync(
                      URI.create("ws://localhost:" + publicPort + "/ws/game"),
                      new WebSocket.Listener() {})
                  .get(10, TimeUnit.SECONDS));
      assertThat(refused).hasCauseInstanceOf(WebSocketHandshakeException.class);
      var response = ((WebSocketHandshakeException) refused.getCause()).getResponse();
      return response.statusCode()
          + " "
          + response.headers().firstValue("X-Firemud-Handshake-Error-Class").orElse("");
    }
  }

  private static DisposableServer startGameSession(LoopbackMtlsTestPki.Pki pki) throws Exception {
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
                "/ws/game/tcp",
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
                  if (inbound.headers().contains("X-World-Slug")) {
                    FIXED_WORLDS.add(inbound.headers().get("X-World-Slug"));
                  }
                  return outbound.sendString(
                      Flux.from(inbound.receive().asString())
                          .map(command -> {
                            COMMANDS.add(command.strip());
                            return "answered " + command.strip().split(" ")[0] + "\n";
                          }));
                }))
        .bindNow();
  }

  private static ConfigurableApplicationContext startGateway(
      int listenerPort, CommonGrpcClientProperties listener, CommonGrpcClientProperties bridge) {
    var application =
        new SpringApplication(
            SpringCloudGatewayApplication.class,
            NoGrpcServerTestConfiguration.class,
            LoopbackAddresses.class);
    application.setWebApplicationType(WebApplicationType.REACTIVE);
    return application.run(
        "--server.port=0",
        "--spring.config.additional-location=" + gatewayApplicationConfig().toUri(),
        "--spring.main.allow-bean-definition-overriding=true",
        "--spring.application.name=spring-cloud-gateway",
        "--spring.flyway.enabled=false",
        "--spring.cloud.discovery.enabled=false",
        "--spring.cloud.gateway.server.webflux.enabled=true",
        "--spring.cloud.gateway.server.webflux.default-filters=",
        "--firemud.database.enabled=false",
        "--firemud.auth.jwt-secret=test-secret-for-first-walk-gateway-only",
        "--firemud.first-walk.enabled=true",
        "--firemud.grpc.workload-namespace=playable-dev",
        "--spring.grpc.server.port=0",
        "--management.endpoint.health.show-components=always",
        "--FIREMUD_GRPC_CERT_CHAIN_PATH=" + listener.getCertChain(),
        "--FIREMUD_GRPC_PRIVATE_KEY_PATH=" + listener.getPrivateKey(),
        "--FIREMUD_GRPC_CA_CERT_PATH=" + listener.getCaCert(),
        "--firemud.gateway.gameplay.bridge.authenticated-upstream-url=wss://localhost:"
            + gameSession.port()
            + "/ws/game/tcp",
        "--firemud.gateway.gameplay.bridge.tls.cert-chain=" + bridge.getCertChain(),
        "--firemud.gateway.gameplay.bridge.tls.private-key=" + bridge.getPrivateKey(),
        "--firemud.gateway.gameplay.bridge.tls.ca-cert=" + bridge.getCaCert(),
        "--firemud.gateway.header-trust.tcp-proxy.allow-insecure-headers-from-trusted-cidrs=false",
        "--firemud.gateway.tcp-proxy-listener.enabled=true",
        "--firemud.gateway.tcp-proxy-listener.port=" + listenerPort,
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

  private static Path gatewayApplicationConfig() {
    var relative = "spring-cloud-gateway/src/main/resources/application.yml";
    var workingDirectory = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    var sibling = workingDirectory.resolveSibling(relative);
    return Files.isRegularFile(sibling)
        ? sibling
        : workingDirectory.resolve("services").resolve(relative);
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

  @TestConfiguration(proxyBeanMethods = false)
  static class LoopbackAddresses {
    @Bean
    FirstWalkWorkload firstWalkWorkload() {
      return mock(FirstWalkWorkload.class);
    }
  }
}
