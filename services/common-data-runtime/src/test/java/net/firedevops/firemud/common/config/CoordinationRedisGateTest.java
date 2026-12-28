package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CoordinationRedisGateTest {
  private static final Duration SOON = Duration.ofSeconds(5);

  private final ClientResources resources = DefaultClientResources.create();
  private final RedisProperties properties = new RedisProperties();
  private final Queue<Properties> coordination = new ArrayDeque<>();
  private final Queue<Properties> cache = new ArrayDeque<>();
  private final List<EmbeddedChannel> channels = new ArrayList<>();
  private CoordinationRedisGate gate;

  @AfterEach
  void close() {
    channels.forEach(EmbeddedChannel::finishAndReleaseAll);
    gate.destroy();
    resources.shutdown();
  }

  @Test
  void aServerIsComparedWithTheCacheUntilItIsKnownToBeSeparate() {
    openBothRoles();
    coordination.addAll(List.of(info("a", "noeviction"), info("a", "noeviction")));
    cache.add(info("cache", "allkeys-lru"));
    assertThat(check()).succeedsWithin(SOON);

    // Another connection to the same process does not need the cache, which may be down.
    coordination.add(info("a", "noeviction"));
    assertThat(check()).succeedsWithin(SOON);

    // A restarted server is a new process, and is compared again.
    coordination.addAll(List.of(info("b", "noeviction"), info("b", "noeviction")));
    cache.add(info("b", "noeviction"));
    assertRefused("reach the same Redis process");
    assertThat(checkCache("b")).failsWithin(SOON);
    assertThat(checkCache("a")).failsWithin(SOON);
    assertThat(coordination).isEmpty();
    assertThat(cache).isEmpty();
  }

  @Test
  void theCacheIsRefusedTheProcessThatCoordinationUses() {
    openBothRoles();
    // A late response after startup must not strand an unchecked cache connection.
    assertThat(check()).failsWithin(SOON);
    assertThat(checkCache("a")).failsWithin(SOON);
    coordination.addAll(List.of(info("a", "noeviction"), info("a", "noeviction")));
    cache.add(info("a", "noeviction"));
    assertRefused("reach the same Redis process");
    assertThat(checkCache("a")).failsWithin(SOON);

    coordination.addAll(List.of(info("a", "noeviction"), info("a", "noeviction")));
    cache.add(info("cache", "allkeys-lru"));
    assertThat(check()).succeedsWithin(SOON);
    gate.requireOpen();
    assertThat(checkCache("cache")).succeedsWithin(SOON);
    assertThat(checkCache("a"))
        .failsWithin(SOON)
        .withThrowableOfType(ExecutionException.class)
        .havingRootCause()
        .withMessageContaining("Coordination Redis uses");

    // Coordination keeps its server.
    coordination.add(info("a", "noeviction"));
    assertThat(check()).succeedsWithin(SOON);
  }

  @Test
  void aConnectionThatDoesNotOutliveTheCachesAnswerProvesNothing() {
    openBothRoles();
    coordination.add(info("old", "noeviction"));
    cache.add(info("new", "noeviction"));
    assertThat(check()).failsWithin(SOON);

    // The process that restarted in between is the cache's own.
    coordination.addAll(List.of(info("new", "noeviction"), info("new", "noeviction")));
    cache.add(info("new", "noeviction"));
    assertRefused("reach the same Redis process");
  }

  @Test
  void aCacheThatCannotBeAskedKeepsANewServerOut() {
    openBothRoles();
    coordination.add(info("a", "noeviction"));
    assertThat(check()).failsWithin(SOON);
    assertThat(coordination).isEmpty();
  }

  @Test
  void bothAnswersMustProveNoEviction() {
    openBothRoles();
    coordination.add(info("a", "allkeys-lru"));
    assertRefused("may evict keys");

    coordination.addAll(List.of(info("a", "noeviction"), info("a", "allkeys-lru")));
    cache.add(info("cache", "allkeys-lru"));
    assertRefused("may evict keys");
  }

  @Test
  void noCacheOrExplicitEphemeralSharingRequiresOnlyCoordinationPolicy() {
    properties.getCoord().setHost("coord.invalid");
    gate = new CoordinationRedisGate(properties, resources);
    coordination.add(info("a", "noeviction"));
    assertThat(check()).succeedsWithin(SOON);

    properties.getCache().setHost("cache.invalid");
    properties.setEphemeralTestSharedEndpoint(true);
    coordination.add(info("a", "noeviction"));
    assertThat(check()).succeedsWithin(SOON);
    assertThat(checkCache("a")).succeedsWithin(SOON);
  }

  @Test
  void replacementCannotUseACacheConnectionAdmittedByThePreviousProof() {
    openBothRoles();
    coordination.addAll(List.of(info("old", "noeviction"), info("old", "noeviction")));
    cache.add(info("cache", "allkeys-lru"));
    assertThat(check()).succeedsWithin(SOON);

    // A temporary cache address reaches the replacement before Coordination sees it.
    var delayedClose = new DelayedClose();
    var stale = new EmbeddedChannel(delayedClose);
    channels.add(stale);
    var unrelated = channel();
    assertThat(gate.checkCache(stale, answer("replacement"))).succeedsWithin(SOON);
    assertThat(gate.checkCache(unrelated, answer("cache"))).succeedsWithin(SOON);

    // INFO for another cache handshake is still in flight as the replacement is discovered.
    var pendingInfo = new CompletableFuture<Properties>();
    var pending = gate.checkCache(channel(), pendingInfo);
    coordination.addAll(
        List.of(info("replacement", "noeviction"), info("replacement", "noeviction")));
    cache.add(info("replacement", "noeviction"));
    var comparison = check();
    assertThat(delayedClose.requested).isTrue();
    assertThat(stale.isActive()).isTrue();
    assertThat(comparison).isNotDone();
    pendingInfo.complete(info("replacement", "noeviction"));
    assertThat(pending).failsWithin(SOON);
    assertThat(checkCache("replacement")).failsWithin(SOON);

    delayedClose.finish();
    assertThat(stale.isActive()).isFalse();
    assertThat(comparison)
        .failsWithin(SOON)
        .withThrowableOfType(ExecutionException.class)
        .havingRootCause()
        .withMessageContaining("reach the same Redis process");
    assertThat(unrelated.isActive()).isTrue();

    // Fixing the cache address cannot strand the old connection, which is already closed.
    coordination.addAll(
        List.of(info("replacement", "noeviction"), info("replacement", "noeviction")));
    cache.add(info("cache", "allkeys-lru"));
    assertThat(check()).succeedsWithin(SOON);
    gate.requireOpen();
    assertThat(stale.isActive()).isFalse();
    assertThat(unrelated.isActive()).isTrue();
    assertThat(checkCache("replacement")).failsWithin(SOON);
    // An old Coordination channel can still be open while the new identity is confirmed.
    assertThat(checkCache("old")).failsWithin(SOON);
    assertThat(checkCache("cache")).succeedsWithin(SOON);
  }

  @Test
  void replacementCannotPublishSeparateProofUntilConflictingCacheChannelCloses() {
    openBothRoles();
    coordination.addAll(List.of(info("old", "noeviction"), info("old", "noeviction")));
    cache.add(info("cache", "allkeys-lru"));
    assertThat(check()).succeedsWithin(SOON);

    var delayedClose = new DelayedClose();
    var stale = new EmbeddedChannel(delayedClose);
    channels.add(stale);
    assertThat(gate.checkCache(stale, answer("replacement"))).succeedsWithin(SOON);

    // The cache address has already been corrected, but its old connection still exists.
    coordination.addAll(
        List.of(info("replacement", "noeviction"), info("replacement", "noeviction")));
    cache.add(info("cache", "allkeys-lru"));
    var comparison = check();
    assertThat(comparison).isNotDone();
    assertThat(delayedClose.requested).isTrue();
    assertThat(checkCache("replacement")).failsWithin(SOON);
    delayedClose.finish();
    assertThat(comparison).succeedsWithin(SOON);
    assertThat(stale.isActive()).isFalse();
    assertThat(checkCache("replacement")).failsWithin(SOON);
  }

  private static CompletableFuture<Properties> answer(String runId) {
    return CompletableFuture.completedFuture(info(runId, "allkeys-lru"));
  }

  private EmbeddedChannel channel() {
    var channel = new EmbeddedChannel();
    channels.add(channel);
    return channel;
  }

  private static final class DelayedClose extends ChannelOutboundHandlerAdapter {
    private ChannelHandlerContext context;
    private ChannelPromise promise;
    private boolean requested;

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise closePromise) {
      if (requested) {
        if (promise != null) {
          finish();
        }
        ctx.close(closePromise);
        return;
      }
      requested = true;
      context = ctx;
      promise = closePromise;
    }

    void finish() {
      var closing = promise;
      promise = null;
      context.close(closing);
    }
  }

  private void openBothRoles() {
    properties.getCoord().setHost("coord.invalid");
    properties.getCache().setHost("cache.invalid");
    gate = new CoordinationRedisGate(properties, resources);
  }

  private void assertRefused(String because) {
    assertThat(check())
        .failsWithin(SOON)
        .withThrowableOfType(ExecutionException.class)
        .havingRootCause()
        .withMessageContaining(because);
  }

  private CompletableFuture<Void> check() {
    return gate.check(channel(), () -> next(coordination), () -> next(cache)).toCompletableFuture();
  }

  private CompletableFuture<Void> checkCache(String runId) {
    return gate.checkCache(channel(), CompletableFuture.completedFuture(info(runId, "allkeys-lru")))
        .toCompletableFuture();
  }

  /** The next answer, or the failure of a server that gives none. */
  private static CompletionStage<Properties> next(Queue<Properties> answers) {
    var answer = answers.poll();
    return answer == null
        ? CompletableFuture.failedFuture(new IllegalStateException("no answer"))
        : CompletableFuture.completedFuture(answer);
  }

  private static Properties info(String runId, String policy) {
    var value = new Properties();
    value.setProperty("run_id", runId);
    value.setProperty("maxmemory_policy", policy);
    return value;
  }
}
