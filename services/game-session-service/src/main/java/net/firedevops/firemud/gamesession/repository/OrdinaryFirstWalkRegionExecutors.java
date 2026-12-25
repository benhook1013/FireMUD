package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import java.util.function.BiFunction;
import net.firedevops.firemud.common.world.FirstWalkInstanceSourceCodec.Identity;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;

/**
 * Holds the one region executor of an ordinary {@code playable-dev} Game Session. Login calls
 * {@link #start} right after a region installation's first FINAL and {@link #stop} before it lets
 * that installation's lease go. Shutting the service down stops the executor as well.
 */
final class OrdinaryFirstWalkRegionExecutors implements AutoCloseable {
  /** World's current registration of the open target; refuses when there is none. */
  @FunctionalInterface
  interface Registration {
    Identity requireServing(CanonicalPlayableTarget target);
  }

  /** Proves the issuer OPEN for one registration, or refuses. */
  @FunctionalInterface
  interface Issuer {
    void requireOpen(Identity registration);
  }

  private final Registration registration;
  private final Issuer issuer;
  private final BiFunction<Installation, Runnable, OrdinaryFirstWalkRegionExecutor> executors;
  private OrdinaryFirstWalkRegionExecutor current;
  private boolean closed;

  OrdinaryFirstWalkRegionExecutors(
      Registration registration,
      Issuer issuer,
      BiFunction<Installation, Runnable, OrdinaryFirstWalkRegionExecutor> executors) {
    this.registration = Objects.requireNonNull(registration);
    this.issuer = Objects.requireNonNull(issuer);
    this.executors = Objects.requireNonNull(executors);
  }

  /**
   * Starts execution for this exact installation. It refuses while another executor runs, before
   * the target is registered and its issuer OPEN, and before the installation is committed.
   */
  synchronized void start(Installation installation, CanonicalPlayableTarget target) {
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(target, "target");
    if (closed) throw new IllegalStateException("First-walk region execution is shut down");
    if (running()) throw new IllegalStateException("A first-walk region is already executing");
    issuer.requireOpen(registration.requireServing(target));
    stop();
    if (current != null) {
      throw new IllegalStateException("The last first-walk region executor is still stopping");
    }
    var next = executors.apply(installation, () -> registration.requireServing(target));
    try {
      next.start();
    } catch (RuntimeException | Error refused) {
      next.close();
      throw refused;
    }
    current = next;
  }

  /** False as soon as the executor stopped by itself: its lease or registration is gone. */
  synchronized boolean running() {
    return current != null && current.running();
  }

  /** Waits for the current bounded operation, and keeps an executor that did not finish in time. */
  synchronized void stop() {
    if (current == null) return;
    current.close();
    if (!current.running()) current = null;
  }

  @Override
  public synchronized void close() {
    closed = true;
    stop();
  }
}
