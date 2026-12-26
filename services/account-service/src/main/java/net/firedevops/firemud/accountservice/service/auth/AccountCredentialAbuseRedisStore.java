package net.firedevops.firemud.accountservice.service.auth;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisFuture;
import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.firedevops.firemud.common.redis.contracts.RedisScriptCatalog;
import net.firedevops.firemud.common.redis.contracts.RedisScriptDescriptor;

/**
 * Owner-local controlled standalone store. A supplied dedicated connection is not proof of
 * production endpoint custody. No ambient Redis factory, topology discovery fallback or retry is
 * used.
 */
public final class AccountCredentialAbuseRedisStore
    implements AccountCredentialAbuseService.Backend {
  private static final String PREFIX = AccountCredentialAbuseSubjectKeys.PREFIX;
  private static final String IDENTIFIER = "([a-z0-9][a-z0-9_-]{0,63})";
  private static final Pattern SUBJECT =
      Pattern.compile(
          Pattern.quote(PREFIX)
              + "subject:"
              + IDENTIFIER
              + ":(source|candidate):rsh-v2-"
              + IDENTIFIER
              + "-([0-9a-f]{64}):([0-9]{1,16})");
  private static final Pattern PRESSURE =
      Pattern.compile(
          Pattern.quote(PREFIX) + "pressure:" + IDENTIFIER + ":" + IDENTIFIER + ":([0-9]{1,16})");
  private final Supplier<CompletableFuture<StatefulRedisConnection<byte[], byte[]>>> reopen;
  // The invocation lock owns all connection and lifecycle state. Null until the first one opens.
  private StatefulRedisConnection<byte[], byte[]> connection;
  private volatile boolean fenced; // State transitions still require invocation ownership.
  private volatile boolean preparationTransportSuspect; // State transitions require the same lock.
  private CompletableFuture<Void> retirement;
  private CompletableFuture<StatefulRedisConnection<byte[], byte[]>> opening;
  private final RedisScriptCatalog catalog;
  private final LongSupplier monotonicNanos;
  private final ReentrantLock invocation = new ReentrantLock();

  /**
   * The composition must supply a private connection and retain its lifecycle, never an ambient
   * one.
   */
  public AccountCredentialAbuseRedisStore(StatefulRedisConnection<byte[], byte[]> connection) {
    this(connection, System::nanoTime);
  }

  /** Package-local monotonic clock seam for deterministic deadline tests, not policy input. */
  AccountCredentialAbuseRedisStore(
      StatefulRedisConnection<byte[], byte[]> connection, LongSupplier monotonicNanos) {
    this(connection, monotonicNanos, null);
  }

  /**
   * Recover only via the explicit owner of the initial dedicated connection. The nonblocking
   * supplier opens a new pinned physical connection to the same qualified authority; its owner
   * retains lifecycle responsibility for initial and replacement connections, including a
   * connection delivered by an underlying transport after the owner's opening future was cancelled.
   */
  public static AccountCredentialAbuseRedisStore recovering(
      StatefulRedisConnection<byte[], byte[]> connection,
      Supplier<CompletableFuture<StatefulRedisConnection<byte[], byte[]>>> reopen) {
    return new AccountCredentialAbuseRedisStore(
        Objects.requireNonNull(connection, "Explicit credential-abuse connection required"),
        System::nanoTime,
        Objects.requireNonNull(reopen));
  }

  /**
   * As {@link #recovering}, but the first invocation opens the connection too, so its decision time
   * covers connecting as well.
   */
  public static AccountCredentialAbuseRedisStore connecting(
      Supplier<CompletableFuture<StatefulRedisConnection<byte[], byte[]>>> open) {
    return new AccountCredentialAbuseRedisStore(
        null, System::nanoTime, Objects.requireNonNull(open));
  }

  AccountCredentialAbuseRedisStore(
      StatefulRedisConnection<byte[], byte[]> connection,
      LongSupplier monotonicNanos,
      Supplier<CompletableFuture<StatefulRedisConnection<byte[], byte[]>>> reopen) {
    this.reopen = reopen;
    this.monotonicNanos = Objects.requireNonNull(monotonicNanos);
    if (reopen == null) {
      Objects.requireNonNull(connection, "Explicit credential-abuse connection required");
    }
    this.connection = connection;
    this.catalog =
        RedisScriptCatalog.fromContributions(
            List.of(new AccountCredentialAbuseRedisScriptContribution()));
  }

  @Override
  public AccountCredentialAbusePolicy.Signals admit(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseService.Buckets buckets,
      Instant now) {
    return execute(policy, buckets, now, false);
  }

  @Override
  public boolean recordFailure(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseService.Buckets buckets,
      Instant now) {
    return execute(policy, buckets, now, true) != null;
  }

  private AccountCredentialAbusePolicy.Signals execute(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseService.Buckets buckets,
      Instant now,
      boolean failure) {
    try {
      validate(policy, buckets, now);
      return execute(
          new DispatchLimits(
              policy.decisionTimeout().toNanos(),
              policy.maximumSignalSkew().toMillis(),
              policy.maximumActiveSubjects(),
              policy.maximumMemoryBytes(),
              policy.maximumBucketMemoryBytes(),
              policy.maximumCounter(),
              policy.maximumAdmissionsPerWindow(),
              policy.window().toMillis(),
              policy.timeToLive().toMillis()),
          new AccountCredentialAbuseSettlement.StoredBuckets(
              buckets.source().redisKey(), buckets.source().collisionWitness(),
              buckets.candidate().redisKey(), buckets.candidate().collisionWitness(),
              buckets.pressure(), buckets.expiryEpochMillis()),
          now,
          failure);
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  @Override
  public boolean settleRetainedFailure(AccountCredentialAbuseSettlement facts, Instant now) {
    if (facts == null || now == null || now.toEpochMilli() >= facts.buckets().expiryEpochMillis())
      return false;
    return execute(
            new DispatchLimits(
                java.time.Duration.ofMillis(facts.decisionTimeoutMillis()).toNanos(),
                facts.maximumSignalSkewMillis(),
                facts.maximumActiveSubjects(),
                facts.maximumMemoryBytes(),
                facts.maximumBucketMemoryBytes(),
                facts.maximumCounter(),
                facts.maximumAdmissionsPerWindow(),
                facts.windowMillis(),
                facts.ttlMillis()),
            facts.buckets(),
            now,
            true)
        != null;
  }

  @Override
  public OptionalLong observeRetainedWindow(AccountCredentialAbuseSettlement facts, Instant now) {
    if (facts == null || now == null) return OptionalLong.empty();
    boolean locked = false;
    try {
      var attempt =
          new Attempt(java.time.Duration.ofMillis(facts.decisionTimeoutMillis()).toNanos());
      locked = invocation.tryLock(attempt.remainingNanos(), TimeUnit.NANOSECONDS);
      if (!locked || !recoverIfFenced(attempt) || !connection.isOpen()) return OptionalLong.empty();
      var options = connection.getOptions();
      if (options == null || options.isAutoReconnect()) return OptionalLong.empty();
      attempt.remainingNanos();
      attempt.commands = connection.async();
      String principal = await(attempt.commands::aclWhoami, attempt, true);
      if (!AccountCredentialAbuseRedisScriptContribution.PRINCIPAL.equals(principal)
          || !hasInfoLine(
              await(() -> attempt.commands.info("server"), attempt, true), "redis_version:8.10.3")
          || !hasInfoLine(
              await(() -> attempt.commands.info("cluster"), attempt, true), "cluster_enabled:0")
          || !hasInfoLine(
              await(() -> attempt.commands.info("replication"), attempt, true), "role:master")) {
        return OptionalLong.empty();
      }
      List<byte[]> time = await(attempt.commands::time, attempt, true);
      if (time == null || time.size() != 2) return OptionalLong.empty();
      long seconds = parseTimePart(time.get(0));
      long microseconds = parseTimePart(time.get(1));
      if (microseconds > 999_999) return OptionalLong.empty();
      long actual = Math.addExact(Math.multiplyExact(seconds, 1000L), microseconds / 1000L);
      long expected = now.toEpochMilli();
      long max = AccountCredentialAbusePolicy.MAX_EXACT_REDIS_INTEGER;
      if (actual < 0
          || actual > max
          || expected < 0
          || expected > max
          || Math.abs(actual - expected) > facts.maximumSignalSkewMillis())
        return OptionalLong.empty();
      attempt.remainingNanos();
      return OptionalLong.of(actual - actual % facts.windowMillis());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return OptionalLong.empty();
    } catch (Exception unavailable) {
      return OptionalLong.empty();
    } finally {
      if (locked) invocation.unlock();
    }
  }

  private static boolean hasInfoLine(String info, String expected) {
    return info != null && info.length() <= 32 * 1024 && info.lines().anyMatch(expected::equals);
  }

  private static long parseTimePart(byte[] value) {
    if (value == null || value.length == 0 || value.length > 16) throw invalid();
    String text = new String(value, StandardCharsets.US_ASCII);
    if (!text.matches("0|[1-9][0-9]{0,15}")) throw invalid();
    return Long.parseLong(text);
  }

  private record DispatchLimits(
      long decisionTimeoutNanos,
      long maximumSignalSkewMillis,
      long maximumActiveSubjects,
      long maximumMemoryBytes,
      long maximumBucketMemoryBytes,
      long maximumCounter,
      long maximumAdmissionsPerWindow,
      long windowMillis,
      long ttlMillis) {}

  private AccountCredentialAbusePolicy.Signals execute(
      DispatchLimits limits,
      AccountCredentialAbuseSettlement.StoredBuckets buckets,
      Instant now,
      boolean failure) {
    boolean locked = false;
    Attempt attempt = null;
    try {
      attempt = new Attempt(limits.decisionTimeoutNanos());
      locked = invocation.tryLock(attempt.remainingNanos(), TimeUnit.NANOSECONDS);
      if (!locked || !recoverIfFenced(attempt)) return null;
      if (!connection.isOpen()) return null;
      var options = connection.getOptions();
      if (options == null || options.isAutoReconnect()) return null;
      attempt.remainingNanos();
      attempt.commands = connection.async();
      attempt.remainingNanos();
      String principal = await(attempt.commands::aclWhoami, attempt, true);
      if (!AccountCredentialAbuseRedisScriptContribution.PRINCIPAL.equals(principal)) return null;
      String pressureSha =
          loadVerifiedScript(AccountCredentialAbuseRedisScriptContribution.ADMISSION_ID, attempt);
      if (pressureSha == null) return null;
      long[] pressure =
          evaluate(
              pressureSha,
              buckets.pressure(),
              "pressure-v1",
              limits,
              buckets,
              now,
              failure ? "FAIL" : "ADMIT",
              attempt);
      if (pressure == null) return null;
      // Source and candidate use the same immutable script in this decision only.
      String subjectSha =
          loadVerifiedScript(AccountCredentialAbuseRedisScriptContribution.BUCKET_ID, attempt);
      if (subjectSha == null) return null;
      long[] source =
          evaluate(
              subjectSha,
              buckets.sourceKey(),
              buckets.sourceWitness(),
              limits,
              buckets,
              now,
              failure ? "FAIL" : "READ",
              attempt);
      if (source == null) return null;
      long[] candidate =
          evaluate(
              subjectSha,
              buckets.candidateKey(),
              buckets.candidateWitness(),
              limits,
              buckets,
              now,
              failure ? "FAIL" : "READ",
              attempt);
      if (candidate == null || source[1] != 0 || candidate[1] != 0) return null;
      var signals = new AccountCredentialAbusePolicy.Signals(source[0], candidate[0], pressure[1]);
      attempt.remainingNanos();
      return signals;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      if (locked && attempt != null && attempt.inFlight) fenced = true;
      return null;
    } catch (Exception unavailable) {
      // Fence a dispatched command with an unknown outcome, never a queued/pre-dispatch refusal.
      if (locked && attempt != null && attempt.inFlight) fenced = true;
      return null;
    } finally {
      if (locked) invocation.unlock();
    }
  }

  private boolean recoverIfFenced(Attempt attempt) throws Exception {
    if (connection != null && !fenced && !preparationTransportSuspect && connection.isOpen())
      return true;
    if (reopen == null) return false;
    // Start recovery on a fresh invocation only. Retirement proves local transport custody,
    // not whether Redis applied the old command. Never replay, refund or settle that command.
    attempt.remainingNanos();
    if (connection != null) {
      if (retirement == null) retirement = Objects.requireNonNull(connection.closeAsync());
      retirement.get(attempt.remainingNanos(), TimeUnit.NANOSECONDS);
      if (connection.isOpen()) return false;
      attempt.remainingNanos();
    }
    if (opening == null) opening = Objects.requireNonNull(reopen.get());
    StatefulRedisConnection<byte[], byte[]> replacement;
    try {
      replacement = opening.get(attempt.remainingNanos(), TimeUnit.NANOSECONDS);
    } catch (ExecutionException | CancellationException failure) {
      // No connection was delivered to this store. Later independent requests may try opening
      // again.
      opening = null;
      throw failure;
    }
    if (replacement == null || replacement == connection) {
      opening = null;
      return false;
    }
    connection = replacement;
    retirement = null;
    opening = null;
    fenced = false;
    preparationTransportSuspect = false;
    return true;
  }

  private String loadVerifiedScript(String id, Attempt attempt) throws Exception {
    RedisScriptDescriptor descriptor = catalog.require(id);
    byte[] source;
    try (InputStream input =
        getClass().getClassLoader().getResourceAsStream(descriptor.resourcePath())) {
      if (input == null) return null;
      source = input.readNBytes(32 * 1024 + 1);
    }
    if (source.length == 0
        || source.length > 32 * 1024
        || !digest("SHA-256", source).equals(descriptor.sha256())) return null;
    String sha = await(() -> attempt.commands.scriptLoad(source), attempt, true);
    return digest("SHA-1", source).equals(sha) ? sha : null;
  }

  private long[] evaluate(
      String sha,
      String key,
      String witness,
      DispatchLimits limits,
      AccountCredentialAbuseSettlement.StoredBuckets buckets,
      Instant now,
      String operation,
      Attempt attempt)
      throws Exception {
    byte[][] arguments = {
      ascii(now.toEpochMilli()),
      ascii(buckets.expiryEpochMillis()),
      ascii(limits.maximumSignalSkewMillis()),
      // Every retained-window and pressure key consumes this conservative real-key ceiling.
      ascii(limits.maximumActiveSubjects()),
      ascii(limits.maximumMemoryBytes()),
      ascii(limits.maximumBucketMemoryBytes()),
      ascii(limits.maximumCounter()),
      ascii(limits.maximumAdmissionsPerWindow()),
      ascii(operation),
      ascii(witness),
      ascii(limits.windowMillis()),
      ascii(limits.ttlMillis())
    };
    List<Object> result =
        await(
            () ->
                attempt.commands.evalsha(
                    sha, ScriptOutputType.MULTI, new byte[][] {ascii(key)}, arguments),
            attempt);
    return decode(result, limits.maximumCounter());
  }

  static long[] decode(List<Object> result, long maximumCounter) {
    if (result == null
        || result.size() != 3
        || !(result.get(0) instanceof byte[] code)
        || code.length > 32
        || !(result.get(1) instanceof Long first)
        || !(result.get(2) instanceof Long second)
        || first < 0
        || second < 0
        || first > maximumCounter
        || second > maximumCounter) return null;
    String outcome = new String(code, StandardCharsets.US_ASCII);
    return switch (outcome) {
      case "APPLIED", "OBSERVED" -> new long[] {first, second};
      case "UNAVAILABLE", "CLEANED_UNAVAILABLE", "ACCOUNTED_UNAVAILABLE" -> null;
      default -> null;
    };
  }

  private static void validate(
      AccountCredentialAbusePolicy policy,
      AccountCredentialAbuseService.Buckets buckets,
      Instant now) {
    Objects.requireNonNull(policy);
    Objects.requireNonNull(buckets);
    if (!policy.isEffectiveAt(now)) throw invalid();
    var source = SUBJECT.matcher(buckets.source().redisKey());
    var candidate = SUBJECT.matcher(buckets.candidate().redisKey());
    var pressure = PRESSURE.matcher(buckets.pressure());
    if (!source.matches()
        || !candidate.matches()
        || !pressure.matches()
        || !source.group(1).equals(policy.scope())
        || !candidate.group(1).equals(policy.scope())
        || !pressure.group(1).equals(policy.scope())
        || !source.group(2).equals("source")
        || !candidate.group(2).equals("candidate")
        || !source.group(3).equals(candidate.group(3))
        || !source.group(3).equals(pressure.group(2))
        || !source.group(5).equals(candidate.group(5))
        || !source.group(5).equals(pressure.group(3))) throw invalid();
    long window = Long.parseLong(source.group(5));
    if (!Long.toString(window).equals(source.group(5))
        || policy.expiryEpochMillis(window) != buckets.expiryEpochMillis()
        || now.toEpochMilli() >= buckets.expiryEpochMillis()) throw invalid();
    String witnessPrefix = "wsh-v2-" + source.group(3) + "-";
    for (var subject : List.of(buckets.source(), buckets.candidate())) {
      if (!subject.collisionWitness().matches(Pattern.quote(witnessPrefix) + "[0-9a-f]{64}"))
        throw invalid();
    }
  }

  // Redis 8.10.3 rejects this exact dispatcher OOM before running the command.
  private static final String DISPATCH_OOM =
      "OOM command not allowed when used memory > 'maxmemory'.";

  // Redis 8.10.3 scriptPrepareForRun returns this exact error before the Lua body runs.
  private static final String PRE_EVAL_OOM =
      "OOM allow-oom flag is not set on the script, can not run it when used memory > 'maxmemory'";

  private static <T> T await(Supplier<RedisFuture<T>> dispatch, Attempt attempt) throws Exception {
    return await(dispatch, attempt, false);
  }

  /** Preparation commands cannot change bucket state, even when their result is uncertain. */
  private static <T> T await(
      Supplier<RedisFuture<T>> dispatch, Attempt attempt, boolean nonMutating) throws Exception {
    // Defer command dispatch until this check; the async accessor is checked separately.
    attempt.remainingNanos();
    attempt.inFlight = !nonMutating;
    RedisFuture<T> future = dispatch.get();
    try {
      long waitNanos;
      TimeoutException expired = null;
      try {
        waitNanos = attempt.remainingNanos();
      } catch (TimeoutException deadline) {
        // Dispatch can complete before the caller gets to wait. Sample without blocking.
        waitNanos = 0;
        expired = deadline;
      }
      T result = future.get(waitNanos, TimeUnit.NANOSECONDS);
      // A returned reply is known even when completion wins the deadline race.
      attempt.inFlight = false;
      if (expired != null) throw expired;
      attempt.remainingNanos();
      return result;
    } catch (Exception failure) {
      if (nonMutating && failure instanceof TimeoutException && !hasCompletedReply(future)) {
        attempt.markPreparationTransportSuspect();
      }
      if (failure instanceof InterruptedException && hasCompletedReply(future)) {
        // Refuse this interrupted request, but a received reply settles its mutation outcome.
        attempt.inFlight = false;
        throw failure;
      }
      if (!nonMutating
          && failure instanceof ExecutionException completed
          && isPreExecutionRefusal(completed.getCause())) {
        // Deny this attempt; earlier known script effects are retained, with no refund or replay.
        attempt.inFlight = false;
        return null;
      }
      try {
        future.cancel(false);
      } catch (RuntimeException cancellationFailure) {
        // Cancellation cannot erase the original interruption or uncertain dispatch boundary.
      }
      throw failure;
    }
  }

  private static boolean hasCompletedReply(RedisFuture<?> future) {
    try {
      var completed = future.toCompletableFuture();
      return switch (completed.state()) {
        case SUCCESS -> true;
        case FAILED -> isPreExecutionRefusal(completed.exceptionNow());
        default -> false;
      };
    } catch (RuntimeException unavailable) {
      return false;
    }
  }

  private static boolean isPreExecutionRefusal(Throwable failure) {
    return failure instanceof RedisCommandExecutionException refusal
        && (refusal instanceof RedisNoScriptException
            || PRE_EVAL_OOM.equals(refusal.getMessage())
            || DISPATCH_OOM.equals(refusal.getMessage()));
  }

  private final class Attempt {
    private final long started = monotonicNanos.getAsLong();
    private final long budget;
    private boolean inFlight;
    private RedisAsyncCommands<byte[], byte[]> commands;

    private Attempt(long budget) {
      this.budget = budget;
    }

    private void markPreparationTransportSuspect() {
      // A preparation timeout cannot have changed bucket custody. Only
      // stores that own replacement can retire this suspect transport.
      // The fixed connection remains caller-owned and this request refuses.
      if (reopen != null) preparationTransportSuspect = true;
    }

    private long remainingNanos() throws TimeoutException, InterruptedException {
      if (Thread.currentThread().isInterrupted())
        throw new InterruptedException("Credential-abuse decision interrupted");
      long elapsed = monotonicNanos.getAsLong() - started;
      if (elapsed < 0 || elapsed >= budget)
        throw new TimeoutException("Credential-abuse decision expired");
      return budget - elapsed;
    }
  }

  private static byte[] ascii(long value) {
    return ascii(Long.toString(value));
  }

  private static byte[] ascii(String value) {
    return value.getBytes(StandardCharsets.US_ASCII);
  }

  private static String digest(String algorithm, byte[] source) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(source));
  }

  private static IllegalArgumentException invalid() {
    return new IllegalArgumentException("Credential-abuse store input is unavailable");
  }
}
