package net.firedevops.firemud.tcpproxy.telnet;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.ScheduledFuture;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLHandshakeException;
import net.firedevops.firemud.tcpproxy.service.TcpProxyEventService;
import net.firedevops.firemud.test.TestAsyncAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

class TelnetServerHandlerTest {

  private TelnetServerHandler newHandler(SimpleMeterRegistry registry, boolean advertiseMcp) {
    return newHandler(
        registry,
        advertiseMcp,
        () -> true,
        (clientIp,
            proxyConnectionId,
            gameInstanceId,
            tenantId,
            worldSlug,
            realmSlug,
            pointerVersion,
            listener) -> new CompletableFuture<>());
  }

  private TelnetServerHandler newHandler(
      SimpleMeterRegistry registry,
      boolean advertiseMcp,
      TelnetServerHandler.WebSocketConnector connector) {
    return newHandler(registry, advertiseMcp, () -> true, connector);
  }

  private TelnetServerHandler newHandler(
      SimpleMeterRegistry registry,
      boolean advertiseMcp,
      java.util.function.BooleanSupplier gameplayTrafficReady,
      TelnetServerHandler.WebSocketConnector connector) {
    return newHandler(
        registry,
        advertiseMcp,
        gameplayTrafficReady,
        connector,
        TelnetServerHandler.DEFAULT_MAX_BUFFERED_LINES);
  }

  private TelnetServerHandler newHandler(
      SimpleMeterRegistry registry,
      boolean advertiseMcp,
      java.util.function.BooleanSupplier gameplayTrafficReady,
      TelnetServerHandler.WebSocketConnector connector,
      int maxBufferedLines) {
    return newHandler(
        registry,
        advertiseMcp,
        gameplayTrafficReady,
        connector,
        Mockito.mock(TcpProxyEventService.class),
        "1",
        "1",
        "demo",
        "production",
        "1",
        maxBufferedLines);
  }

  private TelnetServerHandler newHandler(
      SimpleMeterRegistry registry,
      boolean advertiseMcp,
      java.util.function.BooleanSupplier gameplayTrafficReady,
      TelnetServerHandler.WebSocketConnector connector,
      TcpProxyEventService eventService,
      String sessionId,
      String tenantId,
      String worldSlug,
      String realmSlug,
      String pointerVersion,
      int maxBufferedLines) {
    return new TelnetServerHandler(
        "ws://localhost/ws",
        () -> {},
        () -> {},
        registry.counter("test"),
        registry.counter("discarded"),
        advertiseMcp,
        registry,
        gameplayTrafficReady,
        connector,
        eventService,
        new AtomicInteger(),
        sessionId,
        tenantId,
        worldSlug,
        realmSlug,
        pointerVersion,
        maxBufferedLines);
  }

  private TelnetServerHandler newMetadataHandler(
      SimpleMeterRegistry registry,
      TelnetServerHandler.WebSocketConnector connector,
      TcpProxyEventService eventService,
      String sessionId,
      String tenantId,
      String worldSlug,
      String realmSlug,
      String pointerVersion) {
    return newHandler(
        registry,
        false,
        () -> true,
        connector,
        eventService,
        sessionId,
        tenantId,
        worldSlug,
        realmSlug,
        pointerVersion,
        TelnetServerHandler.DEFAULT_MAX_BUFFERED_LINES);
  }

  private WebSocket stubWebSocket() {
    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);
    return ws;
  }

  private TelnetServerHandler.WebSocketConnector capturingConnector(
      AtomicReference<WebSocket.Listener> listenerRef,
      CompletableFuture<WebSocket> pendingConnection) {
    return (clientIp,
        proxyConnectionId,
        sessionId,
        tenantId,
        worldSlug,
        realmSlug,
        pointerVersion,
        listener) -> {
      listenerRef.set(listener);
      return pendingConnection;
    };
  }

  private static ChannelHandlerContext contextWithCompletedWrites() {
    ChannelFuture completed = mock(ChannelFuture.class);
    when(completed.isDone()).thenReturn(true);
    when(completed.isSuccess()).thenReturn(true);
    return mock(
        ChannelHandlerContext.class,
        invocation -> {
          if ("writeAndFlush".equals(invocation.getMethod().getName())) return completed;
          return Mockito.RETURNS_DEFAULTS.answer(invocation);
        });
  }

  @Test
  void bufferedInputFlushedOnWebSocketConnect() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> new CompletableFuture<>());
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

    handler.channelRead0(ctx, "look");
    handler.channelRead0(ctx, "move north");
    assertEquals(2, handler.getBufferedSize());

    WebSocket ws = mock(WebSocket.class);
    // sendText returns CompletableFuture<WebSocket>
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);

    handler.setWebSocket(ws);

    verify(ws, times(2)).sendText(anyString(), eq(true));
    assertEquals(0, handler.getBufferedSize());
  }

  @Test
  void noSanitizedPlayerLineIsSentUntilGatewayHandshakeOpens() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    CompletableFuture<WebSocket> pendingConnection = new CompletableFuture<>();
    TelnetServerHandler handler =
        newHandler(registry, false, capturingConnector(listenerRef, pendingConnection));
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    EventExecutor executor = mock(EventExecutor.class);
    when(ctx.channel()).thenReturn(channel);
    when(ctx.executor()).thenReturn(executor);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    handler.channelActive(ctx);

    List<String> lines =
        List.of("WORLDS", "LOGIN player@example.com secret", "PLAY demo", "opaque extension");
    for (String line : lines) {
      handler.channelRead0(ctx, line);
    }

    assertEquals(lines.size(), handler.getBufferedSize());
    RecordingWebSocket webSocket = new RecordingWebSocket();
    listenerRef.get().onOpen(webSocket);

    assertEquals(lines, webSocket.sentTexts);
    assertEquals(0, handler.getBufferedSize());
  }

  @ParameterizedTest(name = "HTTP {0}")
  @ValueSource(ints = {403, 503})
  void failedGatewayHandshakeDropsBufferedLinesAndUsesPolicyOrAvailabilityOutcome(int statusCode) {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    CompletableFuture<WebSocket> pendingConnection = new CompletableFuture<>();
    TelnetServerHandler handler =
        newHandler(registry, false, capturingConnector(listenerRef, pendingConnection));
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);

      handler.channelActive(ctx);
      handler.channelRead0(ctx, "WORLDS");
      handler.channelRead0(ctx, "LOGIN player@example.com secret");
      assertEquals(2, handler.getBufferedSize());

      HttpResponse<Void> response = mockHttpResponse();
      when(response.statusCode()).thenReturn(statusCode);
      pendingConnection.completeExceptionally(new WebSocketHandshakeException(response));

      String reason = statusCode == 403 ? "policy_violation" : "backend_unavailable";
      verify(ctx).writeAndFlush(startsWith("DISCONNECT " + reason + " "));
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
      assertEquals(0, handler.getBufferedSize());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void failedGatewayConnectionDoesNotRetainCommandWhenClosingInline() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);
      TelnetServerHandler handler =
          new TelnetServerHandler(
              "ws://localhost/ws",
              () -> {},
              () -> {},
              registry.counter("test"),
              registry.counter("discarded"),
              false,
              registry,
              () -> true,
              (ip,
                  proxyConnectionId,
                  session,
                  tenant,
                  worldSlug,
                  realmSlug,
                  pointerVersion,
                  listener) -> CompletableFuture.failedFuture(new IllegalStateException("failed")),
              Mockito.mock(TcpProxyEventService.class),
              new AtomicInteger());

      handler.channelActive(ctx);
      verify(ctx, never()).writeAndFlush(startsWith("DISCONNECT "));
      handler.channelRead0(ctx, "LOOK");

      assertEquals(0, handler.getBufferedSize());
      verify(ctx).writeAndFlush(startsWith("DISCONNECT backend_unavailable "));
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void unknownCaGatewayHandshakeIsReportedAsPolicyViolation() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);
      TelnetServerHandler handler =
          newHandler(
              registry,
              false,
              (ip,
                  proxyConnectionId,
                  session,
                  tenant,
                  worldSlug,
                  realmSlug,
                  pointerVersion,
                  listener) ->
                  CompletableFuture.failedFuture(
                      new SSLHandshakeException("Received fatal alert: unknown_ca")));

      handler.channelActive(ctx);
      handler.channelRead0(ctx, "LOOK");

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT policy_violation Gateway link rejected by policy; please reconnect\n");
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void connectionRejectedWhileGameplayPathIsUnready() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) ->
                CompletableFuture.failedFuture(new IllegalStateException("should not connect")));
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);
      when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);

      handler.channelActive(ctx);

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT startup_unavailable Gameplay path starting; please reconnect\n");
      verify(future).addListener(any(ChannelFutureListener.class));
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void connectionWritesInitialGuidanceWhenGameplayPathIsReady() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);

      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);

      verify(ctx)
          .writeAndFlush(
              "OK CONNECTED\n"
                  + "Type WORLDS to list available worlds.\n"
                  + "Type LOGIN <email> <password> to authenticate.\n"
                  + "Type PLAY <world> after LOGIN to enter a world.\n"
                  + "Type HELP for commands.\n");
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void helpCommandReprintsInitialGuidance() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    EventExecutor executor = mock(EventExecutor.class);
    when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenReturn(mockScheduledFutureTyped());
    when(ctx.channel()).thenReturn(channel);
    when(ctx.executor()).thenReturn(executor);

    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

    handler.channelActive(ctx);
    handler.channelRead0(ctx, "HELP");
    handler.channelRead0(ctx, "HELP\n");
    handler.channelRead0(ctx, "HELP\r\n");

    verify(ctx, times(4))
        .writeAndFlush(
            "OK CONNECTED\n"
                + "Type WORLDS to list available worlds.\n"
                + "Type LOGIN <email> <password> to authenticate.\n"
                + "Type PLAY <world> after LOGIN to enter a world.\n"
                + "Type HELP for commands.\n");
    verify(executor, times(5)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS));
  }

  @ParameterizedTest
  @ValueSource(strings = {"HELP\n", "HELP\r\n", "HELP school\n"})
  void helpGoesToTheGameAfterTheFirstOtherCommand(String request) {
    TelnetServerHandler handler = newHandler(new SimpleMeterRegistry(), false);
    ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
    Channel channel = mock(Channel.class);
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    WebSocket socket = mock(WebSocket.class);
    when(socket.sendText(anyString(), eq(true)))
        .thenReturn(CompletableFuture.completedFuture(socket));
    handler.setWebSocket(socket);

    handler.channelRead0(ctx, "WORLDS\n");
    handler.channelRead0(ctx, request);

    verify(socket).sendText(request.replace("\r\n", "\n"), true);
    verify(ctx, never()).writeAndFlush(any());
  }

  @Test
  void bufferClearedOnDisconnect() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> new CompletableFuture<>());
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

    handler.channelRead0(ctx, "say hello");
    assertEquals(1, handler.getBufferedSize());

    handler.channelInactive(ctx);
    assertEquals(0, handler.getBufferedSize());
  }

  @Test
  @SuppressWarnings("unchecked")
  void disconnectWaitsForLockProtectedSendInitiation() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    WebSocket socket = mock(WebSocket.class);
    CountDownLatch sendEntered = new CountDownLatch(1);
    CountDownLatch allowSend = new CountDownLatch(1);
    CompletableFuture<WebSocket> sendFuture = new CompletableFuture<>();
    when(socket.sendText(anyString(), eq(true)))
        .thenAnswer(invocation -> {
          sendEntered.countDown();
          assertTrue(allowSend.await(5, TimeUnit.SECONDS));
          return sendFuture;
        });

    handler.channelRead0(ctx, "look");
    assertEquals(1, handler.getBufferedSize());
    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(socket);
    var drainBuffer = TelnetServerHandler.class.getDeclaredMethod("drainBuffer");
    drainBuffer.setAccessible(true);
    AtomicReference<Throwable> drainFailure = new AtomicReference<>();
    Thread drainThread =
        new Thread(() -> {
          try {
            drainBuffer.invoke(handler);
          } catch (Throwable error) {
            drainFailure.set(error);
          }
        });
    drainThread.start();
    assertTrue(sendEntered.await(5, TimeUnit.SECONDS));

    CountDownLatch disconnectStarted = new CountDownLatch(1);
    CountDownLatch disconnectFinished = new CountDownLatch(1);
    Thread disconnectThread =
        new Thread(() -> {
          disconnectStarted.countDown();
          handler.channelInactive(ctx);
          disconnectFinished.countDown();
        });
    disconnectThread.start();
    assertTrue(disconnectStarted.await(5, TimeUnit.SECONDS));
    assertFalse(disconnectFinished.await(100, TimeUnit.MILLISECONDS));

    allowSend.countDown();
    drainThread.join(5_000);
    disconnectThread.join(5_000);

    assertNull(drainFailure.get());
    assertEquals(0, disconnectFinished.getCount());
    verify(socket).sendText("look", true);
    assertEquals(0, handler.getBufferedSize());
  }

  @Test
  void channelInactiveCancelsStalledGatewayConnectionAndAbortsLateOpen() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicInteger cancellationAttempts = new AtomicInteger();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    CompletableFuture<WebSocket> pendingConnection =
        new CompletableFuture<>() {
          @Override
          public boolean cancel(boolean mayInterruptIfRunning) {
            cancellationAttempts.incrementAndGet();
            return super.cancel(mayInterruptIfRunning);
          }
        };
    TelnetServerHandler handler =
        newHandler(registry, false, capturingConnector(listenerRef, pendingConnection));
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);

      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);
      handler.channelInactive(ctx);

      assertTrue(pendingConnection.isCancelled());
      assertEquals(1, cancellationAttempts.get());
      WebSocket lateWebSocket = mock(WebSocket.class);
      listenerRef.get().onOpen(lateWebSocket);
      listenerRef.get().onError(lateWebSocket, new IllegalStateException("late callback"));
      verify(lateWebSocket).abort();
      assertEquals(1, cancellationAttempts.get());
      verify(ctx, Mockito.never()).writeAndFlush(startsWith("DISCONNECT backend_unavailable "));
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void channelInactiveCancelsConnectionReturnedAfterCloseStarted() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    CountDownLatch connectorEntered = new CountDownLatch(1);
    CountDownLatch returnConnection = new CountDownLatch(1);
    AtomicInteger cancellationAttempts = new AtomicInteger();
    CompletableFuture<WebSocket> pendingConnection =
        new CompletableFuture<>() {
          @Override
          public boolean cancel(boolean mayInterruptIfRunning) {
            cancellationAttempts.incrementAndGet();
            return super.cancel(mayInterruptIfRunning);
          }
        };
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              connectorEntered.countDown();
              try {
                assertTrue(returnConnection.await(5, TimeUnit.SECONDS));
              } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
              }
              return pendingConnection;
            });
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);

      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      CompletableFuture<Void> activation =
          CompletableFuture.runAsync(() -> handler.channelActive(ctx));
      assertTrue(connectorEntered.await(5, TimeUnit.SECONDS));
      handler.channelInactive(ctx);
      returnConnection.countDown();
      activation.get(5, TimeUnit.SECONDS);

      assertTrue(pendingConnection.isCancelled());
      assertEquals(1, cancellationAttempts.get());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void socketAttachedAfterCloseStartedIsDetachedAndAborted() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      WebSocket lateWebSocket = mock(WebSocket.class);

      handler.channelInactive(ctx);
      handler.setWebSocket(lateWebSocket);
      handler.channelInactive(ctx);

      verify(lateWebSocket).abort();
      verify(lateWebSocket, Mockito.never()).sendClose(anyInt(), anyString());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void asynchronousGatewayOpenAfterChannelInactiveCannotPublishSocket() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              return new CompletableFuture<>();
            });
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);
      handler.channelInactive(ctx);

      WebSocket lateWebSocket = mock(WebSocket.class);
      listenerRef.get().onOpen(lateWebSocket);

      verify(lateWebSocket).abort();
      verify(lateWebSocket, Mockito.never()).request(anyLong());
      verify(lateWebSocket, Mockito.never()).sendClose(anyInt(), anyString());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void failCloseCancelsStalledGatewayConnectionWithoutDuplicateDisconnect() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicInteger cancellationAttempts = new AtomicInteger();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    CompletableFuture<WebSocket> pendingConnection =
        new CompletableFuture<>() {
          @Override
          public boolean cancel(boolean mayInterruptIfRunning) {
            cancellationAttempts.incrementAndGet();
            return super.cancel(mayInterruptIfRunning);
          }
        };
    TelnetServerHandler handler =
        newHandler(registry, false, capturingConnector(listenerRef, pendingConnection));
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);
      WebSocket gatewayWebSocket = mock(WebSocket.class);
      listenerRef.get().onError(gatewayWebSocket, new IllegalStateException("bridge failed"));
      listenerRef.get().onError(gatewayWebSocket, new IllegalStateException("late callback"));

      assertTrue(pendingConnection.isCancelled());
      assertEquals(1, cancellationAttempts.get());
      verify(ctx, times(1))
          .writeAndFlush("DISCONNECT backend_unavailable Gateway link dropped; please reconnect\n");
      verify(closeFuture).addListener(any(ChannelFutureListener.class));
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void failCloseClosesGatewayWebSocketInstalledBeforeClosing() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    CompletableFuture<WebSocket> pendingConnection = new CompletableFuture<>();
    TelnetServerHandler handler =
        newHandler(registry, false, capturingConnector(listenerRef, pendingConnection));
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);

      handler.channelActive(ctx);
      handler.channelRead0(ctx, "LOOK");

      WebSocket gatewayWebSocket = mock(WebSocket.class);
      when(gatewayWebSocket.sendText(anyString(), eq(true)))
          .thenReturn(CompletableFuture.completedFuture(gatewayWebSocket));
      handler.setWebSocket(gatewayWebSocket);

      listenerRef.get().onError(gatewayWebSocket, new IllegalStateException("bridge failed"));

      assertTrue(pendingConnection.isCancelled());
      verify(gatewayWebSocket).sendClose(WebSocket.NORMAL_CLOSURE, "bye");
      verify(ctx).writeAndFlush(startsWith("DISCONNECT backend_unavailable "));
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void unacknowledgedGatewayCloseAbortsAfterGracePeriod() throws Exception {
    TelnetServerHandler handler = newHandler(new SimpleMeterRegistry(), false);
    ChannelHandlerContext context = contextWithCompletedWrites();
    EventExecutor executor = mock(EventExecutor.class);
    ScheduledFuture<?> task = mock(ScheduledFuture.class);
    WebSocket socket = mock(WebSocket.class);
    AtomicReference<Runnable> fallback = new AtomicReference<>();
    when(context.executor()).thenReturn(executor);
    when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenAnswer(invocation -> {
          fallback.set(invocation.getArgument(0));
          return task;
        });
    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(socket);
    setField(handler, "context", context);

    invokePrivate(handler, "closeGatewayWebSocket");
    verify(socket).sendClose(WebSocket.NORMAL_CLOSURE, "bye");

    fallback.get().run();
    verify(socket).abort();
  }

  @Test
  @SuppressWarnings("unchecked")
  void acknowledgedGatewayCloseCancelsFallbackAndLateFallbackCannotAbortReplacement()
      throws Exception {
    TelnetServerHandler handler = newHandler(new SimpleMeterRegistry(), false);
    ChannelHandlerContext context = contextWithCompletedWrites();
    EventExecutor executor = mock(EventExecutor.class);
    ScheduledFuture<?> task = mock(ScheduledFuture.class);
    WebSocket socket = mock(WebSocket.class);
    WebSocket replacement = mock(WebSocket.class);
    AtomicReference<Runnable> fallback = new AtomicReference<>();
    when(context.executor()).thenReturn(executor);
    when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenAnswer(invocation -> {
          fallback.set(invocation.getArgument(0));
          return task;
        });
    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(socket);
    setField(handler, "context", context);
    setField(handler, "closing", true);

    invokePrivate(handler, "closeGatewayWebSocket");
    WebSocket.Listener listener = (WebSocket.Listener) invokePrivate(handler, "gatewayListener");
    listener.onClose(socket, WebSocket.NORMAL_CLOSURE, "bye");
    verify(task).cancel(false);

    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(replacement);
    fallback.get().run();
    verify(socket, never()).abort();
    verify(replacement, never()).abort();
  }

  @Test
  @SuppressWarnings("unchecked")
  void replacingGatewayCloseAbortsPreviousPendingFallback() throws Exception {
    TelnetServerHandler handler = newHandler(new SimpleMeterRegistry(), false);
    ChannelHandlerContext context = contextWithCompletedWrites();
    EventExecutor executor = mock(EventExecutor.class);
    ScheduledFuture<?> task = mock(ScheduledFuture.class);
    ScheduledFuture<?> replacementTask = mock(ScheduledFuture.class);
    WebSocket socket = mock(WebSocket.class);
    WebSocket replacement = mock(WebSocket.class);
    AtomicInteger scheduleCount = new AtomicInteger();
    when(context.executor()).thenReturn(executor);
    when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenAnswer(invocation -> scheduleCount.getAndIncrement() == 0 ? task : replacementTask);
    setField(handler, "context", context);

    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(socket);
    invokePrivate(handler, "closeGatewayWebSocket");

    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(replacement);
    invokePrivate(handler, "closeGatewayWebSocket");

    verify(task).cancel(false);
    verify(socket).abort();
    verify(replacement).sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    verify(replacement, never()).abort();
  }

  @Test
  @SuppressWarnings("unchecked")
  void gatewayCloseAbortsImmediatelyWhenExecutorIsAbsent() throws Exception {
    TelnetServerHandler handler = newHandler(new SimpleMeterRegistry(), false);
    WebSocket socket = mock(WebSocket.class);
    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(socket);

    invokePrivate(handler, "closeGatewayWebSocket");

    verify(socket).sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    verify(socket).abort();
    assertNull(fieldValue(handler, "closeAbortSocket"));
    assertNull(fieldValue(handler, "closeAbortTask"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void gatewayCloseAbortsImmediatelyWhenFallbackSchedulingIsRejected() throws Exception {
    TelnetServerHandler handler = newHandler(new SimpleMeterRegistry(), false);
    ChannelHandlerContext context = contextWithCompletedWrites();
    EventExecutor executor = mock(EventExecutor.class);
    WebSocket socket = mock(WebSocket.class);
    when(context.executor()).thenReturn(executor);
    when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenThrow(new IllegalStateException("executor is shutting down"));
    ((AtomicReference<WebSocket>) fieldValue(handler, "webSocket")).set(socket);
    setField(handler, "context", context);

    invokePrivate(handler, "closeGatewayWebSocket");

    verify(socket).sendClose(WebSocket.NORMAL_CLOSURE, "bye");
    verify(socket).abort();
    assertNull(fieldValue(handler, "closeAbortSocket"));
    assertNull(fieldValue(handler, "closeAbortTask"));
  }

  @Test
  void synchronousGatewayConnectFailureFailClosesTelnet() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              throw new IllegalStateException("connector failed before returning a future");
            });
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);

      handler.channelActive(ctx);

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT backend_unavailable Gateway link unavailable; please reconnect\n");
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void connectionClosedWhenBufferDepthExceeded() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> new CompletableFuture<>());
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    AtomicBoolean closeWhileHoldingBufferLifecycleLock = new AtomicBoolean();
    Object bufferLifecycleLock = fieldValue(handler, "bufferLifecycleLock");
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      doAnswer(
              invocation -> {
                closeWhileHoldingBufferLifecycleLock.set(Thread.holdsLock(bufferLifecycleLock));
                return null;
              })
          .when(ctx)
          .close();

      handler.channelActive(ctx);

      int maxDepth = maxBufferDepth();
      for (int i = 0; i <= maxDepth; i++) {
        handler.channelRead0(ctx, "cmd" + i);
      }

      verify(ctx).close();
      assertFalse(closeWhileHoldingBufferLifecycleLock.get());
      assertEquals(0, handler.getBufferedSize());
      assertEquals(1.0, registry.counter("discarded").count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  private static Object fieldValue(Object target, String name) {
    try {
      Field field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      return field.get(target);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("unable to inspect handler field '" + name + "'", e);
    }
  }

  private static void setField(Object target, String name, Object value) {
    try {
      Field field = target.getClass().getDeclaredField(name);
      field.setAccessible(true);
      field.set(target, value);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError("unable to update handler field", e);
    }
  }

  private static Object invokePrivate(Object target, String name) throws Exception {
    var method = target.getClass().getDeclaredMethod(name);
    method.setAccessible(true);
    return method.invoke(target);
  }

  @Test
  void telnetConnectionClosesWhenBufferDepthLimitReached() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> new CompletableFuture<>(),
            1);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);

      int maxDepth = 1;
      for (int i = 0; i < maxDepth; i++) {
        handler.channelRead0(ctx, "cmd" + i);
      }

      assertEquals(maxDepth, handler.getBufferedSize());
      handler.channelRead0(ctx, "overflow");

      verify(ctx).close();
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void discardedCounterIncrementsWhenBufferDepthLimitReached() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> new CompletableFuture<>(),
            1);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);

      int maxDepth = 1;
      for (int i = 0; i < maxDepth; i++) {
        handler.channelRead0(ctx, "cmd" + i);
      }

      assertEquals(0.0, registry.counter("discarded").count());
      handler.channelRead0(ctx, "overflow");

      assertEquals(1.0, registry.counter("discarded").count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void reachableGatewayBufferOverflowEmitsBackpressureDisconnectAndMetric() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> new CompletableFuture<>(),
            1);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    WebSocket gateway = mock(WebSocket.class);
    CompletableFuture<WebSocket> sendFuture = new CompletableFuture<>();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);
      when(gateway.sendText(anyString(), eq(true))).thenReturn(sendFuture);

      handler.channelActive(ctx);
      handler.channelRead0(ctx, "first");
      handler.setWebSocket(gateway);
      handler.channelRead0(ctx, "overflow");

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT policy_violation;subreason=edge_backpressure "
                  + "Gameplay connection closed due to policy violation\n");
      assertEquals(
          1.0,
          registry.counter("tcpproxy.telnet.discarded", "reason", "gateway_buffer_full").count());
      assertEquals(0.0, registry.counter("discarded").count());
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void unavailableGatewayBufferOverflowTakesBackendUnavailablePrecedence() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> new CompletableFuture<>(),
            1);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);

      handler.channelActive(ctx);
      handler.channelRead0(ctx, "first");
      handler.channelRead0(ctx, "overflow");

      verify(ctx)
          .writeAndFlush("DISCONNECT backend_unavailable Gateway link dropped; please reconnect\n");
      assertEquals(
          0.0,
          registry.counter("tcpproxy.telnet.discarded", "reason", "gateway_buffer_full").count());
      assertEquals(1.0, registry.counter("discarded").count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void unsupportedTelnetCommandsAreDropped() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);

    handler.setWebSocket(ws);

    byte[] bytes = {(byte) 255, (byte) 1, 'l', 'o', 'o', 'k'};
    String msg = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    handler.channelRead0(ctx, msg);

    verify(ws).sendText(anyString(), eq(true));
  }

  @Test
  void applicationInputUsesHiddenBootstrapDefaults() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);

    handler.setWebSocket(ws);
    handler.channelRead0(ctx, "move north");

    verify(ws).sendText("move north", true);
  }

  @Test
  void controlCharactersAreRemoved() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);

    handler.setWebSocket(ws);

    byte[] bytes = {'t', 'e', 's', 't', 7};
    String msg = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    handler.channelRead0(ctx, msg);

    verify(ws).sendText("test", true);
  }

  @Test
  void hiddenBootstrapMetadataPropagatesIntoWebSocketHeaders() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    List<String> captured = new ArrayList<>();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              captured.add(session);
              captured.add(tenant);
              WebSocket ws = mock(WebSocket.class);
              return CompletableFuture.completedFuture(ws);
            });
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);

      assertEquals(List.of("1", "1"), captured);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void emptyAfterSanitizeIsIgnored() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);
    handler.setWebSocket(ws);

    byte[] bytes = {(byte) 255, (byte) 1};
    String msg = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    handler.channelRead0(ctx, msg);

    verify(ws, times(0)).sendText(anyString(), eq(true));
  }

  @Test
  void repliesToSupportedDoWithWill() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();

    handler.setWebSocket(stubWebSocket());

    byte[] bytes = {(byte) 255, (byte) 253, (byte) 1, 'g', 'o'};
    String msg = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    handler.channelRead0(ctx, msg);

    ArgumentCaptor<ByteBuf> captor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(captor.capture());
    ByteBuf buf = captor.getValue();
    assertEquals((byte) 255, buf.readByte());
    assertEquals((byte) 251, buf.readByte());
    assertEquals((byte) 1, buf.readByte());
    buf.release();
    assertEquals(0, handler.getBufferedSize());
  }

  @Test
  void unsupportedSubNegotiationIsDroppedAndCounted() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (clientIp,
                proxyConnectionId,
                gameInstanceId,
                tenantId,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> CompletableFuture.completedFuture(mock(WebSocket.class)));
    ChannelHandlerContext ctx = contextWithCompletedWrites();

    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);

    handler.setWebSocket(ws);

    byte[] bytes = {
      (byte) 255, (byte) 250, (byte) 99, 'x', (byte) 255, (byte) 240, 'l', 'o', 'o', 'k'
    };
    String msg = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    handler.channelRead0(ctx, msg);

    assertEquals(1.0, registry.counter("discarded").count());
    verify(ws).sendText("look", true);
  }

  @Test
  void mcpNegotiationAdvertisedWhenEnabled() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, true);
    ChannelHandlerContext ctx = contextWithCompletedWrites();

    handler.setWebSocket(stubWebSocket());

    handler.channelRead0(ctx, "#$#mcp-negotiate\r\n");

    assertTrue(handler.isMcpNegotiated());
    verify(ctx).writeAndFlush("#$#mcp version:2.1\r\n");
  }

  @Test
  void unsupportedDoNegotiationRespondsWithWontAndCounts() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();

    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);

    handler.setWebSocket(ws);

    byte[] bytes = {(byte) 255, (byte) 253, (byte) 99, 'c', 'm', 'd'};
    String msg = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    handler.channelRead0(ctx, msg);

    ArgumentCaptor<ByteBuf> captor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(captor.capture());
    ByteBuf buf = captor.getValue();
    assertEquals((byte) 255, buf.readByte());
    assertEquals((byte) 252, buf.readByte());
    assertEquals((byte) 99, buf.readByte());
    buf.release();
    assertEquals(1.0, registry.counter("discarded").count());
    verify(ws).sendText("cmd", true);
  }

  @Test
  void unsupportedWillNegotiationRespondsWithDontAndCounts() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    ChannelHandlerContext ctx = contextWithCompletedWrites();

    WebSocket ws = mock(WebSocket.class);
    CompletableFuture<WebSocket> future = CompletableFuture.completedFuture(ws);
    org.mockito.Mockito.when(ws.sendText(anyString(), eq(true))).thenReturn(future);

    handler.setWebSocket(ws);

    byte[] bytes = {(byte) 255, (byte) 251, (byte) 99, 'c', 'm', 'd'};
    String msg = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    handler.channelRead0(ctx, msg);

    ArgumentCaptor<ByteBuf> captor = ArgumentCaptor.forClass(ByteBuf.class);
    verify(ctx).writeAndFlush(captor.capture());
    ByteBuf buf = captor.getValue();
    assertEquals((byte) 255, buf.readByte());
    assertEquals((byte) 254, buf.readByte());
    assertEquals((byte) 99, buf.readByte());
    buf.release();
    assertEquals(1.0, registry.counter("discarded").count());
    verify(ws).sendText("cmd", true);
  }

  @Test
  void defaultBootstrapMetadataCapturedAndSentToConnector() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RecordingConnector connector = new RecordingConnector();
    TelnetServerHandler handler =
        newMetadataHandler(
            registry,
            connector,
            Mockito.mock(TcpProxyEventService.class),
            "1",
            "1",
            "demo",
            "production",
            "1");
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);

      assertEquals("1", connector.getSessionId());
      assertEquals("1", connector.getTenantId());
      assertEquals("demo", connector.getWorldSlug());
      assertEquals("production", connector.getRealmSlug());
      assertEquals("1", connector.getPointerVersion());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void preLoginCommandsFlowWithoutDefaultBootstrapMetadata() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RecordingConnector connector = new RecordingConnector();
    TelnetServerHandler handler =
        newMetadataHandler(
            registry,
            connector,
            Mockito.mock(TcpProxyEventService.class),
            null,
            null,
            null,
            null,
            null);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);
      handler.channelRead0(ctx, "WORLDS");

      assertEquals("WORLDS", connector.current.sentTexts.get(0));
      assertNull(connector.getSessionId());
      assertNull(connector.getTenantId());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void partialDefaultRoutingBundleIsDroppedBeforeGatewayBootstrap() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RecordingConnector connector = new RecordingConnector();
    TelnetServerHandler handler =
        newMetadataHandler(
            registry,
            connector,
            Mockito.mock(TcpProxyEventService.class),
            "1",
            "1",
            "demo",
            "production",
            "");
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);

      assertEquals("1", connector.getSessionId());
      assertEquals("1", connector.getTenantId());
      assertNull(connector.getWorldSlug());
      assertNull(connector.getRealmSlug());
      assertNull(connector.getPointerVersion());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void nonPositiveDefaultRoutingBundleIsDroppedBeforeGatewayBootstrap() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RecordingConnector connector = new RecordingConnector();
    TelnetServerHandler handler =
        newMetadataHandler(
            registry,
            connector,
            Mockito.mock(TcpProxyEventService.class),
            "1",
            "1",
            "demo",
            "production",
            "0");
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);

      assertEquals("1", connector.getSessionId());
      assertEquals("1", connector.getTenantId());
      assertNull(connector.getWorldSlug());
      assertNull(connector.getRealmSlug());
      assertNull(connector.getPointerVersion());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void disconnectNotificationSentWhenSessionKnown() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TcpProxyEventService eventService = Mockito.mock(TcpProxyEventService.class);
    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listener.onOpen(new RecordingWebSocket());
              return CompletableFuture.completedFuture(new RecordingWebSocket());
            },
            eventService,
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);
      handler.channelRead0(ctx, "look");
      handler.channelInactive(ctx);

      Mockito.verify(eventService, Mockito.timeout(500))
          .notifyDisconnect(eq("1"), eq("1"), anyString(), anyLong());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void shutdownPathSuppressesExpectedDisconnectNotifyTransportNoise() throws InterruptedException {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TcpProxyEventService eventService = Mockito.mock(TcpProxyEventService.class);
    Mockito.when(eventService.notifyDisconnect(eq("1"), eq("1"), anyString(), anyLong()))
        .thenThrow(new StatusRuntimeException(Status.UNAVAILABLE));
    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listener.onOpen(new RecordingWebSocket());
              return CompletableFuture.completedFuture(new RecordingWebSocket());
            },
            eventService,
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    EventExecutor executor = mock(EventExecutor.class);
    when(ctx.channel()).thenReturn(channel);
    when(ctx.executor()).thenReturn(executor);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    when(executor.isShuttingDown()).thenReturn(true);

    handler.channelActive(ctx);
    handler.channelRead0(ctx, "look");
    handler.channelInactive(ctx);

    TestAsyncAssertions.assertEventually(
        "expected shutdown disconnect notify metric",
        Duration.ofSeconds(1),
        () ->
            registry
                    .counter(
                        "tcpproxy.disconnect.notify.expected_shutdown_transport_failure",
                        "status",
                        Status.Code.UNAVAILABLE.name())
                    .count()
                >= 1.0);
    assertEquals(
        0.0,
        registry
            .counter("tcpproxy.disconnect.notify.transport_failure", "status", "UNAVAILABLE")
            .count());
  }

  @Test
  void gatewayDisconnectFailClosesTelnet() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicInteger connectAttempts = new AtomicInteger();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    AtomicReference<RecordingWebSocket> initialSocket = new AtomicReference<>();
    List<ScheduledTask> scheduledTasks = new ArrayList<>();
    EventExecutor executor = mock(EventExecutor.class);
    when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
        .thenAnswer(invocation -> {
          Runnable command = invocation.getArgument(0);
          long delay = invocation.getArgument(1);
          TimeUnit unit = invocation.getArgument(2);
          scheduledTasks.add(new ScheduledTask(command, unit.toMillis(delay)));
          return mockScheduledFutureTyped();
        });
    when(executor.scheduleAtFixedRate(
            any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class)))
        .thenReturn(mockScheduledFutureTyped());
    when(executor.scheduleWithFixedDelay(
            any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class)))
        .thenReturn(mockScheduledFutureTyped());

    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              if (connectAttempts.getAndIncrement() == 0) {
                RecordingWebSocket ws = new RecordingWebSocket();
                initialSocket.set(ws);
                listener.onOpen(ws);
                return CompletableFuture.completedFuture(ws);
              }
              return CompletableFuture.failedFuture(new RuntimeException("boom"));
            },
            Mockito.mock(TcpProxyEventService.class),
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");

    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);
    Channel channel = writableChannel();
    when(ctx.channel()).thenReturn(channel);
    when(ctx.executor()).thenReturn(executor);
    when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
    when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);

    handler.channelActive(ctx);
    handler.channelRead0(ctx, "look");

    WebSocket.Listener listener = listenerRef.get();
    listener.onClose(initialSocket.get(), 1001, "closing");

    verify(ctx).writeAndFlush(startsWith("DISCONNECT backend_unavailable "));
    verify(future).addListener(any(ChannelFutureListener.class));
  }

  @Test
  void gatewayCleanLogoutWithGatewayRestartPreservesLogoutSubreason() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();

    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              RecordingWebSocket ws = new RecordingWebSocket();
              listener.onOpen(ws);
              return CompletableFuture.completedFuture(ws);
            },
            Mockito.mock(TcpProxyEventService.class),
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");

    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);
      when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);

      handler.channelActive(ctx);
      listenerRef.get().onClose(mock(WebSocket.class), 1000, "logout;subreason=gateway_restart");

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT logout;subreason=gateway_restart Gameplay session ended; please reconnect\n");
      verify(future).addListener(any(ChannelFutureListener.class));
      assertEquals(
          1.0,
          registry.counter("tcpproxy.bridge.shutdown", "classification", "planned_drain").count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void gatewayCleanLogoutWithTakeoverPreservesLogoutSubreason() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();

    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              RecordingWebSocket ws = new RecordingWebSocket();
              listener.onOpen(ws);
              return CompletableFuture.completedFuture(ws);
            },
            Mockito.mock(TcpProxyEventService.class),
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");

    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);
      when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);

      handler.channelActive(ctx);
      listenerRef.get().onClose(mock(WebSocket.class), 1000, "logout;subreason=takeover");

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT logout;subreason=takeover Gameplay session ended; please reconnect\n");
      verify(future).addListener(any(ChannelFutureListener.class));
      assertEquals(
          1.0,
          registry
              .counter("tcpproxy.bridge.shutdown", "classification", "upstream_logout")
              .count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void malformedLogoutPrefixFallsBackToBackendUnavailable() {
    assertGatewayCloseFallsBackToBackendUnavailable(1000, "logoutgarbage");
  }

  @Test
  void closeReasonWithSurroundingWhitespaceFallsBackToBackendUnavailable() {
    assertGatewayCloseFallsBackToBackendUnavailable(1000, " logout ");
  }

  @Test
  void unknownCloseSubreasonFallsBackToBackendUnavailable() {
    assertGatewayCloseFallsBackToBackendUnavailable(
        1008, "policy_violation;subreason=not_a_supported_subreason");
  }

  private void assertGatewayCloseFallsBackToBackendUnavailable(int statusCode, String reason) {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              RecordingWebSocket ws = new RecordingWebSocket();
              listener.onOpen(ws);
              return CompletableFuture.completedFuture(ws);
            });
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);
      when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);

      handler.channelActive(ctx);
      listenerRef.get().onClose(mock(WebSocket.class), statusCode, reason);

      verify(ctx)
          .writeAndFlush("DISCONNECT backend_unavailable Gateway link dropped; please reconnect\n");
      verify(future).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void gatewayErrorClosesTelnetAsBackendUnavailable() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();

    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              RecordingWebSocket ws = new RecordingWebSocket();
              listener.onOpen(ws);
              return CompletableFuture.completedFuture(ws);
            },
            Mockito.mock(TcpProxyEventService.class),
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");

    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);
      when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);

      handler.channelActive(ctx);
      listenerRef.get().onError(mock(WebSocket.class), new RuntimeException("boom"));

      verify(ctx).writeAndFlush(startsWith("DISCONNECT backend_unavailable "));
      verify(future).addListener(any(ChannelFutureListener.class));
      assertEquals(
          1.0,
          registry
              .counter("tcpproxy.bridge.shutdown", "classification", "unattributed_failure")
              .count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void gatewayExplicitInternalErrorPreservesInternalErrorDisconnect() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();

    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              RecordingWebSocket ws = new RecordingWebSocket();
              listener.onOpen(ws);
              return CompletableFuture.completedFuture(ws);
            },
            Mockito.mock(TcpProxyEventService.class),
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");

    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);

      handler.channelActive(ctx);
      listenerRef.get().onClose(stubWebSocket(), 1011, "internal_error");

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT internal_error Gameplay connection failed; please reconnect\n");
      verify(future).addListener(any(ChannelFutureListener.class));
      assertEquals(
          1.0,
          registry
              .counter("tcpproxy.bridge.shutdown", "classification", "unattributed_failure")
              .count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void fragmentedGatewayTextIsWrittenAsOneTelnetLine() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    RecordingWebSocket gateway = new RecordingWebSocket();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              listener.onOpen(gateway);
              return CompletableFuture.completedFuture(gateway);
            },
            64);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      handler.channelActive(ctx);
      Mockito.clearInvocations(ctx);
      listenerRef.get().onText(gateway, "hel", false);
      listenerRef.get().onText(gateway, "lo", true);

      verify(ctx).writeAndFlush("hello\n");
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void utf8ByteLengthMatchesJavaEncodingForMultibyteAndMalformedText() throws Exception {
    var method = TelnetServerHandler.class.getDeclaredMethod("utf8ByteLength", String.class);
    method.setAccessible(true);

    assertEquals(3, method.invoke(null, "Aé"));
    assertEquals(4, method.invoke(null, "😀"));
    assertEquals(1, method.invoke(null, "\uD800"));
    assertEquals(1, method.invoke(null, "\uDC00"));
  }

  @Test
  void fragmentedGatewayTextOverflowFailsClosedWithoutWritingPartialLine() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    RecordingWebSocket gateway = new RecordingWebSocket();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              listener.onOpen(gateway);
              return CompletableFuture.completedFuture(gateway);
            },
            64);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);

      handler.channelActive(ctx);
      Mockito.clearInvocations(ctx);
      listenerRef
          .get()
          .onText(gateway, "€".repeat(TelnetServerHandler.MAX_GATEWAY_TEXT_BYTES / 3), false);
      listenerRef.get().onText(gateway, "€", true);

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT policy_violation Gateway response exceeded the maximum text limit\n");
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void splitSurrogateAtExactGatewayTextLimitIsAccepted() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    RecordingWebSocket gateway = new RecordingWebSocket();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              listener.onOpen(gateway);
              return CompletableFuture.completedFuture(gateway);
            },
            64);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));

      String prefix = "a".repeat(TelnetServerHandler.MAX_GATEWAY_TEXT_BYTES - 4);
      handler.channelActive(ctx);
      Mockito.clearInvocations(ctx);
      listenerRef.get().onText(gateway, prefix + "\uD83D", false);
      listenerRef.get().onText(gateway, "\uDE00", true);

      verify(ctx).writeAndFlush(prefix + "😀\n");
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void splitSurrogateJustOverGatewayTextLimitFailsClosed() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();
    RecordingWebSocket gateway = new RecordingWebSocket();
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              listener.onOpen(gateway);
              return CompletableFuture.completedFuture(gateway);
            },
            64);
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture closeFuture = mock(ChannelFuture.class);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(closeFuture);
      when(closeFuture.addListener(any(ChannelFutureListener.class))).thenReturn(closeFuture);

      String prefix = "a".repeat(TelnetServerHandler.MAX_GATEWAY_TEXT_BYTES - 3);
      handler.channelActive(ctx);
      Mockito.clearInvocations(ctx);
      listenerRef.get().onText(gateway, prefix + "\uD83D", false);
      listenerRef.get().onText(gateway, "\uDE00", true);

      verify(ctx)
          .writeAndFlush(
              "DISCONNECT policy_violation Gateway response exceeded the maximum text limit\n");
      verify(closeFuture).addListener(ChannelFutureListener.CLOSE);
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void gatewayMissingCloseMetadataFallsBackToBackendUnavailable() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    AtomicReference<WebSocket.Listener> listenerRef = new AtomicReference<>();

    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            (ip,
                proxyConnectionId,
                session,
                tenant,
                worldSlug,
                realmSlug,
                pointerVersion,
                listener) -> {
              listenerRef.set(listener);
              RecordingWebSocket ws = new RecordingWebSocket();
              listener.onOpen(ws);
              return CompletableFuture.completedFuture(ws);
            },
            Mockito.mock(TcpProxyEventService.class),
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");

    ChannelHandlerContext ctx = contextWithCompletedWrites();
    ChannelFuture future = mock(ChannelFuture.class);
    when(future.addListener(any(ChannelFutureListener.class))).thenReturn(future);
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("127.0.0.1", 0));
      when(ctx.writeAndFlush(startsWith("DISCONNECT "))).thenReturn(future);

      handler.channelActive(ctx);
      listenerRef.get().onClose(stubWebSocket(), 1006, "");

      verify(ctx)
          .writeAndFlush("DISCONNECT backend_unavailable Gateway link dropped; please reconnect\n");
      verify(future).addListener(any(ChannelFutureListener.class));
      assertEquals(
          1.0,
          registry
              .counter("tcpproxy.bridge.shutdown", "classification", "unattributed_failure")
              .count());
    } finally {
      executor.shutdownGracefully();
    }
  }

  @Test
  void structuredEventsIncludeConnectionDuration() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TcpProxyEventService eventService = Mockito.mock(TcpProxyEventService.class);
    TelnetServerHandler handler =
        new TelnetServerHandler(
            "ws://localhost/ws",
            () -> {},
            () -> {},
            registry.counter("test"),
            registry.counter("discarded"),
            false,
            registry,
            () -> true,
            new RecordingConnector(),
            eventService,
            new AtomicInteger(),
            "1",
            "1",
            "demo",
            "production",
            "1");
    ChannelHandlerContext ctx = contextWithCompletedWrites();
    Channel channel = writableChannel();
    DefaultEventExecutor executor = new DefaultEventExecutor();
    try {
      when(ctx.channel()).thenReturn(channel);
      when(ctx.executor()).thenReturn(executor);
      when(channel.remoteAddress()).thenReturn(new InetSocketAddress("10.0.0.5", 9000));

      handler.channelActive(ctx);
      handler.channelInactive(ctx);

      ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
      verify(eventService).recordConnectEvent("1", "1", "10.0.0.5");
      verify(eventService)
          .recordDisconnectEvent(eq("1"), eq("1"), eq("10.0.0.5"), durationCaptor.capture());
      assertTrue(durationCaptor.getValue().toMillis() >= 0);
    } finally {
      executor.shutdownGracefully();
    }
  }

  private static int maxBufferDepth() {
    return TelnetServerHandler.DEFAULT_MAX_BUFFERED_LINES;
  }

  @SuppressWarnings("unchecked")
  private static <V> ScheduledFuture<V> mockScheduledFutureTyped() {
    return mock(ScheduledFuture.class);
  }

  @SuppressWarnings("unchecked")
  private static HttpResponse<Void> mockHttpResponse() {
    return mock(HttpResponse.class);
  }

  private static final class RecordingConnector implements TelnetServerHandler.WebSocketConnector {
    private StubWebSocket current;
    private String sessionId;
    private String tenantId;
    private String worldSlug;
    private String realmSlug;
    private String pointerVersion;

    @Override
    public CompletableFuture<WebSocket> connect(
        String clientIp,
        String proxyConnectionId,
        String sessionId,
        String tenantId,
        String worldSlug,
        String realmSlug,
        String pointerVersion,
        WebSocket.Listener listener) {
      this.sessionId = sessionId;
      this.tenantId = tenantId;
      this.worldSlug = worldSlug;
      this.realmSlug = realmSlug;
      this.pointerVersion = pointerVersion;
      current = new StubWebSocket();
      listener.onOpen(current);
      return CompletableFuture.completedFuture(current);
    }

    String getSessionId() {
      return sessionId;
    }

    String getTenantId() {
      return tenantId;
    }

    String getWorldSlug() {
      return worldSlug;
    }

    String getRealmSlug() {
      return realmSlug;
    }

    String getPointerVersion() {
      return pointerVersion;
    }
  }

  private static final class StubWebSocket implements WebSocket {
    private final List<String> sentTexts = new ArrayList<>();
    private boolean closed;

    @Override
    public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
      sentTexts.add(data.toString());
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendPing(ByteBuffer message) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendPong(ByteBuffer message) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
      closed = true;
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public void request(long n) {}

    @Override
    public String getSubprotocol() {
      return "";
    }

    @Override
    public boolean isOutputClosed() {
      return closed;
    }

    @Override
    public boolean isInputClosed() {
      return closed;
    }

    @Override
    public void abort() {
      closed = true;
    }
  }

  private static final class RecordingWebSocket implements WebSocket {
    private final List<String> sentTexts = new ArrayList<>();

    @Override
    public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
      sentTexts.add(data.toString());
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendPing(ByteBuffer message) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendPong(ByteBuffer message) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
      return CompletableFuture.completedFuture(this);
    }

    @Override
    public void request(long n) {}

    @Override
    public String getSubprotocol() {
      return "";
    }

    @Override
    public boolean isOutputClosed() {
      return false;
    }

    @Override
    public boolean isInputClosed() {
      return false;
    }

    @Override
    public void abort() {}
  }

  private static final record ScheduledTask(Runnable command, long delayMillis) {}

  @Test
  void aClientThatStopsReadingIsNotReadAndThenClosed() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    EmbeddedChannel channel = new EmbeddedChannel(newHandler(registry, false));
    channel.freezeTime();
    channel.outboundMessages().clear();

    setWritable(channel, false);
    assertThat(channel.config().isAutoRead()).isFalse();
    // No more accepted input while auto-read is paused.
    assertThat(channel.outboundMessages()).isEmpty();

    channel.advanceTimeBy(TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis() - 1, MILLISECONDS);
    channel.runScheduledPendingTasks();
    assertThat(channel.isOpen()).isTrue();
    setWritable(channel, true);
    assertThat(channel.config().isAutoRead()).isTrue();
    channel.writeInbound("HELP\r\n");
    assertThat(channel.outboundMessages()).hasSize(1);

    setWritable(channel, false);
    // The first wait would have ended here, but the client read again in between.
    channel.advanceTimeBy(TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis() - 1, MILLISECONDS);
    channel.runScheduledPendingTasks();
    assertThat(channel.isOpen()).isTrue();
    channel.advanceTimeBy(1, MILLISECONDS);
    channel.runScheduledPendingTasks();
    assertThat(channel.isOpen()).isFalse();
    assertThat(registry.counter("tcpproxy.telnet.discarded", "reason", "output_unread").count())
        .isEqualTo(1.0);
  }

  @Test
  void aClientThatSendsNothingForTheGameIsClosed() {
    EmbeddedChannel channel = new EmbeddedChannel(undirectedHandler(new CompletableFuture<>()));
    channel.freezeTime();
    channel.outboundMessages().clear();
    channel.advanceTimeBy(1, TimeUnit.MINUTES);
    channel.writeInbound("HELP\r\n");
    channel.advanceTimeBy(1, TimeUnit.MINUTES);
    channel.runScheduledPendingTasks();

    assertThat(channel.isOpen()).isFalse();
    assertThat(channel.outboundMessages().toString()).contains("DISCONNECT idle_timeout ");
  }

  @ParameterizedTest
  @ValueSource(strings = {"stalled", "both stalled", "success", "failure"})
  void aFinalDisconnectBelowTheWatermarkCannotRetainAConnection(String completion) {
    var stallLocal = new AtomicBoolean();
    var local = new AtomicReference<ChannelPromise>();
    var disconnect = new AtomicReference<ChannelPromise>();
    var closeCalls = new AtomicInteger();
    var hold =
        new ChannelOutboundHandlerAdapter() {
          @Override
          public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof String text && text.startsWith("DISCONNECT idle_timeout ")) {
              assertThat(disconnect.compareAndSet(null, promise)).isTrue();
              return;
            }
            if (stallLocal.get()) {
              assertThat(local.compareAndSet(null, promise)).isTrue();
              return;
            }
            ctx.write(msg, promise);
          }

          @Override
          public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            closeCalls.incrementAndGet();
            ctx.close(promise);
          }
        };
    EmbeddedChannel channel =
        new EmbeddedChannel(hold, undirectedHandler(new CompletableFuture<>()));
    channel.freezeTime();
    channel.outboundMessages().clear();
    // The earlier HELP deadline must still win if both writes stall.
    long beforeCutoff =
        TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis()
            - TelnetServerHandler.DISCONNECT_WRITE_TIMEOUT.toMillis() / 2;
    channel.advanceTimeBy(
        TelnetServerHandler.FIRST_COMMAND_TIMEOUT.toMillis() - beforeCutoff, MILLISECONDS);
    channel.runScheduledPendingTasks();
    stallLocal.set(true);
    channel.writeInbound("HELP\r\n");
    assertThat(local.get()).isNotNull();
    assertTrue(channel.isWritable());
    channel.advanceTimeBy(beforeCutoff, MILLISECONDS);
    channel.runScheduledPendingTasks();
    assertThat(disconnect.get()).isNotNull();
    assertTrue(channel.isOpen());
    assertTrue(channel.isWritable());

    boolean bothStalled = "both stalled".equals(completion);
    if (!bothStalled) local.get().setSuccess();
    if (bothStalled || "stalled".equals(completion)) {
      // Queuing DISCONNECT cannot extend the deadline of an earlier pending answer.
      long remaining =
          bothStalled
              ? TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis() - beforeCutoff
              : TelnetServerHandler.DISCONNECT_WRITE_TIMEOUT.toMillis();
      channel.advanceTimeBy(remaining - 1, MILLISECONDS);
      channel.runScheduledPendingTasks();
      assertTrue(channel.isOpen());
      channel.advanceTimeBy(1, MILLISECONDS);
      channel.runScheduledPendingTasks();
    } else {
      if ("success".equals(completion)) {
        disconnect.get().setSuccess();
      } else {
        disconnect.get().setFailure(new java.io.IOException("write failed"));
      }
      channel.runPendingTasks();
    }
    assertFalse(channel.isOpen());
    assertEquals(1, closeCalls.get());
    // A settled or inactive connection must not receive another forced close.
    channel.advanceTimeBy(TelnetServerHandler.DISCONNECT_WRITE_TIMEOUT.toMillis(), MILLISECONDS);
    channel.runScheduledPendingTasks();
    assertEquals(1, closeCalls.get());
    local.get().tryFailure(new java.io.IOException("closed"));
    disconnect.get().tryFailure(new java.io.IOException("closed"));
    channel.runPendingTasks();
    channel.finishAndReleaseAll();
  }

  @Test
  void anUnwrittenStartupRefusalAlsoHasAFinalDeadline() {
    var disconnect = new AtomicReference<ChannelPromise>();
    var hold =
        new ChannelOutboundHandlerAdapter() {
          @Override
          public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof String text && text.startsWith("DISCONNECT startup_unavailable ")) {
              assertThat(disconnect.compareAndSet(null, promise)).isTrue();
              return;
            }
            ctx.write(msg, promise);
          }
        };
    var handler =
        newHandler(
            new SimpleMeterRegistry(),
            false,
            () -> false,
            (ip, id, instance, tenant, world, realm, pointer, opened) -> {
              throw new AssertionError("refused startup must not connect to Gateway");
            });
    EmbeddedChannel channel = new EmbeddedChannel(hold, handler);
    channel.freezeTime();
    assertThat(disconnect.get()).isNotNull();
    assertTrue(channel.isOpen());
    assertTrue(channel.isWritable());
    channel.advanceTimeBy(TelnetServerHandler.DISCONNECT_WRITE_TIMEOUT.toMillis(), MILLISECONDS);
    channel.runScheduledPendingTasks();
    assertFalse(channel.isOpen());
    disconnect.get().tryFailure(new java.io.IOException("closed"));
    channel.runPendingTasks();
    channel.finishAndReleaseAll();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "HELP\r\n"})
  void aPreconnectedGatewayDoesNotCountAsPlayerInput(String input) {
    var gateway = new RecordingWebSocket();
    var connected = new AtomicBoolean();
    var handler =
        newHandler(
            new SimpleMeterRegistry(),
            false,
            (ip, id, instance, tenant, world, realm, pointer, opened) -> {
              opened.onOpen(gateway);
              connected.set(true);
              return CompletableFuture.completedFuture(gateway);
            });
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    assertThat(connected.get()).isTrue();
    channel.freezeTime();
    channel.outboundMessages().clear();
    channel.advanceTimeBy(1, TimeUnit.MINUTES);
    if (!input.isEmpty()) channel.writeInbound(input);
    channel.advanceTimeBy(1, TimeUnit.MINUTES);
    channel.runScheduledPendingTasks();

    assertThat(gateway.sentTexts).isEmpty();
    assertThat(channel.isOpen()).isFalse();
    assertThat(channel.outboundMessages().toString()).contains("DISCONNECT idle_timeout ");
    channel.finishAndReleaseAll();
  }

  @Test
  void aPendingDefaultGatewayConnectionDoesNotCountAsPlayerInput() {
    var pending = new CompletableFuture<WebSocket>();
    var listener = new AtomicReference<WebSocket.Listener>();
    var handler =
        newHandler(new SimpleMeterRegistry(), false, capturingConnector(listener, pending));
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    channel.freezeTime();
    assertThat(listener.get()).isNotNull(); // Default metadata started a connection.
    channel.advanceTimeBy(TelnetServerHandler.FIRST_COMMAND_TIMEOUT.toMillis(), MILLISECONDS);
    channel.runScheduledPendingTasks();

    assertThat(channel.isOpen()).isFalse();
    assertThat(pending.isCancelled()).isTrue();
    assertThat(channel.outboundMessages().toString()).contains("DISCONNECT idle_timeout ");
    channel.finishAndReleaseAll();
  }

  @Test
  void aPreconnectedGatewayWithAcceptedPlayerInputDoesNotCloseAtFirstCommandDeadline() {
    var gateway = new RecordingWebSocket();
    var handler =
        newHandler(
            new SimpleMeterRegistry(),
            false,
            (ip, id, instance, tenant, world, realm, pointer, opened) -> {
              opened.onOpen(gateway);
              return CompletableFuture.completedFuture(gateway);
            });
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    channel.freezeTime();
    channel.writeInbound("WORLDS\r\n");
    assertThat(gateway.sentTexts).containsExactly("WORLDS\n");
    channel.advanceTimeBy(TelnetServerHandler.FIRST_COMMAND_TIMEOUT.toMillis(), MILLISECONDS);
    channel.runScheduledPendingTasks();

    assertThat(channel.isOpen()).isTrue();
    channel.finishAndReleaseAll();
  }

  @Test
  void aClientThatSentACommandIsLeftToTheGame() {
    EmbeddedChannel channel = new EmbeddedChannel(undirectedHandler(new CompletableFuture<>()));
    channel.freezeTime();
    channel.writeInbound("WORLDS\r\n");
    channel.advanceTimeBy(TelnetServerHandler.FIRST_COMMAND_TIMEOUT.toMillis(), MILLISECONDS);
    channel.runScheduledPendingTasks();
    assertThat(channel.isOpen()).isTrue();
    channel.close();
  }

  @Test
  void anAcceptedHelpResponseThatCannotBeWrittenClosesRatherThanDisappearing() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    channel.freezeTime();
    channel.outboundMessages().clear();
    setWritable(channel, false);
    // A decoder can already have produced this line in the same socket read.
    channel.writeInbound("HELP\r\n");
    assertFalse(channel.isOpen());
    assertThat(channel.outboundMessages()).isEmpty();
    assertEquals(
        1.0, registry.counter("tcpproxy.telnet.discarded", "reason", "output_unread").count());
  }

  @Test
  void anAcceptedNegotiationBufferIsReleasedAndFurtherDecodedLinesAreIgnored() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    TelnetServerHandler handler = newHandler(registry, false);
    EmbeddedChannel channel = new EmbeddedChannel(handler);
    channel.outboundMessages().clear();
    setWritable(channel, false);
    ByteBuf response = Unpooled.buffer(3).writeByte(255).writeByte(251).writeByte(1);
    var method =
        TelnetServerHandler.class.getDeclaredMethod(
            "answer", ChannelHandlerContext.class, Object.class);
    method.setAccessible(true);
    var ctx = channel.pipeline().context(handler);
    method.invoke(handler, ctx, response);
    assertEquals(0, response.refCnt());
    assertFalse(channel.isOpen());
    handler.channelRead0(ctx, "HELP\r\n");
    assertThat(channel.outboundMessages()).isEmpty();
    assertEquals(
        1.0, registry.counter("tcpproxy.telnet.discarded", "reason", "output_unread").count());
  }

  /** Hold exactly one write below the watermark without completing its promise. */
  private record StalledGateway(
      EmbeddedChannel channel,
      SimpleMeterRegistry registry,
      WebSocket socket,
      WebSocket.Listener listener,
      AtomicReference<ChannelPromise> unfinished,
      AtomicInteger credits) {}

  private StalledGateway stalledGateway() {
    return stalledPlayerWrite("a room\n");
  }

  private StalledGateway stalledPlayerWrite(String textPrefix) {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    var listener = new AtomicReference<WebSocket.Listener>();
    WebSocket socket = mock(WebSocket.class);
    AtomicInteger credits = new AtomicInteger();
    doAnswer(
            call -> {
              credits.addAndGet(Math.toIntExact((Long) call.getArgument(0)));
              return null;
            })
        .when(socket)
        .request(anyLong());
    var unfinished = new AtomicReference<ChannelPromise>();
    var armed = new AtomicBoolean();
    var hold =
        new ChannelOutboundHandlerAdapter() {
          @Override
          public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (armed.get() && msg instanceof String text && text.startsWith(textPrefix)) {
              assertThat(unfinished.compareAndSet(null, promise)).isTrue();
              return;
            }
            ctx.write(msg, promise);
          }
        };
    TelnetServerHandler handler =
        newHandler(
            registry,
            false,
            (ip, id, instance, tenant, world, realm, pointer, opened) -> {
              listener.set(opened);
              return new CompletableFuture<>();
            });
    EmbeddedChannel channel = new EmbeddedChannel(hold, handler);
    channel.freezeTime();
    channel.outboundMessages().clear();
    armed.set(true);
    listener.get().onOpen(socket);
    assertEquals(1, credits.get());
    return new StalledGateway(channel, registry, socket, listener.get(), unfinished, credits);
  }

  @Test
  void theNextGameMessageIsTakenOnlyAfterTheLastOneLeft() {
    StalledGateway fixture = stalledGateway();
    // Simulate Java delivering each callback against one accumulated receive credit.
    for (int i = 0; i < 3; i++) {
      assertEquals(0, fixture.credits().decrementAndGet());
      fixture.listener().onPing(fixture.socket(), ByteBuffer.allocate(0));
      assertEquals(1, fixture.credits().get());
      assertEquals(0, fixture.credits().decrementAndGet());
      fixture.listener().onPong(fixture.socket(), ByteBuffer.allocate(0));
      assertEquals(1, fixture.credits().get());
    }
    verify(fixture.socket(), never()).sendPong(any());
    assertEquals(0, fixture.credits().decrementAndGet());
    fixture.listener().onText(fixture.socket(), "a room", true);
    assertThat(fixture.unfinished().get()).isNotNull();
    assertEquals(0, fixture.credits().get());
    assertThat(fixture.channel().isWritable()).isTrue();
    fixture.unfinished().get().setSuccess();
    fixture.channel().runPendingTasks();
    assertEquals(1, fixture.credits().get());
    fixture
        .channel()
        .advanceTimeBy(TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis(), MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertTrue(fixture.channel().isOpen());
    fixture.channel().finishAndReleaseAll();
  }

  @Test
  void aPendingGatewayWriteBelowTheWatermarkHasItsOwnDeadline() {
    StalledGateway fixture = stalledGateway();
    assertEquals(0, fixture.credits().decrementAndGet());
    fixture.listener().onText(fixture.socket(), "a room", true);
    assertThat(fixture.unfinished().get()).isNotNull();
    assertTrue(fixture.channel().isWritable());
    fixture
        .channel()
        .advanceTimeBy(TelnetServerHandler.GAME_WRITE_TIMEOUT.toMillis() - 1, MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertTrue(fixture.channel().isOpen());
    assertEquals(0, fixture.credits().get());
    fixture.channel().advanceTimeBy(1, MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertFalse(fixture.channel().isOpen());
    fixture.unfinished().get().trySuccess();
    fixture.channel().runPendingTasks();
    assertEquals(0, fixture.credits().get());
    assertEquals(
        1.0,
        fixture.registry().counter("tcpproxy.telnet.discarded", "reason", "output_unread").count());
    fixture.channel().finishAndReleaseAll();
  }

  @Test
  void aFailedGatewayWriteClosesWithoutReplenishingDemand() {
    StalledGateway fixture = stalledGateway();
    assertEquals(0, fixture.credits().decrementAndGet());
    fixture.listener().onText(fixture.socket(), "a room", true);
    fixture.unfinished().get().setFailure(new java.io.IOException("write failed"));
    fixture.channel().runPendingTasks();
    assertFalse(fixture.channel().isOpen());
    assertEquals(0, fixture.credits().get());
    assertEquals(1.0, fixture.registry().counter("discarded").count());
    fixture
        .channel()
        .advanceTimeBy(TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis(), MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertEquals(
        0.0,
        fixture.registry().counter("tcpproxy.telnet.discarded", "reason", "output_unread").count());
    fixture.channel().finishAndReleaseAll();
  }

  @Test
  void aPendingHelpWriteBelowTheWatermarkHasItsOwnDeadline() {
    StalledGateway fixture = stalledPlayerWrite("OK CONNECTED\n");
    fixture.channel().writeInbound("HELP\r\n");
    assertThat(fixture.unfinished().get()).isNotNull();
    assertTrue(fixture.channel().isWritable());
    fixture
        .channel()
        .advanceTimeBy(TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis() - 1, MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertTrue(fixture.channel().isOpen());
    assertEquals(1, fixture.credits().get());
    fixture.channel().advanceTimeBy(1, MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertFalse(fixture.channel().isOpen());
    fixture.unfinished().get().trySuccess();
    fixture.channel().runPendingTasks();
    assertEquals(1, fixture.credits().get());
    assertEquals(
        1.0,
        fixture.registry().counter("tcpproxy.telnet.discarded", "reason", "output_unread").count());
    fixture.channel().finishAndReleaseAll();
  }

  @Test
  void aFailedHelpWriteClosesWithoutReplenishingGatewayDemand() {
    StalledGateway fixture = stalledPlayerWrite("OK CONNECTED\n");
    fixture.channel().writeInbound("HELP\r\n");
    fixture.unfinished().get().setFailure(new java.io.IOException("write failed"));
    fixture.channel().runPendingTasks();
    assertFalse(fixture.channel().isOpen());
    assertEquals(1, fixture.credits().get());
    assertEquals(1.0, fixture.registry().counter("discarded").count());
    fixture
        .channel()
        .advanceTimeBy(TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis(), MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertEquals(
        0.0,
        fixture.registry().counter("tcpproxy.telnet.discarded", "reason", "output_unread").count());
    fixture.channel().finishAndReleaseAll();
  }

  @Test
  void aCompletedHelpWriteCancelsItsDeadlineWithoutReplenishingGatewayDemand() {
    StalledGateway fixture = stalledPlayerWrite("OK CONNECTED\n");
    fixture.channel().writeInbound("HELP\r\n");
    fixture.unfinished().get().setSuccess();
    fixture.channel().runPendingTasks();
    fixture
        .channel()
        .advanceTimeBy(TelnetServerHandler.UNREAD_OUTPUT_TIMEOUT.toMillis(), MILLISECONDS);
    fixture.channel().runScheduledPendingTasks();
    assertTrue(fixture.channel().isOpen());
    assertEquals(1, fixture.credits().get());
    fixture.channel().finishAndReleaseAll();
  }

  @ParameterizedTest
  @ValueSource(strings = {"LOGN me@example.com secret", "secret", "PLAY secret", "LOGIN a secret"})
  void whatAPlayerTypesIsNeverLogged(String line) {
    var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(TelnetServerHandler.class);
    var appender =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    appender.start();
    logger.addAppender(appender);
    try {
      EmbeddedChannel channel = new EmbeddedChannel(newHandler(new SimpleMeterRegistry(), false));
      channel.writeInbound(line + "\r\n");
      channel.close();
    } finally {
      logger.detachAppender(appender);
    }
    assertThat(appender.list)
        .extracting(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
        .anyMatch(message -> message.startsWith("Received Telnet command: "))
        .noneMatch(message -> message.contains("secret") || message.contains("example.com"));
  }

  private TelnetServerHandler undirectedHandler(CompletableFuture<WebSocket> connection) {
    return newHandler(
        new SimpleMeterRegistry(),
        false,
        () -> true,
        (ip, id, instance, tenant, world, realm, pointer, opened) -> connection,
        Mockito.mock(TcpProxyEventService.class),
        null,
        null,
        null,
        null,
        null,
        TelnetServerHandler.DEFAULT_MAX_BUFFERED_LINES);
  }

  private static void setWritable(EmbeddedChannel channel, boolean writable) {
    channel.unsafe().outboundBuffer().setUserDefinedWritability(1, writable);
    channel.runPendingTasks();
  }

  private static Channel writableChannel() {
    Channel channel = mock(Channel.class);
    when(channel.isWritable()).thenReturn(true);
    return channel;
  }
}
