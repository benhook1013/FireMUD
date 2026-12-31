package net.firedevops.firemud.tcpproxy.telnet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.haproxy.HAProxyMessageDecoder;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.ReferenceCountUtil;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.TlsCertificateWatcher;
import net.firedevops.firemud.common.grpc.TlsServerCredentialCheck;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.tcpproxy.health.GatewayGameplayReadinessProbe;
import net.firedevops.firemud.tcpproxy.service.TcpProxyEventService;
import net.firedevops.firemud.test.LoopbackMtlsTestPki;
import net.firedevops.firemud.test.TestAsyncAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

class TelnetServerTest {
  private static final int TLS_CONNECT_TIMEOUT_MILLIS = 5_000;
  private static final int TLS_READ_TIMEOUT_MILLIS = 5_000;

  private static final String TELNET_GUIDANCE =
      "OK CONNECTED\n"
          + "Type WORLDS to list available worlds.\n"
          + "Type LOGIN <email> <password> to authenticate.\n"
          + "Type PLAY <world> after LOGIN to enter a world.\n"
          + "Type HELP for commands.\n";

  private static final String EDGE_ID = "spiffe://firemud/ns/playable-dev/sa/telnet-edge";
  private static final LoopbackMtlsTestPki.Pki EDGE_PKI =
      pki(
          new LoopbackMtlsTestPki.IdentitySpec(
              "telnet", "spiffe://firemud/ns/playable-dev/sa/tcp-proxy-service", true),
          new LoopbackMtlsTestPki.IdentitySpec("edge", EDGE_ID, false),
          new LoopbackMtlsTestPki.IdentitySpec(
              "otherService", "spiffe://firemud/ns/playable-dev/sa/account-service", false),
          new LoopbackMtlsTestPki.IdentitySpec(
              "otherNamespace", "spiffe://firemud/ns/other/sa/telnet-edge", false));
  private static final LoopbackMtlsTestPki.Pki STRANGER_PKI =
      pki(new LoopbackMtlsTestPki.IdentitySpec("stranger", EDGE_ID, false));

  @TempDir private Path edgeFiles;
  private TelnetServer server;

  private static LoopbackMtlsTestPki.Pki pki(LoopbackMtlsTestPki.IdentitySpec... identities) {
    try {
      return LoopbackMtlsTestPki.createInProcess("telnet-edge-test-ca", identities);
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    }
  }

  @AfterEach
  void cleanup() {
    if (server != null) {
      server.stop();
    }
  }

  @Test
  void serverStartsAndStops() throws Exception {
    server =
        new TelnetServer(
            0,
            false,
            "",
            "",
            false,
            0,
            0,
            4096,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
            Mockito.mock(TcpProxyEventService.class),
            readyProbe(),
            gatewayClient());
    server.start();
    assertTrue(server.isTlsMaterialHealthy());
    server.stop();
    assertTrue(true); // no exception means success
  }

  @Test
  void failedBindReleasesEventLoopGroupsForRetry() throws Exception {
    try (ServerSocket blocker = new ServerSocket(0)) {
      server =
          new TelnetServer(
              blocker.getLocalPort(),
              false,
              "",
              "",
              false,
              0,
              0,
              4096,
              new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
              Mockito.mock(TcpProxyEventService.class),
              readyProbe(),
              gatewayClient());

      assertThrows(IllegalStateException.class, () -> server.start());
    }

    server.start();
    assertTrue(server.isTlsMaterialHealthy());
    assertTrue(server.isRunning());
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void invalidGatewayBufferLimitFailsFast(int maxBufferedLines) {
    IllegalArgumentException exception =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new TelnetServer(
                    0,
                    false,
                    "",
                    "",
                    false,
                    0,
                    0,
                    4096,
                    maxBufferedLines,
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                    Mockito.mock(TcpProxyEventService.class),
                    readyProbe(),
                    gatewayClient()));

    assertEquals("TCP_PROXY_GATEWAY_MAX_BUFFERED_LINES must be positive", exception.getMessage());
  }

  @Test
  void tlsMisconfigurationFailsFastAndIncrementsMetric(@TempDir Path tempDir) {
    var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    String cert = tempDir.resolve("missing-cert.pem").toString();
    String key = tempDir.resolve("missing-key.pem").toString();

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                new TelnetServer(
                    0,
                    true,
                    cert,
                    key,
                    false,
                    0,
                    0,
                    4096,
                    registry,
                    Mockito.mock(TcpProxyEventService.class),
                    readyProbe(),
                    gatewayClient()));

    assertTrue(ex.getMessage().contains("TLS"));
    assertEquals(1.0, registry.counter("tcpproxy.tls.misconfig").count());
  }

  @ParameterizedTest
  @ValueSource(strings = {"203.0.113.7", "2001:db8:0:0:0:0:0:7", "2001:db8::7"})
  void theEdgeNamesTheClientForLimitsAndForTheGateway(String client) throws Exception {
    GatewayWebSocketClient gateway = gatewayClient();
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gateway, registry);
    server.start();

    try (Socket first = connectEdge(client, "edge")) {
      send(first, "WORLDS\r\n");
      assertGuidance(first.getInputStream());
      Mockito.verify(gateway, Mockito.timeout(5_000))
          .connect(
              Mockito.eq(InetAddress.ofLiteral(client).getHostAddress()),
              Mockito.anyString(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any());

      try (Socket same = connectEdge(client, "edge")) {
        assertClosed(same);
      }
      awaitActiveConnections(1);
      try (Socket other = connectEdge("203.0.113.8", "edge")) {
        assertGuidance(other.getInputStream());
        assertEquals(2, server.getActiveConnectionCount());
        assertEquals(1.0, registry.get("tcpproxy.connections.limit.exceeded").counter().count());
        assertEquals(0.0, proxyProtocolDiscards(registry));
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"cb007107.edge.test", "00000000000000000000ffffcb007107.edge.test"})
  void anIpv4MappedEdgeSourceSharesItsCanonicalIpv4Slot(String sni) throws Exception {
    GatewayWebSocketClient gateway = gatewayClient();
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gateway, registry);
    server.start();

    // The literal SNI deliberately does not use serverName(), which canonicalizes the address.
    try (Socket first = connectEdge("::ffff:203.0.113.7", "edge", sni)) {
      send(first, "WORLDS\r\n");
      assertGuidance(first.getInputStream());
      Mockito.verify(gateway, Mockito.timeout(5_000))
          .connect(
              Mockito.eq("203.0.113.7"),
              Mockito.anyString(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any(),
              Mockito.any());
      try (Socket same = connectEdge("203.0.113.7", "edge")) {
        assertClosed(same);
      }
      awaitActiveConnections(1);
      assertEquals(1.0, registry.get("tcpproxy.connections.limit.exceeded").counter().count());
      assertEquals(0.0, proxyProtocolDiscards(registry));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "00000000000000000000ffffcb007108.edge.test",
        "000000000000000000000000cb007107.edge.test",
        "00000000000000000000ffffcb007107a.edge.test"
      })
  void anIpv4MappedEdgeSourceRejectsOtherAddressLabels(String sni) throws Exception {
    var registry = new SimpleMeterRegistry();
    var gateway = gatewayClient();
    server = newServerWithEdgeListener(gateway, registry);
    server.start();

    assertThrows(
        IOException.class,
        () -> {
          try (Socket socket = connectEdge("::ffff:203.0.113.7", "edge", sni)) {
            send(socket, "WORLDS\r\n");
            if (socket.getInputStream().read() == -1) throw new IOException("closed");
          }
        });
    assertRefusedOnce(registry);
    Mockito.verify(gateway, Mockito.never())
        .connect(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void pendingEdgeOpeningUsesGlobalCapacityBeforeHeaderAndTls() throws Exception {
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gatewayClient(), registry, 1);
    server.start();

    try (Socket pending = connectEdgePort()) {
      awaitActiveConnections(1);
      // No opening bytes have been sent. Both listeners must already be full.
      try (Socket excess = connectEdgePort()) {
        assertClosed(excess);
      }
      try (Socket direct = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
        direct.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
        assertClosed(direct);
      }

      send(pending, proxyHeader("203.0.113.7"));
      // A plain header alone cannot convert the reservation to a client slot.
      try (Socket excess = connectEdgePort()) {
        assertClosed(excess);
      }
      assertEquals(1, server.getActiveConnectionCount());
      assertEquals(3.0, registry.get("tcpproxy.connections.limit.exceeded").counter().count());
      assertEquals(0.0, proxyProtocolDiscards(registry));
    }
    awaitActiveConnections(0);
    try (Socket admitted = connectEdge("203.0.113.7", "edge")) {
      assertGuidance(admitted.getInputStream());
      assertEquals(1, server.getActiveConnectionCount());
    }
    awaitActiveConnections(0);
  }

  @Test
  void pendingDirectTlsUsesTheSameGlobalCapacityAsEdge() throws Exception {
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gatewayClient(), registry, 1);
    server.start();

    try (Socket direct = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
      direct.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
      awaitActiveConnections(1);
      try (Socket excess = connectEdgePort()) {
        assertClosed(excess);
      }
      assertEquals(1.0, registry.get("tcpproxy.connections.limit.exceeded").counter().count());
      assertEquals(0.0, proxyProtocolDiscards(registry));
    }
    awaitActiveConnections(0);
    try (Socket admitted = connectEdge("203.0.113.7", "edge")) {
      assertGuidance(admitted.getInputStream());
    }
    awaitActiveConnections(0);
  }

  @Test
  void onlyAuthenticatedEdgeSourceUsesPerIpCapacity() throws Exception {
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gatewayClient(), registry, 3);
    server.start();
    String address = "203.0.113.7";

    try (Socket first = connectEdgePort();
        Socket second = connectEdgePort()) {
      awaitActiveConnections(2);
      send(first, proxyHeader(address));
      send(second, proxyHeader(address));
      // Same claimed address, neither authenticated. Both may open TLS.
      try (Socket authenticated = overTls(first, "edge", serverName(address))) {
        assertGuidance(authenticated.getInputStream());
        try (Socket same = overTls(second, "edge", serverName(address))) {
          assertClosed(same);
        }
        awaitActiveConnections(1);
        assertEquals(1.0, registry.get("tcpproxy.connections.limit.exceeded").counter().count());
        assertEquals(0.0, proxyProtocolDiscards(registry));
      }
    }
    awaitActiveConnections(0);
    try (Socket admitted = connectEdge(address, "edge")) {
      assertGuidance(admitted.getInputStream());
    }
    awaitActiveConnections(0);
  }

  static Stream<Arguments> directEdgeAddressPairs() {
    return Stream.of(
        Arguments.of("::1", "::1", "0:0:0:0:0:0:0:1"),
        Arguments.of("127.0.0.1", "::ffff:7f00:1", "127.0.0.1"));
  }

  @ParameterizedTest
  @MethodSource("directEdgeAddressPairs")
  void directAndEdgeIpShareOneSlotAndReleaseTheSameKey(
      String directAddress, String edgeAddress, String sameAddress) throws Exception {
    if ("::1".equals(directAddress)) {
      requireIpv6Loopback();
    }
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gatewayClient(), registry);
    server.start();

    // Connect from an actual loopback socket, not a simulated remote address.
    try (Socket direct = new Socket(InetAddress.ofLiteral(directAddress), server.getPort())) {
      direct.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
      try (Socket tls = overTls(direct, "nobody", "")) {
        assertGuidance(tls.getInputStream());
        assertEquals(1.0, server.getTotalConnections());
        assertEquals(1, server.getActiveConnectionCount());
        try (Socket edge = connectEdge(edgeAddress, "edge")) {
          assertClosed(edge);
        }
        awaitActiveConnections(1);
        assertEquals(1.0, server.getTotalConnections());
        assertEquals(1, server.getActiveConnectionCount());
      }
    }
    TestAsyncAssertions.assertEventually(
        "the direct socket releases its canonical slot",
        Duration.ofSeconds(5),
        () -> server.getActiveConnectionCount() == 0);

    try (Socket edge = connectEdge(edgeAddress, "edge")) {
      assertGuidance(edge.getInputStream());
      assertEquals(2.0, server.getTotalConnections());
      assertEquals(1, server.getActiveConnectionCount());
      try (Socket same = connectEdge(sameAddress, "edge")) {
        assertClosed(same);
      }
      awaitActiveConnections(1);
      assertEquals(2.0, server.getTotalConnections());
      assertEquals(1, server.getActiveConnectionCount());
    }
    TestAsyncAssertions.assertEventually(
        "the edge socket releases its canonical slot",
        Duration.ofSeconds(5),
        () -> server.getActiveConnectionCount() == 0);
    try (Socket same = connectEdge(sameAddress, "edge")) {
      assertGuidance(same.getInputStream());
      assertEquals(3.0, server.getTotalConnections());
    }
    assertEquals(2.0, registry.get("tcpproxy.connections.limit.exceeded").counter().count());
    assertEquals(0.0, proxyProtocolDiscards(registry));
  }

  /** Skip only the physical socket case on a machine without IPv6 loopback support. */
  private static void requireIpv6Loopback() throws IOException {
    var loopback = InetAddress.ofLiteral("::1");
    assumeTrue(
        NetworkInterface.getByInetAddress(loopback) != null,
        "IPv6 loopback is not configured on this machine");
    try (var probe = ServerSocketChannel.open(StandardProtocolFamily.INET6)) {
      probe.bind(new InetSocketAddress(loopback, 0));
    } catch (UnsupportedOperationException unavailable) {
      assumeTrue(false, "IPv6 protocol family is unavailable: " + unavailable.getMessage());
    } catch (SocketException unavailable) {
      // This is the independent platform probe, not a connection to the server
      // under test. Other socket or server failures must still fail the test.
      String message = unavailable.getMessage();
      if ("Protocol family unavailable".equals(message)
          || "Address family not supported by protocol".equals(message)) {
        assumeTrue(false, "IPv6 protocol family is unavailable: " + message);
      }
      throw unavailable;
    }
  }

  @Test
  void canonicalDirectAndEdgeAddressesMatchWithoutSockets() {
    String ipv6 =
        TelnetServer.extractIp(new InetSocketAddress(InetAddress.ofLiteral("2001:db8::7"), 0));
    assertEquals(ipv6, TelnetServer.canonicalEdgeClientIp("2001:db8::7"));
    assertEquals(ipv6, TelnetServer.canonicalEdgeClientIp("2001:db8:0:0:0:0:0:7"));
    String ipv4 =
        TelnetServer.extractIp(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0));
    assertEquals(ipv4, TelnetServer.canonicalEdgeClientIp("127.0.0.1"));
    assertEquals(ipv4, TelnetServer.canonicalEdgeClientIp("::ffff:7f00:1"));
    assertEquals(ipv4, TelnetServer.canonicalEdgeClientIp("::ffff:127.0.0.1"));
    assertThrows(
        IllegalArgumentException.class, () -> TelnetServer.canonicalEdgeClientIp("not-a-literal"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"WORLDS WORLDS WORLDS\r\n", "PROXY UNKNOWN\r\n", "PROXY TCP4 nowhere\r\n"})
  void anEdgeConnectionWithoutAClientAddressIsClosed(String opening) throws Exception {
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gatewayClient(), registry);
    server.start();

    try (Socket socket = connectEdgePort()) {
      send(socket, opening);
      assertClosed(socket);
    }
    assertRefusedOnce(registry);
  }

  @Test
  void aTruncatedEdgeHeaderAtEofIsCountedInPrometheus() throws Exception {
    var registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    var gateway = gatewayClient();
    server = newServerWithEdgeListener(gateway, registry);
    try {
      server.start();
      try (Socket socket = connectEdgePort()) {
        send(socket, "PROXY TCP4 203.0.113.7");
        socket.shutdownOutput();
        assertClosed(socket);
      }
      assertRefusedOnce(registry);
      // The generic and specific reasons must coexist in the real exported meter.
      String scrape = registry.scrape();
      assertTrue(scrape.contains("tcpproxy_telnet_discarded_total{reason=\"proxy_protocol\"} 1.0"));
      assertTrue(scrape.contains("tcpproxy_telnet_discarded_total{reason=\"other\"} 0.0"));
      Mockito.verify(gateway, Mockito.never())
          .connect(any(), any(), any(), any(), any(), any(), any(), any());
    } finally {
      server.stop();
      registry.close();
    }
  }

  @Test
  void aTrickledEdgeHeaderCannotExtendTheOpeningDeadline() {
    var channel = new EmbeddedChannel();
    channel.freezeTime();
    var timedOut = new AtomicInteger();
    var released = new AtomicInteger();
    channel.closeFuture().addListener(ignored -> released.incrementAndGet());
    channel
        .pipeline()
        .addLast(new TelnetServer.EdgeOpeningDeadline())
        .addLast(new HAProxyMessageDecoder())
        .addLast(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                if (cause == ReadTimeoutException.INSTANCE) timedOut.incrementAndGet();
              }
            });
    try {
      // Keep delivering an incomplete header, once a second. No idle interval reaches 5s.
      for (byte next : "PROXY".getBytes(StandardCharsets.US_ASCII)) {
        channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {next}));
        assertTrue(channel.isActive());
        channel.advanceTimeBy(1, TimeUnit.SECONDS);
        channel.runScheduledPendingTasks();
      }
      assertFalse(channel.isActive());
      assertEquals(1, timedOut.get());
      assertEquals(1, released.get());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void anAuthenticatedEdgeOpeningCancelsItsDeadline() {
    var channel = new EmbeddedChannel();
    channel.freezeTime();
    channel.pipeline().addLast(new TelnetServer.EdgeOpeningDeadline());
    try {
      channel.advanceTimeBy(4, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      // EdgeOpening removes the timer only after its certificate and TLS address agree.
      channel.pipeline().remove(TelnetServer.EdgeOpeningDeadline.class);
      channel.advanceTimeBy(6, TimeUnit.SECONDS);
      channel.runScheduledPendingTasks();
      assertTrue(channel.isActive());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  @Test
  void anAuthenticatedEdgeStillServesCommandsAfterTheOpeningDeadline() throws Exception {
    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gatewayClient(), registry);
    server.start();

    try (var socket = (SSLSocket) connectEdge("203.0.113.7", "edge")) {
      socket.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
      assertGuidance(socket.getInputStream());
      // The opening deadline is five seconds. Wait past it after the successful handshake
      // and greeting, then exercise the real command pipeline rather than removing the timer.
      Thread.sleep(Duration.ofSeconds(6));
      assertHelpRoundTrip(socket);
      assertEquals(1, server.getActiveConnectionCount());
      assertEquals(0.0, proxyProtocolDiscards(registry));
    }
  }

  @Test
  void anEdgeOpeningThatStopsSendingTimesOutAndCountsOnce() throws Exception {
    var registry = new SimpleMeterRegistry();
    var gateway = gatewayClient();
    server = newServerWithEdgeListener(gateway, registry);
    server.start();

    try (Socket socket = connectEdgePort()) {
      socket.setSoTimeout(10_000);
      send(socket, "PROXY TCP4 203.0.113.7");
      assertClosed(socket);
    }
    assertRefusedOnce(registry);
    Mockito.verify(gateway, Mockito.never())
        .connect(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void anAddressWithoutTheEdgesTlsIsClosed() throws Exception {
    var registry = new SimpleMeterRegistry();
    var gateway = gatewayClient();
    server = newServerWithEdgeListener(gateway, registry);
    server.start();

    try (Socket socket = connectEdgePort()) {
      send(socket, proxyHeader("203.0.113.7") + "WORLDS\r\n");
      while (socket.getInputStream().read() != -1) {
        // The TLS alert may arrive before the close.
      }
    }
    assertRefusedOnce(registry);
    Mockito.verify(gateway, Mockito.never())
        .connect(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"nobody", "otherService", "otherNamespace", "stranger"})
  void onlyTheEdgesOwnCertificateMayNameAnAddress(String caller) throws Exception {
    var registry = new SimpleMeterRegistry();
    var gateway = gatewayClient();
    server = newServerWithEdgeListener(gateway, registry);
    server.start();

    // With TLS 1.3 the client learns of the refusal only when it reads.
    assertThrows(
        IOException.class,
        () -> {
          try (Socket socket = connectEdge("203.0.113.7", caller)) {
            send(socket, "WORLDS\r\n");
            if (socket.getInputStream().read() == -1) throw new IOException("closed");
          }
        });
    assertRefusedOnce(registry);
    Mockito.verify(gateway, Mockito.never())
        .connect(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"cb007108.edge.test", "cb00710.edge.test", "cb007107a.edge.test", ""})
  void anAddressTheEdgesTlsDoesNotNameIsClosed(String serverName) throws Exception {
    var registry = new SimpleMeterRegistry();
    var gateway = gatewayClient();
    server = newServerWithEdgeListener(gateway, registry);
    server.start();

    assertThrows(
        IOException.class,
        () -> {
          try (Socket socket = connectEdge("203.0.113.7", "edge", serverName)) {
            send(socket, "WORLDS\r\n");
            if (socket.getInputStream().read() == -1) throw new IOException("closed");
          }
        });
    assertRefusedOnce(registry);
    Mockito.verify(gateway, Mockito.never())
        .connect(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void anEdgeListenerThatCannotCheckItsCallerDoesNotStart() throws Exception {
    var registry = new SimpleMeterRegistry();
    var files = EDGE_PKI.clientProperties(edgeFiles, EDGE_PKI.identity("telnet"));
    assertThrows(
        IllegalStateException.class,
        () -> newServerWithEdgeListener(gatewayClient(), registry, files, ""));
    files.setCaCert("");
    assertThrows(
        IllegalStateException.class,
        () -> newServerWithEdgeListener(gatewayClient(), registry, files, EDGE_ID));
    assertEquals(2.0, registry.counter("tcpproxy.tls.misconfig").count());
  }

  @Test
  void theOrdinaryListenerReadsNoEdgeHeader() throws Exception {
    server = newServerWithEdgeListener(gatewayClient(), new SimpleMeterRegistry());
    server.start();

    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
      send(socket, proxyHeader("203.0.113.7"));
      assertThrows(IOException.class, () -> overTls(socket, "edge", serverName("203.0.113.7")));
    }
  }

  @Test
  void aClientThatNeverReadsItsAnswersIsClosed() throws Exception {
    var registry = new SimpleMeterRegistry();
    server =
        new TelnetServer(
            0,
            false,
            "",
            "",
            false,
            0,
            0,
            4096,
            registry,
            Mockito.mock(TcpProxyEventService.class),
            readyProbe(),
            gatewayClient());
    server.start();
    byte[] flood = "HELP\n".repeat(20_000).getBytes(StandardCharsets.US_ASCII);

    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
      // The writer blocks once the server stops reading, and fails once it closes.
      assertTimeoutPreemptively(
          Duration.ofMinutes(1),
          () ->
              assertThrows(
                  IOException.class,
                  () -> {
                    for (int sent = 0; sent < 2_000; sent++) socket.getOutputStream().write(flood);
                  }));
    }
    assertEquals(
        1.0, registry.counter("tcpproxy.telnet.discarded", "reason", "output_unread").count());
    TestAsyncAssertions.assertEventually(
        "the connection's place is free again",
        Duration.ofSeconds(5),
        () -> server.getActiveConnectionCount() == 0);
  }

  @Test
  void missingGatewayUriFailsAtConstruction() {
    GatewayWebSocketClient client = Mockito.mock(GatewayWebSocketClient.class);

    NullPointerException ex =
        assertThrows(
            NullPointerException.class,
            () ->
                new TelnetServer(
                    0,
                    false,
                    "",
                    "",
                    false,
                    0,
                    0,
                    4096,
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                    Mockito.mock(TcpProxyEventService.class),
                    readyProbe(),
                    client));
    assertEquals("gatewayUri", ex.getMessage());
  }

  @Test
  void missingGatewayWebSocketClientFailsBeforeGatewayAccess() {
    NullPointerException ex =
        assertThrows(
            NullPointerException.class,
            () ->
                new TelnetServer(
                    0,
                    false,
                    "",
                    "",
                    false,
                    0,
                    0,
                    4096,
                    new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                    Mockito.mock(TcpProxyEventService.class),
                    readyProbe(),
                    null));
    assertEquals("gatewayWebSocketClient", ex.getMessage());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("invalidConfiguredDefaultMetadata")
  void invalidConfiguredDefaultsFailBeforeAcceptingSessions(
      String label,
      String gameInstanceId,
      String tenantId,
      String worldSlug,
      String realmSlug,
      String pointerVersion) {
    var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    IllegalStateException ex =
        assertThrows(
            IllegalStateException.class,
            () ->
                newServerWithDefaults(
                    registry, gameInstanceId, tenantId, worldSlug, realmSlug, pointerVersion));

    assertEquals(
        "TCP proxy default bridge metadata is invalid; reason=bad_header", ex.getMessage());
    assertEquals(1.0, registry.counter("tcpproxy.bridge.metadata.misconfig").count());
  }

  private static Stream<Arguments> invalidConfiguredDefaultMetadata() {
    String invalid = "safe\r\ninjected";
    return Stream.of(
        Arguments.of("gameInstanceId rejects CRLF", invalid, "7", "world", "realm", "1"),
        Arguments.of("tenantId rejects CRLF", "42", invalid, "world", "realm", "1"),
        Arguments.of("worldSlug rejects CRLF", "42", "7", invalid, "realm", "1"),
        Arguments.of("realmSlug rejects CRLF", "42", "7", "world", invalid, "1"),
        Arguments.of("pointerVersion rejects CRLF", "42", "7", "world", "realm", invalid),
        Arguments.of("pointerVersion rejects zero", "42", "7", "world", "realm", "0"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"/certs/dev-cert.pem", "/certs/rotated-gateway-client.crt"})
  void unusableServerCredentialsKeepLastContextAndTurnUnhealthy(
      String certificate, @TempDir Path tempDir) throws Exception {
    Path mount = Files.createDirectory(tempDir.resolve("telnet-tls"));
    createProjectedGeneration(mount, "..one", "/certs/dev-cert.pem", "/certs/dev-key.pem");
    Files.createSymbolicLink(mount.resolve("..data"), Path.of("..one"));
    Files.createSymbolicLink(mount.resolve("tls.crt"), Path.of("..data/tls.crt"));
    Files.createSymbolicLink(mount.resolve("tls.key"), Path.of("..data/tls.key"));
    server =
        new TelnetServer(
            0,
            true,
            mount.resolve("tls.crt").toString(),
            mount.resolve("tls.key").toString(),
            false,
            0,
            0,
            4096,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
            Mockito.mock(TcpProxyEventService.class),
            readyProbe(),
            gatewayClient());
    server.start();
    Field contextField = TelnetServer.class.getDeclaredField("sslContext");
    contextField.setAccessible(true);
    Object workingContext = contextField.get(server);

    // The key mismatches dev-cert.pem; its own certificate is only valid for client auth.
    switchProjectedGeneration(mount, "..two", certificate, "/certs/rotated-gateway-client.key");

    assertEquals("FAILED", invokeWatcherReload(server));
    assertFalse(server.isTlsMaterialHealthy());
    assertEquals(workingContext, contextField.get(server));
  }

  @Test
  void tlsContextUsesValidatedCredentialsDespiteSamePathOverwrite(@TempDir Path tempDir)
      throws Exception {
    var credentials =
        LoopbackMtlsTestPki.serverChainProperties(
            tempDir, Duration.ofDays(-1), Duration.ofDays(1), Duration.ofDays(3));
    Path certificatePath = Path.of(credentials.getCertChain());
    Path keyPath = Path.of(credentials.getPrivateKey());
    X509Certificate[] expectedChain;
    try (InputStream input = Files.newInputStream(certificatePath)) {
      expectedChain =
          CertificateFactory.getInstance("X.509")
              .generateCertificates(input)
              .toArray(X509Certificate[]::new);
    }

    var context =
        TlsServerCredentialCheck.withUsableServerCredentials(
            certificatePath,
            keyPath,
            (key, chain) -> {
              assertArrayEquals(expectedChain, chain);
              // Truncate the same ordinary files after validation, before Netty consumes them.
              assertDoesNotThrow(() -> Files.writeString(certificatePath, "invalid certificate"));
              assertDoesNotThrow(() -> Files.writeString(keyPath, "invalid private key"));
              return SslContextBuilder.forServer(key, chain).build();
            });
    try {
      assertNotNull(context);
      assertThrows(
          SSLException.class,
          () -> TlsServerCredentialCheck.requireUsable(certificatePath, keyPath));
    } finally {
      ReferenceCountUtil.release(context);
    }
  }

  @Test
  void configuredTlsCertificateAcceptsTlsHandshake(@TempDir Path tempDir) throws Exception {
    Path certificatePath = tempDir.resolve("dev-cert.pem");
    Path keyPath = tempDir.resolve("dev-key.pem");
    try (InputStream certificate = getClass().getResourceAsStream("/certs/dev-cert.pem");
        InputStream key = getClass().getResourceAsStream("/certs/dev-key.pem")) {
      assertNotNull(certificate);
      assertNotNull(key);
      Files.copy(certificate, certificatePath);
      Files.copy(key, keyPath);
    }

    server =
        new TelnetServer(
            0,
            true,
            certificatePath.toString(),
            keyPath.toString(),
            false,
            0,
            0,
            4096,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
            Mockito.mock(TcpProxyEventService.class),
            readyProbe(),
            gatewayClient());
    server.start();

    KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
    trustStore.load(null, null);
    try (InputStream certificate = getClass().getResourceAsStream("/certs/dev-cert.pem")) {
      assertNotNull(certificate);
      X509Certificate devCertificate =
          (X509Certificate)
              CertificateFactory.getInstance("X.509").generateCertificate(certificate);
      Instant minimumNotAfter = Instant.now().plus(30, ChronoUnit.DAYS);
      assertTrue(
          devCertificate.getNotAfter().toInstant().isAfter(minimumNotAfter),
          () ->
              "Generated development certificate expires at "
                  + devCertificate.getNotAfter()
                  + "; regenerate the Gradle-owned fixture with "
                  + "./gradlew :tcp-proxy-service:clean "
                  + ":tcp-proxy-service:generateTcpProxyDevCerts");
      trustStore.setCertificateEntry("telnet-server", devCertificate);
    }
    TrustManagerFactory trustManagers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trustManagers.init(trustStore);
    SSLContext sslContext = SSLContext.getInstance("TLS");
    sslContext.init(null, trustManagers.getTrustManagers(), null);

    try (Socket plainSocket = new Socket()) {
      plainSocket.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
      plainSocket.connect(
          new InetSocketAddress("localhost", server.getPort()), TLS_CONNECT_TIMEOUT_MILLIS);
      try (SSLSocket socket =
          (SSLSocket)
              sslContext
                  .getSocketFactory()
                  .createSocket(plainSocket, "localhost", server.getPort(), true)) {
        socket.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
        SSLParameters sslParameters = socket.getSSLParameters();
        sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(sslParameters);
        socket.startHandshake();
        assertTrue(socket.getSession().isValid());
      }
    }
  }

  @Test
  void projectedTlsRotationIsAtomicAndLeavesExistingConnectionsOpen(@TempDir Path tempDir)
      throws Exception {
    Path mount = Files.createDirectory(tempDir.resolve("telnet-tls"));
    createProjectedGeneration(
        mount, "..2026_09_24_00_00_00", "/certs/dev-cert.pem", "/certs/dev-key.pem");
    Files.createSymbolicLink(mount.resolve("..data"), Path.of("..2026_09_24_00_00_00"));
    Files.createSymbolicLink(mount.resolve("tls.crt"), Path.of("..data/tls.crt"));
    Files.createSymbolicLink(mount.resolve("tls.key"), Path.of("..data/tls.key"));

    var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    int activeWatchersBefore = activeWatcherCount(TlsCertificateWatcher.health());
    server =
        new TelnetServer(
            0,
            true,
            mount.resolve("tls.crt").toString(),
            mount.resolve("tls.key").toString(),
            false,
            0,
            0,
            4096,
            registry,
            Mockito.mock(TcpProxyEventService.class),
            readyProbe(),
            gatewayClient());
    server.start();
    assertTrue(server.isTlsMaterialHealthy());

    var rotatedPki =
        LoopbackMtlsTestPki.createInProcess(
            "telnet-rotation-ca",
            new LoopbackMtlsTestPki.IdentitySpec(
                "telnet-rotation", "spiffe://firemud/ns/dev/sa/tcp-proxy-service", true));
    var rotatedFiles = rotatedPki.clientProperties(tempDir, rotatedPki.identity("telnet-rotation"));
    SSLContext clientContext = tlsClientContext(rotatedPki.caCertificate());
    try (SSLSocket existingConnection = connectTls(server, clientContext)) {
      X509Certificate initialCertificate = peerCertificate(existingConnection);
      assertGuidance(existingConnection.getInputStream()); // Drain the unsolicited greeting.

      Field contextField = TelnetServer.class.getDeclaredField("sslContext");
      contextField.setAccessible(true);
      Object initialContext = contextField.get(server);
      assertNotNull(initialContext);

      String rotatedGeneration = "..2026_09_24_00_00_01";
      Path rotatedDirectory = Files.createDirectory(mount.resolve(rotatedGeneration));
      Files.copy(Path.of(rotatedFiles.getCertChain()), rotatedDirectory.resolve("tls.crt"));
      Files.copy(Path.of(rotatedFiles.getPrivateKey()), rotatedDirectory.resolve("tls.key"));
      activateProjectedGeneration(mount, rotatedGeneration);
      // Only the filesystem watcher may install this valid generation.
      awaitObservedContextReplacement(server, contextField, initialContext);

      try (SSLSocket rotatedConnection = connectTls(server, clientContext)) {
        X509Certificate rotatedCertificate = peerCertificate(rotatedConnection);
        assertFalse(
            initialCertificate.getSerialNumber().equals(rotatedCertificate.getSerialNumber()));
      }
      assertExistingTlsSession(existingConnection, initialCertificate);
      assertHelpRoundTrip(existingConnection);

      switchProjectedGeneration(mount, "..2026_09_24_00_00_02", "/certs/dev-cert.pem", null);
      assertEquals("FAILED", invokeWatcherReload(server));
      assertFalse(server.isTlsMaterialHealthy());
      assertEquals(Status.OUT_OF_SERVICE, TlsCertificateWatcher.health().getStatus());
      assertTrue(registry.counter("tcpproxy.tls.misconfig").count() >= 1.0);

      assertThrows(IOException.class, () -> connectTls(server, clientContext));
      assertExistingTlsSession(existingConnection, initialCertificate);
      assertHelpRoundTrip(existingConnection);

      switchProjectedGeneration(
          mount, "..2026_09_24_00_00_03", "/certs/dev-cert.pem", "/certs/dev-key.pem");
      assertEquals("SUCCEEDED", invokeWatcherReload(server));
      assertTrue(server.isTlsMaterialHealthy());
      assertEquals(Status.UP, TlsCertificateWatcher.health().getStatus());
      try (SSLSocket recoveredConnection = connectTls(server, clientContext)) {
        assertEquals(
            initialCertificate.getSerialNumber(),
            peerCertificate(recoveredConnection).getSerialNumber());
      }
      assertExistingTlsSession(existingConnection, initialCertificate);
      assertHelpRoundTrip(existingConnection);
    }

    server.stop();
    assertEquals(activeWatchersBefore, activeWatcherCount(TlsCertificateWatcher.health()));
  }

  @Test
  void separateProjectedEdgeCaRotationReloadsTrustAndReadiness(@TempDir Path tempDir)
      throws Exception {
    var files = EDGE_PKI.clientProperties(edgeFiles, EDGE_PKI.identity("telnet"));
    var strangerFiles = STRANGER_PKI.clientProperties(tempDir, STRANGER_PKI.identity("stranger"));
    Path caMount = Files.createDirectory(tempDir.resolve("edge-ca"));
    Path first = Files.createDirectory(caMount.resolve("..first"));
    Files.copy(Path.of(files.getCaCert()), first.resolve("ca.crt"));
    Files.createSymbolicLink(caMount.resolve("..data"), Path.of("..first"));
    Files.createSymbolicLink(caMount.resolve("ca.crt"), Path.of("..data/ca.crt"));
    files.setCaCert(caMount.resolve("ca.crt").toString());

    var registry = new SimpleMeterRegistry();
    server = newServerWithEdgeListener(gatewayClient(), registry, files, EDGE_ID);
    server.start();
    assertTrue(server.isTlsMaterialHealthy());
    try (Socket old = connectEdge("203.0.113.7", "edge")) {
      assertGuidance(old.getInputStream());
    }

    Field contextField = TelnetServer.class.getDeclaredField("edgeSslContext");
    contextField.setAccessible(true);
    Object initialContext = contextField.get(server);
    assertNotNull(initialContext);

    Path rotated = Files.createDirectory(caMount.resolve("..rotated"));
    Files.copy(Path.of(strangerFiles.getCaCert()), rotated.resolve("ca.crt"));
    // Only the edge CA changes, in a separate Secret from the server cert/key.
    // The real filesystem watcher must replace the context.
    activateProjectedGeneration(caMount, "..rotated");
    awaitObservedContextReplacement(server, contextField, initialContext);
    TestAsyncAssertions.assertEventually(
        "the rotated CA is healthy", Duration.ofSeconds(5), server::isTlsMaterialHealthy);
    assertThrows(
        IOException.class,
        () -> {
          try (Socket old = connectEdge("203.0.113.8", "edge")) {
            send(old, "WORLDS\r\n");
            if (old.getInputStream().read() == -1) throw new IOException("closed");
          }
        });
    try (Socket replacement = connectEdge("203.0.113.9", "stranger")) {
      assertGuidance(replacement.getInputStream());
    }

    Path invalid = Files.createDirectory(caMount.resolve("..invalid"));
    Files.writeString(invalid.resolve("ca.crt"), "not a CA certificate");
    activateProjectedGeneration(caMount, "..invalid");
    TestAsyncAssertions.assertEventually(
        "the invalid CA makes the listener unhealthy",
        Duration.ofSeconds(5),
        () -> !server.isTlsMaterialHealthy());
    assertThrows(IOException.class, () -> connectEdge("203.0.113.10", "stranger"));

    activateProjectedGeneration(caMount, "..first");
    TestAsyncAssertions.assertEventually(
        "the recovered CA is healthy", Duration.ofSeconds(5), server::isTlsMaterialHealthy);
    try (Socket recovered = connectEdge("203.0.113.11", "edge")) {
      assertGuidance(recovered.getInputStream());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void unhealthyEdgeTrustRefusesAnAlreadyAcceptedOpening(boolean failBeforeHeader)
      throws Exception {
    var files = EDGE_PKI.clientProperties(edgeFiles, EDGE_PKI.identity("telnet"));
    Path ca = Path.of(files.getCaCert());
    byte[] validCa = Files.readAllBytes(ca);
    var registry = new SimpleMeterRegistry();
    server = Mockito.spy(newServerWithEdgeListener(gatewayClient(), registry, files, EDGE_ID));
    server.start();

    try (SSLSocket established = (SSLSocket) connectEdge("203.0.113.7", "edge")) {
      assertGuidance(established.getInputStream());
      var accepted = new CountDownLatch(1);
      // Observe the actual healthy acceptance check, not merely a completed TCP connect.
      Mockito.doAnswer(
              invocation -> {
                boolean healthy = (boolean) invocation.callRealMethod();
                if (healthy) accepted.countDown();
                return healthy;
              })
          .when(server)
          .isTlsMaterialHealthy();

      long openingStarted = System.nanoTime();
      try (Socket pending = connectEdgePort()) {
        assertTrue(accepted.await(2, TimeUnit.SECONDS));
        assertEquals(2, server.getActiveConnectionCount());
        if (failBeforeHeader) {
          failEdgeTrustReload(ca);
          assertTrue(Duration.ofNanos(System.nanoTime() - openingStarted).toSeconds() < 3);
          // Refuse the valid header promptly, rather than merely waiting for the five-second
          // opening deadline or a subsequent bad TLS handshake.
          pending.setSoTimeout(1_000);
          send(pending, proxyHeader("203.0.113.8"));
          assertClosed(pending);
        } else {
          var reloadFailed = new AtomicBoolean();
          // Validate the genuine server certificate first, then fail the real CA reload while
          // the client is still negotiating its own authenticated handshake.
          var trust = (X509TrustManager) EDGE_PKI.trustManagerFactory().getTrustManagers()[0];
          TrustManager[] duringHandshake = {
            new X509TrustManager() {
              @Override
              public void checkClientTrusted(X509Certificate[] chain, String authType)
                  throws CertificateException {
                trust.checkClientTrusted(chain, authType);
              }

              @Override
              public void checkServerTrusted(X509Certificate[] chain, String authType)
                  throws CertificateException {
                trust.checkServerTrusted(chain, authType);
                try {
                  failEdgeTrustReload(ca);
                  assertTrue(Duration.ofNanos(System.nanoTime() - openingStarted).toSeconds() < 3);
                  reloadFailed.set(true);
                } catch (Exception failure) {
                  throw new CertificateException(
                      "Could not arrange the CA reload failure", failure);
                }
              }

              @Override
              public X509Certificate[] getAcceptedIssuers() {
                return trust.getAcceptedIssuers();
              }
            }
          };
          send(pending, proxyHeader("203.0.113.8"));
          try (Socket tls = overTls(pending, "edge", serverName("203.0.113.8"), duringHandshake)) {
            assertClosed(tls);
          } catch (SSLException refused) {
            // The server can close before the client has received its handshake completion.
          }
          assertTrue(reloadFailed.get(), "the real TLS negotiation reached the reload failure");
        }
        assertTrue(
            Duration.ofNanos(System.nanoTime() - openingStarted).toSeconds() < 5,
            "the refusal must precede the opening deadline");
      }

      awaitActiveConnections(1);
      assertEquals(1.0, proxyProtocolDiscards(registry));
      assertEquals(1.0, server.getTotalConnections());
      assertFalse(server.isTlsMaterialHealthy());
      assertHelpRoundTrip(established);

      Files.write(ca, validCa);
      assertEquals("SUCCEEDED", invokeWatcherReload(server));
      assertTrue(server.isTlsMaterialHealthy());
      try (Socket recovered = connectEdge("203.0.113.9", "edge")) {
        assertGuidance(recovered.getInputStream());
      }
      assertHelpRoundTrip(established);
    }
    awaitActiveConnections(0);
  }

  private void failEdgeTrustReload(Path ca) throws Exception {
    Files.writeString(ca, "not a CA certificate");
    assertEquals("FAILED", invokeWatcherReload(server));
    assertFalse(server.isTlsMaterialHealthy());
  }

  private GatewayGameplayReadinessProbe readyProbe() {
    GatewayGameplayReadinessProbe probe = Mockito.mock(GatewayGameplayReadinessProbe.class);
    Mockito.when(probe.isReady()).thenReturn(true);
    return probe;
  }

  private GatewayWebSocketClient gatewayClient() {
    GatewayWebSocketClient client = Mockito.mock(GatewayWebSocketClient.class);
    Mockito.when(client.gatewayUri()).thenReturn(URI.create("ws://localhost/ws/game"));
    return client;
  }

  private TelnetServer newServerWithDefaults(
      io.micrometer.core.instrument.simple.SimpleMeterRegistry registry,
      String gameInstanceId,
      String tenantId,
      String worldSlug,
      String realmSlug,
      String pointerVersion) {
    return new TelnetServer(
        0,
        false,
        "",
        "",
        false,
        0,
        0,
        4096,
        gameInstanceId,
        tenantId,
        worldSlug,
        realmSlug,
        pointerVersion,
        registry,
        Mockito.mock(TcpProxyEventService.class),
        readyProbe(),
        gatewayClient(),
        new RuntimeIdentity(
            "tcp-proxy-service", "tcp-proxy-test", null, Instant.EPOCH, null, null, null));
  }

  private TelnetServer newServerWithEdgeListener(
      GatewayWebSocketClient gateway, MeterRegistry registry) throws Exception {
    return newServerWithEdgeListener(gateway, registry, 0);
  }

  private TelnetServer newServerWithEdgeListener(
      GatewayWebSocketClient gateway, MeterRegistry registry, int maxConnections) throws Exception {
    return newServerWithEdgeListener(
        gateway,
        registry,
        EDGE_PKI.clientProperties(edgeFiles, EDGE_PKI.identity("telnet")),
        EDGE_ID,
        maxConnections);
  }

  private TelnetServer newServerWithEdgeListener(
      GatewayWebSocketClient gateway,
      MeterRegistry registry,
      CommonGrpcClientProperties files,
      String edgeIdentity) {
    return newServerWithEdgeListener(gateway, registry, files, edgeIdentity, 0);
  }

  private TelnetServer newServerWithEdgeListener(
      GatewayWebSocketClient gateway,
      MeterRegistry registry,
      CommonGrpcClientProperties files,
      String edgeIdentity,
      int maxConnections) {
    Mockito.when(
            gateway.connect(
                Mockito.any(),
                Mockito.any(),
                Mockito.any(),
                Mockito.any(),
                Mockito.any(),
                Mockito.any(),
                Mockito.any(),
                Mockito.any()))
        .thenReturn(new CompletableFuture<>());
    return new TelnetServer(
        0,
        0,
        files.getCaCert(),
        edgeIdentity,
        true,
        files.getCertChain(),
        files.getPrivateKey(),
        false,
        maxConnections,
        1,
        4096,
        64,
        null,
        null,
        null,
        null,
        null,
        registry,
        Mockito.mock(TcpProxyEventService.class),
        readyProbe(),
        gateway,
        new RuntimeIdentity(
            "tcp-proxy-service", "tcp-proxy-test", null, Instant.EPOCH, null, null, null));
  }

  private Socket connectEdgePort() throws IOException {
    Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getProxyProtocolPort());
    socket.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
    return socket;
  }

  private Socket connectEdge(String client, String caller) throws Exception {
    return connectEdge(client, caller, serverName(client));
  }

  /** What the edge does: the plain header, then TLS on the same connection. */
  private Socket connectEdge(String client, String caller, String serverName) throws Exception {
    Socket socket = connectEdgePort();
    try {
      send(socket, proxyHeader(client));
      return overTls(socket, caller, serverName);
    } catch (Exception failure) {
      socket.close();
      throw failure;
    }
  }

  private static Socket overTls(Socket socket, String caller, String serverName) throws Exception {
    return overTls(socket, caller, serverName, EDGE_PKI.trustManagerFactory().getTrustManagers());
  }

  private static Socket overTls(
      Socket socket, String caller, String serverName, TrustManager[] trustManagers)
      throws Exception {
    var context = SSLContext.getInstance("TLS");
    var signer = "stranger".equals(caller) ? STRANGER_PKI : EDGE_PKI;
    context.init(
        "nobody".equals(caller)
            ? null
            : signer.keyManagerFactory(signer.identity(caller)).getKeyManagers(),
        trustManagers,
        null);
    var tls = (SSLSocket) context.getSocketFactory().createSocket(socket, "localhost", 0, true);
    SSLParameters parameters = tls.getSSLParameters();
    parameters.setServerNames(
        serverName.isEmpty() ? List.of() : List.of(new SNIHostName(serverName)));
    tls.setSSLParameters(parameters);
    tls.startHandshake();
    return tls;
  }

  private void assertRefusedOnce(MeterRegistry registry) throws Exception {
    TestAsyncAssertions.assertEventually(
        "the closed connection is counted",
        Duration.ofSeconds(5),
        () -> proxyProtocolDiscards(registry) == 1.0 && server.getActiveConnectionCount() == 0);
    assertEquals(
        1.0,
        registry.find("tcpproxy.telnet.discarded").counters().stream()
            .mapToDouble(counter -> counter.count())
            .sum());
    assertTrue(
        registry.find("tcpproxy.telnet.discarded").counters().stream()
            .allMatch(counter -> counter.getId().getTag("reason") != null));
    assertEquals(0, server.getActiveConnectionCount());
    assertEquals(0.0, server.getTotalConnections());
  }

  private void awaitActiveConnections(int expected) throws Exception {
    TestAsyncAssertions.assertEventually(
        "active connection reservations settle",
        Duration.ofSeconds(5),
        () -> server.getActiveConnectionCount() == expected);
  }

  private static double proxyProtocolDiscards(MeterRegistry registry) {
    return registry
        .get("tcpproxy.telnet.discarded")
        .tag("reason", "proxy_protocol")
        .counter()
        .count();
  }

  private static String serverName(String client) {
    return HexFormat.of().formatHex(InetAddress.ofLiteral(client).getAddress()) + ".edge.test";
  }

  private static String proxyHeader(String client) {
    boolean ipv6 = client.contains(":");
    String addresses = ipv6 ? "TCP6 " + client + " ::1" : "TCP4 " + client + " 127.0.0.1";
    return "PROXY " + addresses + " 40000 32016\r\n";
  }

  private static void send(Socket socket, String text) throws IOException {
    socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
  }

  private static void assertClosed(Socket socket) throws IOException {
    assertEquals(-1, socket.getInputStream().read());
  }

  private static void createProjectedGeneration(
      Path mount, String generation, String certificateResource, String keyResource)
      throws IOException {
    Path generationDirectory = Files.createDirectory(mount.resolve(generation));
    copyResource(certificateResource, generationDirectory.resolve("tls.crt"));
    if (keyResource == null) {
      Files.writeString(generationDirectory.resolve("tls.key"), "partial projected private key");
    } else {
      copyResource(keyResource, generationDirectory.resolve("tls.key"));
    }
  }

  private static void copyResource(String resource, Path target) throws IOException {
    try (InputStream input = TelnetServerTest.class.getResourceAsStream(resource)) {
      assertNotNull(input, "Missing TLS test fixture " + resource);
      Files.copy(input, target);
    }
  }

  private static void switchProjectedGeneration(
      Path mount, String generation, String certificateResource, String keyResource)
      throws IOException {
    createProjectedGeneration(mount, generation, certificateResource, keyResource);
    activateProjectedGeneration(mount, generation);
  }

  private static void activateProjectedGeneration(Path mount, String generation)
      throws IOException {
    Path nextPointer = mount.resolve("..data-next");
    Files.createSymbolicLink(nextPointer, Path.of(generation));
    Files.move(
        nextPointer,
        mount.resolve("..data"),
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING);
  }

  private static void awaitObservedContextReplacement(
      TelnetServer server, Field contextField, Object initialContext)
      throws IllegalAccessException, InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (contextField.get(server) == initialContext) {
      assertTrue(
          System.nanoTime() - deadline < 0,
          "The projected ..data swap did not replace the listener's TLS context");
      Thread.sleep(25L);
    }
  }

  private static String invokeWatcherReload(TelnetServer server) throws Exception {
    Field watcherField = TelnetServer.class.getDeclaredField("tlsCertificateWatcher");
    watcherField.setAccessible(true);
    TlsCertificateWatcher watcher = (TlsCertificateWatcher) watcherField.get(server);
    assertNotNull(watcher);
    Method invokeReload =
        TlsCertificateWatcher.class.getDeclaredMethod("invokeReloadCallback", boolean.class);
    invokeReload.setAccessible(true);
    return invokeReload.invoke(watcher, false).toString();
  }

  private static SSLContext tlsClientContext(X509Certificate rotatedCa) throws Exception {
    KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
    trustStore.load(null, null);
    try (InputStream certificate =
        TelnetServerTest.class.getResourceAsStream("/certs/dev-cert.pem")) {
      assertNotNull(certificate);
      trustStore.setCertificateEntry(
          "initial-telnet-server",
          CertificateFactory.getInstance("X.509").generateCertificate(certificate));
    }
    trustStore.setCertificateEntry("rotated-telnet-server-ca", rotatedCa);
    TrustManagerFactory trustManagers =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trustManagers.init(trustStore);
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, trustManagers.getTrustManagers(), null);
    return context;
  }

  private static SSLSocket connectTls(TelnetServer server, SSLContext clientContext)
      throws IOException {
    Socket plainSocket = new Socket();
    plainSocket.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
    plainSocket.connect(
        new InetSocketAddress("localhost", server.getPort()), TLS_CONNECT_TIMEOUT_MILLIS);
    SSLSocket tlsSocket =
        (SSLSocket)
            clientContext
                .getSocketFactory()
                .createSocket(plainSocket, "localhost", server.getPort(), true);
    try {
      tlsSocket.setSoTimeout(TLS_READ_TIMEOUT_MILLIS);
      tlsSocket.startHandshake();
      return tlsSocket;
    } catch (IOException e) {
      tlsSocket.close();
      throw e;
    }
  }

  private static X509Certificate peerCertificate(SSLSocket socket) throws Exception {
    return (X509Certificate) socket.getSession().getPeerCertificates()[0];
  }

  private static void assertExistingTlsSession(SSLSocket socket, X509Certificate initialCertificate)
      throws Exception {
    assertTrue(socket.isConnected());
    assertFalse(socket.isClosed());
    assertTrue(socket.getSession().isValid());
    assertEquals(initialCertificate.getSerialNumber(), peerCertificate(socket).getSerialNumber());
  }

  private static void assertHelpRoundTrip(SSLSocket socket) throws IOException {
    var output = socket.getOutputStream();
    output.write("HELP\r\n".getBytes(StandardCharsets.US_ASCII));
    output.flush();
    assertGuidance(socket.getInputStream());
  }

  private static void assertGuidance(InputStream input) throws IOException {
    byte[] guidance = input.readNBytes(TELNET_GUIDANCE.length());
    assertEquals(TELNET_GUIDANCE, new String(guidance, StandardCharsets.US_ASCII));
  }

  private static int activeWatcherCount(Health health) {
    return ((Number) health.getDetails().get("activeWatchers")).intValue();
  }
}
