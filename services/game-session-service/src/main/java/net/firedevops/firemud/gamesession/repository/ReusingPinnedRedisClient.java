package net.firedevops.firemud.gamesession.repository;

import io.lettuce.core.ConnectionFuture;
import io.lettuce.core.RedisChannelWriter;
import io.lettuce.core.RedisException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.StatefulRedisConnectionImpl;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.ConnectionFacade;
import io.lettuce.core.protocol.RedisCommand;
import io.lettuce.core.resource.ClientResources;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * A pinned client that keeps a few closed connections for the next caller. One PLAY opens about a
 * hundred connections one after another, and their TLS handshakes took a good part of its limits.
 *
 * <p>Callers see an ordinary pinned connection: theirs alone until they close it, and dead to them
 * afterwards, including to a late thread of theirs. Closing sends a last PING. Its answer proves
 * that no earlier command of that caller is still outstanding, and only then may another caller get
 * the physical connection. Without an answer it is closed for real, as after any command that
 * changes the connection's own state. Nothing Redis answered is remembered.
 */
final class ReusingPinnedRedisClient extends PinnedRedisClient {
  private static final int MAX_IDLE = 4;
  private static final long MAX_IDLE_NANOS = TimeUnit.SECONDS.toNanos(30);
  private static final long LAST_ANSWER_MILLIS = 1_000;
  private static final Set<CommandType> CONNECTION_STATE =
      EnumSet.of(
          CommandType.AUTH,
          CommandType.CLIENT,
          CommandType.DISCARD,
          CommandType.EXEC,
          CommandType.HELLO,
          CommandType.MONITOR,
          CommandType.MULTI,
          CommandType.PSUBSCRIBE,
          CommandType.READONLY,
          CommandType.READWRITE,
          CommandType.SELECT,
          CommandType.SSUBSCRIBE,
          CommandType.SUBSCRIBE,
          CommandType.UNWATCH,
          CommandType.WATCH);

  private final RedisURI uri;
  private final ArrayDeque<Idle> idle = new ArrayDeque<>();

  ReusingPinnedRedisClient(RedisURI uri, SslOptions sslOptions) {
    super(null, Objects.requireNonNull(uri), sslOptions);
    this.uri = uri;
  }

  /** The one endpoint and login whose connections are reused. */
  RedisURI uri() {
    return uri;
  }

  @Override
  public <K, V> StatefulRedisConnection<K, V> connect(RedisCodec<K, V> codec) {
    if (codec != ByteArrayCodec.INSTANCE) return super.connect(codec);
    var known = takeIdle();
    return lease(known == null ? super.connect(codec) : cast(known), uri.getTimeout());
  }

  @Override
  public <K, V> StatefulRedisConnection<K, V> connect(RedisCodec<K, V> codec, RedisURI target) {
    if (codec != ByteArrayCodec.INSTANCE || !sameLogin(target)) return super.connect(codec, target);
    var known = takeIdle();
    return lease(known == null ? super.connect(codec, target) : cast(known), target.getTimeout());
  }

  @Override
  public <K, V> ConnectionFuture<StatefulRedisConnection<K, V>> connectAsync(
      RedisCodec<K, V> codec, RedisURI target) {
    if (codec != ByteArrayCodec.INSTANCE || !sameLogin(target)) {
      return super.connectAsync(codec, target);
    }
    var known = takeIdle();
    if (known == null) {
      return super.connectAsync(codec, target)
          .thenApply(opened -> lease(opened, target.getTimeout()));
    }
    return ConnectionFuture.completed(null, lease(cast(known), target.getTimeout()));
  }

  private boolean sameLogin(RedisURI target) {
    return uri.equals(target)
        && uri.isSsl() == target.isSsl()
        && uri.getVerifyMode() == target.getVerifyMode()
        && uri.getCredentialsProvider() == target.getCredentialsProvider();
  }

  private ActivationAwareConnection<?, ?> takeIdle() {
    while (true) {
      Idle next;
      synchronized (idle) {
        next = idle.pollFirst();
      }
      if (next == null) return null;
      if (next.connection().isOpen() && System.nanoTime() - next.since() < MAX_IDLE_NANOS) {
        return next.connection();
      }
      next.connection().closeAsync();
    }
  }

  @SuppressWarnings("unchecked")
  private static <K, V> StatefulRedisConnection<K, V> cast(ActivationAwareConnection<?, ?> known) {
    return (StatefulRedisConnection<K, V>) known;
  }

  private <K, V> StatefulRedisConnection<K, V> lease(
      StatefulRedisConnection<K, V> opened, Duration timeout) {
    var physical = (ActivationAwareConnection<K, V>) opened;
    try {
      // The physical writer expires commands, not the outer lease writer. The caller now
      // exclusively owns this connection, including when its deadline differs from the last.
      physical.setTimeout(timeout);
      return new Lease<>(physical, new LeaseWriter(physical), timeout);
    } catch (RuntimeException | Error failure) {
      try {
        // Failed setup must never return this connection to the reusable idle pool.
        physical.closeAsync();
      } catch (RuntimeException | Error closing) {
        if (closing != failure) failure.addSuppressed(closing);
      }
      throw failure;
    }
  }

  /** Ends one caller's use. The future completes once none of its commands can still run. */
  private CompletableFuture<Void> giveBack(
      ActivationAwareConnection<?, ?> physical, boolean reusable) {
    if (!reusable || !physical.isOpen()) return physical.closeAsync();
    CompletableFuture<Boolean> answered;
    try {
      answered =
          physical
              .async()
              .ping()
              .toCompletableFuture()
              .orTimeout(LAST_ANSWER_MILLIS, TimeUnit.MILLISECONDS)
              .handle((answer, failure) -> failure == null && "PONG".equals(answer));
    } catch (RuntimeException closing) {
      return physical.closeAsync();
    }
    return answered.thenCompose(atRest -> {
      if (atRest && physical.isOpen()) {
        synchronized (idle) {
          if (idle.size() < MAX_IDLE) {
            idle.addFirst(new Idle(physical, System.nanoTime()));
            return CompletableFuture.completedFuture(null);
          }
        }
      }
      return physical.closeAsync();
    });
  }

  private record Idle(ActivationAwareConnection<?, ?> connection, long since) {}

  private static final class Lease<K, V> extends StatefulRedisConnectionImpl<K, V> {
    private final ActivationAwareConnection<K, V> physical;

    Lease(ActivationAwareConnection<K, V> physical, RedisChannelWriter writer, Duration timeout) {
      super(writer, physical.pushHandler(), physical.getCodec(), timeout);
      this.physical = physical;
      setOptions(physical.getOptions());
    }

    @Override
    public boolean isOpen() {
      return super.isOpen() && physical.isOpen();
    }
  }

  /** Passes one caller's commands on until that caller closes. */
  private final class LeaseWriter implements RedisChannelWriter {
    private final ActivationAwareConnection<?, ?> physical;
    private final RedisChannelWriter writer;
    private boolean reusable = true;
    private CompletableFuture<Void> ended;

    LeaseWriter(ActivationAwareConnection<?, ?> physical) {
      this.physical = physical;
      this.writer = physical.getChannelWriter();
    }

    @Override
    public synchronized <K, V, T> RedisCommand<K, V, T> write(RedisCommand<K, V, T> command) {
      if (ended != null) {
        command.completeExceptionally(new RedisException("Connection is closed"));
        return command;
      }
      if (!(command.getType() instanceof CommandType type) || CONNECTION_STATE.contains(type)) {
        reusable = false;
      }
      return writer.write(command);
    }

    @Override
    public synchronized <K, V> Collection<RedisCommand<K, V, ?>> write(
        Collection<? extends RedisCommand<K, V, ?>> commands) {
      // No pinned owner batches; a batch is passed on but its connection is not reused.
      if (ended != null) throw new RedisException("Connection is closed");
      reusable = false;
      return writer.write(commands);
    }

    @Override
    public void close() {
      closeAsync().join();
    }

    @Override
    public synchronized CompletableFuture<Void> closeAsync() {
      if (ended == null) ended = giveBack(physical, reusable);
      return ended.copy();
    }

    @Override
    public void setConnectionFacade(ConnectionFacade facade) {
      // The channel keeps reporting to its physical connection, which every lease asks.
    }

    @Override
    public synchronized void setAutoFlushCommands(boolean autoFlush) {
      if (ended != null) throw new RedisException("Connection is closed");
      reusable = false;
      writer.setAutoFlushCommands(autoFlush);
    }

    @Override
    public synchronized void flushCommands() {
      if (ended == null) writer.flushCommands();
    }

    @Override
    public ClientResources getClientResources() {
      return writer.getClientResources();
    }
  }
}
