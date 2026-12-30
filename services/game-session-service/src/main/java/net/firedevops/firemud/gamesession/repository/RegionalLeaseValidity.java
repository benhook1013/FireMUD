package net.firedevops.firemud.gamesession.repository;

import java.util.concurrent.TimeUnit;

/** Conservative local duration of an integer-millisecond lease proof. */
final class RegionalLeaseValidity {
  private RegionalLeaseValidity() {}

  static long conservativeNanos(long remainingMillis) {
    // Match the canonical owner's one-millisecond inset for Redis PTTL rounding.
    if (remainingMillis <= 1) return 0;
    return TimeUnit.MILLISECONDS.toNanos(remainingMillis - 1);
  }
}
