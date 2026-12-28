package net.firedevops.firemud.tcpproxy.telnet;

import io.micrometer.core.annotation.Timed;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.codec.haproxy.HAProxyCommand;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyMessageDecoder;
import io.netty.handler.codec.haproxy.HAProxyProxiedProtocol;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.concurrent.ScheduledFuture;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.common.grpc.TlsCertificateWatcher;
import net.firedevops.firemud.common.grpc.TlsServerCredentialCheck;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.tcpproxy.health.GatewayGameplayReadinessProbe;
import net.firedevops.firemud.tcpproxy.service.TcpProxyEventService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** Simple Netty-based Telnet server that forwards input to the gateway via WebSocket. */
@Component
public final class TelnetServer {
  private static final Logger logger = LoggerFactory.getLogger(TelnetServer.class);

  /** The edge sends its header and its TLS at once; nobody types them. */
  private static final int EDGE_OPENING_TIMEOUT_SECONDS = 5;

  /** The type of a URI among a certificate's subject alternative names. */
  private static final Integer URI_NAME = 6;

  private static final int NO_PORT = -1;

  private final int port;
  private final int proxyProtocolPort;
  private final String edgeCaPath;
  private final String edgeIdentity;
  private final boolean tlsEnabled;
  private final String certPath;
  private final String keyPath;
  private final boolean advertiseMcp;
  private final int maxConnections;
  private final int maxConnectionsPerIp;
  private final int maxLineBytes;
  private final int maxBufferedLines;
  private final String defaultGameInstanceId;
  private final String defaultTenantId;
  private final String defaultWorldSlug;
  private final String defaultRealmSlug;
  private final String defaultPointerVersion;
  private final java.util.concurrent.atomic.AtomicInteger activeConnections =
      new java.util.concurrent.atomic.AtomicInteger();
  private final java.util.concurrent.atomic.AtomicInteger bufferDepth =
      new java.util.concurrent.atomic.AtomicInteger();
  private final Counter connectionCounter;
  private final Counter discardedCommandCounter;
  private final Counter proxyProtocolDiscardedCounter;
  private final Counter tlsMisconfigCounter;
  private final Counter bridgeMetadataMisconfigCounter;
  private final Counter connectionLimitExceededCounter;
  private final MeterRegistry meterRegistry;
  private final TcpProxyEventService eventService;
  private final BooleanSupplier gameplayTrafficReady;
  private final String gatewayWsUrl;
  private final TelnetServerHandler.WebSocketConnector webSocketConnector;
  private final RuntimeIdentity runtimeIdentity;
  private final Map<String, Integer> connectionsByIp = new ConcurrentHashMap<>();
  private volatile int boundPort;
  private EventLoopGroup bossGroup;
  private EventLoopGroup workerGroup;
  private volatile Channel serverChannel;
  private volatile Channel proxyProtocolChannel;
  private final AtomicBoolean running = new AtomicBoolean(false);
  private final Object tlsReloadMonitor = new Object();
  private volatile SslContext sslContext;
  private volatile SslContext edgeSslContext;
  private volatile TlsCertificateWatcher tlsCertificateWatcher;

  @Autowired
  public TelnetServer(
      @Value("${TCP_PROXY_PORT:2323}") int port,
      @Value("${TCP_PROXY_PROXY_PROTOCOL_PORT:}") Integer proxyProtocolPort,
      @Value("${TCP_PROXY_PROXY_PROTOCOL_CLIENT_CA_CERT:}") String edgeCaPath,
      @Value("${TCP_PROXY_PROXY_PROTOCOL_CLIENT_ID:}") String edgeIdentity,
      @Value("${TCP_PROXY_TLS_ENABLED:false}") boolean tlsEnabled,
      @Value("${TCP_PROXY_TLS_CERT:}") String certPath,
      @Value("${TCP_PROXY_TLS_KEY:}") String keyPath,
      @Value("${TCP_PROXY_MCP_ENABLED:false}") boolean advertiseMcp,
      @Value("${TCP_PROXY_MAX_CONNECTIONS:0}") int maxConnections,
      @Value("${TCP_PROXY_MAX_CONNECTIONS_PER_IP:0}") int maxConnectionsPerIp,
      @Value("${TCP_PROXY_MAX_LINE_BYTES:4096}") int maxLineBytes,
      @Value("${TCP_PROXY_GATEWAY_MAX_BUFFERED_LINES:64}") int maxBufferedLines,
      @Value("${TCP_PROXY_DEFAULT_GAME_INSTANCE_ID:}") String defaultGameInstanceId,
      @Value("${TCP_PROXY_DEFAULT_TENANT_ID:}") String defaultTenantId,
      @Value("${TCP_PROXY_DEFAULT_WORLD_SLUG:}") String defaultWorldSlug,
      @Value("${TCP_PROXY_DEFAULT_REALM_SLUG:}") String defaultRealmSlug,
      @Value("${TCP_PROXY_DEFAULT_POINTER_VERSION:}") String defaultPointerVersion,
      MeterRegistry meterRegistry,
      TcpProxyEventService eventService,
      GatewayGameplayReadinessProbe gatewayGameplayReadinessProbe,
      GatewayWebSocketClient gatewayWebSocketClient,
      RuntimeIdentity runtimeIdentity) {
    GatewayWebSocketClient requiredGatewayWebSocketClient =
        Objects.requireNonNull(gatewayWebSocketClient, "gatewayWebSocketClient");
    this.port = port;
    this.boundPort = port;
    this.proxyProtocolPort = proxyProtocolPort == null ? NO_PORT : proxyProtocolPort;
    this.edgeCaPath = edgeCaPath;
    this.edgeIdentity = edgeIdentity;
    this.tlsEnabled = tlsEnabled;
    this.certPath = certPath;
    this.keyPath = keyPath;
    this.advertiseMcp = advertiseMcp;
    this.maxConnections = maxConnections;
    this.maxConnectionsPerIp = maxConnectionsPerIp;
    this.maxLineBytes = maxLineBytes;
    if (maxBufferedLines <= 0) {
      throw new IllegalArgumentException("TCP_PROXY_GATEWAY_MAX_BUFFERED_LINES must be positive");
    }
    this.maxBufferedLines = maxBufferedLines;
    this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry");
    this.connectionCounter = meterRegistry.counter("tcpproxy.connections.total");
    this.discardedCommandCounter =
        meterRegistry.counter("tcpproxy.telnet.discarded", "reason", "other");
    this.proxyProtocolDiscardedCounter =
        meterRegistry.counter("tcpproxy.telnet.discarded", "reason", "proxy_protocol");
    this.tlsMisconfigCounter = meterRegistry.counter("tcpproxy.tls.misconfig");
    this.bridgeMetadataMisconfigCounter =
        meterRegistry.counter("tcpproxy.bridge.metadata.misconfig");
    this.connectionLimitExceededCounter =
        meterRegistry.counter("tcpproxy.connections.limit.exceeded");
    TelnetRoutingBundle defaultRoutingBundle;
    try {
      defaultRoutingBundle =
          TelnetRoutingBundle.validateConfiguredDefaults(
              defaultGameInstanceId,
              defaultTenantId,
              defaultWorldSlug,
              defaultRealmSlug,
              defaultPointerVersion);
    } catch (IllegalArgumentException e) {
      bridgeMetadataMisconfigCounter.increment();
      String message = "TCP proxy default bridge metadata is invalid; reason=bad_header";
      logger.error(message, e);
      throw new IllegalStateException(message, e);
    }
    this.defaultGameInstanceId = defaultGameInstanceId;
    this.defaultTenantId = defaultTenantId;
    this.defaultWorldSlug = defaultRoutingBundle == null ? null : defaultRoutingBundle.worldSlug();
    this.defaultRealmSlug = defaultRoutingBundle == null ? null : defaultRoutingBundle.realmSlug();
    this.defaultPointerVersion =
        defaultRoutingBundle == null ? null : defaultRoutingBundle.pointerVersion();
    this.eventService = eventService;
    this.gameplayTrafficReady = gatewayGameplayReadinessProbe::isReady;
    this.gatewayWsUrl =
        Objects.requireNonNull(requiredGatewayWebSocketClient.gatewayUri(), "gatewayUri")
            .toString();
    this.webSocketConnector = requiredGatewayWebSocketClient::connect;
    this.runtimeIdentity = runtimeIdentity;
    Gauge.builder(
            "tcpproxy.connections.active",
            activeConnections,
            java.util.concurrent.atomic.AtomicInteger::get)
        .register(meterRegistry);
    Gauge.builder(
            "tcpproxy.buffer.depth", bufferDepth, java.util.concurrent.atomic.AtomicInteger::get)
        .register(meterRegistry);
    meterRegistry.counter("tcpproxy.websocket.reconnects").increment(0.0);
    if (this.proxyProtocolPort != NO_PORT) validateEdgeConfiguration();
    if (tlsEnabled) {
      validateTlsConfiguration();
      try {
        loadServerSslContexts();
      } catch (SSLException e) {
        tlsMisconfigCounter.increment();
        String message = "TCP proxy TLS configuration failed to load";
        logger.error(message, e);
        throw new IllegalStateException(message, e);
      }
    }
  }

  TelnetServer(
      int port,
      boolean tlsEnabled,
      String certPath,
      String keyPath,
      boolean advertiseMcp,
      int maxConnections,
      int maxConnectionsPerIp,
      int maxLineBytes,
      String defaultGameInstanceId,
      String defaultTenantId,
      String defaultWorldSlug,
      String defaultRealmSlug,
      String defaultPointerVersion,
      MeterRegistry meterRegistry,
      TcpProxyEventService eventService,
      GatewayGameplayReadinessProbe gatewayGameplayReadinessProbe,
      GatewayWebSocketClient gatewayWebSocketClient,
      RuntimeIdentity runtimeIdentity) {
    this(
        port,
        null,
        null,
        null,
        tlsEnabled,
        certPath,
        keyPath,
        advertiseMcp,
        maxConnections,
        maxConnectionsPerIp,
        maxLineBytes,
        TelnetServerHandler.DEFAULT_MAX_BUFFERED_LINES,
        defaultGameInstanceId,
        defaultTenantId,
        defaultWorldSlug,
        defaultRealmSlug,
        defaultPointerVersion,
        meterRegistry,
        eventService,
        gatewayGameplayReadinessProbe,
        gatewayWebSocketClient,
        runtimeIdentity);
  }

  public TelnetServer(
      int port,
      boolean tlsEnabled,
      String certPath,
      String keyPath,
      boolean advertiseMcp,
      int maxConnections,
      int maxConnectionsPerIp,
      int maxLineBytes,
      MeterRegistry meterRegistry,
      TcpProxyEventService eventService,
      GatewayGameplayReadinessProbe gatewayGameplayReadinessProbe,
      GatewayWebSocketClient gatewayWebSocketClient) {
    this(
        port,
        null,
        null,
        null,
        tlsEnabled,
        certPath,
        keyPath,
        advertiseMcp,
        maxConnections,
        maxConnectionsPerIp,
        maxLineBytes,
        TelnetServerHandler.DEFAULT_MAX_BUFFERED_LINES,
        null,
        null,
        null,
        null,
        null,
        meterRegistry,
        eventService,
        gatewayGameplayReadinessProbe,
        gatewayWebSocketClient,
        new RuntimeIdentity(
            "tcp-proxy-service",
            "tcp-proxy-test",
            null,
            java.time.Instant.EPOCH,
            null,
            null,
            null));
  }

  TelnetServer(
      int port,
      boolean tlsEnabled,
      String certPath,
      String keyPath,
      boolean advertiseMcp,
      int maxConnections,
      int maxConnectionsPerIp,
      int maxLineBytes,
      int maxBufferedLines,
      MeterRegistry meterRegistry,
      TcpProxyEventService eventService,
      GatewayGameplayReadinessProbe gatewayGameplayReadinessProbe,
      GatewayWebSocketClient gatewayWebSocketClient) {
    this(
        port,
        null,
        null,
        null,
        tlsEnabled,
        certPath,
        keyPath,
        advertiseMcp,
        maxConnections,
        maxConnectionsPerIp,
        maxLineBytes,
        maxBufferedLines,
        null,
        null,
        null,
        null,
        null,
        meterRegistry,
        eventService,
        gatewayGameplayReadinessProbe,
        gatewayWebSocketClient,
        new RuntimeIdentity(
            "tcp-proxy-service",
            "tcp-proxy-test",
            null,
            java.time.Instant.EPOCH,
            null,
            null,
            null));
  }

  private void validateEdgeConfiguration() {
    if (tlsEnabled && StringUtils.hasText(edgeCaPath) && StringUtils.hasText(edgeIdentity)) return;
    tlsMisconfigCounter.increment();
    throw new IllegalStateException(
        "TCP_PROXY_PROXY_PROTOCOL_PORT needs TCP_PROXY_TLS_ENABLED,"
            + " TCP_PROXY_PROXY_PROTOCOL_CLIENT_CA_CERT and TCP_PROXY_PROXY_PROTOCOL_CLIENT_ID");
  }

  private record ServerSslContexts(SslContext telnet, SslContext edge) {}

  private void loadServerSslContexts() throws SSLException {
    ServerSslContexts loaded = buildServerSslContexts();
    sslContext = loaded.telnet();
    edgeSslContext = loaded.edge();
  }

  /** Both listeners get the same certificate and key, read once. */
  private ServerSslContexts buildServerSslContexts() throws SSLException {
    Path certificatePath = Path.of(certPath).toAbsolutePath().normalize();
    Path privateKeyPath = Path.of(keyPath).toAbsolutePath().normalize();
    Path edgeCa =
        proxyProtocolPort == NO_PORT ? null : Path.of(edgeCaPath).toAbsolutePath().normalize();
    boolean certificateProjected = isProjectedSecretFile(certificatePath);
    boolean privateKeyProjected = isProjectedSecretFile(privateKeyPath);
    Path certificateParent = certificatePath.getParent();
    Path privateKeyParent = privateKeyPath.getParent();

    if (certificateProjected || privateKeyProjected) {
      if (!certificateProjected
          || !privateKeyProjected
          || certificateParent == null
          || !certificateParent.equals(privateKeyParent)) {
        throw new SSLException(
            "TCP proxy Telnet TLS certificate and key must share one projected Secret");
      }
    }

    try {
      Path certificateSnapshot = certificatePath.toRealPath();
      Path privateKeySnapshot = privateKeyPath.toRealPath();
      Path edgeCaSnapshot = edgeCa == null ? null : edgeCa.toRealPath();
      Path certificateGeneration = certificateSnapshot.getParent();
      if (certificateProjected
          && (certificateGeneration == null
              || !certificateGeneration.equals(privateKeySnapshot.getParent()))) {
        throw new SSLException(
            "TCP proxy Telnet TLS certificate and key resolve to different Secret generations");
      }

      ServerSslContexts candidate =
          TlsServerCredentialCheck.withUsableServerCredentials(
              certificateSnapshot,
              privateKeySnapshot,
              (key, chain) ->
                  new ServerSslContexts(
                      SslContextBuilder.forServer(key, chain).build(),
                      proxyProtocolPort == NO_PORT
                          ? null
                          : SslContextBuilder.forServer(key, chain)
                              .trustManager(edgeCaSnapshot.toFile())
                              .clientAuth(ClientAuth.REQUIRE)
                              .build()));

      if (!certificateSnapshot.equals(certificatePath.toRealPath())
          || !privateKeySnapshot.equals(privateKeyPath.toRealPath())
          || (edgeCa != null && !edgeCaSnapshot.equals(edgeCa.toRealPath()))) {
        throw new SSLException(
            "TCP proxy Telnet TLS projection changed while the TLS material was loading");
      }
      return candidate;
    } catch (IOException e) {
      SSLException failure = new SSLException("TCP proxy Telnet TLS files could not be loaded");
      failure.initCause(e);
      throw failure;
    }
  }

  private boolean isProjectedSecretFile(Path path) {
    Path directory = path.getParent();
    return directory != null && Files.isSymbolicLink(directory.resolve("..data"));
  }

  private void reloadServerSslContext() {
    if (!tlsEnabled) {
      return;
    }
    synchronized (tlsReloadMonitor) {
      try {
        loadServerSslContexts();
        logger.info("TCP proxy Telnet TLS material reloaded");
      } catch (SSLException | RuntimeException e) {
        tlsMisconfigCounter.increment();
        logger.error(
            "TCP proxy Telnet TLS reload failed; retaining the last valid TLS material", e);
        throw new IllegalStateException("TCP proxy Telnet TLS reload failed", e);
      }
    }
  }

  private void reloadServerSslContextFromWatcher() {
    reloadServerSslContext();
  }

  private IOException closeTlsCertificateWatcher() {
    TlsCertificateWatcher watcherToClose = tlsCertificateWatcher;
    tlsCertificateWatcher = null;
    if (watcherToClose == null) {
      return null;
    }
    try {
      watcherToClose.close();
      return null;
    } catch (IOException e) {
      return e;
    }
  }

  private void validateTlsConfiguration() {
    if (!StringUtils.hasText(certPath) || !StringUtils.hasText(keyPath)) {
      tlsMisconfigCounter.increment();
      String message =
          "TCP proxy TLS is enabled but TCP_PROXY_TLS_CERT and TCP_PROXY_TLS_KEY must be set";
      logger.error(message);
      throw new IllegalStateException(message);
    }

    File certFile = new File(certPath);
    File keyFile = new File(keyPath);
    if (!certFile.isFile() || !keyFile.isFile() || !certFile.canRead() || !keyFile.canRead()) {
      tlsMisconfigCounter.increment();
      String message =
          "TCP proxy TLS configuration invalid: certificate or key file does not exist or is unreadable";
      logger.error(
          "{} (certPath={}, keyPath={})",
          message,
          certFile.getAbsolutePath(),
          keyFile.getAbsolutePath());
      throw new IllegalStateException(message);
    }
  }

  @Timed(value = "tcpproxy.start")
  public synchronized void start() throws InterruptedException {
    if (!running.compareAndSet(false, true)) {
      return;
    }
    EventLoopGroup allocatedBossGroup = null;
    EventLoopGroup allocatedWorkerGroup = null;
    try {
      if (tlsEnabled) {
        TlsCertificateWatcher watcher =
            new TlsCertificateWatcher(
                proxyProtocolPort == NO_PORT
                    ? List.of(Path.of(certPath), Path.of(keyPath))
                    : List.of(Path.of(certPath), Path.of(keyPath), Path.of(edgeCaPath)),
                this::reloadServerSslContextFromWatcher);
        tlsCertificateWatcher = watcher;
        watcher.start();
        reloadServerSslContext();
      }
      allocatedBossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
      allocatedWorkerGroup = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
      bossGroup = allocatedBossGroup;
      workerGroup = allocatedWorkerGroup;
      serverChannel = listener(this::acceptDirect).bind(port).sync().channel();
      boundPort = ((InetSocketAddress) serverChannel.localAddress()).getPort();
      logger.info("Telnet server started on port {}", boundPort);
      if (proxyProtocolPort != NO_PORT) {
        // Whoever reaches this port chooses the address, so only the pod itself may.
        proxyProtocolChannel =
            listener(this::acceptFromEdge)
                .bind(InetAddress.getLoopbackAddress(), proxyProtocolPort)
                .sync()
                .channel();
        logger.info("Telnet edge listener started on port {}", getProxyProtocolPort());
      }
    } catch (InterruptedException e) {
      running.set(false);
      IOException watcherCloseFailure = closeTlsCertificateWatcher();
      if (watcherCloseFailure != null) {
        e.addSuppressed(watcherCloseFailure);
      }
      closeServerChannelAfterStartFailure(e);
      shutdownEventLoopGroups(allocatedBossGroup, allocatedWorkerGroup);
      Thread.currentThread().interrupt();
      throw e;
    } catch (Exception e) {
      running.set(false);
      IOException watcherCloseFailure = closeTlsCertificateWatcher();
      if (watcherCloseFailure != null) {
        e.addSuppressed(watcherCloseFailure);
      }
      closeServerChannelAfterStartFailure(e);
      shutdownEventLoopGroups(allocatedBossGroup, allocatedWorkerGroup);
      String message = "Telnet server failed to start";
      logger.error(message, e);
      throw new IllegalStateException(message, e);
    }
  }

  private ServerBootstrap listener(BiConsumer<SocketChannel, ConnectionSlot> accept) {
    return new ServerBootstrap()
        .group(bossGroup, workerGroup)
        .channel(NioServerSocketChannel.class)
        .childHandler(
            new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel ch) {
                // Reserve before any opening protocol. The close future covers
                // even a refusal or disconnect before Telnet is installed.
                ConnectionSlot slot = reserveGlobalSlot(ch);
                if (slot != null) accept.accept(ch, slot);
              }
            });
  }

  private void acceptDirect(SocketChannel ch, ConnectionSlot slot) {
    InetSocketAddress remoteAddress = ch.remoteAddress();
    String clientIp = extractIp(remoteAddress);
    if (tlsEnabled && !isTlsMaterialHealthy()) {
      logger.warn(
          "Rejecting Telnet TLS connection from {} because TLS material is unhealthy",
          clientIp != null ? clientIp : remoteAddress);
      ch.close();
      return;
    }
    if (!claimClientOrClose(ch, slot, clientIp)) return;
    SslContext activeSslContext = sslContext;
    if (tlsEnabled && activeSslContext != null) {
      ch.pipeline().addLast(activeSslContext.newHandler(ch.alloc()));
    }
    openTelnet(ch, clientIp);
  }

  /**
   * The edge's plain header comes first, then its TLS. The address it names counts only once the
   * edge has proved itself with its own certificate and named the same address inside that TLS,
   * where nobody on the way can change it; until then nothing is read as Telnet.
   */
  private void acceptFromEdge(SocketChannel ch, ConnectionSlot slot) {
    if (!isTlsMaterialHealthy()) {
      logger.warn("Rejecting an edge connection because TLS material is unhealthy");
      ch.close();
      return;
    }
    ch.pipeline()
        .addLast(new EdgeOpeningDeadline())
        .addLast(new HAProxyMessageDecoder())
        .addLast(new EdgeOpening(ch, slot));
  }

  /** The entire unauthenticated opening has one budget, not a fresh timeout on each byte. */
  static final class EdgeOpeningDeadline extends ChannelInboundHandlerAdapter {
    private ScheduledFuture<?> timeout;

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
      timeout =
          ctx.executor()
              .schedule(
                  () -> {
                    ctx.fireExceptionCaught(ReadTimeoutException.INSTANCE);
                    ctx.close();
                  },
                  EDGE_OPENING_TIMEOUT_SECONDS,
                  TimeUnit.SECONDS);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
      cancelTimeout();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      cancelTimeout();
      super.channelInactive(ctx);
    }

    private void cancelTimeout() {
      if (timeout != null) {
        timeout.cancel(false);
        timeout = null;
      }
    }
  }

  private final class EdgeOpening extends SimpleChannelInboundHandler<HAProxyMessage> {
    private final SocketChannel channel;
    private final ConnectionSlot slot;
    private String clientIp;
    private boolean settled;

    EdgeOpening(SocketChannel channel, ConnectionSlot slot) {
      this.channel = channel;
      this.slot = slot;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, HAProxyMessage header) {
      var protocol = header.proxiedProtocol();
      if (header.command() != HAProxyCommand.PROXY
          || (protocol != HAProxyProxiedProtocol.TCP4 && protocol != HAProxyProxiedProtocol.TCP6)) {
        refuse(ctx, "no client address");
        return;
      }
      // Use the same literal representation as a directly accepted socket.
      // This is not trusted until the edge certificate and TLS address agree.
      try {
        if (header.sourceAddress() == null) {
          refuse(ctx, "no client address");
          return;
        }
        clientIp = canonicalEdgeClientIp(header.sourceAddress());
      } catch (IllegalArgumentException invalid) {
        refuse(ctx, "invalid client address");
        return;
      }
      // The socket may have spent part of its opening budget waiting for this header.
      // Do not begin a new handshake with retained material after a failed reload.
      if (!isTlsMaterialHealthy()) {
        refuse(ctx, "TLS material is unhealthy");
        return;
      }
      ctx.pipeline().addBefore(ctx.name(), null, edgeSslContext.newHandler(ctx.alloc()));
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
      if (!(event instanceof SslHandshakeCompletionEvent handshake)) {
        super.userEventTriggered(ctx, event);
        return;
      }
      if (!handshake.isSuccess()) {
        refuse(ctx, handshake.cause().getClass().getSimpleName());
        return;
      }
      var session = ctx.pipeline().get(SslHandler.class).engine().getSession();
      if (!isEdge(session)) {
        refuse(ctx, "not the edge's certificate");
        return;
      }
      if (!namesClient(session, clientIp)) {
        refuse(ctx, "its TLS names another client address");
        return;
      }
      // Reload can also fail while TLS is negotiating. This is still a new opening,
      // not an established Telnet session.
      if (!isTlsMaterialHealthy()) {
        refuse(ctx, "TLS material is unhealthy");
        return;
      }
      // Capacity rejection is not a PROXY protocol failure once the edge is authenticated.
      settle();
      if (!claimClientOrClose(channel, slot, clientIp)) return;
      ctx.pipeline().remove(EdgeOpeningDeadline.class);
      openTelnet(channel, clientIp);
      ctx.fireChannelActive();
      ctx.pipeline().remove(this);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      refuse(ctx, cause.getClass().getSimpleName());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
      // A peer may close with a truncated header before a decoder error or timeout.
      recordRefusal("connection closed before the edge was authenticated");
      super.channelInactive(ctx);
    }

    private void refuse(ChannelHandlerContext ctx, String reason) {
      recordRefusal(reason);
      ctx.close();
    }

    /** True the first time only: an edge connection is let in or refused once. */
    private boolean settle() {
      if (settled) return false;
      settled = true;
      return true;
    }

    private void recordRefusal(String reason) {
      // One failure can arrive as an event, an exception, and an inactive channel.
      if (!settle()) return;
      proxyProtocolDiscardedCounter.increment();
      logger.warn("Closing a connection to the edge listener: {}", reason);
    }
  }

  /** The certificate must name the configured edge and nobody else. */
  private boolean isEdge(SSLSession session) throws SSLPeerUnverifiedException {
    try {
      var names = ((X509Certificate) session.getPeerCertificates()[0]).getSubjectAlternativeNames();
      return names != null
          && names.stream()
              .filter(name -> URI_NAME.equals(name.get(0)))
              .map(name -> name.get(1))
              .toList()
              .equals(List.of(edgeIdentity));
    } catch (CertificateParsingException unreadable) {
      return false;
    }
  }

  /** The server name the edge asks for starts with the client's address in hexadecimal. */
  private static boolean namesClient(SSLSession session, String clientIp) {
    var asked =
        session instanceof ExtendedSSLSession extended
            ? extended.getRequestedServerNames()
            : List.of();
    byte[] bytes = InetAddress.ofLiteral(clientIp).getAddress();
    String address = HexFormat.of().formatHex(bytes);
    return asked.size() == 1
        && asked.getFirst() instanceof SNIHostName name
        && (name.getAsciiName().startsWith(address + ".")
            || (bytes.length == 4
                && name.getAsciiName().startsWith("00000000000000000000ffff" + address + ".")));
  }

  private boolean claimClientOrClose(SocketChannel ch, ConnectionSlot slot, String clientIp) {
    if (slot.claimClient(clientIp)) return true;
    logger.warn(
        "Rejecting Telnet connection from {} due to connection limits",
        clientIp != null ? clientIp : ch.remoteAddress());
    ch.close();
    return false;
  }

  private void openTelnet(SocketChannel ch, String clientIp) {
    ch.pipeline()
        .addLast(new LineBasedFrameDecoder(maxLineBytes, false, true))
        .addLast(new StringDecoder(StandardCharsets.ISO_8859_1))
        .addLast(new StringEncoder(StandardCharsets.ISO_8859_1))
        .addLast(
            new TelnetServerHandler(
                    gatewayWsUrl,
                    () -> {},
                    () -> {},
                    connectionCounter,
                    discardedCommandCounter,
                    advertiseMcp,
                    meterRegistry,
                    gameplayTrafficReady,
                    webSocketConnector,
                    eventService,
                    bufferDepth,
                    defaultGameInstanceId,
                    defaultTenantId,
                    defaultWorldSlug,
                    defaultRealmSlug,
                    defaultPointerVersion,
                    runtimeIdentity,
                    maxBufferedLines)
                .withClientAddress(clientIp));
  }

  @Timed(value = "tcpproxy.stop")
  public synchronized void stop() {
    if (!running.compareAndSet(true, false)) {
      IOException watcherCloseFailure = closeTlsCertificateWatcher();
      if (watcherCloseFailure != null) {
        logger.error("Failed to close Telnet TLS certificate watcher", watcherCloseFailure);
      }
      return;
    }
    IOException watcherCloseFailure = closeTlsCertificateWatcher();
    if (watcherCloseFailure != null) {
      logger.error("Failed to close Telnet TLS certificate watcher", watcherCloseFailure);
    }
    try {
      if (proxyProtocolChannel != null) {
        proxyProtocolChannel.close().sync();
      }
      if (serverChannel != null) {
        serverChannel.close().sync();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      proxyProtocolChannel = null;
      serverChannel = null;
    }
    shutdownEventLoopGroups(bossGroup, workerGroup);
    bossGroup = null;
    workerGroup = null;
    logger.info("Telnet server stopped");
  }

  private void closeServerChannelAfterStartFailure(Exception failure) {
    Channel channelToClose = serverChannel;
    serverChannel = null;
    if (channelToClose != null) {
      try {
        channelToClose.close().sync();
      } catch (InterruptedException closeFailure) {
        failure.addSuppressed(closeFailure);
        Thread.currentThread().interrupt();
      }
    }
  }

  private void shutdownEventLoopGroups(
      EventLoopGroup allocatedBossGroup, EventLoopGroup allocatedWorkerGroup) {
    if (allocatedBossGroup != null) {
      allocatedBossGroup.shutdownGracefully();
    }
    if (allocatedWorkerGroup != null) {
      allocatedWorkerGroup.shutdownGracefully();
    }
    if (bossGroup == allocatedBossGroup) {
      bossGroup = null;
    }
    if (workerGroup == allocatedWorkerGroup) {
      workerGroup = null;
    }
  }

  /** Expose the configured port for testing purposes. */
  public int getPort() {
    return boundPort;
  }

  /** The bound edge listener port, or -1 where there is none. */
  int getProxyProtocolPort() {
    Channel channel = proxyProtocolChannel;
    return channel == null ? NO_PORT : ((InetSocketAddress) channel.localAddress()).getPort();
  }

  public boolean isRunning() {
    return running.get() && serverChannel != null;
  }

  /** Returns true when the listener is serving the latest valid watched TLS material. */
  public boolean isTlsMaterialHealthy() {
    if (!tlsEnabled) {
      return true;
    }
    TlsCertificateWatcher watcher = tlsCertificateWatcher;
    return watcher != null && watcher.isHealthy();
  }

  /** Current active connection count for metrics testing. */
  int getActiveConnectionCount() {
    return activeConnections.get();
  }

  /** Total connection count for metrics testing. */
  double getTotalConnections() {
    return connectionCounter.count();
  }

  private ConnectionSlot reserveGlobalSlot(SocketChannel ch) {
    while (true) {
      int total = activeConnections.get();
      if (maxConnections > 0 && total >= maxConnections) {
        connectionLimitExceededCounter.increment();
        logger.warn("Rejecting Telnet connection due to global connection limit");
        ch.close();
        return null;
      }
      if (activeConnections.compareAndSet(total, total + 1)) {
        ConnectionSlot slot = new ConnectionSlot();
        ch.closeFuture().addListener(ignored -> slot.release());
        return slot;
      }
    }
  }

  /** Owns exactly one global reservation and, only after authentication, its client slot. */
  private final class ConnectionSlot {
    private String ipKey;
    private boolean admitted;
    private boolean released;

    synchronized boolean claimClient(String clientIp) {
      if (released || admitted) return false;
      if (maxConnectionsPerIp > 0) {
        String key =
            clientIp == null || clientIp.isBlank() ? "unknown" : clientIp.trim().toLowerCase();
        var claimed = new AtomicBoolean();
        connectionsByIp.compute(
            key,
            (ignored, current) -> {
              int count = current == null ? 0 : current;
              if (count >= maxConnectionsPerIp) return current;
              claimed.set(true);
              return count + 1;
            });
        if (!claimed.get()) {
          connectionLimitExceededCounter.increment();
          return false;
        }
        ipKey = key;
      }
      admitted = true;
      return true;
    }

    synchronized void release() {
      if (released) return;
      released = true;
      if (ipKey != null) {
        connectionsByIp.computeIfPresent(ipKey, (ignored, count) -> count <= 1 ? null : count - 1);
      }
      activeConnections.decrementAndGet();
    }
  }

  static String canonicalEdgeClientIp(String literal) {
    return InetAddress.ofLiteral(literal).getHostAddress();
  }

  static String extractIp(InetSocketAddress remote) {
    if (remote == null) {
      return null;
    }
    var inetAddress = remote.getAddress();
    if (inetAddress != null) {
      return inetAddress.getHostAddress();
    }
    return null;
  }
}
