package net.firedevops.firemud.common.grpc;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.File;
import java.io.InputStream;
import java.time.Duration;
import java.util.Objects;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLException;

/** Builds outbound gRPC channels with FireMUD's standard TLS and keepalive behavior. */
public class GrpcChannelFactory {

  /**
   * Interval at which platform channels ping, including while idle. Platform gRPC servers must
   * admit pings at this rate or they answer with GOAWAY {@code too_many_pings}.
   */
  public static final Duration KEEP_ALIVE_TIME = Duration.ofSeconds(30);

  private final KeyManagerFactory keys;

  /** Reads the client certificate and key files once, when each channel is built. */
  public GrpcChannelFactory() {
    this(null);
  }

  private GrpcChannelFactory(KeyManagerFactory keys) {
    this.keys = keys;
  }

  /** Channels that present {@code keys} instead of the client certificate and key files. */
  public static GrpcChannelFactory presenting(KeyManagerFactory keys) {
    return new GrpcChannelFactory(Objects.requireNonNull(keys, "keys"));
  }

  public ManagedChannel buildChannel(
      String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
      throws SSLException {
    return buildChannel(target, defaultPort, properties, keepAlive, null);
  }

  public ManagedChannel buildChannel(
      String target,
      int defaultPort,
      CommonGrpcClientProperties properties,
      boolean keepAlive,
      ResolvedGrpcTlsMaterial tlsMaterial)
      throws SSLException {
    return buildChannel(target, defaultPort, properties, keepAlive, tlsMaterial, true);
  }

  /**
   * Builds a dedicated channel whose mutations require explicit reconciliation before replay. It
   * ignores resolver service config, so only the caller's deadline bounds a call.
   */
  public ManagedChannel buildChannelWithoutRetries(
      String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
      throws SSLException {
    return buildChannel(target, defaultPort, properties, keepAlive, null, false);
  }

  /** Builds a dedicated channel for calls that require explicit reconciliation before replay. */
  public ManagedChannel buildNonRetryingChannel(
      String target, int defaultPort, CommonGrpcClientProperties properties, boolean keepAlive)
      throws SSLException {
    return buildChannelWithoutRetries(target, defaultPort, properties, keepAlive);
  }

  private ManagedChannel buildChannel(
      String target,
      int defaultPort,
      CommonGrpcClientProperties properties,
      boolean keepAlive,
      ResolvedGrpcTlsMaterial tlsMaterial,
      boolean retriesEnabled)
      throws SSLException {
    String resolved = target;
    if (resolved == null || resolved.isBlank()) {
      resolved = "localhost:" + defaultPort;
    }

    if (properties.isPlaintext()) {
      ManagedChannelBuilder<?> builder = createPlaintextBuilder(resolved, defaultPort);
      configureKeepAlive(builder, keepAlive);
      if (!retriesEnabled) {
        builder.disableRetry();
        builder.disableServiceConfigLookUp();
      }
      return builder.build();
    }

    NettyChannelBuilder builder = createTlsBuilder(resolved, defaultPort);
    var sslBuilder = GrpcSslContexts.forClient();
    if (tlsMaterial != null) {
      try (InputStream certChainStream = tlsMaterial.certChain().openStream();
          InputStream privateKeyStream = tlsMaterial.privateKey().openStream();
          InputStream caCertStream = tlsMaterial.caCert().openStream()) {
        sslBuilder.trustManager(caCertStream).keyManager(certChainStream, privateKeyStream);
        builder = builder.sslContext(sslBuilder.build());
      } catch (Exception e) {
        if (e instanceof SSLException sslException) {
          throw sslException;
        }
        throw new SSLException("Failed to load TLS materials: " + e.getMessage());
      }
    } else {
      sslBuilder.trustManager(new File(properties.getCaCert()));
      if (keys != null) {
        sslBuilder.keyManager(keys);
      } else if (properties.getCertChain() != null
          && !properties.getCertChain().isBlank()
          && properties.getPrivateKey() != null
          && !properties.getPrivateKey().isBlank()) {
        sslBuilder.keyManager(
            new File(properties.getCertChain()), new File(properties.getPrivateKey()));
      }
      builder = builder.sslContext(sslBuilder.build());
    }
    configureKeepAlive(builder, keepAlive);
    // Resolver-supplied service config must not add retries, hedging or method timeouts here.
    if (!retriesEnabled) {
      builder.disableRetry();
      builder.disableServiceConfigLookUp();
    }
    return builder.build();
  }

  protected ManagedChannelBuilder<?> createPlaintextBuilder(String resolved, int defaultPort) {
    if (resolved.contains("://")) {
      return ManagedChannelBuilder.forTarget(resolved).usePlaintext();
    }
    String[] parts = resolved.split(":");
    String host = parts[0];
    int port = parts.length > 1 ? Integer.parseInt(parts[1]) : defaultPort;
    return ManagedChannelBuilder.forAddress(host, port).usePlaintext();
  }

  protected NettyChannelBuilder createTlsBuilder(String resolved, int defaultPort) {
    if (resolved.contains("://")) {
      return NettyChannelBuilder.forTarget(resolved);
    }
    String[] parts = resolved.split(":");
    String host = parts[0];
    int port = parts.length > 1 ? Integer.parseInt(parts[1]) : defaultPort;
    return NettyChannelBuilder.forAddress(host, port);
  }

  private void configureKeepAlive(ManagedChannelBuilder<?> builder, boolean keepAlive) {
    if (!keepAlive) {
      return;
    }
    GrpcKeepAlivePolicy.configureClient(builder);
  }
}
