package net.firedevops.firemud.gamesession.repository;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Owner;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;

/**
 * Unregistered current-region reconciliation. No player admission, planning, or World dispatch can
 * be obtained from this entry point, even if the original player session has expired.
 */
final class CanonicalMovementReceiptRecoveryOwner {
  private final CanonicalMovementBatchRepository batches;
  private final CanonicalWorldMovementClient world;
  private final Consumer<UUID> ended;

  /**
   * @param ended told the batch ID once a batch is durably over, so that the process's movement
   *     owner stops remembering it
   */
  CanonicalMovementReceiptRecoveryOwner(
      CanonicalMovementBatchRepository batches,
      CanonicalWorldMovementClient world,
      Consumer<UUID> ended) {
    this.batches = Objects.requireNonNull(batches);
    this.world = Objects.requireNonNull(world);
    this.ended = Objects.requireNonNull(ended);
  }

  /**
   * Ends the region's active batch when this process cannot know whether its move happened: an
   * earlier process prepared or sent it, or a send had no answer. World decides, and its answer
   * lasts. Returns the receipt of a move that happened, or empty for one that never will.
   */
  Optional<WorldReceipt> recoverCurrent(Installation installation, OperationDeadline deadline) {
    return recover(null, installation, deadline);
  }

  /** The same for one batch only. It refuses when the region's active batch is another one. */
  Optional<WorldReceipt> recoverSelected(
      UUID batchId, Installation installation, OperationDeadline deadline) {
    return recover(Objects.requireNonNull(batchId), installation, deadline);
  }

  private Optional<WorldReceipt> recover(
      UUID selected, Installation installation, OperationDeadline deadline) {
    Objects.requireNonNull(installation);
    Objects.requireNonNull(deadline);
    var observed = installation.observeMovementLedger(batches, Phase.READ, deadline);
    var owner = observed.owner();
    var batch = observed.snapshot().active();
    if (batch == null || batch.cleared()) throw unavailable();
    if (selected != null && !selected.equals(batch.batchId())) throw unavailable();
    var move =
        installation.withMovementBudget(
            deadline, budget -> batches.forBudget(budget).readRecoveryRoot(owner, batch));
    if (!owner.matches(move.plan())
        || move.plan().executorFence() != batch.originalFence()
        || !batch.effectId().equals(move.root().effectId())
        || !batch.requestDigest().equals(move.root().requestDigest())
        || !batch.requestDigest().equals(move.plan().digest())
        || (batch.state() == State.COMMITTED) != move.root().settled()) throw unavailable();
    requireLive(deadline);
    if (move.root().abandoned()) {
      clear(installation, deadline, owner, batch);
      return Optional.empty();
    }
    if (batch.state() == State.PREPARED && observed.pending() == PendingObservation.ABSENT) {
      // Cleanup needs the marker that the earlier process never wrote. It permits no send.
      var staged = installation.observeMovementLedger(batches, Phase.STAGE, batch, deadline);
      staged.requireSameActive(batch);
      if (!owner.equals(staged.owner())) throw unavailable();
    }
    // The concrete client pins the World peer and validates the immutable answer.
    // An unresolved or ambiguous dispatch is never sent again from historical custody.
    var receipt = world.settle(move, deadline);
    if (receipt.isPresent()
        ? !move.root().effectId().equals(receipt.get().effectId())
            || !batch.requestDigest().equals(receipt.get().requestDigest())
            || receipt.get().roomId() != move.plan().toRoomId()
            || receipt.get().locationVersion() != move.plan().fromLocationVersion() + 1
        : batch.state() == State.COMMITTED) throw unavailable();
    requireLive(deadline);
    var current = installation.observeMovementLedger(batches, Phase.READ, deadline);
    if (!owner.equals(current.owner())) throw unavailable();
    current.requireSameActive(batch);
    var committed =
        installation.withMovementBudget(
            deadline,
            budget -> {
              var bounded = batches.forBudget(budget);
              return receipt.isPresent()
                  ? bounded.commit(owner, batch, move.plan(), receipt.get())
                  : bounded.abandon(owner, batch, move.plan());
            });
    clear(installation, deadline, owner, committed);
    return receipt;
  }

  private void clear(
      Installation installation, OperationDeadline deadline, Owner owner, Batch committed) {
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
    ended.accept(committed.batchId());
  }

  private static void requireLive(OperationDeadline deadline) {
    if (deadline.isExpired()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact retained World movement receipt unavailable");
  }
}
