package net.firedevops.firemud.springcloudgateway.websocket;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.common.runtime.RuntimeLoggingContext;
import net.firedevops.firemud.springcloudgateway.config.GameplayWebSocketBridgeProperties;
import net.firedevops.firemud.springcloudgateway.filter.GameplayHandshakeFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpHeaders;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.server.HttpServerRequest;

/** Keeps the downstream gameplay socket open while rebinding a replacement upstream session. */
public class GameplayWebSocketBridgeHandler implements WebSocketHandler, SmartLifecycle {
  private static final Logger LOG = LoggerFactory.getLogger(GameplayWebSocketBridgeHandler.class);
  private static final Duration UPSTREAM_CONNECT_TIMEOUT = Duration.ofSeconds(1);
  private static final Duration DOWNSTREAM_CLOSE_TIMEOUT = UPSTREAM_CONNECT_TIMEOUT;
  private static final Duration UPSTREAM_CLOSE_TIMEOUT = Duration.ofSeconds(5);
  private static final Duration SILENCE_LIMIT = Duration.ofSeconds(90);
  private static final int PINGS_PER_SILENCE_LIMIT = 3;
  private static final CloseStatus PLANNED_DRAIN =
      new CloseStatus(1000, "logout;subreason=gateway_restart");
  private static final String CONNECTION_MODE_HEADER = "X-Firemud-Connection-Mode";
  private static final String CONNECT_CONTEXT_HEADER = "X-Firemud-Connect-Context";
  private static final String TRANSPORT_SESSION_HEADER = "X-Firemud-Transport-Session-Id";
  private static final String WORLD_SLUG_HEADER = "X-World-Slug";
  private static final String REALM_SLUG_HEADER = "X-Realm-Slug";
  private static final String POINTER_VERSION_HEADER = "X-Pointer-Version";
  private static final CloseStatus BACKEND_UNAVAILABLE =
      new CloseStatus(1013, "backend_unavailable");
  private static final CloseStatus INTERNAL_ERROR = new CloseStatus(1011, "internal_error");
  private static final List<String> FORWARDED_HEADERS =
      List.of(
          "X-Game-Instance-Id",
          "X-Tenant-Id",
          WORLD_SLUG_HEADER,
          REALM_SLUG_HEADER,
          POINTER_VERSION_HEADER,
          "X-Requires-Solo-Tick",
          "X-Proxy-Connection-Id",
          CONNECTION_MODE_HEADER,
          CONNECT_CONTEXT_HEADER,
          TRANSPORT_SESSION_HEADER);

  private final ReactorNettyWebSocketClient client;
  private final AuthenticatedGameplayWebSocketClient authenticatedClient;
  private final GameplayWebSocketBridgeProperties properties;
  private final RuntimeIdentity runtimeIdentity;
  private final GameplayWebSocketObservability gameplayWebSocketObservability;
  private final Duration silenceLimit;
  private final Set<BridgeState> activeBridges = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean shuttingDown = new AtomicBoolean();
  private final AtomicBoolean missingAuthenticatedClientWarningLogged = new AtomicBoolean();
  private final Object lifecycleMonitor = new Object();
  private volatile Mono<Void> shutdownCompletion;

  public GameplayWebSocketBridgeHandler(
      ReactorNettyWebSocketClient client,
      GameplayWebSocketBridgeProperties properties,
      RuntimeIdentity runtimeIdentity,
      GameplayWebSocketObservability gameplayWebSocketObservability) {
    this(client, properties, runtimeIdentity, gameplayWebSocketObservability, null);
  }

  public GameplayWebSocketBridgeHandler(
      ReactorNettyWebSocketClient client,
      GameplayWebSocketBridgeProperties properties,
      RuntimeIdentity runtimeIdentity,
      GameplayWebSocketObservability gameplayWebSocketObservability,
      AuthenticatedGameplayWebSocketClient authenticatedClient) {
    this(
        client,
        properties,
        runtimeIdentity,
        gameplayWebSocketObservability,
        authenticatedClient,
        SILENCE_LIMIT);
  }

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Injected clients, properties, runtime identity, and observability remain internal.")
  public GameplayWebSocketBridgeHandler(
      ReactorNettyWebSocketClient client,
      GameplayWebSocketBridgeProperties properties,
      RuntimeIdentity runtimeIdentity,
      GameplayWebSocketObservability gameplayWebSocketObservability,
      AuthenticatedGameplayWebSocketClient authenticatedClient,
      Duration silenceLimit) {
    this.client = client;
    this.properties = properties;
    this.runtimeIdentity = runtimeIdentity;
    this.gameplayWebSocketObservability = gameplayWebSocketObservability;
    this.authenticatedClient = authenticatedClient;
    this.silenceLimit = silenceLimit;
  }

  GameplayWebSocketBridgeHandler(
      ReactorNettyWebSocketClient client,
      GameplayWebSocketBridgeProperties properties,
      RuntimeIdentity runtimeIdentity) {
    this(client, properties, runtimeIdentity, GameplayWebSocketObservability.disabled());
  }

  /** A browser drops the connection when nothing it offered is selected. */
  @Override
  public List<String> getSubProtocols() {
    return List.of(GameplayHandshakeFilter.PLAY_SUB_PROTOCOL);
  }

  /** Retain the exact upgraded channel. Completing a close publisher need not mean TCP closed. */
  public WebSocketHandler onTransport(HttpServerRequest request) {
    return new WebSocketHandler() {
      @Override
      public List<String> getSubProtocols() {
        return GameplayWebSocketBridgeHandler.this.getSubProtocols();
      }

      @Override
      public Mono<Void> handle(WebSocketSession session) {
        return GameplayWebSocketBridgeHandler.this.handle(
            session,
            () ->
                request.withConnection(connection -> {
                  var channel = connection.channel();
                  channel
                      .eventLoop()
                      .schedule(
                          () -> {
                            if (channel.isOpen()) channel.close();
                          },
                          DOWNSTREAM_CLOSE_TIMEOUT.toMillis(),
                          TimeUnit.MILLISECONDS);
                }));
      }
    };
  }

  @Override
  public Mono<Void> handle(WebSocketSession downstream) {
    return handle(downstream, () -> {});
  }

  private Mono<Void> handle(WebSocketSession downstream, Runnable armCloseDeadline) {
    BridgeState state = new BridgeState(downstream, properties.bufferCapacity(), armCloseDeadline);
    synchronized (lifecycleMonitor) {
      activeBridges.add(state);
      if (shuttingDown.get()) {
        return closeDownstream(state, plannedDrainClassification())
            .doFinally(signal -> activeBridges.remove(state));
      }
    }
    var origin =
        net.firedevops.firemud.springcloudgateway.filter.VerifiedTcpProxyOrigin.from(downstream);
    if ("trusted_tcp_proxy"
            .equals(downstream.getHandshakeInfo().getHeaders().getFirst(CONNECTION_MODE_HEADER))
        && origin == null
        && authenticatedClient != null) {
      return closeDownstream(state, gameplayWebSocketObservability.authenticatedTcpOriginRequired())
          .doFinally(signal -> activeBridges.remove(state));
    }
    if (origin != null && authenticatedClient == null) {
      // This configuration cannot change during the handler's lifetime; do not log every retry.
      if (missingAuthenticatedClientWarningLogged.compareAndSet(false, true)) {
        LOG.warn(
            "Verified TCP Proxy gameplay origin rejected: no authenticated gameplay upstream client is configured; set firemud.gateway.gameplay.bridge.authenticated-upstream-url (logged once per handler)");
      }
      return closeDownstream(state, gameplayWebSocketObservability.classify(BACKEND_UNAVAILABLE))
          .doFinally(signal -> activeBridges.remove(state));
    }
    HttpHeaders upstreamHeaders = buildUpstreamHeaders(downstream);
    Function<WebSocketHandler, Mono<Void>> upstreamConnector;
    int reconnectAttempts = properties.reconnectAttempts();
    if (origin == null && isFirstPartyWeb(downstream)) {
      if (authenticatedClient == null) {
        return closeDownstream(state, gameplayWebSocketObservability.classify(BACKEND_UNAVAILABLE))
            .doFinally(signal -> activeBridges.remove(state));
      }
      HttpHeaders firstParty = firstPartyHeaders(downstream);
      upstreamConnector =
          upstreamHandler -> authenticatedClient.executeFirstParty(firstParty, upstreamHandler);
      // Its context is spent with the first attempt; the browser reconnects with a new token.
      reconnectAttempts = 0;
    } else if (origin == null) {
      URI upstreamUri = URI.create(properties.upstreamUrl());
      upstreamConnector =
          upstreamHandler -> client.execute(upstreamUri, upstreamHeaders, upstreamHandler);
    } else {
      upstreamHeaders.remove(TRANSPORT_SESSION_HEADER);
      upstreamHeaders.set("X-Client-IP", origin.clientAddress());
      upstreamHeaders.set("X-Proxy-Connection-Id", origin.proxyConnectionId().toString());
      upstreamHeaders.set(CONNECTION_MODE_HEADER, "trusted_tcp_proxy");
      upstreamConnector =
          upstreamHandler ->
              authenticatedClient.execute(
                  upstreamHeaders,
                  upstream -> {
                    // The authenticated TCP listener only offers a fresh login. A correlation ID
                    // alone
                    // cannot prove that the previous admission survived a lost upstream.
                    state.freshLoginRequired.set(true);
                    return upstreamHandler.handle(upstream);
                  });
    }

    Mono<Void> downstreamSend =
        downstream.send(state.outboundToClient.asFlux().map(text -> downstream.textMessage(text)));

    Mono<Void> downstreamReceive =
        downstream
            .receive()
            .doOnNext(message -> state.lastHeardNanos = System.nanoTime())
            // An answer to a ping is for this Gateway alone. Game Session never sees it.
            .filter(message -> message.getType() != WebSocketMessage.Type.PONG)
            .map(WebSocketMessage::getPayloadAsText)
            .doOnNext(payload -> emitIfConnected(downstream, state, payload))
            .then()
            .onErrorResume(
                GameplayBridgeTerminalCloseException.class,
                terminal -> closeDownstream(state, terminal.closeClassification()))
            .doFinally(signal -> {
              state.downstreamClosed.set(true);
              state.inboundToUpstream.tryEmitComplete();
              state.outboundToClient.tryEmitComplete();
              state.downstreamGone.tryEmitEmpty();
            });

    // The last commands get a moment to be sent. A write that is stuck can't hold the upstream
    // socket, and with it the character, any longer than that.
    Mono<Void> upstreamLoop =
        connectWithRetry(downstream, upstreamConnector, state, 0, reconnectAttempts)
            .takeUntilOther(state.downstreamGone.asMono().then(Mono.delay(UPSTREAM_CLOSE_TIMEOUT)));
    return Mono.using(
            () -> watchForSilence(state),
            watch -> Mono.when(downstreamSend, downstreamReceive, upstreamLoop),
            Disposable::dispose)
        .doFinally(signal -> activeBridges.remove(state));
  }

  /**
   * A phone that loses its network says nothing, so the pings are what tells a quiet player from a
   * vanished one. The close ends the upstream socket too, which frees the character for the next
   * PLAY.
   */
  private Disposable watchForSilence(BridgeState state) {
    WebSocketSession downstream = state.downstream;
    // Apart, so that a ping stuck behind a full socket can't hold up the close.
    Disposable pings =
        Flux.interval(silenceLimit.dividedBy(PINGS_PER_SILENCE_LIMIT))
            .onBackpressureDrop()
            .concatMap(tick ->
                downstream.send(
                    Mono.fromSupplier(
                        () -> downstream.pingMessage(factory -> factory.wrap(new byte[0])))))
            .subscribe(ignored -> {}, failure -> LOG.debug("A gameplay ping was not sent"));
    Disposable close =
        Mono.defer(() -> Mono.delay(Duration.ofNanos(silenceLeftNanos(state))))
            .repeat(() -> silenceLeftNanos(state) > 0)
            .then(
                Mono.defer(() ->
                    closeDownstream(state, gameplayWebSocketObservability.silentClientClose())))
            .subscribe(ignored -> {}, failure -> LOG.debug("A silent client's socket stayed open"));
    return Disposables.composite(pings, close);
  }

  private long silenceLeftNanos(BridgeState state) {
    return silenceLimit.toNanos() - (System.nanoTime() - state.lastHeardNanos);
  }

  @Override
  public void start() {
    synchronized (lifecycleMonitor) {
      shuttingDown.set(false);
      shutdownCompletion = null;
    }
  }

  @Override
  public void stop() {
    stop(() -> {});
  }

  @Override
  public void stop(Runnable callback) {
    getOrCreateShutdownCompletion()
        .doFinally(signal -> callback.run())
        .subscribe(
            ignored -> {},
            error -> LOG.warn("Gameplay websocket shutdown encountered a close failure", error));
  }

  @Override
  public boolean isRunning() {
    return !shuttingDown.get();
  }

  @Override
  public int getPhase() {
    return Integer.MAX_VALUE;
  }

  private Mono<Void> getOrCreateShutdownCompletion() {
    synchronized (lifecycleMonitor) {
      if (shutdownCompletion == null) {
        shuttingDown.set(true);
        GameplayWebSocketObservability.CloseClassification plannedDrain =
            plannedDrainClassification();
        List<Mono<Void>> closeOperations =
            activeBridges.stream().map(state -> closeDownstream(state, plannedDrain)).toList();
        shutdownCompletion = Mono.whenDelayError(closeOperations).cache();
      }
      return shutdownCompletion;
    }
  }

  private Mono<Void> connectWithRetry(
      WebSocketSession downstream,
      Function<WebSocketHandler, Mono<Void>> upstreamConnector,
      BridgeState state,
      int attempt,
      int reconnectAttempts) {
    if (state.downstreamClosed.get()) {
      return Mono.empty();
    }
    Sinks.One<Void> connected = Sinks.one();
    WebSocketHandler upstreamHandler =
        upstream -> {
          connected.tryEmitEmpty();
          return bridgeUpstreamSession(downstream, upstream, state);
        };
    Mono<Void> sessionLifecycle = upstreamConnector.apply(upstreamHandler);
    return Mono.when(connected.asMono().timeout(UPSTREAM_CONNECT_TIMEOUT), sessionLifecycle)
        .onErrorResume(
            GameplayBridgeReconnectException.class,
            reconnect -> {
              if (state.downstreamClosed.get()) {
                return Mono.empty();
              }
              if (state.freshLoginRequired.get() || attempt >= reconnectAttempts) {
                try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
                  LOG.warn(
                      "Gameplay upstream reconnect exhausted after {} attempts for downstream {}",
                      attempt + 1,
                      downstream.getId());
                }
                return closeDownstream(
                    state, gameplayWebSocketObservability.classify(BACKEND_UNAVAILABLE));
              }
              try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
                LOG.info(
                    "Gameplay upstream reconnecting attempt {} for downstream {}",
                    attempt + 1,
                    downstream.getId());
              }
              return Mono.delay(Duration.ofMillis(properties.reconnectDelayMs()))
                  .flatMap(ignored ->
                      connectWithRetry(
                          downstream, upstreamConnector, state, attempt + 1, reconnectAttempts));
            })
        .onErrorResume(
            GameplayBridgeTerminalCloseException.class,
            terminal -> {
              if (state.downstreamClosed.get()) {
                return Mono.empty();
              }
              return closeDownstream(state, terminal.closeClassification());
            })
        .onErrorResume(transportError ->
            retryTransportFailure(
                downstream, upstreamConnector, state, attempt, reconnectAttempts));
  }

  private Mono<Void> retryTransportFailure(
      WebSocketSession downstream,
      Function<WebSocketHandler, Mono<Void>> upstreamConnector,
      BridgeState state,
      int attempt,
      int reconnectAttempts) {
    if (state.downstreamClosed.get()) {
      return Mono.empty();
    }
    if (state.freshLoginRequired.get() || attempt >= reconnectAttempts) {
      try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
        LOG.warn(
            "Gameplay upstream transport reconnect exhausted after {} attempts for downstream {}",
            attempt + 1,
            downstream.getId());
      }
      return closeDownstream(state, gameplayWebSocketObservability.classify(BACKEND_UNAVAILABLE));
    }
    try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
      LOG.info(
          "Gameplay upstream transport reconnecting attempt {} for downstream {}",
          attempt + 1,
          downstream.getId());
    }
    return Mono.delay(Duration.ofMillis(properties.reconnectDelayMs()))
        .flatMap(ignored ->
            connectWithRetry(downstream, upstreamConnector, state, attempt + 1, reconnectAttempts));
  }

  private Mono<Void> bridgeUpstreamSession(
      WebSocketSession downstream, WebSocketSession upstream, BridgeState state) {
    state.upstreamConnected.set(true);
    Mono<Void> send =
        upstream.send(
            state
                .inboundToUpstream
                .asFlux()
                .map(upstream::textMessage)
                .doFinally(signal -> state.upstreamConnected.set(false)));
    Mono<Void> receive =
        upstream
            .receive()
            .map(WebSocketMessage::getPayloadAsText)
            .doOnNext(payload -> emitToDownstream(downstream, state, payload))
            .then();

    return Mono.firstWithSignal(send, receive)
        .then(
            upstream.closeStatus().defaultIfEmpty(BACKEND_UNAVAILABLE).flatMap(this::closeOutcome));
  }

  private Mono<Void> closeOutcome(CloseStatus status) {
    if (shouldReconnect(status)) {
      return Mono.error(new GameplayBridgeReconnectException(status));
    }
    return Mono.error(
        new GameplayBridgeTerminalCloseException(gameplayWebSocketObservability.classify(status)));
  }

  private boolean shouldReconnect(CloseStatus status) {
    if (status == null) {
      return true;
    }
    return status.getCode() != 1000
        && status.getCode() != 1001
        && status.getCode() != 1008
        && status.getCode() != 1011;
  }

  private void emitToDownstream(WebSocketSession downstream, BridgeState state, String payload) {
    Sinks.EmitResult result = state.outboundToClient.tryEmitNext(payload);
    if (result == Sinks.EmitResult.FAIL_OVERFLOW) {
      try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
        LOG.warn("Gameplay downstream buffer overflow result={}", result);
      }
      GameplayWebSocketObservability.CloseClassification slowClientClose =
          gameplayWebSocketObservability.slowClientClose();
      throw new GameplayBridgeTerminalCloseException(slowClientClose);
    }
    if (!result.isFailure()) {
      return;
    }
    if (state.downstreamClosed.get()) {
      try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
        LOG.debug("Ignoring gameplay downstream emission during closure result={}", result);
      }
      return;
    }
    try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
      LOG.warn("Gameplay downstream emission failed result={}", result);
    }
    throw new GameplayBridgeTerminalCloseException(
        gameplayWebSocketObservability.classify(INTERNAL_ERROR));
  }

  private Mono<Void> closeDownstream(
      BridgeState state, GameplayWebSocketObservability.CloseClassification closeClassification) {
    Mono<Void> existing = state.closeOperation.get();
    if (existing != null) {
      return existing;
    }
    Mono<Void> closeOperation =
        Mono.defer(
                () -> {
                  if (!state.downstreamClosed.compareAndSet(false, true)) {
                    return Mono.empty();
                  }
                  state.armCloseDeadline.run();
                  state.inboundToUpstream.tryEmitComplete();
                  state.outboundToClient.tryEmitComplete();
                  state.downstreamGone.tryEmitEmpty();
                  return Mono.defer(() -> state.downstream.close(closeClassification.status()))
                      .timeout(DOWNSTREAM_CLOSE_TIMEOUT)
                      .doOnSuccess(unused -> {
                        gameplayWebSocketObservability.recordClose(closeClassification);
                        try (RuntimeLoggingContext ignored = openLoggingContext(state.downstream)) {
                          LOG.info(
                              "Gameplay websocket closed reason={} subreason={} bridge_shutdown_class={} code={}",
                              closeClassification.reason(),
                              closeClassification.subreason(),
                              closeClassification.bridgeShutdownClass(),
                              closeClassification.status().getCode());
                        }
                      })
                      .doOnError(error -> {
                        GameplayWebSocketObservability.CloseClassification failedClose =
                            closeClassification.asUnattributedFailure();
                        gameplayWebSocketObservability.recordClose(failedClose);
                        try (RuntimeLoggingContext ignored = openLoggingContext(state.downstream)) {
                          LOG.warn(
                              "Gameplay websocket close failed reason={} subreason={} bridge_shutdown_class={} code={} error={}",
                              failedClose.reason(),
                              failedClose.subreason(),
                              failedClose.bridgeShutdownClass(),
                              failedClose.status().getCode(),
                              error.getMessage(),
                              error);
                        }
                      });
                })
            .cache();
    if (state.closeOperation.compareAndSet(null, closeOperation)) {
      return closeOperation;
    }
    return state.closeOperation.get();
  }

  private GameplayWebSocketObservability.CloseClassification plannedDrainClassification() {
    return gameplayWebSocketObservability.classify(PLANNED_DRAIN);
  }

  private void emitIfConnected(WebSocketSession downstream, BridgeState state, String payload) {
    if (!state.upstreamConnected.get()) {
      try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
        LOG.debug("Queuing downstream gameplay message during upstream stall");
      }
    }
    Sinks.EmitResult result = state.inboundToUpstream.tryEmitNext(payload);
    if (result.isFailure()) {
      if (state.downstreamClosed.get()) {
        try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
          LOG.debug("Ignoring gameplay inbound emission during closure result={}", result);
        }
        return;
      }
      try (RuntimeLoggingContext ignored = openLoggingContext(downstream)) {
        LOG.warn("Failed to queue downstream gameplay message result={}", result);
      }
      throw new GameplayBridgeTerminalCloseException(
          gameplayWebSocketObservability.classify(BACKEND_UNAVAILABLE));
    }
  }

  RuntimeLoggingContext openLoggingContext(WebSocketSession session) {
    String correlationId =
        firstNonBlank(
            session.getHandshakeInfo().getHeaders().getFirst(TRANSPORT_SESSION_HEADER),
            session.getId());
    return RuntimeLoggingContext.open(runtimeIdentity, correlationId);
  }

  private static String firstNonBlank(String primary, String fallback) {
    return StringUtils.hasText(primary) ? primary : fallback;
  }

  /** The mode is Gateway-owned: every caller-sent value was removed before this one was set. */
  private static boolean isFirstPartyWeb(WebSocketSession downstream) {
    HttpHeaders headers = downstream.getHandshakeInfo().getHeaders();
    return "first_party_web".equals(headers.getFirst(CONNECTION_MODE_HEADER))
        && StringUtils.hasText(headers.getFirst(CONNECT_CONTEXT_HEADER));
  }

  /** Only the signed context: it already carries the target and the browser's address. */
  private static HttpHeaders firstPartyHeaders(WebSocketSession downstream) {
    HttpHeaders headers = new HttpHeaders();
    headers.set(CONNECTION_MODE_HEADER, "first_party_web");
    headers.set(
        CONNECT_CONTEXT_HEADER,
        downstream.getHandshakeInfo().getHeaders().getFirst(CONNECT_CONTEXT_HEADER));
    return headers;
  }

  private HttpHeaders buildUpstreamHeaders(WebSocketSession downstream) {
    HttpHeaders headers = new HttpHeaders();
    HttpHeaders source = downstream.getHandshakeInfo().getHeaders();
    FORWARDED_HEADERS.forEach(name -> {
      String value = source.getFirst(name);
      if (StringUtils.hasText(value)) {
        headers.set(name, value);
      }
    });
    if (!StringUtils.hasText(headers.getFirst(TRANSPORT_SESSION_HEADER))) {
      headers.set(
          TRANSPORT_SESSION_HEADER, Long.toUnsignedString(stablePositiveLong(downstream.getId())));
    }
    return headers;
  }

  private long stablePositiveLong(String value) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      long candidate = ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
      return candidate == Long.MIN_VALUE ? 0L : Math.abs(candidate);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static final class BridgeState {
    private final WebSocketSession downstream;
    private final Sinks.Many<String> inboundToUpstream;
    private final Sinks.Many<String> outboundToClient;
    private final AtomicReference<Mono<Void>> closeOperation = new AtomicReference<>();
    private final AtomicBoolean upstreamConnected = new AtomicBoolean(false);
    private final AtomicBoolean downstreamClosed = new AtomicBoolean(false);
    private final Sinks.Empty<Void> downstreamGone = Sinks.empty();
    private volatile long lastHeardNanos = System.nanoTime();

    private final AtomicBoolean freshLoginRequired = new AtomicBoolean();
    private final Runnable armCloseDeadline;

    private BridgeState(
        WebSocketSession downstream, int bufferCapacity, Runnable armCloseDeadline) {
      this.downstream = downstream;
      this.armCloseDeadline = armCloseDeadline;
      this.inboundToUpstream = Sinks.many().multicast().onBackpressureBuffer(bufferCapacity, false);
      this.outboundToClient =
          Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(bufferCapacity));
    }
  }
}
