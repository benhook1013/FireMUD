package net.firedevops.firemud.gamesession;

import io.grpc.Context;
import io.grpc.Deadline;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Immutable monotonic cutoff for one Game Session admission or handoff operation. */
public final class OperationDeadline {
  public static final long MAX_MILLIS = 5_000L;
  private static final Duration MAX_DURATION = Duration.ofMillis(MAX_MILLIS);

  private final Deadline cutoff;

  private OperationDeadline(Deadline cutoff) {
    this.cutoff = cutoff;
  }

  public static OperationDeadline start(Clock wallClock, long expiresAtMillis) {
    return new OperationDeadline(Deadline.after(MAX_MILLIS, TimeUnit.MILLISECONDS))
        .withLimit(Context.current().getDeadline())
        .withWallLimit(wallClock, expiresAtMillis);
  }

  static OperationDeadline testing(Deadline.Ticker ticker) {
    return new OperationDeadline(Deadline.after(MAX_MILLIS, TimeUnit.MILLISECONDS, ticker));
  }

  public OperationDeadline withLimit(OperationDeadline other) {
    return withLimit(other.cutoff);
  }

  public OperationDeadline withLimit(Deadline other) {
    if (other == null || other == cutoff) {
      return this;
    }
    // Anchor before sampling the other clock. Time spent sampling can only shorten this child.
    var sampledAt = now();
    return earlier(
        sampledAt.offset(other.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS));
  }

  public OperationDeadline withWallLimit(Clock wallClock, long expiresAtMillis) {
    if (expiresAtMillis == Long.MAX_VALUE) {
      return this;
    }
    var sampledAt = now();
    Duration remaining =
        Duration.between(wallClock.instant(), Instant.ofEpochMilli(expiresAtMillis));
    if (remaining.isNegative() || remaining.isZero()) return earlier(sampledAt);
    if (remaining.compareTo(MAX_DURATION) >= 0) return this;
    return earlier(sampledAt.offset(remaining.toNanos(), TimeUnit.NANOSECONDS));
  }

  public boolean isExpired() {
    return cutoff.isExpired();
  }

  public long remainingNanos() {
    return cutoff.timeRemaining(TimeUnit.NANOSECONDS);
  }

  public Deadline toGrpcDeadline() {
    return cutoff;
  }

  public long toSqlStatementTimeout() {
    return wholeRemainingMillis();
  }

  /** Sample Redis TIME on the mutation connection, then convert only what still remains. */
  public long toRedisCutoff(LongSupplier redisTimeMillis) {
    long redisNow = Objects.requireNonNull(redisTimeMillis).getAsLong();
    return Math.addExact(redisNow, wholeRemainingMillis());
  }

  /** Converts a retained operation cutoff for an epoch-based protocol field. */
  public long toEpochCutoff(Clock wallClock) {
    long nowMillis = wallClock.millis();
    return Math.addExact(nowMillis, wholeRemainingMillis());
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
    return earliest == cutoff ? this : new OperationDeadline(earliest);
  }
}
