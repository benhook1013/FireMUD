package net.firedevops.firemud.springcloudgateway.websocket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.springcloudgateway.config.GameplayWebSocketBridgeProperties;
import net.firedevops.firemud.springcloudgateway.filter.VerifiedTcpProxyOrigin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.HandshakeInfo;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class GameplayWebSocketBridgeHandlerTest {

  @AfterEach
  void clearMdc() {
    MDC.clear();
  }

  @Test
  void openLoggingContextPrefersTransportSessionHeader() {
    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            mock(ReactorNettyWebSocketClient.class),
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 2, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null));
    WebSocketSession session = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Firemud-Transport-Session-Id", "9001");
    when(session.getId()).thenReturn("session-fallback");
    when(session.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);

    try (var ignored = handler.openLoggingContext(session)) {
      assertThat(MDC.get("service")).isEqualTo("spring-cloud-gateway");
      assertThat(MDC.get("serviceInstanceId")).isEqualTo("gateway-test");
      assertThat(MDC.get("correlationId")).isEqualTo("9001");
    }

    assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
  }

  @Test
  void bridgeGeneratesTransportSessionIdWhenTrustedAdmissionProvidesNone() {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Firemud-Connection-Mode", "trusted_tcp_proxy");
    AtomicReference<HttpHeaders> upstreamHeaders = new AtomicReference<>();

    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          upstreamHeaders.set(invocation.getArgument(1));
          return Mono.never();
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null));

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .thenCancel()
        .verify();

    assertThat(upstreamHeaders.get()).isNotNull();
    assertThat(upstreamHeaders.get().getFirst("X-Firemud-Connection-Mode"))
        .isEqualTo("trusted_tcp_proxy");
    assertThat(upstreamHeaders.get().getFirst("X-Firemud-Transport-Session-Id"))
        .matches("\\d+")
        .isNotEqualTo("9001");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ws", "wss"})
  void ordinaryUpstreamKeepsItsClientWhenAuthenticatedUpstreamIsConfigured(String scheme) {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    AuthenticatedGameplayWebSocketClient authenticated =
        mock(AuthenticatedGameplayWebSocketClient.class);
    URI ordinaryUpstream = URI.create(scheme + "://game-session-service:8080/ws/game");
    when(authenticated.upstream())
        .thenReturn(URI.create("wss://game-session-service:8444/ws/game/tcp"));
    WebSocketSession downstream = mock(WebSocketSession.class);
    HandshakeInfo handshake = mock(HandshakeInfo.class);
    when(downstream.getId()).thenReturn("ordinary-downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshake);
    when(handshake.getHeaders()).thenReturn(new HttpHeaders());
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenReturn(Mono.never());
    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(ordinaryUpstream.toString(), 1, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            GameplayWebSocketObservability.disabled(),
            authenticated);

    StepVerifier.create(handler.handle(downstream)).expectSubscription().thenCancel().verify();

    verify(client)
        .execute(eq(ordinaryUpstream), any(HttpHeaders.class), any(WebSocketHandler.class));
    verify(authenticated, never()).execute(any(), any());
  }

  @Test
  void ordinaryUpstreamRetryKeepsItsClientWhenUrisMatchAuthenticatedUpstream() {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    AuthenticatedGameplayWebSocketClient authenticated =
        mock(AuthenticatedGameplayWebSocketClient.class);
    URI upstream = URI.create("wss://game-session-service:8444/ws/game/tcp");
    when(authenticated.upstream()).thenReturn(upstream);
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenReturn(Mono.error(new IllegalStateException("connection failed")));
    WebSocketSession downstream = mock(WebSocketSession.class);
    HandshakeInfo handshake = mock(HandshakeInfo.class);
    when(downstream.getId()).thenReturn("ordinary-retry-downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshake);
    when(handshake.getHeaders()).thenReturn(new HttpHeaders());
    Sinks.Empty<Void> closed = Sinks.empty();
    when(downstream.send(any())).thenReturn(Mono.empty());
    when(downstream.receive()).thenReturn(closed.asMono().thenMany(Flux.empty()));
    when(downstream.close(any(CloseStatus.class)))
        .thenReturn(Mono.fromRunnable(closed::tryEmitEmpty));
    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(upstream.toString(), 1, 0L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            GameplayWebSocketObservability.disabled(),
            authenticated);

    StepVerifier.create(handler.handle(downstream)).expectComplete().verify(Duration.ofSeconds(5));

    verify(client, times(2))
        .execute(eq(upstream), any(HttpHeaders.class), any(WebSocketHandler.class));
    verify(authenticated, never()).execute(any(), any());
    verify(downstream).close(new CloseStatus(1013, "backend_unavailable"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void downstreamClosureDuringReconnectBackoffSkipsNextUpstreamExecution(
      boolean failAfterTransportConnect) {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshake = mock(HandshakeInfo.class);
    Sinks.Empty<Void> downstreamClosed = Sinks.empty();

    when(downstream.getId()).thenReturn("reconnect-backoff-downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshake);
    when(handshake.getHeaders()).thenReturn(new HttpHeaders());
    when(downstream.send(any())).thenReturn(Mono.empty());
    when(downstream.receive())
        .thenReturn(downstreamClosed.asMono().thenMany(Flux.<WebSocketMessage>empty()));
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.empty());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          if (!failAfterTransportConnect) {
            return Mono.error(new IllegalStateException("connection failed"));
          }
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 1, 1_000L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null));

    StepVerifier.withVirtualTime(() -> handler.handle(downstream))
        .then(() -> {
          verify(client)
              .execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class));
          downstreamClosed.tryEmitEmpty();
        })
        .thenAwait(Duration.ofSeconds(2))
        .expectComplete()
        .verify(Duration.ofSeconds(5));

    verify(client).execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void tcpCanRetrySetupButCannotReplaceALostAdmissionWithAnEmptyLogin(boolean streamError) {
    var origin = mock(VerifiedTcpProxyOrigin.class);
    when(origin.clientAddress()).thenReturn("127.0.0.1");
    when(origin.proxyConnectionId()).thenReturn(UUID.randomUUID());
    var downstream = mock(WebSocketSession.class);
    var handshake = mock(HandshakeInfo.class);
    when(downstream.getId()).thenReturn("tcp");
    when(downstream.getAttributes())
        .thenReturn(Map.of(VerifiedTcpProxyOrigin.class.getName(), origin));
    when(downstream.getHandshakeInfo()).thenReturn(handshake);
    when(handshake.getHeaders()).thenReturn(new HttpHeaders());
    var closed = Sinks.<Void>empty();
    when(downstream.send(any())).thenReturn(Mono.empty());
    when(downstream.receive()).thenReturn(closed.asMono().thenMany(Flux.empty()));
    when(downstream.close(any())).thenReturn(Mono.fromRunnable(closed::tryEmitEmpty));
    var upstream = mock(WebSocketSession.class);
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive())
        .thenReturn(
            streamError ? Flux.error(new java.io.IOException("transport lost")) : Flux.empty());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    var authenticated = mock(AuthenticatedGameplayWebSocketClient.class);
    when(authenticated.execute(any(), any()))
        .thenReturn(Mono.error(new java.io.IOException("setup refused")))
        .thenAnswer(call -> call.<WebSocketHandler>getArgument(1).handle(upstream));
    var handler =
        new GameplayWebSocketBridgeHandler(
            mock(ReactorNettyWebSocketClient.class),
            new GameplayWebSocketBridgeProperties(null, 40, 1L, 16),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            GameplayWebSocketObservability.disabled(),
            authenticated);

    StepVerifier.create(handler.handle(downstream)).expectComplete().verify(Duration.ofSeconds(5));
    verify(authenticated, times(2)).execute(any(), any());
    verify(downstream).close(new CloseStatus(1013, "backend_unavailable"));
  }

  @Test
  void verifiedTcpOriginSelectsAuthenticatedClientAndRelaysOnlyVerifiedOrigin() {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    AuthenticatedGameplayWebSocketClient authenticated =
        mock(AuthenticatedGameplayWebSocketClient.class);
    when(authenticated.upstream())
        .thenReturn(URI.create("wss://game-session-service:8444/ws/game/tcp"));
    when(authenticated.execute(any(), any())).thenReturn(Mono.never());
    VerifiedTcpProxyOrigin origin = mock(VerifiedTcpProxyOrigin.class);
    UUID connectionId = UUID.fromString("9fb38c88-2f1d-42aa-8e0b-7eb69caf8814");
    when(origin.clientAddress()).thenReturn("203.0.113.99");
    when(origin.proxyConnectionId()).thenReturn(connectionId);
    WebSocketSession downstream = mock(WebSocketSession.class);
    HandshakeInfo handshake = mock(HandshakeInfo.class);
    when(downstream.getId()).thenReturn("tcp-downstream");
    when(downstream.getAttributes())
        .thenReturn(Map.of(VerifiedTcpProxyOrigin.class.getName(), origin));
    when(downstream.getHandshakeInfo()).thenReturn(handshake);
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Client-IP", "unverified");
    headers.set("X-Proxy-Connection-Id", "unverified");
    headers.set("X-Firemud-Transport-Session-Id", "9001");
    when(handshake.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "wss://game-session-service:8080/ws/game", 1, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            GameplayWebSocketObservability.disabled(),
            authenticated);

    StepVerifier.create(handler.handle(downstream)).expectSubscription().thenCancel().verify();

    ArgumentCaptor<HttpHeaders> forwarded = ArgumentCaptor.forClass(HttpHeaders.class);
    verify(authenticated).execute(forwarded.capture(), any());
    verify(client, never())
        .execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class));
    assertThat(forwarded.getValue().getFirst("X-Client-IP")).isEqualTo("203.0.113.99");
    assertThat(forwarded.getValue().getFirst("X-Proxy-Connection-Id"))
        .isEqualTo(connectionId.toString());
    assertThat(forwarded.getValue().getFirst("X-Firemud-Connection-Mode"))
        .isEqualTo("trusted_tcp_proxy");
    assertThat(forwarded.getValue().getFirst("X-Firemud-Transport-Session-Id")).isNull();
  }

  @Test
  @ExtendWith(OutputCaptureExtension.class)
  void missingAuthenticatedClientWarnsOnceWithoutConnectionDetailsAndKeepsFailClosed(
      CapturedOutput output) {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 1, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null));
    VerifiedTcpProxyOrigin origin = mock(VerifiedTcpProxyOrigin.class);
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Firemud-Connection-Mode", "trusted_tcp_proxy");
    headers.set("X-Firemud-Transport-Session-Id", "private-transport-session");
    headers.set("X-Firemud-Connect-Context", "private-connect-context");
    headers.set(HttpHeaders.AUTHORIZATION, "Bearer private-credential");
    headers.set(HttpHeaders.COOKIE, "private-cookie");

    for (int attempt = 0; attempt < 10; attempt++) {
      WebSocketSession downstream = mock(WebSocketSession.class);
      HandshakeInfo handshake = mock(HandshakeInfo.class);
      when(downstream.getId()).thenReturn("private-downstream-session");
      when(downstream.getAttributes())
          .thenReturn(Map.of(VerifiedTcpProxyOrigin.class.getName(), origin));
      when(downstream.getHandshakeInfo()).thenReturn(handshake);
      when(handshake.getHeaders()).thenReturn(headers);
      when(downstream.close(any(CloseStatus.class))).thenReturn(Mono.empty());

      StepVerifier.create(handler.handle(downstream)).verifyComplete();

      verify(downstream).close(new CloseStatus(1013, "backend_unavailable"));
      verify(downstream, never()).send(any());
      verify(downstream, never()).receive();
    }

    verify(client, never())
        .execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class));
    assertThat(output.getAll())
        .containsOnlyOnce("no authenticated gameplay upstream client is configured")
        .contains("firemud.gateway.gameplay.bridge.authenticated-upstream-url")
        .doesNotContain(
            "private-transport-session",
            "private-connect-context",
            "private-credential",
            "private-cookie",
            "private-downstream-session");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void rejectedTcpOriginCloseIsBoundedAndRecorded(boolean verifiedOrigin) {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    AuthenticatedGameplayWebSocketClient authenticated =
        mock(AuthenticatedGameplayWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    HandshakeInfo handshake = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    headers.set("X-Firemud-Connection-Mode", "trusted_tcp_proxy");
    Map<String, Object> attributes =
        verifiedOrigin
            ? Map.of(VerifiedTcpProxyOrigin.class.getName(), mock(VerifiedTcpProxyOrigin.class))
            : Map.of();
    when(downstream.getId()).thenReturn("tcp-downstream");
    when(downstream.getAttributes()).thenReturn(attributes);
    when(downstream.getHandshakeInfo()).thenReturn(handshake);
    when(handshake.getHeaders()).thenReturn(headers);
    when(downstream.close(any(CloseStatus.class))).thenReturn(Mono.never());

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 1, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            new GameplayWebSocketObservability(meterRegistry),
            verifiedOrigin ? null : authenticated);

    StepVerifier.withVirtualTime(() -> handler.handle(downstream))
        .thenAwait(Duration.ofSeconds(2))
        .expectError(TimeoutException.class)
        .verify(Duration.ofSeconds(5));

    CloseStatus expected =
        verifiedOrigin
            ? new CloseStatus(1013, "backend_unavailable")
            : new CloseStatus(1008, "authenticated_tcp_origin_required");
    verify(downstream).close(expected);
    verify(client, never())
        .execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class));
    verify(authenticated, never()).execute(any(), any());
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason", verifiedOrigin ? "backend_unavailable" : "policy_violation",
                    "subreason", "none",
                    "bridge_shutdown_class", "unattributed_failure")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void actualLocalShutdownClosesEstablishedBridgeWithPlannedDrain() {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    GameplayWebSocketObservability observability =
        new GameplayWebSocketObservability(meterRegistry);
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();

    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    when(downstream.close(any(CloseStatus.class))).thenReturn(Mono.empty());
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.never());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            observability);
    AtomicBoolean shutdownComplete = new AtomicBoolean();

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .then(() -> handler.stop(() -> shutdownComplete.set(true)))
        .thenCancel()
        .verify();

    assertThat(shutdownComplete).isTrue();
    ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
    verify(downstream).close(closeStatus.capture());
    assertThat(closeStatus.getValue().getCode()).isEqualTo(1000);
    assertThat(closeStatus.getValue().getReason()).isEqualTo("logout;subreason=gateway_restart");
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason",
                    "logout",
                    "subreason",
                    "gateway_restart",
                    "bridge_shutdown_class",
                    "planned_drain")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void closeWriteFailureRecordsUnattributedClassificationAndCompletesStopCallback() {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    GameplayWebSocketObservability observability =
        new GameplayWebSocketObservability(meterRegistry);
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();

    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    when(downstream.close(any(CloseStatus.class)))
        .thenReturn(Mono.error(new IllegalStateException("close write failed")));
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.never());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            observability);
    AtomicBoolean shutdownComplete = new AtomicBoolean();

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .then(() -> handler.stop(() -> shutdownComplete.set(true)))
        .thenCancel()
        .verify();

    assertThat(shutdownComplete).isTrue();
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason",
                    "logout",
                    "subreason",
                    "gateway_restart",
                    "bridge_shutdown_class",
                    "unattributed_failure")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(meterRegistry.find("gateway.websocket.closes").counters()).hasSize(1);
    verify(downstream).close(any(CloseStatus.class));
  }

  @Test
  void neverCompletingCloseIsBoundedAndRecordsUnattributedClassification() {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    GameplayWebSocketObservability observability =
        new GameplayWebSocketObservability(meterRegistry);
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();

    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    when(downstream.close(any(CloseStatus.class))).thenReturn(Mono.never());
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.never());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            observability);
    AtomicBoolean shutdownComplete = new AtomicBoolean();

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .then(() -> handler.stop(() -> shutdownComplete.set(true)))
        .thenAwait(Duration.ofSeconds(2))
        .thenCancel()
        .verify();

    assertThat(shutdownComplete).isTrue();
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason",
                    "logout",
                    "subreason",
                    "gateway_restart",
                    "bridge_shutdown_class",
                    "unattributed_failure")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(meterRegistry.find("gateway.websocket.closes").counters()).hasSize(1);
    verify(downstream).close(any(CloseStatus.class));
  }

  @Test
  void repeatedStopCallbacksWaitForTheSamePendingCloseWrite() {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    GameplayWebSocketObservability observability =
        new GameplayWebSocketObservability(meterRegistry);
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    Sinks.One<Void> closeWrite = Sinks.one();

    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    when(downstream.close(any(CloseStatus.class))).thenReturn(closeWrite.asMono());
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.never());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            observability);
    AtomicBoolean firstShutdownComplete = new AtomicBoolean();
    AtomicBoolean secondShutdownComplete = new AtomicBoolean();

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .then(() -> {
          handler.stop(() -> firstShutdownComplete.set(true));
          handler.stop(() -> secondShutdownComplete.set(true));
          assertThat(firstShutdownComplete).isFalse();
          assertThat(secondShutdownComplete).isFalse();
          closeWrite.tryEmitEmpty();
        })
        .then(() -> {
          assertThat(firstShutdownComplete).isTrue();
          assertThat(secondShutdownComplete).isTrue();
        })
        .thenCancel()
        .verify();

    verify(downstream, times(1)).close(any(CloseStatus.class));
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason",
                    "logout",
                    "subreason",
                    "gateway_restart",
                    "bridge_shutdown_class",
                    "planned_drain")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void actualDownstreamBufferOverflowRecordsSlowClientClassification() {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    GameplayWebSocketObservability observability =
        new GameplayWebSocketObservability(meterRegistry);
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    WebSocketMessage firstPayload = mock(WebSocketMessage.class);
    WebSocketMessage secondPayload = mock(WebSocketMessage.class);

    when(firstPayload.getPayloadAsText()).thenReturn("first");
    when(secondPayload.getPayloadAsText()).thenReturn("second");
    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any()))
        .thenAnswer(invocation -> {
          Publisher<WebSocketMessage> outbound = invocation.getArgument(0);
          Flux.from(outbound)
              .subscribe(
                  new BaseSubscriber<>() {
                    @Override
                    protected void hookOnSubscribe(Subscription subscription) {
                      // Keep the outbound sink subscribed without consuming its first item.
                    }
                  });
          return Mono.never();
        });
    when(downstream.receive()).thenReturn(Flux.never());
    when(downstream.close(any(CloseStatus.class))).thenReturn(Mono.empty());
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.just(firstPayload, secondPayload));
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 1),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            observability);

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .thenCancel()
        .verify();

    ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
    verify(downstream).close(closeStatus.capture());
    assertThat(closeStatus.getValue().getCode()).isEqualTo(1008);
    assertThat(closeStatus.getValue().getReason())
        .isEqualTo("policy_violation;subreason=edge_backpressure");
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason",
                    "policy_violation",
                    "subreason",
                    "edge_backpressure",
                    "bridge_shutdown_class",
                    "unattributed_failure")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(meterRegistry.get("gateway.websocket.slow_client_closes").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void inboundBufferWithoutUpstreamSubscriberClosesBackendUnavailable() {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    WebSocketMessage payload = mock(WebSocketMessage.class);
    Sinks.Many<WebSocketMessage> downstreamMessages = Sinks.many().unicast().onBackpressureBuffer();
    CountDownLatch closeInvoked = new CountDownLatch(1);
    Sinks.One<Void> closeWrite = Sinks.one();
    AtomicReference<CloseStatus> closeStatus = new AtomicReference<>();

    when(payload.getPayloadAsText()).thenReturn("command");
    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(downstreamMessages.asFlux());
    when(downstream.close(any(CloseStatus.class)))
        .thenAnswer(invocation -> {
          closeStatus.set(invocation.getArgument(0));
          closeInvoked.countDown();
          return closeWrite.asMono();
        });
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.never());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 1),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null));

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .then(() -> {
          assertThat(downstreamMessages.tryEmitNext(payload)).isEqualTo(Sinks.EmitResult.OK);
          downstreamMessages.tryEmitNext(payload);
        })
        .then(() -> {
          awaitClose(closeInvoked);
          assertThat(closeStatus.get()).isNotNull();
          assertThat(closeStatus.get().getCode()).isEqualTo(1013);
          assertThat(closeStatus.get().getReason()).isEqualTo("backend_unavailable");
          closeWrite.tryEmitEmpty();
        })
        .thenCancel()
        .verify();
  }

  @Test
  void inboundBufferOverflowClosesBackendUnavailable() {
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    WebSocketMessage firstPayload = mock(WebSocketMessage.class);
    WebSocketMessage secondPayload = mock(WebSocketMessage.class);
    Sinks.Many<WebSocketMessage> downstreamMessages = Sinks.many().unicast().onBackpressureBuffer();
    CountDownLatch closeInvoked = new CountDownLatch(1);
    Sinks.One<Void> closeWrite = Sinks.one();
    AtomicReference<CloseStatus> closeStatus = new AtomicReference<>();

    when(firstPayload.getPayloadAsText()).thenReturn("first");
    when(secondPayload.getPayloadAsText()).thenReturn("second");
    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(downstreamMessages.asFlux());
    when(downstream.close(any(CloseStatus.class)))
        .thenAnswer(invocation -> {
          closeStatus.set(invocation.getArgument(0));
          closeInvoked.countDown();
          return closeWrite.asMono();
        });
    when(upstream.send(any()))
        .thenAnswer(invocation -> {
          Publisher<WebSocketMessage> outbound = invocation.getArgument(0);
          Flux.from(outbound)
              .subscribe(
                  new BaseSubscriber<>() {
                    @Override
                    protected void hookOnSubscribe(Subscription subscription) {
                      // Keep the inbound sink subscribed without consuming its buffer.
                    }
                  });
          return Mono.never();
        });
    when(upstream.receive()).thenReturn(Flux.never());
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 1),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null));

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .then(() -> {
          assertThat(downstreamMessages.tryEmitNext(firstPayload)).isEqualTo(Sinks.EmitResult.OK);
          downstreamMessages.tryEmitNext(secondPayload);
        })
        .then(() -> {
          awaitClose(closeInvoked);
          assertThat(closeStatus.get()).isNotNull();
          assertThat(closeStatus.get().getCode()).isEqualTo(1013);
          assertThat(closeStatus.get().getReason()).isEqualTo("backend_unavailable");
          closeWrite.tryEmitEmpty();
        })
        .thenCancel()
        .verify();
  }

  @Test
  void liveNonOverflowDownstreamEmissionUsesInternalClassification() {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    GameplayWebSocketObservability observability =
        new GameplayWebSocketObservability(meterRegistry);
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    WebSocketMessage payload = mock(WebSocketMessage.class);

    when(payload.getPayloadAsText()).thenReturn("payload");
    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any()))
        .thenAnswer(invocation -> {
          Publisher<WebSocketMessage> outbound = invocation.getArgument(0);
          Flux.from(outbound)
              .subscribe(
                  new BaseSubscriber<>() {
                    @Override
                    protected void hookOnSubscribe(Subscription subscription) {
                      subscription.cancel();
                    }
                  });
          return Mono.never();
        });
    when(downstream.receive()).thenReturn(Flux.never());
    when(downstream.close(any(CloseStatus.class))).thenReturn(Mono.empty());
    when(upstream.send(any())).thenReturn(Mono.never());
    when(upstream.receive()).thenReturn(Flux.just(payload));
    when(upstream.closeStatus()).thenReturn(Mono.empty());
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            observability);

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .thenCancel()
        .verify();

    ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
    verify(downstream).close(closeStatus.capture());
    assertThat(closeStatus.getValue().getCode()).isEqualTo(1011);
    assertThat(closeStatus.getValue().getReason()).isEqualTo("internal_error");
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason",
                    "internal_error",
                    "subreason",
                    "none",
                    "bridge_shutdown_class",
                    "unattributed_failure")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(meterRegistry.find("gateway.websocket.slow_client_closes").counter()).isNull();
  }

  @Test
  void actualBridgeCloseRecordsPlannedDrainAttribution() {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    GameplayWebSocketObservability observability =
        new GameplayWebSocketObservability(meterRegistry);
    ReactorNettyWebSocketClient client = mock(ReactorNettyWebSocketClient.class);
    WebSocketSession downstream = mock(WebSocketSession.class);
    WebSocketSession upstream = mock(WebSocketSession.class);
    HandshakeInfo handshakeInfo = mock(HandshakeInfo.class);
    HttpHeaders headers = new HttpHeaders();
    CloseStatus plannedDrain = new CloseStatus(1000, "logout;subreason=gateway_restart");

    when(downstream.getId()).thenReturn("downstream");
    when(downstream.getHandshakeInfo()).thenReturn(handshakeInfo);
    when(handshakeInfo.getHeaders()).thenReturn(headers);
    when(downstream.send(any())).thenReturn(Mono.never());
    when(downstream.receive()).thenReturn(Flux.never());
    when(downstream.close(any(CloseStatus.class))).thenReturn(Mono.empty());
    when(upstream.send(any())).thenReturn(Mono.empty());
    when(upstream.receive()).thenReturn(Flux.empty());
    when(upstream.closeStatus()).thenReturn(Mono.just(plannedDrain));
    when(client.execute(any(URI.class), any(HttpHeaders.class), any(WebSocketHandler.class)))
        .thenAnswer(invocation -> {
          WebSocketHandler upstreamHandler = invocation.getArgument(2);
          return upstreamHandler.handle(upstream);
        });

    GameplayWebSocketBridgeHandler handler =
        new GameplayWebSocketBridgeHandler(
            client,
            new GameplayWebSocketBridgeProperties(
                "ws://game-session-service:8080/ws/game", 0, 50L, 128),
            new RuntimeIdentity(
                "spring-cloud-gateway", "gateway-test", null, Instant.EPOCH, null, null, null),
            observability);

    StepVerifier.create(handler.handle(downstream))
        .expectSubscription()
        .thenAwait(Duration.ofMillis(100))
        .thenCancel()
        .verify();

    ArgumentCaptor<CloseStatus> closeStatus = ArgumentCaptor.forClass(CloseStatus.class);
    verify(downstream).close(closeStatus.capture());
    assertThat(closeStatus.getValue().getCode()).isEqualTo(1000);
    assertThat(closeStatus.getValue().getReason()).isEqualTo("logout;subreason=gateway_restart");
    assertThat(
            meterRegistry
                .get("gateway.websocket.closes")
                .tags(
                    "reason",
                    "logout",
                    "subreason",
                    "gateway_restart",
                    "bridge_shutdown_class",
                    "planned_drain")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  private static void awaitClose(CountDownLatch closeInvoked) {
    try {
      assertThat(closeInvoked.await(5, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("Interrupted while waiting for WebSocket close", e);
    }
  }
}
