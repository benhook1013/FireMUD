package net.firedevops.firemud.gamesession;

import io.grpc.Context;
import io.grpc.Deadline;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

/** Immutable monotonic cutoff for one Game Session admission or handoff operation. */
public final class OperationDeadline {
  public static final long MAX_MILLIS = 5_000L;

  /**
   * Cap for the one operation that completes a player's admission. It chains several owners, and
   * freshly started services need more than {@link #MAX_MILLIS} for it. Account's lease still ends
   * it earlier.
   */
  public static final long FINAL_ADMISSION_MAX_MILLIS = 8_000L;

  // No operation is longer, so a longer limit can never narrow one.
  private static final Duration LONGEST_DURATION = Duration.ofMillis(FINAL_ADMISSION_MAX_MILLIS);

  private final Deadline cutoff;
  private final Instant wallCutoff;

  private OperationDeadline(Deadline cutoff, Instant wallCutoff) {
    this.cutoff = cutoff;
    this.wallCutoff = wallCutoff;
  }

  /** Caps a borrowed deadline on the system ticker used by gRPC transport. */
  public static Deadline capGrpcDeadline(Deadline requested, long cap, TimeUnit unit) {
    long capNanos = unit.toNanos(cap);
    Deadline capDeadline = Deadline.after(capNanos, TimeUnit.NANOSECONDS);
    try {
      return capDeadline.minimum(requested);
    } catch (AssertionError differentTickers) {
      // The cap was anchored before sampling the foreign ticker. Sampling time can only
      // shorten the translated deadline; never compare absolute times across tickers.
      long remaining = Math.max(0, requested.timeRemaining(TimeUnit.NANOSECONDS));
      return capDeadline.offset(Math.min(capNanos, remaining) - capNanos, TimeUnit.NANOSECONDS);
    }
  }

  public static OperationDeadline start(Clock wallClock, long expiresAtMillis) {
    return start(MAX_MILLIS, wallClock, expiresAtMillis);
  }

  /** Only for completing one original admission; its nested operations keep their own caps. */
  public static OperationDeadline startFinalAdmission(Clock wallClock, long expiresAtMillis) {
    return start(FINAL_ADMISSION_MAX_MILLIS, wallClock, expiresAtMillis);
  }

  private static OperationDeadline start(long maxMillis, Clock wallClock, long expiresAtMillis) {
    return new OperationDeadline(Deadline.after(maxMillis, TimeUnit.MILLISECONDS), null)
        .withLimit(Context.current().getDeadline())
        .withWallLimit(wallClock, expiresAtMillis);
  }

  static OperationDeadline testing(Deadline.Ticker ticker) {
    return testing(ticker, MAX_MILLIS);
  }

  static OperationDeadline testing(Deadline.Ticker ticker, long maxMillis) {
    return new OperationDeadline(Deadline.after(maxMillis, TimeUnit.MILLISECONDS, ticker), null);
  }

  public OperationDeadline withLimit(OperationDeadline other) {
    return withLimit(other.cutoff).retainWallCutoff(other.wallCutoff);
  }

  public OperationDeadline withLimit(Deadline other) {
    if (other == null || other == cutoff) {
      return this;
    }
    try {
      return earlier(other);
    } catch (AssertionError differentTickers) {
      // gRPC refuses to compare deadlines from distinct tickers. Anchor before sampling
      // the other clock so time spent sampling can only shorten the translated child.
      var sampledAt = now();
      return earlier(
          sampledAt.offset(other.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS));
    }
  }

  public OperationDeadline withWallLimit(Clock wallClock, long expiresAtMillis) {
    if (expiresAtMillis == Long.MAX_VALUE) {
      return this;
    }
    return withWallLimit(wallClock, Instant.ofEpochMilli(expiresAtMillis));
  }

  public OperationDeadline withWallLimit(Clock wallClock, Instant expiresAt) {
    var sampledAt = now();
    Duration remaining = Duration.between(wallClock.instant(), expiresAt);
    return withElapsedLimit(sampledAt, remaining).retainWallCutoff(expiresAt);
  }

  /** Samples wall time once, conservatively anchoring only the wall-derived cutoff. */
  public WallProjection sampleWallProjection(Clock wallClock) {
    return sampleWallProjection(wallClock, Duration.ZERO);
  }

  /**
   * A transport may reserve headroom within a nondegenerate wall-derived bracket. This only insets
   * the early projection; the original operation cutoff and comparison edge are unchanged.
   */
  public WallProjection sampleWallProjection(Clock wallClock, Duration transportHeadroom) {
    if (transportHeadroom.isNegative()) {
      throw new IllegalArgumentException("Transport sampling headroom must be nonnegative");
    }
    var before = now();
    var instant = wallClock.instant();
    if (wallCutoff == null) return new WallProjection(instant, this, cutoff);
    var remaining = Duration.between(instant, wallCutoff);
    var conservative = withElapsedLimit(before, remaining);
    var comparison = withElapsedLimit(now(), remaining).cutoff;
    if (!transportHeadroom.isZero()
        && !remaining.isNegative()
        && conservative.cutoff.isBefore(comparison)) {
      // A near-cutoff transport still keeps at least half of its sampled wall budget.
      var halfRemaining = remaining.dividedBy(2);
      var inset =
          transportHeadroom.compareTo(halfRemaining) < 0 ? transportHeadroom : halfRemaining;
      conservative = withElapsedLimit(before, remaining.minus(inset));
    }
    return new WallProjection(instant, conservative, comparison);
  }

  /**
   * The later projection is for comparing a configured transport limit, never for admission. It
   * ignores sampling elapsed time when judging whether that limit is too loose.
   */
  public record WallProjection(
      Instant instant, OperationDeadline conservative, Deadline forTransportComparison) {}

  public OperationDeadline withElapsedLimit(Duration duration) {
    return withElapsedLimit(now(), duration);
  }

  private OperationDeadline withElapsedLimit(Deadline sampledAt, Duration duration) {
    if (duration.isNegative() || duration.isZero()) return earlier(sampledAt);
    if (duration.compareTo(LONGEST_DURATION) >= 0) return this;
    return earlier(sampledAt.offset(duration.toNanos(), TimeUnit.NANOSECONDS));
  }

  private OperationDeadline retainWallCutoff(Instant candidate) {
    if (candidate == null || (wallCutoff != null && !candidate.isBefore(wallCutoff))) {
      return this;
    }
    return new OperationDeadline(cutoff, candidate);
  }

  public boolean isExpired() {
    return cutoff.isExpired();
  }

  /** Evidence with a retained absolute expiry must also be current on its owning clock. */
  public boolean isExpiredIncludingWallCutoff(Clock wallClock) {
    return (wallCutoff != null && !wallClock.instant().isBefore(wallCutoff)) || isExpired();
  }

  public long remainingNanos() {
    return cutoff.timeRemaining(TimeUnit.NANOSECONDS);
  }

  public Deadline toGrpcDeadline() {
    return cutoff;
  }

  /** Narrows a transmitted deadline when absolute evidence has less time left. */
  public Deadline toGrpcDeadline(Clock wallClock) {
    return remainingAt(wallClock).toGrpcDeadline();
  }

  public long toSqlStatementTimeout() {
    return wholeRemainingMillis();
  }

  /** Sample Redis TIME, then project the remaining operation and evidence lifetime. */
  public long toRedisCutoff(Clock wallClock, LongSupplier redisTimeMillis) {
    return toRedisCutoffWithBudget(
        wallClock, ignored -> Objects.requireNonNull(redisTimeMillis).getAsLong());
  }

  /** Pass the same sampled cutoff to the waiter and the eventual Redis projection. */
  public long toRedisCutoffWithBudget(
      Clock wallClock, ToLongFunction<OperationDeadline> redisTimeMillis) {
    // Do not start a time sample if there is no longer enough budget to use it.
    OperationDeadline sampledBudget = remainingAt(wallClock);
    sampledBudget.wholeRemainingMillis();
    long redisNow = Objects.requireNonNull(redisTimeMillis).applyAsLong(sampledBudget);
    return Math.addExact(redisNow, sampledBudget.remainingAt(wallClock).wholeRemainingMillis());
  }

  private OperationDeadline remainingAt(Clock wallClock) {
    return wallCutoff == null ? this : withWallLimit(wallClock, wallCutoff);
  }

  /** Converts a retained operation cutoff for an epoch-based protocol field. */
  public long toEpochCutoff(Clock wallClock) {
    long nowMillis = wallClock.millis();
    long remaining = cutoff.timeRemaining(TimeUnit.MILLISECONDS);
    if (remaining <= 0) {
      throw new EpochCutoffUnavailable("No whole millisecond remains in the operation");
    }
    long projected = Math.addExact(nowMillis, remaining);
    if (wallCutoff != null && wallCutoff.isBefore(Instant.ofEpochMilli(projected))) {
      projected = wallCutoff.toEpochMilli();
    }
    if (projected <= nowMillis) {
      throw new EpochCutoffUnavailable("No whole millisecond remains before the wall cutoff");
    }
    return projected;
  }

  /** The current budget cannot express a future cutoff in an epoch-millisecond protocol field. */
  public static final class EpochCutoffUnavailable extends IllegalStateException {
    private EpochCutoffUnavailable(String message) {
      super(message);
    }
  }

  private long wholeRemainingMillis() {
    long remaining = cutoff.timeRemaining(TimeUnit.MILLISECONDS);
    if (remaining <= 0) {
      throw new IllegalStateException("No whole millisecond remains in the operation");
    }
    return remaining;
  }

  private Deadline now() {
    return cutoff.offset(-cutoff.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
  }

  private OperationDeadline earlier(Deadline deadline) {
    Deadline earliest = cutoff.minimum(deadline);
    return earliest == cutoff ? this : new OperationDeadline(earliest, wallCutoff);
  }
}
