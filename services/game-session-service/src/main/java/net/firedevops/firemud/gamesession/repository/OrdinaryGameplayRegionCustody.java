package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.FrozenTransferUnconfirmed;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.TransferCompletionUnconfirmed;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;

/** Serializes PLAY for one region. Only the scheduler keeps admitted regions alive. */
final class OrdinaryGameplayRegionCustody implements AutoCloseable {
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

  /** Installation work is serialized by {@code lock}; readers use the volatiles. */
  private static final class Slot {
    private final ReentrantLock lock = new ReentrantLock(true);
    private volatile CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant handedOff;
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
  private volatile boolean closed;

  /**
   * @param transfers the explicit owner-transfer protocol, or null to refuse a region whose grant
   *     this process no longer holds
   */
  OrdinaryGameplayRegionCustody(
      CanonicalGameplayRegionLeaseOwner owner,
      CanonicalGameplayRegionOwnerTransferCoordinator transfers,
      Clock clock) {
    this.owner = Objects.requireNonNull(owner, "Region lease owner is required");
    this.transfers = transfers;
    this.clock = Objects.requireNonNull(clock, "Clock is required");
  }

  /** Check a prior owner's region before creating any new issuer or Account obligation. */
  void awaitRestart(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long epoch,
      Deadline playDeadline) {
    if (closed) throw unavailable("closed");
    var region = new Region(source.tenantId(), source.gameInstanceId(), source.regionId());
    var slot = slots.get(region);
    if (slot != null) {
      var held = slot.installation;
      // A provisional installation is still under PLAY's control until FINAL hands it off.
      if (held != null) {
        if (slot.handedOff != held.grant && slot.lostGrant != held.grant) return;
        owner.awaitRestart(source, epoch, playDeadline, held.grant);
        return;
      }
    }
    owner.awaitRestart(source, epoch, playDeadline, null);
  }

  Installation installForPlay(
      CanonicalGameplayBindingIdentity identity,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      long leaseExpiry,
      Deadline playDeadline) {
    long now = clock.millis();
    long remaining = playDeadline.timeRemaining(TimeUnit.MILLISECONDS);
    if (remaining <= 0 || leaseExpiry <= now)
      throw new OrdinaryGameplayAdmissionOwner.RegionStartingException();
    return install(
        identity, transitionId, worldRequest, Math.min(leaseExpiry, Math.addExact(now, remaining)));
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
    var limit = OperationDeadline.start(clock, absoluteDeadlineMillis);
    lockWithin(slot, absoluteDeadlineMillis);
    try {
      if (closed || slot.released) throw unavailable("closed");
      if (slot.interrupted != null) resumeInterrupted(slot, absoluteDeadlineMillis);
      var held = slot.installation;
      if (held != null && owner.scheduler() != null) {
        // A first PLAY can still be between provisional installation and FINAL.
        // Once handed off, never reuse a stale installation, even on this server.
        boolean active =
            CanonicalGameplayRegionLeaseOwner.schedulerRead(
                clock, limit, () -> owner.scheduler().isActive(held.grant));
        if (active) {
          slot.handedOff = held.grant;
          slot.lostGrant = null;
        } else if (slot.handedOff == held.grant) {
          // The scheduler may still be settling this exact grant. Only a negative Redis read
          // permits a new transfer. A pending or unconfirmed handoff retains the installation.
          if (owner.isRegionGrantLive(held, absoluteDeadlineMillis))
            throw new OrdinaryGameplayAdmissionOwner.RegionStartingException();
          slot.lostGrant = held.grant;
          return establish(slot, transitionId, worldRequest, absoluteDeadlineMillis);
        }
      }
      if (held == null) return establish(slot, transitionId, worldRequest, absoluteDeadlineMillis);
      try {
        var installed =
            owner.installForTransition(
                held, transitionId, worldRequest, null, absoluteDeadlineMillis);
        slot.installation = installed;
        return installed;
      } catch (RuntimeException refused) {
        // Only an actual negative read is loss. A live grant keeps its original refusal.
        if (!provedLost(slot, held, refused, absoluteDeadlineMillis)) throw refused;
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

  /** The latest PLAY installation. It cannot establish authority to run a regional tick. */
  Optional<Installation> serving(Region region) {
    if (closed) return Optional.empty();
    var slot = slots.get(Objects.requireNonNull(region, "region"));
    return slot == null ? Optional.empty() : slot.serving();
  }

  /** Called only after FINAL. Two concurrent admissions can reference the same grant. */
  void admitted(Installation installed) {
    var source = installed.source;
    var region = new Region(source.tenantId(), source.gameInstanceId(), source.regionId());
    report(region, installed, true);
  }

  /** A direct grant handoff always requires the exact installation's grant. */
  void handoff(Region region, Installation installed) {
    report(region, installed, false);
  }

  private void report(Region region, Installation installed, boolean verifiedFinal) {
    var slot = slots.get(region);
    if (closed || slot == null) throw unavailable("closed");
    long deadline = clock.millis() + 1000;
    var limit = OperationDeadline.start(clock, deadline);
    lockWithin(slot, deadline);
    try {
      var serving = slot.installation;
      if (closed || slot.released || serving == null) throw unavailable("replaced");
      if (serving.grant != installed.grant) {
        if (!verifiedFinal || slot.interrupted != null || slot.lostGrant == serving.grant)
          throw unavailable("replaced");
        requireActiveSuccessor(installed, serving, limit);
        return;
      }
      var scheduler = Objects.requireNonNull(owner.scheduler());
      if (slot.handedOff == serving.grant) return;
      if (slot.lostGrant != serving.grant) {
        try {
          // The grant pins its recipient before the read, so a handoff that finishes late is
          // still this exact handoff, and the next PLAY finds it.
          CanonicalGameplayRegionLeaseOwner.schedulerRead(
              clock,
              limit,
              () -> {
                if (!scheduler.isActive(serving.grant)) serving.grant.handoffTo(scheduler);
                return true;
              });
          slot.handedOff = serving.grant;
          return;
        } catch (RuntimeException refused) {
          if (!provedLost(slot, serving, refused, deadline)) throw refused;
        }
      }
      // FINAL already belongs to this player. As on restart, only discovery may acquire
      // a fresh grant. RegionalPlay still requires an active owner in the original epoch.
      scheduler.requestTransfer(serving.source, serving.status.regionEpoch());
    } finally {
      slot.lock.unlock();
    }
  }

  /**
   * A verified FINAL can outlive its first grant. If the scheduler already owns the replacement,
   * the notification has no handoff left to perform. RegionalPlay still opens the original binding
   * against the active owner in its original epoch.
   */
  private void requireActiveSuccessor(
      Installation original, Installation successor, OperationDeadline limit) {
    if (successor.status.regionEpoch() != original.status.regionEpoch()
        || successor.status.executorFence().compareTo(original.status.executorFence()) <= 0
        || !CanonicalGameplayRegionRuntimeStatusRepository.sameRegionSource(
            original.source, successor.source)
        || !original.incarnation.equals(successor.incarnation)
        || owner.isRegionGrantLive(original, limit.toEpochCutoff(clock))
        || !CanonicalGameplayRegionLeaseOwner.schedulerRead(
            clock, limit, () -> owner.scheduler().isActive(successor.grant))
        || closed) throw unavailable("replaced");
  }

  /** Drops only PLAY's reference. Scheduler lease lifetime is independent. */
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
    slots.clear();
  }

  private Installation establish(
      Slot slot,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      long absoluteDeadlineMillis) {
    final Installation established;
    try {
      established =
          owner.installForTransition(
              null, transitionId, worldRequest, transfers, absoluteDeadlineMillis);
    } catch (TransferCompletionUnconfirmed interrupted) {
      // The interrupted transfer privately holds the only grant that may finish it.
      slot.interrupted = interrupted;
      throw interrupted;
    }
    slot.installation = established;
    if (established.evidence != null) return established;
    // A transfer pinned to a frozen original supplies region ownership without player evidence.
    // Bind this player under the resulting grant, which refuses unless it is still provisional.
    var installed =
        owner.installForTransition(
            established, transitionId, worldRequest, null, absoluteDeadlineMillis);
    slot.installation = installed;
    return installed;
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
      if (owner.isRegionGrantLive(stillUnconfirmed, absoluteDeadlineMillis)) throw stillUnconfirmed;
      // Its grant lapsed, so only a new explicit transfer can continue from the durable record.
      slot.interrupted = null;
      slot.installation = null;
    }
  }

  private boolean provedLost(
      Slot slot, Installation held, RuntimeException refused, long absoluteDeadlineMillis) {
    try {
      if (owner.isRegionGrantLive(held, absoluteDeadlineMillis)) return false;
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

  private static IllegalStateException unavailable(String reason) {
    return new IllegalStateException("Ordinary region custody is " + reason);
  }
}
