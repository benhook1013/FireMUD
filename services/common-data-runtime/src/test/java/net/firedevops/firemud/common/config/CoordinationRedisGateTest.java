package net.firedevops.firemud.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import java.time.Duration;
import java.util.ArrayDeque;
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
  private CoordinationRedisGate gate;

  @AfterEach
  void close() {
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
    return gate.check(() -> next(coordination), () -> next(cache)).toCompletableFuture();
  }

  private CompletableFuture<Void> checkCache(String runId) {
    return gate.checkCache(CompletableFuture.completedFuture(info(runId, "allkeys-lru")))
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
