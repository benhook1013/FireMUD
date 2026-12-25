package net.firedevops.firemud.gamesession.repository;

import io.grpc.Context;
import io.grpc.Deadline;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.codec.ByteArrayCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.common.world.FirstWalkIssuerCohortSourceCodec;
import net.firedevops.firemud.common.world.GrpcFirstWalkIssuerCohortSourceClient;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayAccountInitialBarrierRedisScriptContribution;
import net.firedevops.firemud.gamesession.service.CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

/**
 * Compares World's current first-walk registration with what Game Session can see live: its own
 * Pod, the scripts in its own package, and the run ID and build of the Coordination Redis it writes
 * to.
 *
 * <p>Everything else in the cohort (ACL, configuration, append-only file, volumes and the replica)
 * was observed by the install tool at registration. It is current only in the sense that World
 * still has that registration, and it is never presented here as a live reading.
 */
public final class OrdinaryFirstWalkIssuerCurrentness {
  private static final String COORDINATION_USER = "gamesession_coord_app";
  private static final int COMMAND_TIMEOUT_MILLIS = 1_000;

  private static final Logger LOG =
      LoggerFactory.getLogger(OrdinaryFirstWalkIssuerCurrentness.class);

  private final CohortSource world;
  private final PinnedRedisClient redis;
  private final AtomicReference<StatefulRedisConnection<byte[], byte[]>> live =
      new AtomicReference<>();
  private final Path podUid;
  private final Map<String, Script> packagedScripts;

  /** World's authenticated cohort for exactly the expected, still current registration. */
  @FunctionalInterface
  interface CohortSource {
    FirstWalkIssuerCohortSourceCodec.Result read(
        FirstWalkIssuerCohortSourceCodec.Request request, Deadline deadline);
  }

  /**
   * @param redis Game Session's Coordination Redis client; it is also the only writer that the
   *     issuer and INITIAL owners use
   * @param podUid Downward API file holding this Pod's own UID
   */
  public OrdinaryFirstWalkIssuerCurrentness(
      GrpcFirstWalkIssuerCohortSourceClient world, PinnedRedisClient redis, Path podUid) {
    this((CohortSource) world::read, redis, podUid);
  }

  OrdinaryFirstWalkIssuerCurrentness(CohortSource world, PinnedRedisClient redis, Path podUid) {
    this.world = Objects.requireNonNull(world);
    this.redis = Objects.requireNonNull(redis);
    if (podUid == null || !podUid.isAbsolute()) throw unavailable();
    this.podUid = podUid;
    // Package contents cannot change while this process runs, so hash them outside every read.
    this.packagedScripts =
        Map.of(
            "installedScript",
            new Script(
                packageDigest(
                    CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution
                        .DESCRIPTOR_PATH),
                packageDigest(
                    CanonicalGameplayIssuerBootstrapPartitionRedisScriptContribution
                        .RESOURCE_PATH)),
            "installedInitialScript",
            new Script(
                packageDigest(
                    CanonicalGameplayAccountInitialBarrierRedisScriptContribution.DESCRIPTOR_PATH),
                packageDigest(
                    CanonicalGameplayAccountInitialBarrierRedisScriptContribution.RESOURCE_PATH)));
  }

  /** The registered cohort after its live fields matched. The JSON is a private copy. */
  record Current(Identity registration, String cohortDigest, JsonNode cohort) {}

  /**
   * Refuses unless {@code expected} is World's current registration and every field that Game
   * Session can see still matches it. A restarted Redis or Game Session refuses here until the
   * install tool has registered the new run ID or Pod with World.
   */
  Current read(
      Identity expected,
      Deadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    Objects.requireNonNull(expected, "expected registration");
    Objects.requireNonNull(deadline, "deadline");
    requireActive(deadline, budget);
    var result =
        world.read(
            new FirstWalkIssuerCohortSourceCodec.Request(UUID.randomUUID(), expected), deadline);
    if (!expected.equals(result.request().identity())) throw differs("REGISTRATION");
    JsonNode cohort = result.cohort();
    requireOwnPackageAndPod(cohort);
    requireActive(deadline, budget);
    requireLiveRedis(cohort.get("redis").get("redis-coord"), deadline, budget);
    requireActive(deadline, budget);
    return new Current(expected, result.cohortDigest(), cohort);
  }

  PinnedRedisClient writer() {
    return redis;
  }

  private void requireOwnPackageAndPod(JsonNode cohort) {
    try (var stream = Files.newInputStream(podUid)) {
      var own = new String(stream.readNBytes(129), StandardCharsets.US_ASCII).strip();
      if (!own.equals(cohort.get("gameSession").get("podUid").textValue())) {
        throw differs("GAME_SESSION_POD");
      }
    } catch (IOException unreadable) {
      throw differs("GAME_SESSION_POD_FILE");
    }
    packagedScripts.forEach((field, script) -> {
      var registered = cohort.get(field);
      if (!script.descriptorSha256().equals(registered.get("descriptorSha256").textValue())
          || !script.scriptSha256().equals(registered.get("scriptSha256").textValue())) {
        throw differs(field);
      }
    });
  }

  private void requireLiveRedis(
      JsonNode registered,
      Deadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var connection = live(deadline, budget);
    try {
      var commands = connection.async();
      if (!COORDINATION_USER.equals(await(commands.aclWhoami(), deadline))) {
        throw differs("REDIS_USER");
      }
      var server =
          await(commands.info("server"), deadline)
              .lines()
              .map(line -> line.split(":", 2))
              .filter(entry -> entry.length == 2)
              .collect(
                  Collectors.toMap(
                      entry -> entry[0], entry -> entry[1].strip(), (first, second) -> ""));
      if (!registered.get("runId").textValue().equals(server.get("run_id"))
          || !registered.get("redisBuildId").textValue().equals(server.get("redis_build_id"))
          || !registered.get("redisVersion").textValue().equals(server.get("redis_version"))) {
        throw differs("REDIS_RUN_OR_BUILD");
      }
    } catch (RuntimeException unproven) {
      // A caller that ran out of its own time says nothing about the shared connection.
      if (!deadline.isExpired()) discard(connection);
      throw unproven;
    }
  }

  /**
   * One connection answers every check: PLAY makes well over a hundred, and a TLS handshake for
   * each took most of FINAL's five seconds. It cannot hide a change, because every check still asks
   * the server for its run ID and this client never reconnects by itself.
   */
  private StatefulRedisConnection<byte[], byte[]> live(
      Deadline deadline, CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var known = live.get();
    if (known != null) {
      if (known.isOpen()) return known;
      discard(known);
    }
    var opened =
        budget == null
            ? connect(deadline)
            : CanonicalGameplayOriginalNewCapacityExecutionOwner.connectForRead(redis, budget);
    while (!live.compareAndSet(null, opened)) {
      var first = live.get();
      if (first == null) continue;
      if (first.isOpen()) {
        opened.closeAsync();
        return first;
      }
      discard(first);
    }
    return opened;
  }

  /** Ends with the caller's time; a connection that arrives later is closed, never kept. */
  private StatefulRedisConnection<byte[], byte[]> connect(Deadline deadline) {
    var opening = new CompletableFuture<StatefulRedisConnection<byte[], byte[]>>();
    Thread.ofVirtual()
        .name("first-walk-currentness-connect")
        .start(() -> {
          try {
            var opened = redis.connect(ByteArrayCodec.INSTANCE);
            if (!opening.complete(opened)) opened.closeAsync();
          } catch (RuntimeException | Error failure) {
            opening.completeExceptionally(failure);
          }
        });
    try {
      return opening.get(
          Math.max(0, deadline.timeRemaining(TimeUnit.MILLISECONDS)), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      abandon(opening);
      throw unavailable();
    } catch (ExecutionException | TimeoutException failure) {
      abandon(opening);
      throw differs("REDIS_UNAVAILABLE");
    }
  }

  private static void abandon(CompletableFuture<StatefulRedisConnection<byte[], byte[]>> opening) {
    if (opening.cancel(false) || opening.isCompletedExceptionally()) return;
    opening.join().closeAsync();
  }

  private void discard(StatefulRedisConnection<byte[], byte[]> connection) {
    live.compareAndSet(connection, null);
    connection.closeAsync();
  }

  private static <T> T await(RedisFuture<T> pending, Deadline deadline) {
    try {
      long remaining =
          Math.min(COMMAND_TIMEOUT_MILLIS, deadline.timeRemaining(TimeUnit.MILLISECONDS));
      return pending.get(Math.max(0, remaining), TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unavailable();
    } catch (ExecutionException | TimeoutException failure) {
      throw differs("REDIS_UNAVAILABLE");
    }
  }

  private static void requireActive(
      Deadline deadline, CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    if (budget != null) budget.check();
    if (deadline.isExpired()
        || Context.current().isCancelled()
        || TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable();
    }
  }

  private static String packageDigest(String resource) {
    String absolute = resource.startsWith("/") ? resource : "/" + resource;
    try (var stream = OrdinaryFirstWalkIssuerCurrentness.class.getResourceAsStream(absolute)) {
      if (stream == null) throw unavailable();
      return CanonicalGameplayIssuerMemberV2Codec.sha256(stream.readAllBytes())
          .substring("sha256:".length());
    } catch (IOException unreadable) {
      throw unavailable();
    }
  }

  /** Names the failed comparison for the operator, without either value. */
  private static IllegalStateException differs(String what) {
    LOG.warn("Game Session differs from World's current first-walk registration: {}", what);
    return unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException(
        "Game Session does not match World's current first-walk registration");
  }

  private record Script(String descriptorSha256, String scriptSha256) {}
}
