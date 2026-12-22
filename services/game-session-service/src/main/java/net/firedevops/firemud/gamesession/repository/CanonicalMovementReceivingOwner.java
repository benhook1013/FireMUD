package net.firedevops.firemud.gamesession.repository;

import java.math.BigInteger;
import java.util.Objects;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.Selector;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;

/** Receives a durable MOVE under the confirmed player binding and current tick authority. */
final class CanonicalMovementReceivingOwner {
  private final String workloadNamespace;
  private final CanonicalGameplayOriginalNewFinalAdmissionReadRepository admissions;
  private final CanonicalMovementExecutor executor;
  private final GameLogicClient planner;
  private final CanonicalWorldMovementClient world;

  CanonicalMovementReceivingOwner(
      String workloadNamespace,
      CanonicalGameplayOriginalNewFinalAdmissionReadRepository admissions,
      CanonicalMovementExecutor executor,
      GameLogicClient planner,
      CanonicalWorldMovementClient world) {
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException("Canonical Game Session workload namespace required");
    }
    this.workloadNamespace = workloadNamespace;
    this.admissions = Objects.requireNonNull(admissions, "admissions");
    this.executor = Objects.requireNonNull(executor, "executor");
    this.planner = Objects.requireNonNull(planner, "planner");
    this.world = Objects.requireNonNull(world, "world");
  }

  WorldReceipt execute(
      Selector selector,
      String confirmedSessionSha256,
      AdmittedMove command,
      Installation installation) {
    Objects.requireNonNull(command, "command");
    Objects.requireNonNull(installation, "installation");
    var binding =
        admissions.readMovementBinding(selector, workloadNamespace, confirmedSessionSha256);
    if (!command.identity().equals(binding.identity())
        || !installation.status.executorFence().equals(BigInteger.valueOf(command.tickFence()))) {
      throw new IllegalStateException("Durable MOVE differs from the confirmed binding or tick");
    }
    // Another actor can use the same region installation. Its original placement is retained
    // separately. If these are the same transition, both owners must agree on the exact selector.
    if (selector.bindingDecisionId().equals(installation.transitionId)
        && !binding.requirePlacementRequest().equals(installation.worldRequest)) {
      throw new IllegalStateException("Durable MOVE placement differs from the region installation");
    }
    return executor.executeAdmitted(
        binding,
        installation,
        command.commandId(),
        command.direction(),
        workloadNamespace,
        planner,
        world);
  }

  /** Exact normalized command and binding carried by the authorized tick caller. */
  record AdmittedMove(
      CanonicalGameplayBindingIdentity identity, String commandId, String direction, long tickFence) {
    AdmittedMove {
      Objects.requireNonNull(identity, "identity");
      if (commandId == null || !commandId.matches("[A-Za-z0-9_-]{1,64}")) {
        throw new IllegalArgumentException("Invalid durable MOVE command ID");
      }
      if (direction == null
          || direction.isBlank()
          || direction.length() > 32
          || !direction.equals(direction.strip())
          || tickFence <= 0) {
        throw new IllegalArgumentException("Durable MOVE requires an exact direction and tick fence");
      }
    }
  }
}
