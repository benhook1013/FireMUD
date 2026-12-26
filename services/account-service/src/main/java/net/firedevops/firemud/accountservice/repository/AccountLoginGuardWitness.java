package net.firedevops.firemud.accountservice.repository;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * How long this process has itself seen each committed LOGIN guard, on its monotonic clock. The
 * database clock can be changed or restored, so it cannot prove alone that a token has run out. A
 * restart of Account or PostgreSQL, or a dropped entry, only starts the wait again.
 */
final class AccountLoginGuardWitness {
  private static final long IDLE_NANOS = TimeUnit.HOURS.toNanos(1);

  private final long guardNanos;
  private final int capacity;
  private final LongSupplier ticker;
  // Access order keeps the guard that nobody has asked about for longest first.
  private final Map<UUID, Seen> guards = new LinkedHashMap<>(16, 0.75f, true);
  private String databaseIncarnation;

  AccountLoginGuardWitness(long guardSeconds, int capacity, LongSupplier ticker) {
    this.guardNanos = TimeUnit.SECONDS.toNanos(guardSeconds);
    this.capacity = capacity;
    this.ticker = ticker;
  }

  /** Whether this process has seen the same guard for the whole window. Starts nothing. */
  synchronized boolean windowElapsed(Guard guard, String incarnation) {
    if (!incarnation.equals(databaseIncarnation)) {
      forgetAll();
      return false;
    }
    Seen seen = guards.get(guard.requestId());
    if (seen == null || !seen.guard.equals(guard)) return false;
    seen.lastAskedAt = ticker.getAsLong();
    return seen.lastAskedAt - seen.firstReadAt >= guardNanos;
  }

  /** Starts the wait. Call only after the transaction that read the committed guard committed. */
  synchronized void start(Guard guard, String incarnation) {
    if (!incarnation.equals(databaseIncarnation)) {
      forgetAll();
      databaseIncarnation = incarnation;
    }
    long now = ticker.getAsLong();
    Seen seen = guards.get(guard.requestId());
    if (seen != null && seen.guard.equals(guard)) return;
    if (seen == null && guards.size() >= capacity) {
      var idle = guards.entrySet().iterator();
      // Dropping a guard that is still being retried would let new ones starve it forever.
      if (now - idle.next().getValue().lastAskedAt < IDLE_NANOS) return;
      idle.remove();
    }
    guards.put(guard.requestId(), new Seen(guard, now));
  }

  synchronized void forget(UUID requestId) {
    guards.remove(requestId);
  }

  synchronized void forgetAll() {
    guards.clear();
    databaseIncarnation = null;
  }

  /**
   * One exact observation. A restored database may hold the same guard observed at another time.
   */
  record Guard(UUID requestId, UUID operationId, String digest, String observedAt) {}

  private static final class Seen {
    private final Guard guard;
    private final long firstReadAt;
    private long lastAskedAt;

    private Seen(Guard guard, long now) {
      this.guard = guard;
      firstReadAt = now;
      lastAskedAt = now;
    }
  }
}
