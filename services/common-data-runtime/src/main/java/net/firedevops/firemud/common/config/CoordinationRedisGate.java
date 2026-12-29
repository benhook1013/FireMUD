package net.firedevops.firemud.common.config;

import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.protocol.AsyncCommand;
import io.lettuce.core.protocol.Command;
import io.lettuce.core.protocol.CommandType;
import io.lettuce.core.protocol.RedisHandshakeHandler;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.NettyCustomizer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/**
 * Lets the coordination client use a server only after that server has shown that it is safe:
 * Coordination Redis must not evict keys, and must not be the cache's process under another name
 * (ADR 0171).
 *
 * <p>Every coordination connection asks its own server as the last step of its handshake, on a
 * reconnect too, so a server that was replaced since the last check is refused before it receives a
 * command. The check does not pin one process: a restarted server passes it again without help.
 * Commands pay nothing for this.
 *
 * <p>When no replacement comparison is in flight, a previously verified separate process does not
 * need another cache comparison, so coordination can reconnect while the cache is down. During an
 * unresolved replacement comparison, new coordination handshakes are temporarily refused even for a
 * previously verified process. The cache may move to a coordination process later, so every
 * connection of the cache client checks for a role conflict and refuses it.
 *
 * <p>A server that answers wrongly stops startup. One that cannot be asked yet, for example because
 * it is still starting, is asked again in the background; until it answers, the client stays
 * unstarted and refuses by itself.
 */
final class CoordinationRedisGate implements DisposableBean {
  private static final Logger LOGGER = LoggerFactory.getLogger(CoordinationRedisGate.class);
  private static final long RETRY_SECONDS = 2;

  /** Longer than the connect timeout, because the check may have to reach the cache as well. */
  private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(20);

  private final RedisProperties properties;
  private final ClientResources resources;
  private final ClientResources checkedResources;
  private final ClientResources cacheResources;
  private ScheduledExecutorService retries;
  private volatile RuntimeException closedBecause;

  // All handshake admission and channel registration decisions share this lock. No network
  // operation or channel close is performed while holding it.
  private final Object separation = new Object();
  private final Map<Channel, String> coordinationChannels = new HashMap<>();
  private final Map<Channel, String> cacheChannels = new HashMap<>();
  private String separateRunId;

  private record Comparison(String runId) {}

  private Comparison comparing;

  CoordinationRedisGate(RedisProperties properties, ClientResources resources) {
    this.properties = properties;
    this.resources = resources;
    checkedResources = checked(this::check);
    cacheResources = checked(channel -> checkCache(channel, info(channel)));
  }

  /** These share the event loops and metrics of the resources they come from. */
  private ClientResources checked(Function<Channel, CompletionStage<Void>> check) {
    return resources
        .mutate()
        .nettyCustomizer(
            new NettyCustomizer() {
              @Override
              public void afterChannelInitialized(Channel channel) {
                CheckedHandshake.install(channel, resources, check);
              }
            })
        .build();
  }

  /** What the cache client uses in a service that has both roles. */
  ClientResources cacheResources() {
    return cacheResources;
  }

  /** The coordination client, started now if the servers allow it, or as soon as they do. */
  LettuceConnectionFactory client() {
    var client =
        RedisRoleClients.connectionFactory(
            "FIREMUD_REDIS_COORD", properties.getCoord(), checkedResources);
    client.setEarlyStartup(false);
    client.setAutoStartup(false);
    client.afterPropertiesSet();
    try {
      confirm();
      client.start();
    } catch (UnsafeCoordinationRedisException unsafe) {
      throw unsafe;
    } catch (RuntimeException unavailable) {
      closedBecause = unavailable;
      LOGGER.warn(
          "Coordination Redis stays closed until it can be confirmed as separate and non-evicting",
          unavailable);
      retries =
          Executors.newSingleThreadScheduledExecutor(
              Thread.ofPlatform().daemon().name("coordination-redis-gate").factory());
      retries.scheduleWithFixedDelay(
          () -> retry(client), RETRY_SECONDS, RETRY_SECONDS, TimeUnit.SECONDS);
    }
    return client;
  }

  /** A refused first connection has no reconnect loop. Let health probe a fresh handshake. */
  void requireOpen() {
    if (closedBecause instanceof UnsafeCoordinationRedisException) {
      confirm();
    }
    var reason = closedBecause;
    if (reason != null) {
      throw new IllegalStateException("Coordination Redis is closed", reason);
    }
  }

  @Override
  public void destroy() {
    if (retries != null) {
      retries.shutdownNow();
    }
    checkedResources.shutdown();
    cacheResources.shutdown();
  }

  private void retry(LettuceConnectionFactory client) {
    try {
      confirm();
      client.start();
      closedBecause = null;
      retries.shutdown();
      LOGGER.info("Coordination Redis is confirmed and open");
    } catch (RuntimeException refused) {
      closedBecause = refused;
    }
  }

  /** Opens a checked connection and closes it again. */
  private void confirm() {
    try {
      withConnection(properties.getCoord(), checkedResources, connection -> null);
    } catch (RuntimeException refused) {
      for (Throwable cause = refused; cause != null; cause = cause.getCause()) {
        if (cause instanceof UnsafeCoordinationRedisException unsafe) {
          throw unsafe;
        }
      }
      throw refused;
    }
  }

  private CompletionStage<Void> check(Channel channel) {
    return check(
        channel,
        () -> info(channel),
        () ->
            CompletableFuture.supplyAsync(
                () ->
                    withConnection(
                        properties.getCache(),
                        resources,
                        connection -> connection.serverCommands().info()),
                Thread::startVirtualThread));
  }

  CompletionStage<Void> check(
      Channel channel,
      Supplier<CompletionStage<Properties>> coordination,
      Supplier<CompletionStage<Properties>> cache) {
    return coordination
        .get()
        .thenCompose(server -> {
          try {
            requireNoEviction(server);
          } catch (UnsafeCoordinationRedisException unsafe) {
            report(unsafe);
            throw unsafe;
          }
          if (!RedisRoleEndpoint.isConfigured(properties.getCache())
              || properties.isEphemeralTestSharedEndpoint()) {
            report(null);
            return CompletableFuture.completedFuture(null);
          }
          var runId = required(server, "run_id");
          var comparison = new Comparison(runId);
          List<Channel> conflicting;
          synchronized (separation) {
            if (comparing != null) {
              return CompletableFuture.failedFuture(
                  new IllegalStateException("Redis role separation is being checked."));
            }
            if (runId.equals(separateRunId)) {
              register(coordinationChannels, channel, runId);
              recordHealth(null);
              return CompletableFuture.completedFuture(null);
            }
            // Fence this candidate before taking the snapshot. A cache handshake that passed
            // the old proof has already registered its channel, even before Lettuce hands it out.
            comparing = comparison;
            conflicting =
                cacheChannels.entrySet().stream()
                    .filter(entry -> runId.equals(entry.getValue()))
                    .map(Map.Entry::getKey)
                    .toList();
          }
          // Finish closing channels before comparing and publishing the new process identity.
          // The cache address may change meanwhile; it cannot erase these live connections.
          // Read coordination again on the same channel to prove it outlived the cache answer.
          return closeChannels(conflicting)
              .thenCompose(ignored -> cache.get())
              .thenCompose(cacheServer ->
                  coordination
                      .get()
                      .thenAccept(
                          still -> requireSeparate(channel, comparison, still, cacheServer)))
              .toCompletableFuture()
              .orTimeout(CHECK_TIMEOUT.toSeconds(), TimeUnit.SECONDS)
              .whenComplete((ignored, failure) -> {
                UnsafeCoordinationRedisException warning = null;
                synchronized (separation) {
                  if (comparing == comparison) {
                    warning = recordHealth(failure);
                    comparing = null;
                  }
                }
                logRefusal(warning);
              });
        });
  }

  CompletionStage<Void> checkCache(Channel channel, CompletionStage<Properties> cache) {
    if (properties.isEphemeralTestSharedEndpoint()) {
      return CompletableFuture.completedFuture(null);
    }
    return cache.thenAccept(server -> {
      var runId = required(server, "run_id");
      synchronized (separation) {
        if (separateRunId == null) {
          throw new IllegalStateException("Redis role separation has not been confirmed.");
        }
        if (runId.equals(separateRunId)
            || (comparing != null && runId.equals(comparing.runId()))
            || coordinationChannels.containsValue(runId)) {
          throw new IllegalStateException(
              "FIREMUD_REDIS_CACHE_* now reaches the Redis process that Coordination Redis uses.");
        }
        register(cacheChannels, channel, runId);
      }
    });
  }

  private void requireSeparate(
      Channel channel, Comparison comparison, Properties coordination, Properties cache) {
    requireNoEviction(coordination);
    synchronized (separation) {
      if (comparing != comparison) {
        throw new IllegalStateException("Redis role comparison is no longer current.");
      }
      var runId = comparison.runId();
      if (!runId.equals(required(coordination, "run_id"))) {
        throw new IllegalStateException("Coordination Redis changed during role comparison.");
      }
      if (runId.equals(required(cache, "run_id"))) {
        separateRunId = null;
        throw new UnsafeCoordinationRedisException(
            "FIREMUD_REDIS_COORD_* and FIREMUD_REDIS_CACHE_* reach the same Redis process.");
      }
      register(coordinationChannels, channel, runId);
      separateRunId = runId;
    }
  }

  /** Called under separation, before the successful handshake is exposed to Lettuce. */
  private void register(Map<Channel, String> channels, Channel channel, String runId) {
    if (!channel.isActive()) {
      throw new IllegalStateException("Redis connection closed during role comparison.");
    }
    channels.put(channel, runId);
    channel
        .closeFuture()
        .addListener(closed -> {
          synchronized (separation) {
            channels.remove(channel, runId);
          }
        });
  }

  private static CompletionStage<Void> closeChannels(List<Channel> channels) {
    var closures =
        channels.stream()
            .map(channel -> {
              var closed = new CompletableFuture<Void>();
              try {
                channel
                    .close()
                    .addListener(result -> {
                      if (!result.isSuccess()) {
                        closed.completeExceptionally(result.cause());
                      } else {
                        channel.closeFuture().addListener(ignored -> closed.complete(null));
                      }
                    });
              } catch (RuntimeException refused) {
                closed.completeExceptionally(refused);
              }
              return closed;
            })
            .toArray(CompletableFuture<?>[]::new);
    return CompletableFuture.allOf(closures);
  }

  /** Keeps the health check down while the server that answers is an unsafe one. */
  private void report(Throwable failure) {
    UnsafeCoordinationRedisException warning;
    synchronized (separation) {
      warning = recordHealth(failure);
    }
    logRefusal(warning);
  }

  private UnsafeCoordinationRedisException recordHealth(Throwable failure) {
    var cause = failure instanceof CompletionException ? failure.getCause() : failure;
    if (cause instanceof UnsafeCoordinationRedisException unsafe) {
      boolean firstRefusal = !(closedBecause instanceof UnsafeCoordinationRedisException);
      closedBecause = unsafe;
      return firstRefusal ? unsafe : null;
    }
    if (cause == null && closedBecause instanceof UnsafeCoordinationRedisException) {
      closedBecause = null;
    }
    return null;
  }

  private static void logRefusal(UnsafeCoordinationRedisException warning) {
    if (warning != null) {
      LOGGER.error("Coordination Redis is refused", warning);
    }
  }

  private static void requireNoEviction(Properties server) {
    var policy = required(server, "maxmemory_policy");
    if (!"noeviction".equals(policy)) {
      throw new UnsafeCoordinationRedisException(
          "Coordination Redis may evict keys: its maxmemory-policy is %s, not noeviction."
              .formatted(policy));
    }
  }

  private static <T> T withConnection(
      RedisProperties.Role role, ClientResources resources, Function<RedisConnection, T> use) {
    var client = RedisRoleEndpoint.of(role).connectionFactory(resources);
    try {
      client.afterPropertiesSet();
      client.start();
      try (var connection = client.getConnection()) {
        return use.apply(connection);
      }
    } finally {
      client.destroy();
    }
  }

  /** Asks over a connection that is still in its handshake, so not through a client. */
  private static CompletionStage<Properties> info(Channel channel) {
    var command =
        new AsyncCommand<>(new Command<>(CommandType.INFO, new StatusOutput<>(StringCodec.UTF8)));
    channel
        .writeAndFlush(command)
        .addListener(written -> {
          if (!written.isSuccess()) {
            command.completeExceptionally(written.cause());
          }
        });
    return command.thenApply(text -> {
      var info = new Properties();
      try {
        info.load(new StringReader(text));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      return info;
    });
  }

  private static String required(Properties info, String name) {
    var value = info == null ? null : info.getProperty(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("Redis INFO did not report " + name);
    }
    return value;
  }

  /**
   * Adds a check to Lettuce's own handshake. Lettuce has no hook for this, so the check is a second
   * handshake handler behind Lettuce's: commands reach the server only once both have finished.
   *
   * <p>Lettuce waits for the first handshake handler that it finds in the pipeline before it hands
   * out a connection or calls a reconnect done. This handler stands in front to be the one found,
   * and reports the outcome of both. It leaves the channel's events to the other two.
   */
  private static final class CheckedHandshake extends RedisHandshakeHandler {
    private final CompletableFuture<Void> outcome = new CompletableFuture<>();

    private CheckedHandshake(ClientResources resources) {
      super(channel -> CompletableFuture.completedFuture(null), resources, CHECK_TIMEOUT);
    }

    static void install(
        Channel channel,
        ClientResources resources,
        Function<Channel, CompletionStage<Void>> check) {
      var pipeline = channel.pipeline();
      var lettuce = pipeline.get(RedisHandshakeHandler.class);
      var name = pipeline.context(lettuce).name();
      var checking = new RedisHandshakeHandler(check::apply, resources, CHECK_TIMEOUT);
      var both = new CheckedHandshake(resources);
      pipeline.addAfter(name, null, checking);
      pipeline.addBefore(name, null, both);
      lettuce
          .channelInitialized()
          .whenComplete((ignored, failure) -> {
            if (failure != null) {
              both.outcome.completeExceptionally(failure);
            }
          });
      checking
          .channelInitialized()
          .whenComplete((ignored, failure) -> {
            if (failure != null) {
              both.outcome.completeExceptionally(failure);
            } else {
              both.outcome.complete(null);
            }
          });
    }

    @Override
    public CompletionStage<Void> channelInitialized() {
      return outcome.minimalCompletionStage();
    }

    @Override
    public void channelRegistered(ChannelHandlerContext ctx) {
      ctx.fireChannelRegistered();
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) {
      ctx.fireChannelActive();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
      ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
      ctx.fireExceptionCaught(cause);
    }
  }

  private static final class UnsafeCoordinationRedisException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    UnsafeCoordinationRedisException(String message) {
      super(message);
    }
  }
}
