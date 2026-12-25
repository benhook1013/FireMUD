package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;

/**
 * Unregistered current-region reconciliation. No player admission, planning, or World dispatch can
 * be obtained from this entry point, even if the original player session has expired.
 */
final class CanonicalMovementReceiptRecoveryOwner {
  private final CanonicalMovementBatchRepository batches;
  private final CanonicalWorldMovementClient world;

  CanonicalMovementReceiptRecoveryOwner(
      CanonicalMovementBatchRepository batches, CanonicalWorldMovementClient world) {
    this.batches = Objects.requireNonNull(batches);
    this.world = Objects.requireNonNull(world);
  }

  /** Settles only the current region's exact uncleared, possibly dispatched batch. */
  WorldReceipt recoverCurrent(Installation installation, OperationDeadline deadline) {
    Objects.requireNonNull(installation);
    Objects.requireNonNull(deadline);
    var observed = installation.observeMovementLedger(batches, Phase.READ, deadline);
    var owner = observed.owner();
    var batch = observed.snapshot().active();
    if (batch == null || batch.cleared() || batch.state() == State.PREPARED) throw unavailable();
    var move =
        installation.withMovementBudget(
            deadline, budget -> batches.forBudget(budget).readRecoveryRoot(owner, batch));
    if (!owner.matches(move.plan())
        || move.plan().executorFence() != batch.originalFence()
        || !batch.effectId().equals(move.root().effectId())
        || !batch.requestDigest().equals(move.root().requestDigest())
        || !batch.requestDigest().equals(move.plan().digest())
        || (batch.state() == State.COMMITTED) != move.root().applied()) throw unavailable();
    requireLive(deadline);
    // The concrete client pins the World peer and validates the immutable receipt wire fields.
    // An unresolved or ambiguous dispatch is never sent again from historical custody.
    var receipt =
        world
            .readReceipt(move, deadline)
            .orElseThrow(CanonicalMovementReceiptRecoveryOwner::unavailable);
    if (!batch.effectId().equals(receipt.effectId())
        || !batch.requestDigest().equals(receipt.requestDigest())
        || receipt.roomId() != move.plan().toRoomId()
        || receipt.locationVersion() != move.plan().fromLocationVersion() + 1) throw unavailable();
    requireLive(deadline);
    var current = installation.observeMovementLedger(batches, Phase.READ, deadline);
    if (!owner.equals(current.owner())) throw unavailable();
    current.requireSameActive(batch);
    var committed =
        installation.withMovementBudget(
            deadline,
            budget -> batches.forBudget(budget).commit(owner, batch, move.plan(), receipt));
    var cleaned = installation.observeMovementLedger(batches, Phase.CLEANUP, committed, deadline);
    cleaned.requireSameActive(committed);
    if (!owner.equals(cleaned.owner()) || cleaned.pending() != PendingObservation.APPLIED) {
      throw unavailable();
    }
    installation.withMovementBudget(
        deadline,
        budget -> {
          batches.forBudget(budget).markCleared(owner, committed);
          return null;
        });
    return receipt;
  }

  private static void requireLive(OperationDeadline deadline) {
    if (deadline.isExpired()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact retained World movement receipt unavailable");
  }
}
