package net.firedevops.firemud.gamesession.repository;

import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.command.text.TextCommand;
import net.firedevops.firemud.gamesession.command.text.TextCommandParser;
import net.firedevops.firemud.gamesession.command.text.TextCommandType;
import net.firedevops.firemud.gamesession.entity.GameplayCommand;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseOwner.Installation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.CommandRef;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.CommandActor;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;

/** Receives a durable MOVE under the confirmed player binding and current tick authority. */
final class CanonicalMovementReceivingOwner {
  private final String workloadNamespace;
  private final CanonicalGameplayOriginalNewFinalAdmissionReadRepository admissions;
  private final CanonicalMovementExecutor executor;
  private final GameLogicClient planner;
  private final CanonicalWorldMovementClient world;
  private final ConcurrentHashMap<DispatchIdentity, Installation> activeDispatches =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<DispatchIdentity, OrdinaryDispatch> ordinaryDispatches =
      new ConcurrentHashMap<>();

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

  /** Executes only the persisted command and locator supplied by the canonical tick owner. */
  WorldReceipt executeDurable(
      GameplayCommand command, TextCommand parsed, long tickFence, Installation installation) {
    if (!"PLAYER".equals(command.getSourceType())
        || parsed.type() != TextCommandType.MOVE
        || parsed.args().size() != 1
        || !parsed.rawLine().equals(command.getCommandText())) {
      throw new IllegalStateException("Expected the exact durable player MOVE");
    }
    var direction =
        parsed
            .directionalPayload()
            .filter(payload -> parsed.args().getFirst().equals(payload.direction()))
            .orElseThrow(() -> new IllegalStateException("Durable MOVE direction is unavailable"))
            .direction();
    var transitionId = command.getOriginalMoveTransitionId();
    var binding =
        admissions.readMovementBinding(
            transitionId, workloadNamespace, command.getOriginalMoveFinalSessionSha256());
    var identity = binding.identity();
    if (!identity.accountId().equals(command.getAccountUuid())
        || !Long.valueOf(identity.runtimeGameInstanceId()).equals(command.getGameInstanceId())
        || !identity.playableStateScope().equals(command.getPlayableStateScope())
        || !identity.regionId().toString().equals(command.getRegionId())
        || !Long.valueOf(identity.regionEpoch().longValueExact())
            .equals(command.getRegionEpoch())) {
      throw new IllegalStateException("Durable MOVE route differs from the confirmed admission");
    }
    return execute(
        transitionId,
        binding,
        new AdmittedMove(command.getCommandId(), direction, tickFence),
        installation);
  }

  /** Ordinary canonical owner only. This is not a legacy queue or fixture admission entry. */
  WorldReceipt executeOrdinaryDurable(
      GameplayCommand command,
      TextCommandParser parser,
      Installation installation,
      CanonicalMovementBatchRepository batches) {
    OperationDeadline deadline = installation.movementDeadline();
    // Reparse the exact retained command, rather than trusting caller-supplied direction fields.
    var parsed = Objects.requireNonNull(parser).parse(command.getCommandText());
    if (!"PLAYER".equals(command.getSourceType())
        || !("MOVE".equals(command.getCommandName()) || "GO".equals(command.getCommandName()))
        || parsed.type() != TextCommandType.MOVE
        || parsed.args().size() != 1
        || !parsed.rawLine().equals(command.getCommandText())
        || command.getId() == null
        || command.getId() <= 0) {
      throw new IllegalStateException("Expected the exact retained canonical player MOVE");
    }
    var direction =
        parsed
            .directionalPayload()
            .filter(payload -> parsed.args().getFirst().equals(payload.direction()))
            .orElseThrow(() -> new IllegalStateException("Durable MOVE direction is unavailable"))
            .direction();
    var transitionId = command.getOriginalMoveTransitionId();
    var binding =
        installation.withMovementBudget(
            deadline,
            budget ->
                admissions.readMovementBinding(
                    transitionId,
                    workloadNamespace,
                    command.getOriginalMoveFinalSessionSha256(),
                    budget));
    var identity = binding.identity();
    if (!identity.accountId().equals(command.getAccountUuid())
        || !Long.valueOf(identity.runtimeGameInstanceId()).equals(command.getGameInstanceId())
        || !identity.playableStateScope().equals(command.getPlayableStateScope())
        || !identity.regionId().toString().equals(command.getRegionId())
        || !Long.valueOf(identity.regionEpoch().longValueExact()).equals(command.getRegionEpoch())
        || (transitionId.equals(installation.transitionId)
            && !binding.requirePlacementRequest().equals(installation.worldRequest))) {
      throw new IllegalStateException("Durable MOVE route differs from the confirmed admission");
    }
    var commandId =
        new AdmittedMove(
                command.getCommandId(),
                direction,
                installation.status.executorFence().longValueExact())
            .commandId();
    var reference =
        new CommandRef(command.getId(), transitionId, command.getOriginalMoveFinalSessionSha256());
    return executor.executeOrdinaryAdmitted(
        binding,
        installation,
        commandId,
        direction,
        workloadNamespace,
        planner,
        world,
        batches,
        reference,
        parsed.rawLine(),
        deadline,
        (batch, move) -> dispatchOrdinary(batch, move, installation, batches, deadline));
  }

  /** Whether this process staged this exact batch and has not yet tried to send it to World. */
  boolean unsent(Batch batch) {
    return executor.unsent(batch);
  }

  /** Drops what this process remembers of a batch that recovery ended. */
  void forget(UUID batchId) {
    executor.forget(batchId);
  }

  private WorldReceipt dispatchOrdinary(
      Batch batch,
      RetainedMove move,
      Installation installation,
      CanonicalMovementBatchRepository batches,
      OperationDeadline deadline) {
    var key = dispatchKey(move.plan());
    var active = new OrdinaryDispatch(batch, move, installation, batches, deadline);
    if (ordinaryDispatches.putIfAbsent(key, active) != null) {
      throw new IllegalStateException("Exact ordinary MOVE is already dispatching");
    }
    try {
      requireOrdinaryDispatch(move);
      executor.claimSend(batch);
      return world.commit(move, deadline);
    } finally {
      ordinaryDispatches.remove(key, active);
    }
  }

  /** The authenticated World callback uses the same live active dispatch, not a lookup by grant. */
  void requireOrdinaryDispatch(RetainedMove move) {
    var key = dispatchKey(move.plan());
    var active = ordinaryDispatches.get(key);
    if (active == null || !active.move().equals(move)) {
      throw new IllegalStateException("Exact ordinary MOVE dispatch is unavailable");
    }
    var checked =
        active
            .installation()
            .observeMovementLedger(active.batches(), Phase.READ, active.deadline());
    checked.requireDispatch(active.batch(), move);
    var actual =
        active
            .installation()
            .withMovementBudget(
                active.deadline(),
                budget ->
                    active
                        .batches()
                        .forBudget(budget)
                        .readRoot(checked.owner(), CommandActor.of(move.plan())));
    if (actual.filter(move::equals).isEmpty()) {
      throw new IllegalStateException("Exact pending ordinary MOVE root unavailable");
    }
    // The SQL lookup may outlast the previous lease observation. Re-prove the same
    // pending batch and actual current private lease after it, within the original budget.
    var finalChecked =
        active
            .installation()
            .observeMovementLedger(active.batches(), Phase.READ, active.deadline());
    if (!checked.owner().equals(finalChecked.owner())) {
      throw new IllegalStateException("Exact ordinary MOVE dispatch owner changed");
    }
    finalChecked.requireDispatch(active.batch(), move);
    if (ordinaryDispatches.get(key) != active || active.deadline().isExpired()) {
      throw new IllegalStateException("Exact ordinary MOVE dispatch is unavailable");
    }
    finalChecked.requireLive();
  }

  private static DispatchIdentity dispatchKey(CanonicalMovementPlan plan) {
    return new DispatchIdentity(
        CommandActor.of(plan), plan.regionId(), plan.regionEpoch(), plan.executorFence());
  }

  private record OrdinaryDispatch(
      Batch batch,
      RetainedMove move,
      Installation installation,
      CanonicalMovementBatchRepository batches,
      OperationDeadline deadline) {}

  Optional<Installation> activeInstallation(CanonicalMovementPlan plan) {
    return Optional.ofNullable(
        activeDispatches.get(
            new DispatchIdentity(
                CommandActor.of(plan), plan.regionId(), plan.regionEpoch(), plan.executorFence())));
  }

  private WorldReceipt execute(
      UUID originalTransitionId,
      MovementBinding binding,
      AdmittedMove command,
      Installation installation) {
    if (!installation.status.executorFence().equals(BigInteger.valueOf(command.tickFence()))) {
      throw new IllegalStateException("Durable MOVE differs from the confirmed tick");
    }
    // Another actor can use the same region installation. Its original placement is retained
    // separately. If these are the same transition, both owners must agree on the exact selector.
    if (originalTransitionId.equals(installation.transitionId)
        && !binding.requirePlacementRequest().equals(installation.worldRequest)) {
      throw new IllegalStateException(
          "Durable MOVE placement differs from the region installation");
    }
    var identity = binding.identity();
    var dispatch =
        new DispatchIdentity(
            new CommandActor(
                identity.tenantId(),
                identity.gameInstanceId(),
                command.commandId(),
                identity.playableStateNamespaceId(),
                identity.playableStateScope(),
                identity.characterId()),
            identity.regionId(),
            identity.regionEpoch().longValueExact(),
            command.tickFence());
    if (activeDispatches.putIfAbsent(dispatch, installation) != null) {
      throw new IllegalStateException("Durable MOVE is already executing under this fence");
    }
    try {
      return executor.executeAdmitted(
          binding,
          installation,
          command.commandId(),
          command.direction(),
          workloadNamespace,
          planner,
          world);
    } finally {
      activeDispatches.remove(dispatch, installation);
    }
  }

  private record DispatchIdentity(
      CommandActor actor, UUID regionId, long regionEpoch, long fence) {}

  private record AdmittedMove(String commandId, String direction, long tickFence) {
    AdmittedMove {
      if (commandId == null || !commandId.matches("[A-Za-z0-9_-]{1,64}")) {
        throw new IllegalArgumentException("Invalid durable MOVE command ID");
      }
      if (direction == null
          || direction.isBlank()
          || direction.length() > 32
          || !direction.equals(direction.strip())
          || tickFence <= 0) {
        throw new IllegalArgumentException(
            "Durable MOVE requires an exact direction and tick fence");
      }
    }
  }
}
