package net.firedevops.firemud.tcpproxy.telnet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.util.ReferenceCountUtil;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.websocket.RevocableGameSession;
import net.firedevops.firemud.springcloudgateway.config.GameplayWebSocketBridgeProperties;
import net.firedevops.firemud.springcloudgateway.filter.VerifiedTcpProxyOrigin;
import net.firedevops.firemud.springcloudgateway.websocket.AuthenticatedGameplayWebSocketClient;
import net.firedevops.firemud.springcloudgateway.websocket.GameplayWebSocketBridgeHandler;
import net.firedevops.firemud.springcloudgateway.websocket.GameplayWebSocketObservability;
import net.firedevops.firemud.tcpproxy.service.TcpProxyEventService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * Exercise actual loopback sockets after admission, with identity and Account supplied by the test.
 */
class RevokedTransportCrossServiceIntegrationTest {
  private static final String LOOPBACK = "127.0.0.1";
  private static final String GAME_TEXT = "You see a lantern swinging in the doorway.";

  @Test
  void tomcatDropsTheSocketWhileTheCloseCallbackAndPeerReplyAreBlocked(@TempDir Path directory)
      throws Exception {
    try (var game = new RevocableGameSession();
        var peer = browser(game.start(directory))) {
      long start = game.revoke();
      assertThat(new String(peer.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1))
          .contains("logout;subreason=admin_termination");
      assertWithinBudget(game, start);
    }
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void blockedPlayerWriteCannotKeepTheRevokedSocketOpen(
      boolean telnet, boolean gameText, @TempDir Path directory) throws Exception {
    var blocked = new BlockedWrite();
    try (var game = new RevocableGameSession()) {
      var gateway = gateway(game.start(directory), telnet, blocked);
      try {
        var uri = URI.create("ws://" + LOOPBACK + ":" + gateway.port() + "/game");
        if (telnet) {
          checkTelnet(game, uri, blocked, gameText);
        } else {
          try (var peer = browser(uri)) {
            blocked.enabled.set(true);
            if (gameText) blockGameText(game, blocked);
            long start = game.revoke();
            assertThat(peer.getInputStream().read()).isEqualTo(-1);
            assertWithinBudget(game, start);
          }
        }
        assertThat(blocked.attempted.get()).isTrue();
      } finally {
        gateway.disposeNow();
      }
    }
  }

  /** The game's own answer is stuck in the player's transport before the session is revoked. */
  private static void blockGameText(RevocableGameSession game, BlockedWrite blocked)
      throws Exception {
    game.sendText(GAME_TEXT);
    assertThat(blocked.pending.await(5, TimeUnit.SECONDS)).isTrue();
  }

  private static void assertWithinBudget(RevocableGameSession game, long start) {
    // In the worst scheduled pass, 50 seconds of silence and the five-second sweep already elapsed.
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    game.assertStillBlocked();
  }

  /** Read through EOF without acknowledging any close frame. */
  private static Socket browser(URI uri) throws Exception {
    var socket = new Socket(LOOPBACK, uri.getPort());
    try {
      socket.setSoTimeout(5_000);
      String upgrade =
          "GET /game HTTP/1.1\r\nHost: "
              + uri.getAuthority()
              + "\r\n"
              + "Connection: Upgrade\r\n"
              + "Upgrade: websocket\r\n"
              + "Sec-WebSocket-Version: 13\r\n"
              + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
              + "X-Firemud-Connection-Mode: first_party_web\r\n"
              + "X-Firemud-Connect-Context: test\r\n\r\n";
      socket.getOutputStream().write(upgrade.getBytes(StandardCharsets.US_ASCII));
      var headers =
          new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
      assertThat(headers.readLine()).startsWith("HTTP/1.1 101");
      String header;
      do {
        header = headers.readLine();
        assertThat(header).isNotNull();
      } while (!header.isEmpty());
      return socket;
    } catch (Exception | AssertionError failure) {
      socket.close();
      throw failure;
    }
  }

  private static DisposableServer gateway(URI game, boolean telnet, BlockedWrite blocked) {
    var client = new ReactorNettyWebSocketClient();
    var authenticated = mock(AuthenticatedGameplayWebSocketClient.class);
    when(authenticated.executeFirstParty(any(), any()))
        .thenAnswer(call -> client.execute(game, call.<WebSocketHandler>getArgument(1)));
    when(authenticated.execute(any(), any()))
        .thenAnswer(call -> client.execute(game, call.<WebSocketHandler>getArgument(1)));
    var bridge =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(game.toString(), 2, 10, 16),
            new RuntimeIdentity(
                "spring-cloud-gateway", "test", null, Instant.EPOCH, null, null, null),
            GameplayWebSocketObservability.disabled(),
            authenticated);
    var upgrade = new HandshakeWebSocketService(new ReactorNettyRequestUpgradeStrategy());
    var origin = mock(VerifiedTcpProxyOrigin.class);
    when(origin.clientAddress()).thenReturn(LOOPBACK);
    when(origin.proxyConnectionId()).thenReturn(UUID.randomUUID());
    var http =
        WebHttpHandlerBuilder.webHandler(
                exchange -> {
                  var handler =
                      bridge.onTransport(
                          ServerHttpRequestDecorator.getNativeRequest(exchange.getRequest()));
                  return upgrade.handleRequest(
                      exchange,
                      session -> {
                        if (telnet)
                          session
                              .getAttributes()
                              .put(VerifiedTcpProxyOrigin.class.getName(), origin);
                        return handler.handle(session);
                      });
                })
            .build();
    return HttpServer.create()
        .host(LOOPBACK)
        .port(0)
        .doOnConnection(connection -> {
          if (!telnet) connection.channel().pipeline().addFirst(blocked);
        })
        .handle(new ReactorHttpHandlerAdapter(http))
        .bindNow();
  }

  private static void checkTelnet(
      RevocableGameSession game, URI uri, BlockedWrite blocked, boolean gameText) throws Exception {
    var group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    var metrics = new SimpleMeterRegistry();
    try (var client = HttpClient.newHttpClient()) {
      var handler =
          new TelnetServerHandler(
              uri.toString(),
              () -> {},
              () -> {},
              metrics.counter("connected"),
              metrics.counter("discarded"),
              false,
              metrics,
              () -> true,
              (ip, id, instance, tenant, world, realm, pointer, listener) ->
                  client.newWebSocketBuilder().buildAsync(uri, listener),
              mock(TcpProxyEventService.class),
              new AtomicInteger());
      var server =
          new ServerBootstrap()
              .group(group)
              .channel(NioServerSocketChannel.class)
              .childHandler(
                  new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel channel) {
                      channel
                          .pipeline()
                          .addLast(
                              new StringDecoder(StandardCharsets.UTF_8),
                              new StringEncoder(StandardCharsets.UTF_8),
                              blocked,
                              handler);
                    }
                  })
              .bind(LOOPBACK, 0)
              .sync()
              .channel();
      try (var peer = new Socket(LOOPBACK, ((InetSocketAddress) server.localAddress()).getPort())) {
        peer.setSoTimeout(5_000);
        peer.getOutputStream().write("LOOK\r\n".getBytes(StandardCharsets.US_ASCII));
        if (gameText) blockGameText(game, blocked);
        long start = game.revoke();
        assertThat(new String(peer.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
            .contains("OK CONNECTED")
            .doesNotContain("DISCONNECT", GAME_TEXT);
        assertWithinBudget(game, start);
      } finally {
        server.close().sync();
      }
    } finally {
      metrics.close();
      group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }
  }

  /** Leave the write promise pending until the real channel closes. */
  private static final class BlockedWrite extends ChannelOutboundHandlerAdapter {
    private final AtomicBoolean enabled = new AtomicBoolean();
    private final AtomicBoolean attempted = new AtomicBoolean();
    private final CountDownLatch pending = new CountDownLatch(1);

    @Override
    public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
      if (enabled.get()
          || (message instanceof String text
              && (text.startsWith("DISCONNECT ") || text.contains(GAME_TEXT)))) {
        attempted.set(true);
        pending.countDown();
        ReferenceCountUtil.release(message);
        ctx.channel()
            .closeFuture()
            .addListener(
                done -> promise.tryFailure(new java.nio.channels.ClosedChannelException()));
      } else {
        ctx.write(message, promise);
      }
    }
  }
}
