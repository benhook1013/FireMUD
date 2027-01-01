package integration.net.firedevops.firemud.springcloudgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.command.text.LookCommandConstants;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.springcloudgateway.SpringCloudGatewayApplication;
import net.firedevops.firemud.springcloudgateway.config.GameplayWebSocketBridgeProperties;
import net.firedevops.firemud.springcloudgateway.health.GameplayRouteReadinessHealthIndicator;
import net.firedevops.firemud.springcloudgateway.websocket.GameplayWebSocketBridgeHandler;
import net.firedevops.firemud.springcloudgateway.websocket.GameplayWebSocketObservability;
import net.firedevops.firemud.test.GatewayTestProperties;
import net.firedevops.firemud.test.NoGrpcServerTestConfiguration;
import net.firedevops.firemud.test.ReactiveTestApplicationSupport;
import net.firedevops.firemud.test.TestAsyncAssertions;
import net.firedevops.firemud.test.WebSocketTestProbe;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.ReactorResourceFactory;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import reactor.core.publisher.Mono;

class GatewayGameplayBridgeIntegrationTest {
  private static final Duration SILENCE_LIMIT = Duration.ofSeconds(3);

  private static volatile UpstreamHolder UPSTREAM;
  private static volatile ReactiveTestApplicationSupport.ReactiveAppHolder GATEWAY;
  private static final AtomicReference<String> TEST_UPSTREAM_URL = new AtomicReference<>();
  private static final AtomicReference<UpstreamRuntimeState> TEST_UPSTREAM_STATE =
      new AtomicReference<>();

  @AfterEach
  void shutdownAfterEach() {
    shutdown();
  }

  @AfterAll
  static void shutdown() {
    if (GATEWAY != null) {
      GATEWAY.close();
      GATEWAY = null;
    }
    if (UPSTREAM != null) {
      UPSTREAM.close();
      UPSTREAM = null;
    }
  }

  @Test
  @SuppressWarnings("removal")
  void gatewayRebindsUpstreamAfterAbruptDropWithoutDroppingClientSocket() throws Exception {
    ensureStarted();

    WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
    headers.add("X-Proxy-Client-IP", "203.0.113.10");
    headers.add("X-Proxy-Game-Instance-Id", "42");
    headers.add("X-Proxy-Tenant-Id", "22");
    headers.add("X-Proxy-Connection-Id", "bridge-test-conn");

    try (WebSocketTestProbe probe = WebSocketTestProbe.connect(GATEWAY.websocketUrl(), headers)) {
      probe.awaitStartsWith("UPSTREAM_READY", Duration.ofSeconds(5));
      probe.send("LOOK");
      probe.awaitStartsWith("OK LOOK", Duration.ofSeconds(5));
      probe.send("FORCE_DROP");
      TestAsyncAssertions.assertEventually(
          "gateway upstream reconnection after forced drop",
          Duration.ofSeconds(5),
          () -> TEST_UPSTREAM_STATE.get().connectionCount() >= 2);
      assertThat(probe.downstreamClosed()).isFalse();
      probe.send("LOOK");
      probe.awaitStartsWith("OK LOOK", Duration.ofSeconds(5));
      assertThat(probe.responses()).contains(LookCommandConstants.LOOK_RESPONSE);
    }
    assertThat(UPSTREAM.seenTransportSessionIds()).hasSize(2);
    assertThat(UPSTREAM.seenTransportSessionIds().get(0))
        .isEqualTo(UPSTREAM.seenTransportSessionIds().get(1));
  }

  @Test
  @SuppressWarnings("removal")
  void clientEdgeClosureClosesTheActualUpstreamBeforeTeardown() throws Exception {
    ensureStarted();

    WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
    headers.add("X-Proxy-Client-IP", "203.0.113.10");
    headers.add("X-Proxy-Game-Instance-Id", "42");
    headers.add("X-Proxy-Tenant-Id", "22");
    headers.add("X-Proxy-Connection-Id", "bridge-test-conn");

    UpstreamRuntimeState state = TEST_UPSTREAM_STATE.get();
    try (WebSocketTestProbe probe = WebSocketTestProbe.connect(GATEWAY.websocketUrl(), headers)) {
      probe.awaitStartsWith("UPSTREAM_READY", Duration.ofSeconds(5));
      assertThat(state.connectionCount()).isEqualTo(1);

      probe.close();

      TestAsyncAssertions.assertEventually(
          "actual upstream WebSocket close after client edge closure",
          Duration.ofSeconds(5),
          () -> !state.closedUpstreamSessions().isEmpty());
      assertThat(state.closedUpstreamSessions()).hasSize(1);
      assertThat(state.closedUpstreamSessions().get(0)).isNotNull();

      Thread.sleep(Duration.ofMillis(750).toMillis());
      assertThat(state.connectionCount()).isEqualTo(1);
      assertThat(state.seenTransportSessionIds()).hasSize(1);
    }
  }

  @Test
  @SuppressWarnings("removal")
  void gatewayRebindsAfterRealUpstreamRestartWithoutDroppingClientSocket() throws Exception {
    ensureStarted();

    WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
    headers.add("X-Proxy-Client-IP", "203.0.113.10");
    headers.add("X-Proxy-Game-Instance-Id", "42");
    headers.add("X-Proxy-Tenant-Id", "22");
    headers.add("X-Proxy-Connection-Id", "bridge-test-conn");

    try (WebSocketTestProbe probe = WebSocketTestProbe.connect(GATEWAY.websocketUrl(), headers)) {
      probe.awaitStartsWith("UPSTREAM_READY", Duration.ofSeconds(5));
      probe.send("LOOK");
      probe.awaitStartsWith("OK LOOK", Duration.ofSeconds(5));

      UPSTREAM.restart();
      TestAsyncAssertions.assertEventually(
          "gateway upstream reconnection after upstream restart",
          Duration.ofSeconds(30),
          () -> TEST_UPSTREAM_STATE.get().connectionCount() >= 2);
      assertThat(probe.downstreamClosed()).isFalse();

      probe.send("LOOK");
      probe.awaitStartsWith("OK LOOK", Duration.ofSeconds(30));
    }

    assertThat(UPSTREAM.seenTransportSessionIds()).hasSize(2);
    assertThat(UPSTREAM.seenTransportSessionIds().get(0))
        .isEqualTo(UPSTREAM.seenTransportSessionIds().get(1));
  }

  @Test
  @SuppressWarnings("removal")
  void quietClientThatAnswersPingsStaysConnectedAndGameSessionSeesNoPing() throws Exception {
    ensureStarted();

    WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
    headers.add("X-Proxy-Client-IP", "203.0.113.10");
    headers.add("X-Proxy-Game-Instance-Id", "42");
    headers.add("X-Proxy-Tenant-Id", "22");
    headers.add("X-Proxy-Connection-Id", "bridge-test-conn");

    try (WebSocketTestProbe probe = WebSocketTestProbe.connect(GATEWAY.websocketUrl(), headers)) {
      probe.awaitStartsWith("UPSTREAM_READY", Duration.ofSeconds(5));
      int answers = probe.responses().size();

      Thread.sleep(SILENCE_LIMIT.multipliedBy(2).toMillis());

      assertThat(probe.downstreamClosed()).isFalse();
      // The stand-in answers every message it gets, so one more here would be a forwarded pong.
      assertThat(probe.responses()).hasSize(answers);
      probe.send("LOOK");
      probe.awaitStartsWith("OK LOOK", Duration.ofSeconds(5));
      assertThat(TEST_UPSTREAM_STATE.get().closedUpstreamSessions()).isEmpty();
    }
  }

  @Test
  void clientWhoseNetworkVanishedLosesItsUpstreamWithinTheSilenceLimit() throws Exception {
    ensureStarted();
    UpstreamRuntimeState state = TEST_UPSTREAM_STATE.get();
    var gateway = URI.create(GATEWAY.websocketUrl());

    // A plain socket keeps its TCP connection open but never answers a ping.
    try (var socket = new Socket(gateway.getHost(), gateway.getPort())) {
      openGameplay(socket, gateway);
      TestAsyncAssertions.assertEventually(
          "upstream connection of the client that will vanish",
          Duration.ofSeconds(5),
          () -> state.connectionCount() == 1);

      // The last thing it says falls between two pings, and the limit counts from there.
      Thread.sleep(SILENCE_LIMIT.dividedBy(3).plusMillis(100).toMillis());
      byte[] emptyMaskedPong = {(byte) 0x8A, (byte) 0x80, 0, 0, 0, 0};
      socket.getOutputStream().write(emptyMaskedPong);
      long lastHeard = System.nanoTime();
      TestAsyncAssertions.assertEventually(
          "upstream close after the client fell silent",
          SILENCE_LIMIT.multipliedBy(3),
          () -> !state.closedUpstreamSessions().isEmpty());
      assertThat(Duration.ofNanos(System.nanoTime() - lastHeard))
          .isBetween(SILENCE_LIMIT.minusMillis(100), SILENCE_LIMIT.plusMillis(600));
      assertThat(state.connectionCount()).isEqualTo(1);
    }
  }

  @Test
  void clientThatVanishesDuringAStalledUpstreamWriteStillLosesItsUpstream() throws Exception {
    byte[] command = new byte[60_000];
    Arrays.fill(command, (byte) 'A');
    int commands = 200;
    try (var upstream = new ServerSocket()) {
      // Game Session's side accepts the connection and then reads nothing.
      upstream.setReceiveBufferSize(4_096);
      upstream.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      var gateway = startGatewayTo("ws://localhost:" + upstream.getLocalPort() + "/ws/game");
      try (var socket = new Socket(gateway.getHost(), gateway.getPort())) {
        openGameplay(socket, gateway);
        upstream.setSoTimeout(5_000);
        try (var stalled = upstream.accept()) {
          acceptUpgrade(stalled);
          var frames = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
          for (int sent = 0; sent < commands; sent++) {
            frames.writeShort(0x81FE);
            frames.writeShort(command.length);
            frames.writeInt(0);
            frames.write(command);
          }
          frames.flush();

          Thread.sleep(SILENCE_LIMIT.plusSeconds(8).toMillis());
          // Only a socket that was closed already loses what was still waiting to be written.
          stalled.setSoTimeout(5_000);
          long received = 0;
          byte[] chunk = new byte[65_536];
          try {
            for (int read; (read = stalled.getInputStream().read(chunk)) >= 0; ) {
              received += read;
            }
          } catch (SocketTimeoutException stillOpen) {
            throw new AssertionError("The upstream socket is still open", stillOpen);
          } catch (SocketException reset) {
            // A reset is a close too.
          }
          assertThat(received).isLessThan((long) commands * command.length);
        }
      }
    }
  }

  private static void acceptUpgrade(Socket upstream) throws Exception {
    var request = new StringBuilder();
    while (request.indexOf("\r\n\r\n") < 0) {
      int next = upstream.getInputStream().read();
      assertThat(next).isNotNegative();
      request.append((char) next);
    }
    String key =
        request
            .toString()
            .lines()
            .filter(line -> line.toLowerCase(Locale.ROOT).startsWith("sec-websocket-key:"))
            .findFirst()
            .orElseThrow()
            .substring("sec-websocket-key:".length())
            .strip();
    byte[] accepted =
        MessageDigest.getInstance("SHA-1")
            .digest(
                (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
    upstream
        .getOutputStream()
        .write(
            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: "
                    + Base64.getEncoder().encodeToString(accepted)
                    + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
  }

  private static void openGameplay(Socket socket, URI gateway) throws Exception {
    socket
        .getOutputStream()
        .write(
            ("GET "
                    + gateway.getPath()
                    + " HTTP/1.1\r\nHost: "
                    + gateway.getAuthority()
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "X-Proxy-Client-IP: 203.0.113.10\r\n"
                    + "X-Proxy-Game-Instance-Id: 42\r\n"
                    + "X-Proxy-Tenant-Id: 22\r\n"
                    + "X-Proxy-Connection-Id: bridge-test-conn\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
  }

  private static synchronized URI startGatewayTo(String upstreamUrl) {
    GATEWAY = startGateway(upstreamUrl).app();
    return URI.create(GATEWAY.websocketUrl());
  }

  private static synchronized void ensureStarted() {
    if (UPSTREAM == null) {
      UPSTREAM = startUpstream();
    }
    if (GATEWAY == null) {
      GATEWAY = startGateway(UPSTREAM.websocketUrl()).app();
    }
  }

  private static UpstreamHolder startUpstream() {
    TEST_UPSTREAM_STATE.set(new UpstreamRuntimeState());
    return UpstreamHolder.start(0);
  }

  private static GatewayHolder startGateway(String upstreamUrl) {
    TEST_UPSTREAM_URL.set(upstreamUrl);
    return new GatewayHolder(
        ReactiveTestApplicationSupport.startReactiveApp(
            Map.ofEntries(
                Map.entry("spring.profiles.active", "test"),
                Map.entry("spring.flyway.enabled", "false"),
                Map.entry("firemud.database.enabled", "false"),
                propertyEntry(GatewayTestProperties.SPRING_GRPC_SERVER_RANDOM_PORT),
                propertyEntry(GatewayTestProperties.DISABLE_GATEWAY_WARNING_AND_GRPC_SERVER)),
            SpringCloudGatewayApplication.class,
            GatewayBridgeTestOverrideConfiguration.class));
  }

  private static Map.Entry<String, String> propertyEntry(String assignment) {
    int separator = assignment.indexOf('=');
    return Map.entry(assignment.substring(0, separator), assignment.substring(separator + 1));
  }

  private record GatewayHolder(ReactiveTestApplicationSupport.ReactiveAppHolder app) {
    String websocketUrl() {
      return app.websocketUrl();
    }

    void close() {
      app.close();
    }
  }

  private static final class UpstreamHolder {
    private ConfigurableApplicationContext context;
    private final int port;

    private UpstreamHolder(ConfigurableApplicationContext context, int port) {
      this.context = context;
      this.port = port;
    }

    static UpstreamHolder start(int port) {
      ReactiveTestApplicationSupport.ReactiveAppHolder app =
          ReactiveTestApplicationSupport.startReactiveApp(
              Map.ofEntries(
                  Map.entry("server.port", Integer.toString(port)),
                  Map.entry("server.shutdown", "immediate"),
                  Map.entry("spring.main.allow-bean-definition-overriding", "true"),
                  Map.entry("spring.flyway.enabled", "false"),
                  Map.entry("firemud.database.enabled", "false"),
                  propertyEntry(GatewayTestProperties.SPRING_GRPC_SERVER_RANDOM_PORT),
                  propertyEntry(GatewayTestProperties.SPRING_GRPC_SERVER_SSL_DISABLED),
                  propertyEntry(GatewayTestProperties.FIREMUD_GRPC_CERT_CHAIN_PATH),
                  propertyEntry(GatewayTestProperties.FIREMUD_GRPC_PRIVATE_KEY_PATH),
                  propertyEntry(GatewayTestProperties.FIREMUD_GRPC_CA_CERT_PATH),
                  Map.entry("firemud.grpc.plaintext", "true"),
                  propertyEntry(GatewayTestProperties.DISABLE_GATEWAY_WARNING_AND_GRPC_SERVER)),
              UpstreamStubApplication.class);
      return new UpstreamHolder(app.context(), app.port());
    }

    String websocketUrl() {
      return "ws://localhost:" + port + "/ws/game";
    }

    List<String> seenTransportSessionIds() {
      return TEST_UPSTREAM_STATE.get().seenTransportSessionIds();
    }

    void restart() {
      context.close();
      context = start(port).context;
    }

    void close() {
      context.close();
    }
  }

  @SpringBootConfiguration
  @EnableAutoConfiguration(
      excludeName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration"
      })
  @Import({UpstreamStubConfiguration.class})
  static class UpstreamStubApplication {}

  @Configuration
  @Import({NoGrpcServerTestConfiguration.class, GameplayRouteReadinessHealthIndicator.class})
  static class UpstreamStubConfiguration {
    @Bean
    UpstreamStub upstreamStub() {
      return new UpstreamStub(TEST_UPSTREAM_STATE.get());
    }

    @Bean
    WebSocketHandler upstreamWebSocketHandler(UpstreamStub upstreamStub) {
      return upstreamStub;
    }

    @Bean
    HandlerMapping upstreamWebSocketMapping(WebSocketHandler upstreamWebSocketHandler) {
      SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
      mapping.setOrder(-1);
      mapping.setUrlMap(
          Map.of("/ws/game", upstreamWebSocketHandler, "/ws/game/**", upstreamWebSocketHandler));
      return mapping;
    }

    @Bean
    WebSocketHandlerAdapter webSocketHandlerAdapter() {
      return new WebSocketHandlerAdapter();
    }

    @Bean
    @Primary
    ServerCodecConfigurer serverCodecConfigurer() {
      return ServerCodecConfigurer.create();
    }

    @Bean
    ReactorResourceFactory reactorResourceFactory() {
      ReactorResourceFactory factory = new ReactorResourceFactory();
      factory.setUseGlobalResources(false);
      return factory;
    }
  }

  @Configuration
  @Import(NoGrpcServerTestConfiguration.class)
  static class GatewayBridgeTestOverrideConfiguration {
    @Bean
    @Primary
    GameplayWebSocketBridgeProperties gameplayWebSocketBridgeProperties() {
      return new GameplayWebSocketBridgeProperties(TEST_UPSTREAM_URL.get(), 160, 250L, 256);
    }

    @Bean
    @Primary
    GameplayWebSocketBridgeHandler shortSilenceBridgeHandler(
        ReactorNettyWebSocketClient client,
        GameplayWebSocketBridgeProperties properties,
        RuntimeIdentity runtimeIdentity,
        GameplayWebSocketObservability observability) {
      return new GameplayWebSocketBridgeHandler(
          client, properties, runtimeIdentity, observability, null, SILENCE_LIMIT);
    }
  }

  static final class UpstreamStub implements WebSocketHandler {
    private final UpstreamRuntimeState state;

    UpstreamStub(UpstreamRuntimeState state) {
      this.state = state;
    }

    @Override
    public Mono<Void> handle(org.springframework.web.reactive.socket.WebSocketSession session) {
      String transportSessionId =
          session.getHandshakeInfo().getHeaders().getFirst("X-Firemud-Transport-Session-Id");
      if (transportSessionId != null) {
        state.recordTransportSessionId(transportSessionId);
      }
      state.incrementConnectionCount();

      return session
          .send(Mono.just(session.textMessage("UPSTREAM_READY " + transportSessionId)))
          .then(
              session
                  .receive()
                  .map(WebSocketMessage::getPayloadAsText)
                  .concatMap(command -> handleCommand(session, command))
                  .then())
          .then(session.closeStatus().doOnNext(state::recordClosedUpstreamSession).then());
    }

    private Mono<Void> handleCommand(
        org.springframework.web.reactive.socket.WebSocketSession session, String command) {
      if ("FORCE_DROP".equalsIgnoreCase(command) && state.markFirstConnectionDropped()) {
        return Mono.error(new IllegalStateException("simulated upstream restart"));
      }
      if ("LOOK".equalsIgnoreCase(command)) {
        return session.send(Mono.just(session.textMessage(LookCommandConstants.LOOK_RESPONSE)));
      }
      return session.send(Mono.just(session.textMessage("OK " + command)));
    }
  }

  private static final class UpstreamRuntimeState {
    private final List<String> seenTransportSessionIds = new CopyOnWriteArrayList<>();
    private final List<CloseStatus> closedUpstreamSessions = new CopyOnWriteArrayList<>();
    private final AtomicBoolean firstConnectionDropped = new AtomicBoolean(false);
    private final AtomicInteger connectionCount = new AtomicInteger();

    void recordTransportSessionId(String transportSessionId) {
      seenTransportSessionIds.add(transportSessionId);
    }

    void incrementConnectionCount() {
      connectionCount.incrementAndGet();
    }

    int connectionCount() {
      return connectionCount.get();
    }

    List<String> seenTransportSessionIds() {
      return seenTransportSessionIds;
    }

    List<CloseStatus> closedUpstreamSessions() {
      return List.copyOf(closedUpstreamSessions);
    }

    void recordClosedUpstreamSession(CloseStatus closeStatus) {
      closedUpstreamSessions.add(closeStatus);
    }

    boolean markFirstConnectionDropped() {
      return firstConnectionDropped.compareAndSet(false, true);
    }
  }
}
