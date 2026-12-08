package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.ConnectionBuilder;
import io.lettuce.core.ConnectionFuture;
import io.lettuce.core.RedisChannelHandler;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.resource.NettyCustomizer;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.resolver.dns.DnsNameResolver;
import io.netty.resolver.dns.DnsNameResolverBuilder;
import io.netty.resolver.dns.DnsServerAddressStreamProviders;
import io.netty.resolver.dns.NoopAuthoritativeDnsServerCache;
import io.netty.resolver.dns.NoopDnsCache;
import io.netty.resolver.dns.NoopDnsCnameCache;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/** Held Game Session Coordination client. One admitted operation owns each submitted attempt. */
final class HandoffRedisDialer {
  private static final Logger LOG = LoggerFactory.getLogger(HandoffRedisDialer.class);
  private static final AttributeKey<Attempt> ATTEMPT =
      AttributeKey.valueOf(HandoffRedisDialer.class, "attempt");
  private static final Semaphore DNS_SLOTS = new Semaphore(2);
  private static final Semaphore REDIS_CHANNEL_SLOTS = new Semaphore(2);
  private static final AtomicLong DNS_WARNING_AT = new AtomicLong();
  private static final AtomicLong CHANNEL_WARNING_AT = new AtomicLong();
  private static final long EXHAUSTION_WARNING_INTERVAL_MILLIS = 60_000;
  private static final long DNS_QUERY_TIMEOUT_MILLIS = 200;
  private static final long DNS_CALLER_TIMEOUT_MILLIS = 800;
  private static final int DNS_QUERY_LIMIT = 4;

  private final DefaultClientResources resources;
  private final NioEventLoopGroup resolverLoops;
  private final DnsNameResolver resolver;
  private final Function<String, CompletableFuture<InetAddress>> resolve;
  private final Executor resolutionExecutor;
  private final ClientOptions options;

  HandoffRedisDialer(ClientOptions options) {
    this(options, null, null);
  }

  // An injected resolver must return its original terminal future, not a caller-timeout proxy.
  HandoffRedisDialer(
      ClientOptions options, Function<String, CompletableFuture<InetAddress>> injectedResolver) {
    this(options, Runnable::run, injectedResolver);
  }

  HandoffRedisDialer(
      ClientOptions options,
      Executor injectedExecutor,
      Function<String, CompletableFuture<InetAddress>> injectedResolver) {
    this.options = Objects.requireNonNull(options);
    if (options.isAutoReconnect()) throw new IllegalArgumentException("reconnect is unsupported");
    if (injectedResolver == null) {
      resolverLoops =
          new NioEventLoopGroup(1, new DefaultThreadFactory("held-coordination-dns", true));
      resolver =
          new DnsNameResolverBuilder(resolverLoops.next())
              .datagramChannelType(NioDatagramChannel.class)
              .socketChannelType(NioSocketChannel.class, false)
              .nameServerProvider(DnsServerAddressStreamProviders.platformDefault())
              .queryTimeoutMillis(DNS_QUERY_TIMEOUT_MILLIS)
              .maxQueriesPerResolve(DNS_QUERY_LIMIT)
              .completeOncePreferredResolved(false)
              .resolveCache(NoopDnsCache.INSTANCE)
              .cnameCache(NoopDnsCnameCache.INSTANCE)
              .authoritativeDnsServerCache(NoopAuthoritativeDnsServerCache.INSTANCE)
              .build();
      resolutionExecutor = resolverLoops.next();
      resolve = this::startNettyResolve;
    } else {
      resolverLoops = null;
      resolver = null;
      resolutionExecutor = Objects.requireNonNull(injectedExecutor);
      resolve = injectedResolver;
    }
    resources =
        DefaultClientResources.builder()
            .nettyCustomizer(
                new NettyCustomizer() {
                  @Override
                  public void afterBootstrapInitialized(Bootstrap bootstrap) {
                    Attempt attempt = (Attempt) bootstrap.config().attrs().get(ATTEMPT);
                    if (attempt == null) throw new IllegalStateException("missing handoff attempt");
                    attempt.bootstrapStarted();
                  }

                  @Override
                  public void afterChannelInitialized(Channel channel) {
                    Attempt attempt = channel.attr(ATTEMPT).get();
                    if (attempt == null) throw new IllegalStateException("missing handoff attempt");
                    attempt.channelInitialized(channel);
                  }
                })
            .build();
  }

  /** Resolves before allocating an attempt or taking a Redis channel custody slot. */
  Attempt prepare(RedisURI uri, Deadline outer) throws InterruptedException {
    requireVerifiedTls(uri);
    Deadline cutoff =
        outer.minimum(Deadline.after(DNS_CALLER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
    if (cutoff.isExpired()) throw new IllegalStateException("held Redis resolution expired");
    if (!DNS_SLOTS.tryAcquire()) {
      warnSlotsExhausted("dns", DNS_WARNING_AT);
      throw new IllegalStateException("held Redis resolution unavailable");
    }
    var terminal = new CompletableFuture<InetAddress>();
    // The worker and executor-refusal path race to claim this one entry. Timeout alone never
    // returns a slot. The pre-entry refusal can fence the worker even if it appears later.
    var entry = new AtomicBoolean();
    try {
      resolutionExecutor.execute(() -> {
        if (!entry.compareAndSet(false, true)) return;
        if (cutoff.isExpired()) {
          completeResolution(
              terminal, null, new IllegalStateException("held DNS expired before entry"));
          return;
        }
        try {
          resolve
              .apply(uri.getHost())
              .whenComplete((address, failure) -> {
                if (failure instanceof CancellationException) warnSlotRetained("dns");
                else completeResolution(terminal, address, failure);
              });
        } catch (RuntimeException | Error ambiguous) {
          // The resolver was entered, so a throw with no terminal receipt cannot return the slot.
          warnSlotRetained("dns");
        }
      });
    } catch (RuntimeException | Error refusal) {
      if (entry.compareAndSet(false, true)) completeResolution(terminal, null, refusal);
      else throw refusal;
    }
    try {
      InetAddress address =
          terminal.get(cutoff.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
      long remaining = outer.timeRemaining(TimeUnit.NANOSECONDS);
      if (address == null || cutoff.isExpired() || remaining <= 0) {
        throw new IllegalStateException("held Redis resolution expired");
      }
      var named = InetAddress.getByAddress(uri.getHost(), address.getAddress());
      return new Attempt(
          RedisURI.builder(uri).withTimeout(Duration.ofNanos(remaining)).build(),
          new InetSocketAddress(named, uri.getPort()),
          outer);
    } catch (ExecutionException | TimeoutException | UnknownHostException failure) {
      throw new IllegalStateException("held Redis resolution unavailable", failure);
    }
  }

  // Only the terminal owner, or the winner proving no resolver was entered, calls this.
  private static void completeResolution(
      CompletableFuture<InetAddress> terminal, InetAddress address, Throwable failure) {
    DNS_SLOTS.release();
    if (failure == null) terminal.complete(address);
    else terminal.completeExceptionally(failure);
  }

  private CompletableFuture<InetAddress> startNettyResolve(String host) {
    var terminal = new CompletableFuture<InetAddress>();
    final io.netty.util.concurrent.Promise<InetAddress> physical;
    try {
      // Allocate and observe the original Netty promise before starting the resolution.
      physical = resolverLoops.next().newPromise();
      physical.addListener(lookup -> {
        if (lookup.isSuccess()) terminal.complete((InetAddress) lookup.getNow());
        else if (lookup.isCancelled()) terminal.cancel(false);
        else terminal.completeExceptionally(lookup.cause());
      });
    } catch (RuntimeException | Error noLookupStarted) {
      terminal.completeExceptionally(noLookupStarted);
      return terminal;
    }
    // Pinned Netty SimpleNameResolver.resolve(String, Promise) reports ordinary initiation
    // exceptions on the supplied promise. A thrown error without that receipt is ambiguous.
    resolver.resolve(host, physical);
    return terminal;
  }

  private static void warnSlotRetained(String resource) {
    LOG.warn(
        "Held Redis transport disposal unproved (resource={}); slot retained."
            + " Game Session owner investigation required.",
        resource);
  }

  private static void warnSlotsExhausted(String resource, AtomicLong lastWarning) {
    long previous = lastWarning.get();
    long now = System.currentTimeMillis();
    if (now - previous >= EXHAUSTION_WARNING_INTERVAL_MILLIS
        && lastWarning.compareAndSet(previous, now)) {
      LOG.warn(
          "Held Redis transport slots exhausted (resource={}); refusing admission until proof"
              + " returns capacity. Persistent exhaustion requires owner investigation.",
          resource);
    }
  }

  void requireVerifiedTls(RedisURI uri) {
    if (uri == null
        || !uri.isSsl()
        || uri.isStartTls()
        || uri.getVerifyMode() != SslVerifyMode.FULL
        || uri.getHost() == null
        || uri.getSocket() != null
        || !uri.getSentinels().isEmpty()) {
      throw new IllegalArgumentException("requires standalone verified TLS Coordination");
    }
  }

  // The held manual composition owns this lifecycle; shutdown is not attempt-disposal evidence.
  CompletableFuture<Void> shutdown() {
    var completed = new CompletableFuture<Void>();
    resources
        .shutdown(0, 2, TimeUnit.SECONDS)
        .addListener(future -> {
          if (future.isSuccess()) completed.complete(null);
          else completed.completeExceptionally(future.cause());
        });
    if (resolver == null) return completed;
    resolver.close();
    var dnsShutdown = new CompletableFuture<Void>();
    resolverLoops
        .shutdownGracefully(0, 2, TimeUnit.SECONDS)
        .addListener(future -> {
          if (future.isSuccess()) dnsShutdown.complete(null);
          else dnsShutdown.completeExceptionally(future.cause());
        });
    return CompletableFuture.allOf(completed, dnsShutdown);
  }

  final class Attempt {
    private final RedisURI uri;
    private final Deadline cutoff;
    private final InetSocketAddress address;
    private final CompletableFuture<StatefulRedisConnection<byte[], byte[]>> ready =
        new CompletableFuture<>();
    private final CompletableFuture<Void> disposed = new CompletableFuture<>();
    private AttemptClient client;
    private Channel channel;
    private boolean started,
        submissionClaimed,
        submissionExited,
        driverTerminal,
        closing,
        bootstrap;
    private boolean closeStarted, channelClosed, shutdownStarted, shutdownSucceeded, unknown;
    private boolean channelSlotHeld;

    private Attempt(RedisURI uri, InetSocketAddress address, Deadline cutoff) {
      this.uri = uri;
      this.address = address;
      this.cutoff = cutoff;
    }

    CompletableFuture<StatefulRedisConnection<byte[], byte[]>> ready() {
      return ready.copy();
    }

    CompletableFuture<Void> disposal() {
      return disposed.copy();
    }

    synchronized void start() {
      if (started || closing) throw new IllegalStateException("attempt already started or closed");
      Thread worker =
          Thread.ofVirtual()
              .unstarted(() -> {
                synchronized (this) {
                  if (closing) return;
                  submissionClaimed = true;
                }
                submit();
              });
      if (cutoff.isExpired()) throw new IllegalStateException("held Redis setup expired");
      if (!REDIS_CHANNEL_SLOTS.tryAcquire()) {
        warnSlotsExhausted("channel", CHANNEL_WARNING_AT);
        throw new IllegalStateException("held Redis channel unavailable");
      }
      channelSlotHeld = true;
      if (cutoff.isExpired()) {
        closing = true;
        completeProvenDisposal();
        throw new IllegalStateException("held Redis setup expired");
      }
      started = true;
      try {
        worker.start();
      } catch (RuntimeException | Error refusal) {
        // Worker must pass the same monitor before calling submit. Fence any late worker.
        closing = true;
        completeProvenDisposal();
        throw refusal;
      }
    }

    private void submit() {
      try {
        var local = new AttemptClient(this);
        local.setOptions(options);
        synchronized (this) {
          client = local;
          if (closing || cutoff.isExpired()) {
            // No driver call has been made and there can be no allocated channel.
            driverTerminal = true;
            ready.completeExceptionally(new IllegalStateException("held Redis setup expired"));
            return;
          }
        }
        var original = local.connectAsync(ByteArrayCodec.INSTANCE, uri);
        original.whenComplete((opened, failure) -> {
          synchronized (this) {
            if (original.isCancelled()) markDisposalUnproved();
            else driverTerminal = true;
            if (!closing && failure == null && channel != null && channel.isOpen()) {
              ready.complete(opened);
            } else if (!closing) {
              ready.completeExceptionally(
                  failure != null
                      ? failure
                      : new IllegalStateException("connection missing physical ownership"));
            }
            afterProgress();
          }
        });
      } catch (RuntimeException failure) {
        synchronized (this) {
          // A synchronous driver exception is not proof it never allocated a channel.
          markDisposalUnproved();
          ready.completeExceptionally(failure);
        }
      } finally {
        synchronized (this) {
          submissionExited = true;
          afterProgress();
        }
      }
    }

    synchronized CompletableFuture<Void> close() {
      closing = true;
      ready.completeExceptionally(new IllegalStateException("attempt closed"));
      if (!submissionClaimed) {
        // Fence entry under the same monitor. A queued worker has not reached the driver.
        completeProvenDisposal();
      } else {
        afterProgress();
      }
      return disposal();
    }

    private synchronized void bootstrapStarted() {
      if (bootstrap || shutdownStarted) markDisposalUnproved();
      bootstrap = true;
    }

    private synchronized void channelInitialized(Channel observed) {
      if (!bootstrap || channel != null || shutdownStarted) {
        markDisposalUnproved();
        observed.close();
        return;
      }
      channel = observed;
      afterProgress();
    }

    // Call only under this attempt's monitor. A retained slot cannot be reused, so
    // repeated driver callbacks cannot turn this into per-request warning traffic.
    private void markDisposalUnproved() {
      if (unknown) return;
      unknown = true;
      warnSlotRetained("channel");
    }

    private void afterProgress() {
      if (!closing) return;
      if (channel != null && !closeStarted) {
        closeStarted = true;
        Channel observed = channel;
        try {
          observed
              .close()
              .addListener(result -> {
                synchronized (this) {
                  if (result.isSuccess() && !observed.isOpen()) channelClosed = true;
                  else markDisposalUnproved();
                  afterProgress();
                }
              });
        } catch (RuntimeException failure) {
          markDisposalUnproved();
        }
      }
      if (submissionExited && driverTerminal && !shutdownStarted && client != null) {
        // No reconnect and the uncancelled original attempt has exited. Retain the first shutdown.
        shutdownStarted = true;
        AttemptClient ownedClient = client;
        Thread.ofVirtual().start(() -> shutdownAttempt(ownedClient));
      }
      if (shutdownSucceeded && bootstrap && channel == null) {
        // The client stopped, but there is no observation of the original physical channel.
        markDisposalUnproved();
      }
      if (!unknown && shutdownSucceeded && (!bootstrap || channelClosed)) completeProvenDisposal();
    }

    // Call under this attempt's monitor, only after an existing disposal proof.
    // Observers may run inline on completion, so return custody before publishing it.
    private void completeProvenDisposal() {
      if (channelSlotHeld) {
        channelSlotHeld = false;
        REDIS_CHANNEL_SLOTS.release();
      }
      disposed.complete(null);
    }

    private void shutdownAttempt(AttemptClient ownedClient) {
      try {
        ownedClient
            .shutdownAsync(0, 2, TimeUnit.SECONDS)
            .whenComplete((ignored, failure) -> {
              synchronized (this) {
                if (failure == null) shutdownSucceeded = true;
                else markDisposalUnproved();
                afterProgress();
              }
            });
      } catch (RuntimeException failure) {
        synchronized (this) {
          markDisposalUnproved();
        }
      }
    }

    private final class AttemptClient extends RedisClient {
      private final Attempt owner;

      AttemptClient(Attempt owner) {
        super(resources, uri);
        this.owner = owner;
      }

      @Override
      protected Mono<SocketAddress> getSocketAddress(RedisURI requested) {
        if (!owner.uri.getHost().equals(requested.getHost())
            || owner.uri.getPort() != requested.getPort()) {
          return Mono.error(new IllegalArgumentException("held Redis address identity changed"));
        }
        return Mono.just(owner.address);
      }

      @Override
      protected <K, V, T extends RedisChannelHandler<K, V>>
          ConnectionFuture<T> initializeChannelAsync(ConnectionBuilder builder) {
        builder.bootstrap().attr(ATTEMPT, owner);
        return super.initializeChannelAsync(builder);
      }
    }
  }
}
