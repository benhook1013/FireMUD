package net.firedevops.firemud.gamesession.repository;

import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.CommandActor;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;

/** Executes a frozen MOVE for an admitted actor on the current region executor. */
final class CanonicalMovementExecutor {
  private final CanonicalMovementRootRepository roots;

  CanonicalMovementExecutor(CanonicalMovementRootRepository roots) {
    this.roots = Objects.requireNonNull(roots, "roots");
  }

  WorldReceipt executeAdmitted(
      MovementBinding binding,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      String commandId,
      Function<CommandActor, CanonicalMovementPlan> planner,
      World world) {
    var identity = binding.identity();
    var command =
        new CommandActor(
            identity.tenantId(),
            identity.gameInstanceId(),
            commandId,
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId());
    var plan = resolvePlan(command, () -> planner.apply(command));
    if (!identity.regionId().equals(plan.regionId())
        || !identity.regionEpoch().equals(BigInteger.valueOf(plan.regionEpoch()))) {
      throw new IllegalStateException("Movement plan differs from the admitted region");
    }
    binding.requirePlacementRequest();
    if (installation.status.executorFence().compareTo(BigInteger.valueOf(plan.executorFence()))
        > 0) {
      return recoverPriorFence(plan, installation, world);
    }
    return executePlan(plan, world, () -> installation.requireMovementExecutor(plan));
  }

  /**
   * A successor may settle an exact World receipt while preserving the original effect identity.
   */
  WorldReceipt recoverPriorFence(
      CanonicalMovementPlan original,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      World world) {
    long currentFence = installation.requireMovementReceiptRecovery(original);
    var root =
        roots
            .readRetained(original)
            .orElseThrow(() -> new IllegalStateException("Prior movement root unavailable"));
    var receipt =
        world
            .readReceipt(new RetainedMove(original, root))
            .orElseThrow(() -> new IllegalStateException("Prior movement requires reconciliation"));
    installation.requireMovementReceiptRecovery(original);
    if (!roots.completeUnderFence(original, receipt, currentFence)) {
      throw new IllegalStateException("Exact World movement receipt did not complete its root");
    }
    return receipt;
  }

  WorldReceipt execute(CommandActor command, Supplier<CanonicalMovementPlan> planner, World world) {
    return executePlan(resolvePlan(command, planner), world, () -> {});
  }

  private CanonicalMovementPlan resolvePlan(
      CommandActor command, Supplier<CanonicalMovementPlan> planner) {
    var plan = roots.readRetained(command).map(RetainedMove::plan).orElseGet(planner);
    if (!command.equals(CommandActor.of(plan))) {
      throw new IllegalArgumentException("Movement plan differs from the admitted command actor");
    }
    return plan;
  }

  private WorldReceipt executePlan(
      CanonicalMovementPlan plan, World world, Runnable requireCurrentExecutor) {
    requireCurrentExecutor.run();
    var root =
        roots
            .reserve(plan)
            .orElseThrow(() -> new IllegalStateException("Current movement authority unavailable"));
    var move = new RetainedMove(plan, root);
    var receipt =
        world
            .readReceipt(move)
            .orElseGet(
                () -> {
                  roots.requirePendingDispatch(move);
                  requireCurrentExecutor.run();
                  return world.commit(move);
                });
    requireCurrentExecutor.run();
    if (!roots.complete(plan, receipt)) {
      throw new IllegalStateException("Exact World movement receipt did not complete its root");
    }
    return receipt;
  }

  /** The authenticated continuation must verify the actor barrier and live executor at dispatch. */
  interface World {
    Optional<WorldReceipt> readReceipt(RetainedMove move);

    WorldReceipt commit(RetainedMove move);
  }
}
