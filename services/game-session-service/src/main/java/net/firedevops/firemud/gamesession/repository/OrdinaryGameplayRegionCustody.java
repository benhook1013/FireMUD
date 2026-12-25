package net.firedevops.firemud.gamesession.repository;

import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.FrozenTransferUnconfirmed;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process-scoped holder of this Game Session's private region grants. The first player's
 * installation creates the region owner; every later or returning player installs under that same
 * grant. Custody never creates a grant itself: a lost one is replaced only through the explicit
 * frozen transfer when a coordinator is supplied, and is refused otherwise.
 *
 * <p>It holds each region from its first installation until {@link #release} or {@link #close},
 * including while no player is present, because an idle lapse would need an owner transfer before
 * the next player could enter. Explicit composition only; no default registration exists.
 */
final class OrdinaryGameplayRegionCustody implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(OrdinaryGameplayRegionCustody.class);

  record Region(UUID tenantId, UUID gameInstanceId, UUID regionId) {
    Region {
      Objects.requireNonNull(tenantId, "tenantId");
      Objects.requireNonNull(gameInstanceId, "gameInstanceId");
      Objects.requireNonNull(regionId, "regionId");
    }

    static Region of(CanonicalGameplayBindingIdentity identity) {
      return new Region(identity.tenantId(), identity.gameInstanceId(), identity.regionId());
    }
  }

  /** Installation work is serialized by {@code lock}; readers and renewal use the volatiles. */
  private static final class Slot {
    private final ReentrantLock lock = new ReentrantLock(true);
    private final AtomicBoolean renewing = new AtomicBoolean();
    private volatile Installation installation;
    // The grant proved lost, compared by identity so a replacement grant is never marked.
    private volatile CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant lostGrant;
    private TransferCompletionUnconfirmed interrupted;
    private boolean released;

    private Optional<Installation> serving() {
      var current = installation;
      return current == null || current.grant == lostGrant
          ? Optional.empty()
          : Optional.of(current);
    }
  }

  private final CanonicalGameplayRegionLeaseOwner owner;
  private final CanonicalGameplayRegionOwnerTransferCoordinator transfers;
  private final Clock clock;
  private final ConcurrentMap<Region, Slot> slots = new ConcurrentHashMap<>();
  private final ScheduledExecutorService renewals;
  // The process admits few background operations and refuses the rest at once, so regions take
  // turns instead of losing the same race at every renewal.
  private final Semaphore renewalTurn = new Semaphore(1, true);
  private volatile boolean closed;

  /**
   * @param transfers the explicit owner-transfer protocol, or null to refuse a region whose grant
   *     this process no longer holds
   */
  OrdinaryGameplayRegionCustody(
      CanonicalGameplayRegionLeaseOwner owner,
      CanonicalGameplayRegionOwnerTransferCoordinator transfers,
      Clock clock) {
    this(owner, transfers, clock, owner.regionGrantRenewalInterval());
  }

  OrdinaryGameplayRegionCustody(
      CanonicalGameplayRegionLeaseOwner owner,
      CanonicalGameplayRegionOwnerTransferCoordinator transfers,
      Clock clock,
      Duration interval) {
    this.owner = Objects.requireNonNull(owner, "Region lease owner is required");
    this.transfers = transfers;
    this.clock = Objects.requireNonNull(clock, "Clock is required");
    renewals =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("ordinary-region-custody").factory());
    renewals.scheduleWithFixedDelay(
        this::renewHeldRegions, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
  }

  /**
   * Installs one provisional player under the region's current grant, creating the region owner for
   * the first player. The lease owner checks the exact World source, epoch and storage incarnation
   * on every call; the region key only selects which private grant to present.
   */
  Installation install(
      CanonicalGameplayBindingIdentity identity,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      long absoluteDeadlineMillis) {
    Objects.requireNonNull(transitionId, "transitionId");
    Objects.requireNonNull(worldRequest, "worldRequest");
    var region = Region.of(identity);
    if (closed) throw unavailable("closed");
    var slot = slots.computeIfAbsent(region, ignored -> new Slot());
    lockWithin(slot, absoluteDeadlineMillis);
    try {
      if (closed || slot.released) throw unavailable("closed");
      if (slot.interrupted != null) resumeInterrupted(slot, absoluteDeadlineMillis);
      var held = slot.installation;
      if (held == null) return establish(slot, transitionId, worldRequest, absoluteDeadlineMillis);
      try {
        var installed =
            owner.installForTransition(
                held, transitionId, worldRequest, null, absoluteDeadlineMillis);
        slot.installation = installed;
        return installed;
      } catch (RuntimeException refused) {
        // Only an actual negative read is loss. A live grant keeps its original refusal.
        if (!provedLost(slot, held, refused)) throw refused;
        if (transfers == null) {
          throw new IllegalStateException(
              CanonicalGameplayRegionLeaseOwner.TRANSFER_REQUIRED, refused);
        }
        return establish(slot, transitionId, worldRequest, absoluteDeadlineMillis);
      }
    } finally {
      slot.lock.unlock();
    }
  }

  /**
   * Holds the region without a player, so that work an earlier process left in it can be ended. A
   * region that this process does not hold is taken over through the explicit transfer, from the
   * committed admission that started the work. That refuses while the earlier grant still lives.
   */
  Installation recover(
      Region region,
      UUID committedTransitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      long absoluteDeadlineMillis) {
    Objects.requireNonNull(committedTransitionId, "committedTransitionId");
    Objects.requireNonNull(worldRequest, "worldRequest");
    if (closed || transfers == null) throw unavailable("closed");
    var slot = slots.computeIfAbsent(region, ignored -> new Slot());
    lockWithin(slot, absoluteDeadlineMillis);
    try {
      if (closed || slot.released) throw unavailable("closed");
      if (slot.interrupted != null) resumeInterrupted(slot, absoluteDeadlineMillis);
      var held = slot.installation;
      if (held != null) {
        if (owner.isRegionGrantLive(held)) return held;
        slot.lostGrant = held.grant;
      }
      return own(slot, committedTransitionId, worldRequest, absoluteDeadlineMillis);
    } finally {
      slot.lock.unlock();
    }
  }

  /**
   * The current installation for region-scoped work such as movement, or empty when this process
   * does not hold the region. Its consumer still proves the live grant for every operation.
   */
  Optional<Installation> serving(Region region) {
    if (closed) return Optional.empty();
    var slot = slots.get(Objects.requireNonNull(region, "region"));
    return slot == null ? Optional.empty() : slot.serving();
  }

  /** Stops holding a region. Its grant then lapses by itself; no live lease is deleted. */
  void release(Region region) {
    var slot = slots.get(Objects.requireNonNull(region, "region"));
    if (slot == null) return;
    slot.lock.lock();
    try {
      slot.released = true;
      slot.installation = null;
      slot.interrupted = null;
      slots.remove(region, slot);
    } finally {
      slot.lock.unlock();
    }
  }

  @Override
  public void close() {
    closed = true;
    renewals.shutdownNow();
    slots.clear();
  }

  private Installation establish(
      Slot slot,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      long absoluteDeadlineMillis) {
    var established = own(slot, transitionId, worldRequest, absoluteDeadlineMillis);
    if (established.evidence != null) return established;
    // A transfer pinned to a frozen original supplies region ownership without player evidence.
    // Bind this player under the resulting grant, which refuses unless it is still provisional.
    var installed =
        owner.installForTransition(
            established, transitionId, worldRequest, null, absoluteDeadlineMillis);
    slot.installation = installed;
    return installed;
  }

  private Installation own(
      Slot slot,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      long absoluteDeadlineMillis) {
    try {
      slot.installation =
          owner.installForTransition(
              null, transitionId, worldRequest, transfers, absoluteDeadlineMillis);
      return slot.installation;
    } catch (TransferCompletionUnconfirmed interrupted) {
      // The interrupted transfer privately holds the only grant that may finish it.
      slot.interrupted = interrupted;
      throw interrupted;
    }
  }

  private void resumeInterrupted(Slot slot, long absoluteDeadlineMillis) {
    var interrupted = slot.interrupted;
    try {
      slot.installation =
          interrupted instanceof FrozenTransferUnconfirmed
              ? owner.resumeFrozenTransfer(interrupted, absoluteDeadlineMillis)
              : owner.resumeCompletedTransfer(interrupted, absoluteDeadlineMillis);
      slot.interrupted = null;
    } catch (TransferCompletionUnconfirmed stillUnconfirmed) {
      slot.interrupted = stillUnconfirmed;
      if (owner.isRegionGrantLive(stillUnconfirmed)) throw stillUnconfirmed;
      // Its grant lapsed, so only a new explicit transfer can continue from the durable record.
      slot.interrupted = null;
      slot.installation = null;
    }
  }

  private boolean provedLost(Slot slot, Installation held, RuntimeException refused) {
    try {
      if (owner.isRegionGrantLive(held)) return false;
    } catch (RuntimeException unknown) {
      if (unknown != refused) refused.addSuppressed(unknown);
      return false;
    }
    slot.lostGrant = held.grant;
    return true;
  }

  private void lockWithin(Slot slot, long absoluteDeadlineMillis) {
    long waitMillis =
        Math.min(
            CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_OPERATION_MILLIS,
            absoluteDeadlineMillis - clock.millis());
    try {
      if (waitMillis <= 0 || !slot.lock.tryLock(waitMillis, TimeUnit.MILLISECONDS)) {
        throw unavailable("busy");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Ordinary region custody is interrupted", interrupted);
    }
  }

  /** Each region waits for its turn outside the scheduler. One owner read is itself bounded. */
  private void renewHeldRegions() {
    slots.forEach((region, slot) -> {
      if (slot.serving().isEmpty() || !slot.renewing.compareAndSet(false, true)) return;
      Thread.ofVirtual()
          .name("ordinary-region-renewal")
          .start(() -> {
            try {
              renewalTurn.acquireUninterruptibly();
              try {
                renew(slot);
              } finally {
                renewalTurn.release();
              }
            } finally {
              slot.renewing.set(false);
            }
          });
    });
  }

  private void renew(Slot slot) {
    var held = slot.serving().orElse(null);
    if (held == null || closed) return;
    try {
      owner.renewRegionGrant(held);
    } catch (RuntimeException failed) {
      if (provedLost(slot, held, failed)) {
        LOG.warn("Ordinary region grant was lost; the region needs an explicit owner transfer");
      } else {
        LOG.warn("Ordinary region grant renewal failed and will be retried", failed);
      }
    }
  }

  private static IllegalStateException unavailable(String reason) {
    return new IllegalStateException("Ordinary region custody is " + reason);
  }
}
