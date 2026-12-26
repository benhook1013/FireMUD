package net.firedevops.firemud.gamesession.repository;

import java.time.Clock;
import java.util.Objects;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionRuntimeStatusRepository.Source;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Snapshot;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;

/** Checks current ordinary World ownership without reissuing first-initialization evidence. */
final class CanonicalGameplayRegionExecutionCurrentness {
  private CanonicalGameplayRegionExecutionCurrentness() {}

  enum Phase {
    READ,
    STAGE,
    CLEANUP
  }

  /** Exact SQL/Redis/SQL observation, scoped by the current genuine installation. */
  record Ledger(
      Owner owner,
      Snapshot snapshot,
      PendingObservation pending,
      OperationDeadline grantDeadline,
      Clock grantClock) {
    Ledger {
      Objects.requireNonNull(owner);
      Objects.requireNonNull(snapshot);
      Objects.requireNonNull(pending);
      Objects.requireNonNull(grantDeadline);
      Objects.requireNonNull(grantClock);
      if (grantDeadline.isExpiredIncludingWallCutoff(grantClock)) throw mismatch();
      if (!owner.equals(snapshot.owner())) throw mismatch();
      Batch active = snapshot.active();
      if (active == null) {
        if (pending != PendingObservation.ABSENT) throw mismatch();
      } else if (active.cleared()
          || owner.executorFence() < active.originalFence()
          || (owner.executorFence() == active.originalFence())
              != active.originalTokenCorrelation().equals(owner.leaseTokenCorrelation())
          || (switch (active.state()) {
            case PREPARED -> pending == PendingObservation.APPLIED;
            case STAGED -> pending != PendingObservation.STAGED;
            case COMMITTED -> pending == PendingObservation.ABSENT;
          })) {
        throw mismatch();
      }
    }

    void requireLive() {
      if (grantDeadline.isExpiredIncludingWallCutoff(grantClock)) throw mismatch();
    }

    void requireSameActive(Batch expected) {
      requireLive();
      if (!expected.equals(snapshot.active())) throw mismatch();
    }

    void requireClear() {
      requireLive();
      if (snapshot.active() != null || pending != PendingObservation.ABSENT) throw mismatch();
    }

    void requireDispatch(Batch batch, RetainedMove move) {
      requireSameActive(batch);
      if (batch.state() != State.STAGED
          || !batch.matches(owner)
          || pending != PendingObservation.STAGED
          || move.root().applied()
          || !owner.matches(move.plan())
          || owner.executorFence() != move.plan().executorFence()
          || !batch.effectId().equals(move.root().effectId())
          || !batch.requestDigest().equals(move.root().requestDigest())
          || !batch.requestDigest().equals(move.plan().digest())) throw mismatch();
    }
  }

  private static IllegalStateException mismatch() {
    return new IllegalStateException("Exact canonical movement ledger unavailable");
  }

  static void requireSameAssignment(
      Source source, CanonicalRegionBootstrapAssignmentResolver.Assignment current) {
    if (source.runOwnedFixture()
        || current == null
        || current.runOwnedFixture()
        || !"ACTIVE".equals(current.lifecycleStatus())
        || !source.lifecycleRequest().equals(current.request())
        || !source.canonicalRegionId().equals(current.canonicalRegionId())
        || !source.regionId().equals(current.operationalRegionId())
        || source.lifecycleEpoch() != current.lifecycleEpoch()
        || source.lifecycleRowVersion() != current.lifecycleRowVersion()
        || !source.captureId().equals(current.captureId())
        || !source.graphSha256().equals(current.graphSha256())
        || !source.preparationInputDigest().equals(current.preparationInputDigest())) {
      throw new IllegalStateException(
          "Canonical execution requires current authored region evidence");
    }
  }
}
