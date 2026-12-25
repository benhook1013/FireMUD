package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.ConnectionBuilder;
import io.lettuce.core.ConnectionFuture;
import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisChannelWriter;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.StatefulRedisConnectionImpl;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.protocol.PushHandler;
import io.lettuce.core.resource.ClientResources;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Lettuce client for pinned Coordination connections: reconnect is off, so a command can never move
 * to another physical connection, and a command sent while disconnected is rejected.
 *
 * <p>Lettuce can complete {@code connect} before the endpoint has taken its channel: when the
 * handshake finishes off the event loop, the channel activation that hands the endpoint its channel
 * is only queued on the event loop. A first command sent in that gap is rejected as "Currently not
 * connected". This client completes {@code connect} only after the endpoint has activated the
 * connection.
 */
public class PinnedRedisClient extends RedisClient {

  protected PinnedRedisClient(ClientResources resources, RedisURI uri) {
    this(resources, uri, SslOptions.builder().build());
  }

  PinnedRedisClient(ClientResources resources, RedisURI uri, SslOptions sslOptions) {
    super(resources, uri);
    setOptions(ClientOptions.builder().autoReconnect(false).sslOptions(sslOptions).build());
  }

  private PinnedRedisClient() {
    super();
    setOptions(ClientOptions.builder().autoReconnect(false).build());
  }

  /** A client with its own resources that connects to the given URI. */
  public static PinnedRedisClient create(RedisURI uri) {
    return create(uri, SslOptions.builder().build());
  }

  /** A client with its own resources and explicit TLS options for the given URI. */
  public static PinnedRedisClient create(RedisURI uri, SslOptions sslOptions) {
    return new PinnedRedisClient(null, Objects.requireNonNull(uri), sslOptions);
  }

  /** A client with its own resources; every connect names its URI. */
  public static PinnedRedisClient create() {
    return new PinnedRedisClient();
  }

  @Override
  protected <K, V> StatefulRedisConnectionImpl<K, V> newStatefulRedisConnection(
      RedisChannelWriter writer,
      PushHandler pushHandler,
      RedisCodec<K, V> codec,
      Duration timeout) {
    return new ActivationAwareConnection<>(writer, pushHandler, codec, timeout);
  }

  @Override
  protected <K, V, T extends RedisChannelHandler<K, V>> ConnectionFuture<T> initializeChannelAsync(
      ConnectionBuilder builder) {
    ConnectionFuture<T> handshake = super.initializeChannelAsync(builder);
    if (!(builder.connection() instanceof ActivationAwareConnection<?, ?> connection)) {
      return handshake;
    }
    long timeoutNanos = connection.getTimeout().toNanos();
    return handshake.thenCompose(handler ->
        connection
            .activation
            .orTimeout(timeoutNanos, TimeUnit.NANOSECONDS)
            .thenApply(ignored -> handler));
  }

  static final class ActivationAwareConnection<K, V> extends StatefulRedisConnectionImpl<K, V> {
    private final CompletableFuture<Void> activation = new CompletableFuture<>();
    private final PushHandler pushHandler;

    ActivationAwareConnection(
        RedisChannelWriter writer,
        PushHandler pushHandler,
        RedisCodec<K, V> codec,
        Duration timeout) {
      super(writer, pushHandler, codec, timeout);
      this.pushHandler = pushHandler;
    }

    PushHandler pushHandler() {
      return pushHandler;
    }

    @Override
    public void activated() {
      super.activated();
      // The endpoint calls this under its channel lock, so connect continuations run elsewhere.
      if (!activation.isDone()) activation.completeAsync(() -> null);
    }
  }
}
