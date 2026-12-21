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
    return executePlan(plan, world, () -> installation.requireMovementExecutor(plan));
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
                  requireCurrentExecutor.run();
                  return commitUnapplied(move, world);
                });
    requireCurrentExecutor.run();
    if (!roots.complete(plan, receipt)) {
      throw new IllegalStateException("Exact World movement receipt did not complete its root");
    }
    return receipt;
  }

  private static WorldReceipt commitUnapplied(RetainedMove move, World world) {
    if (move.root().applied()) {
      throw new IllegalStateException("World receipt unavailable for applied movement");
    }
    return world.commit(move);
  }

  /** The authenticated continuation must verify the actor barrier and live executor at dispatch. */
  interface World {
    Optional<WorldReceipt> readReceipt(RetainedMove move);

    WorldReceipt commit(RetainedMove move);
  }
}
