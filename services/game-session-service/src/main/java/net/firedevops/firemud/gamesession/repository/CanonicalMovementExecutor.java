package net.firedevops.firemud.gamesession.repository;

import java.math.BigInteger;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.gamelogic.v1.PlanCanonicalMoveRequest;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.client.GameLogicClient;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository.MovementBinding;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionExecutionCurrentness.Phase;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionLeaseRedisOwner.PendingObservation;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.Batch;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.CommandRef;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementBatchRepository.State;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.CommandActor;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.RetainedMove;
import net.firedevops.firemud.gamesession.repository.CanonicalMovementRootRepository.WorldReceipt;
import net.firedevops.firemud.worldmanagement.v1.CanonicalWorldMovementRoute;

/** Executes a frozen MOVE for an admitted actor on the current region executor. */
final class CanonicalMovementExecutor {
  private final CanonicalMovementRootRepository roots;

  /**
   * Batches this process staged and has not yet tried to send. Only memory proves that, so another
   * process, or this one after a restart, never finds its batch here.
   */
  private final Set<Batch> unsent = ConcurrentHashMap.newKeySet();

  CanonicalMovementExecutor(CanonicalMovementRootRepository roots) {
    this.roots = Objects.requireNonNull(roots, "roots");
  }

  WorldReceipt executeAdmitted(
      MovementBinding binding,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      String commandId,
      String direction,
      String workloadNamespace,
      GameLogicClient planner,
      CanonicalWorldMovementClient world) {
    var identity = binding.identity();
    var scope =
        switch (identity.playableStateScope()) {
          case "SHARED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
          case "ISOLATED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED;
          default ->
              throw new IllegalArgumentException("Expected a canonical playable state scope");
        };
    var request =
        PlanCanonicalMoveRequest.newBuilder()
            .setSchemaVersion(1)
            .setCanonicalTenantUuid(identity.tenantId().toString())
            .setCanonicalGameInstanceUuid(identity.gameInstanceId().toString())
            .setPlayableStateNamespaceUuid(identity.playableStateNamespaceId().toString())
            .setPlayableStateScope(scope)
            .setCharacterUuid(identity.characterId().toString())
            .setOperationalRegionUuid(identity.regionId().toString())
            .setDirection(direction)
            .build();
    return executeAdmitted(
        binding,
        installation,
        commandId,
        direction,
        route ->
            planner.planCanonicalMove(
                workloadNamespace, request.toBuilder().setRoute(route).build()),
        world);
  }

  WorldReceipt executeAdmitted(
      MovementBinding binding,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      String commandId,
      String direction,
      ToLongFunction<CanonicalWorldMovementRoute> planDestination,
      CanonicalWorldMovementClient world) {
    var identity = binding.identity();
    var command =
        new CommandActor(
            identity.tenantId(),
            identity.gameInstanceId(),
            commandId,
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId());
    var placement = binding.requirePlacementRequest();
    var plan =
        resolvePlan(
            command,
            () -> {
              long executorFence = installation.requireMovementPlanning(identity);
              var route =
                  world
                      .readRoute(placement, identity.regionId(), direction)
                      .orElseThrow(() ->
                          new IllegalStateException("Exact World movement route unavailable"));
              long destination = planDestination.applyAsLong(route);
              if (route.getToRoomInstanceId() != destination) {
                throw new IllegalStateException(
                    "Planned destination differs from the exact World route");
              }
              return new CanonicalMovementPlan(
                  command.tenantId(),
                  command.gameInstanceId(),
                  command.namespaceId(),
                  command.playableStateScope(),
                  command.characterId(),
                  identity.regionId(),
                  identity.regionEpoch().longValueExact(),
                  executorFence,
                  command.commandId(),
                  route.getFromRoomInstanceId(),
                  route.getFromLocationVersion(),
                  destination);
            });
    if (!identity.regionId().equals(plan.regionId())
        || !identity.regionEpoch().equals(BigInteger.valueOf(plan.regionEpoch()))) {
      throw new IllegalStateException("Movement plan differs from the admitted region");
    }
    if (installation.status.executorFence().compareTo(BigInteger.valueOf(plan.executorFence()))
        > 0) {
      return recoverPriorFence(plan, installation, world);
    }
    return executePlan(plan, world, () -> installation.requireMovementExecutor(plan));
  }

  /**
   * Ordinary work uses one durable batch/root and its exact physical projection. Only this
   * process's own PREPARED-to-STAGED transition permits a send, and only once: {@code dispatch}
   * must call {@link #claimSend} immediately before it calls World. A failure between staging and
   * that claim leaves the send to the next call. Any other retained STAGED batch is read-only
   * reconciliation, including same-fence retry after an ambiguous send.
   */
  WorldReceipt executeOrdinaryAdmitted(
      MovementBinding binding,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      String commandId,
      String direction,
      String workloadNamespace,
      GameLogicClient planner,
      CanonicalWorldMovementClient world,
      CanonicalMovementBatchRepository batches,
      CommandRef commandRef,
      String exactCommandText,
      OperationDeadline deadline,
      BiFunction<Batch, RetainedMove, WorldReceipt> dispatch) {
    var identity = binding.identity();
    var actor =
        new CommandActor(
            identity.tenantId(),
            identity.gameInstanceId(),
            commandId,
            identity.playableStateNamespaceId(),
            identity.playableStateScope(),
            identity.characterId());
    var checked = installation.observeMovementLedger(batches, Phase.READ, deadline);
    var owner = checked.owner();
    if (!owner.tenantId().equals(identity.tenantId())
        || !owner.gameInstanceId().equals(identity.gameInstanceId())
        || !owner.regionId().equals(identity.regionId())
        || owner.regionEpoch() != identity.regionEpoch().longValueExact()) throw unavailable();
    var retained =
        installation.withMovementBudget(
            deadline, budget -> batches.forBudget(budget).readRoot(owner, actor));
    CanonicalMovementPlan plan;
    Batch batch;
    if (retained.isPresent()) {
      plan = retained.orElseThrow().plan();
      if (!owner.matches(plan)) throw unavailable();
      batch =
          installation.withMovementBudget(
              deadline, budget -> batches.forBudget(budget).readRetained(owner, plan, commandRef));
      requireExactRoot(batch, retained.orElseThrow());
      if (batch.cleared()) {
        if (batch.state() != State.COMMITTED || !retained.orElseThrow().root().applied()) {
          throw unavailable();
        }
        // Historical receipt read does not alter the current pending batch or heartbeat.
        requireLiveDeadline(deadline);
        var receipt =
            world
                .readReceipt(retained.orElseThrow(), deadline)
                .orElseThrow(CanonicalMovementExecutor::unavailable);
        installation.observeMovementLedger(batches, Phase.READ, deadline);
        return receipt;
      }
      checked.requireSameActive(batch);
    } else {
      checked.requireClear();
      var planningSnapshot = checked.snapshot();
      requireLiveDeadline(deadline);
      var scope =
          switch (identity.playableStateScope()) {
            case "SHARED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED;
            case "ISOLATED" -> PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED;
            default -> throw unavailable();
          };
      var route =
          world
              .readRoute(
                  binding.requirePlacementRequest(), identity.regionId(), direction, deadline)
              .orElseThrow(CanonicalMovementExecutor::unavailable);
      requireLiveDeadline(deadline);
      long destination =
          planner.planCanonicalMove(
              workloadNamespace,
              PlanCanonicalMoveRequest.newBuilder()
                  .setSchemaVersion(1)
                  .setCanonicalTenantUuid(identity.tenantId().toString())
                  .setCanonicalGameInstanceUuid(identity.gameInstanceId().toString())
                  .setPlayableStateNamespaceUuid(identity.playableStateNamespaceId().toString())
                  .setPlayableStateScope(scope)
                  .setCharacterUuid(identity.characterId().toString())
                  .setOperationalRegionUuid(identity.regionId().toString())
                  .setDirection(direction)
                  .setRoute(route)
                  .build(),
              deadline);
      if (destination != route.getToRoomInstanceId()) throw unavailable();
      plan =
          new CanonicalMovementPlan(
              actor.tenantId(),
              actor.gameInstanceId(),
              actor.namespaceId(),
              actor.playableStateScope(),
              actor.characterId(),
              identity.regionId(),
              owner.regionEpoch(),
              owner.executorFence(),
              actor.commandId(),
              route.getFromRoomInstanceId(),
              route.getFromLocationVersion(),
              destination);
      checked = installation.observeMovementLedger(batches, Phase.READ, deadline);
      if (!owner.equals(checked.owner()) || !planningSnapshot.equals(checked.snapshot())) {
        throw unavailable();
      }
      checked.requireClear();
      batch =
          installation.withMovementBudget(
              deadline,
              budget ->
                  batches
                      .forBudget(budget)
                      .prepare(owner, planningSnapshot, plan, commandRef, exactCommandText));
    }
    var move =
        installation
            .withMovementBudget(
                deadline, budget -> batches.forBudget(budget).readRoot(owner, actor))
            .orElseThrow(CanonicalMovementExecutor::unavailable);
    if (!plan.equals(move.plan())) throw unavailable();
    requireExactRoot(batch, move);
    if (batch.state() == State.PREPARED) {
      if (!batch.matches(owner)) throw unavailable();
      var projected = installation.observeMovementLedger(batches, Phase.STAGE, batch, deadline);
      projected.requireSameActive(batch);
      if (!owner.equals(projected.owner()) || projected.pending() != PendingObservation.STAGED) {
        throw unavailable();
      }
      Batch prepared = batch;
      // Recorded first, because the transition can commit and still lose its answer.
      var expected = stagedFrom(prepared);
      unsent.add(expected);
      var staged =
          installation.withMovementBudget(
              deadline, budget -> batches.forBudget(budget).markStaged(owner, prepared));
      batch = staged.batch();
      if (!staged.advanced()) unsent.remove(expected);
    }
    checked = installation.observeMovementLedger(batches, Phase.READ, deadline);
    if (!owner.equals(checked.owner())) throw unavailable();
    checked.requireSameActive(batch);
    requireLiveDeadline(deadline);
    var receipt = world.readReceipt(move, deadline);
    if (receipt.isEmpty()) {
      if (!unsent.contains(batch)) throw unavailable();
      checked = installation.observeMovementLedger(batches, Phase.READ, deadline);
      checked.requireDispatch(batch, move);
      requireLiveDeadline(deadline);
      receipt = Optional.of(dispatch.apply(batch, move));
    }
    checked = installation.observeMovementLedger(batches, Phase.READ, deadline);
    if (!owner.equals(checked.owner())) throw unavailable();
    checked.requireSameActive(batch);
    unsent.remove(batch);
    // Root + command outcome + batch + watermark commit under one durable owner transaction.
    Batch toCommit = batch;
    WorldReceipt exactReceipt = receipt.orElseThrow();
    var committed =
        installation.withMovementBudget(
            deadline,
            budget -> batches.forBudget(budget).commit(owner, toCommit, plan, exactReceipt));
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
    return receipt.orElseThrow();
  }

  /** Whether this process staged this exact batch and has not yet tried to send it. */
  boolean unsent(Batch batch) {
    return unsent.contains(batch);
  }

  /** Uses up the one send of this batch. Call World next, and never again after it. */
  void claimSend(Batch batch) {
    if (!unsent.remove(batch)) throw unavailable();
  }

  /** Drops a batch that recovery ended, because nothing will send it any more. */
  void forget(UUID batchId) {
    unsent.removeIf(batch -> batch.batchId().equals(batchId));
  }

  private static Batch stagedFrom(Batch prepared) {
    return new Batch(
        prepared.batchId(),
        prepared.tickId(),
        prepared.originalFence(),
        prepared.originalTokenCorrelation(),
        prepared.effectId(),
        prepared.requestDigest(),
        prepared.command(),
        State.STAGED,
        prepared.cleared());
  }

  private static void requireExactRoot(Batch batch, RetainedMove move) {
    if (!batch.effectId().equals(move.root().effectId())
        || !batch.requestDigest().equals(move.root().requestDigest())
        || !batch.requestDigest().equals(move.plan().digest())
        || (batch.state() == State.COMMITTED) != move.root().applied()) throw unavailable();
  }

  private static void requireLiveDeadline(OperationDeadline deadline) {
    if (deadline.isExpired()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact ordinary movement reconciliation unavailable");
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
            .orElseGet(() -> {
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
