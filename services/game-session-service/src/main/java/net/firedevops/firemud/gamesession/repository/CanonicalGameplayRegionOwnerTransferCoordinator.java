package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import org.jooq.DSLContext;

/** Explicit normal-handoff composition; not a receiver, scheduler, reset owner or Account owner. */
final class CanonicalGameplayRegionOwnerTransferCoordinator {
  private final DSLContext dsl;
  private final Clock clock;
  private final CanonicalGameplayRegionOwnerTransferRepository repository;
  private final CanonicalGameplayOriginalNewCapacityExecutionOwner capacity;
  private final CanonicalGameplayProtectedIncarnationReceiver observations;
  private final CanonicalGameplayProtectedIncarnationReceiver originObservations;
  private final CanonicalGameplayCapacityOriginTransferRepository origins;

  CanonicalGameplayRegionOwnerTransferCoordinator(
      DSLContext dsl,
      Clock clock,
      CanonicalGameplayRegionOwnerTransferRepository repository,
      CanonicalGameplayOriginalNewCapacityExecutionOwner capacity,
      CanonicalGameplayProtectedIncarnationReceiver observations) {
    this(dsl, clock, repository, capacity, observations, null);
  }

  /** Both independently configured observation arms are required when origins are present. */
  CanonicalGameplayRegionOwnerTransferCoordinator(
      DSLContext dsl,
      Clock clock,
      CanonicalGameplayRegionOwnerTransferRepository repository,
      CanonicalGameplayOriginalNewCapacityExecutionOwner capacity,
      CanonicalGameplayProtectedIncarnationReceiver observations,
      CanonicalGameplayProtectedIncarnationReceiver originObservations) {
    this.dsl = Objects.requireNonNull(dsl);
    this.clock = Objects.requireNonNull(clock);
    this.repository = Objects.requireNonNull(repository);
    this.capacity = Objects.requireNonNull(capacity);
    this.observations = Objects.requireNonNull(observations);
    this.originObservations = originObservations;
    this.origins = new CanonicalGameplayCapacityOriginTransferRepository(repository);
  }

  CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal frozenOriginal(
      UUID transitionId, long deadline) {
    return frozenOriginal(transitionId, OperationDeadline.start(clock, deadline));
  }

  CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal frozenOriginal(
      UUID transitionId, OperationDeadline deadline) {
    return repository.within(deadline, ignored -> repository.frozenOriginal(transitionId));
  }

  void requireRetainedCommittedOriginal(
      CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation source,
      CanonicalGameplayRegionRuntimeStatus prior,
      OperationDeadline deadline) {
    repository.within(
        deadline,
        budget -> {
          capacity.forTransferBudget(budget).requireRetainedCommittedOriginal(source, prior);
          return null;
        });
  }

  /** Runs one lease-owner status operation through the same frozen handoff deadline. */
  <T> T withStatusRepository(
      long deadline, Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return withStatusRepository(OperationDeadline.start(clock, deadline), operation);
  }

  <T> T withStatusRepository(
      long wallDeadline,
      Deadline monotonicDeadline,
      Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return withStatusRepository(
        OperationDeadline.start(clock, wallDeadline).withLimit(monotonicDeadline), operation);
  }

  <T> T withStatusRepository(
      OperationDeadline deadline,
      Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    Objects.requireNonNull(operation, "operation");
    return repository.within(
        deadline,
        budget ->
            operation.apply(
                new CanonicalGameplayRegionRuntimeStatusRepository(dsl).forBudget(budget)));
  }

  <T> T withInstallationStatusRepository(
      long wallDeadline,
      Deadline monotonicDeadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
          prepareCurrentSourceCheck,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant,
      Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return withInstallationStatusRepository(
        OperationDeadline.start(clock, wallDeadline).withLimit(monotonicDeadline),
        prepareCurrentSourceCheck,
        requireCurrentGrant,
        operation);
  }

  <T> T withInstallationStatusRepository(
      OperationDeadline deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
          prepareCurrentSourceCheck,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant,
      Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    Objects.requireNonNull(requireCurrentGrant, "current successor grant check");
    return repository.within(
        deadline,
        budget -> {
          var requireCurrentSource = prepareCurrentSourceCheck.apply(budget);
          return operation.apply(
              new CanonicalGameplayRegionRuntimeStatusRepository(
                  budget.sqlWithCommitGuard(
                      dsl,
                      () -> {
                        requireCurrentSource.run();
                        requireCurrentGrant.accept(budget);
                      })));
        });
  }

  /** Reuses a prepared region operation's permit for its final pre-claim status read/write. */
  <T> T withStatusRepository(
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget,
      Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    Objects.requireNonNull(retainedBudget, "retainedBudget").check();
    Objects.requireNonNull(operation, "operation");
    return operation.apply(
        new CanonicalGameplayRegionRuntimeStatusRepository(dsl).forBudget(retainedBudget));
  }

  void requireFrozenOriginal(
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      OperationDeadline deadline) {
    repository.within(
        deadline,
        ignored -> {
          repository.requireFrozenOriginal(original, source, prior);
          return null;
        });
  }

  UUID resumeWithSuccessorGrant(
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentSuccessorGrant) {
    return resumeWithSuccessorGrant(
        original,
        source,
        prior,
        OperationDeadline.start(clock, deadline).withLimit(monotonicDeadline),
        budget -> {
          requireCurrentSuccessorGrant.accept(budget);
          return budget.deadline();
        });
  }

  UUID resumeWithSuccessorGrant(
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      OperationDeadline deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, OperationDeadline>
          requireCurrentSuccessorGrant) {
    return advance(
        source,
        prior,
        deadline,
        Objects.requireNonNull(original),
        Objects.requireNonNull(requireCurrentSuccessorGrant, "current successor grant check"));
  }

  /**
   * Starts only a new intent; a known frozen transfer must use its process-private continuation.
   */
  UUID beginNewIntent(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline) {
    return repository.within(deadline, ignored -> repository.beginNew(transferId, source, prior));
  }

  boolean hasFrozenIntent(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline) {
    return repository.within(deadline, ignored -> repository.hasFrozenIntent(source, prior));
  }

  void requireUnreservedFrozenIntent(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline) {
    repository.within(
        deadline,
        ignored -> {
          repository.requireUnreservedFrozenIntent(transferId, source, prior);
          return null;
        });
  }

  /** Finds the exact process-owned FROZEN intent without creating a transfer or lease. */
  UUID frozenIntent(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String successorOwner,
      String successorLeaseCorrelation,
      long deadline) {
    return repository.within(
        deadline,
        ignored ->
            repository.frozenIntent(source, prior, successorOwner, successorLeaseCorrelation));
  }

  /** Continues only the exact retained FROZEN intent and its same live successor capability. */
  UUID advanceFrozen(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String successorOwner,
      String successorLeaseCorrelation,
      long deadline) {
    return repository.within(
        deadline,
        budget -> {
          repository.requireFrozenIntent(
              transferId, source, prior, successorOwner, successorLeaseCorrelation);
          return advanceFrozen(budget, transferId);
        });
  }

  /** A bounded step; incomplete progress remains durable and the caller must resume this intent. */
  UUID advanceWithSuccessorGrant(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentSuccessorGrant) {
    return advanceWithSuccessorGrant(
        source,
        prior,
        OperationDeadline.start(clock, deadline).withLimit(monotonicDeadline),
        budget -> {
          requireCurrentSuccessorGrant.accept(budget);
          return budget.deadline();
        });
  }

  UUID advanceWithSuccessorGrant(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      OperationDeadline deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, OperationDeadline>
          requireCurrentSuccessorGrant) {
    return advance(
        source,
        prior,
        deadline,
        null,
        Objects.requireNonNull(requireCurrentSuccessorGrant, "current successor grant check"));
  }

  private UUID advance(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      OperationDeadline deadline,
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, OperationDeadline>
          requireCurrentSuccessorGrant) {
    return repository.within(
        deadline,
        budget -> {
          Supplier<OperationDeadline> requireGrant =
              () -> requireCurrentSuccessorGrant.apply(budget);
          requireGrant.get();
          if (original != null) repository.requireFrozenOriginal(original, source, prior);
          UUID transfer =
              original == null
                  ? repository.begin(source, prior, requireGrant::get)
                  : original.transferId();
          if (transfer == null) return null;
          origins.capture(transfer);
          origins.requireCaptured(transfer);
          var owner = capacity.forTransferBudget(budget);
          for (var item : repository.capture(transfer)) {
            var before = observe(item, budget);
            var dispatch = repository.fenceDispatch(item, before);
            var physical = owner.fenceForTransfer(item, dispatch, budget.deadline(), requireGrant);
            var after = observe(item, budget);
            try {
              repository.retainFence(item, physical, before, after);
            } catch (
                CanonicalGameplayRegionOwnerTransferRepository.RetainFencePrecommitRefusal
                    refused) {
              // The physical receipt exists, but this attempt did not commit it. A fresh owner
              // attempt must re-read the same durable dispatch and Redis proof before retaining.
              throw held();
            }
          }
          // A verification round re-reads every retained marker, including older generations,
          // through bounded restartable pages. It never reinstalls a missing retained fence.
          long cursor = repository.verificationCursor(transfer);
          List<CanonicalGameplayRegionOwnerTransferRepository.Item> page =
              repository.page(transfer, cursor);
          for (var item : page) {
            verifyRetainedFenceItem(item, budget, owner);
          }
          if (!repository.finishVerification(transfer)) throw held();
          return transfer;
        });
  }

  void verifyRetainedFenceItem(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayOriginalNewCapacityExecutionOwner owner) {
    var before = observe(item, budget);
    var actual = owner.readTransferFence(item, budget.deadline());
    CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation after;
    try {
      after = observe(item, budget);
    } catch (CanonicalGameplayProtectedIncarnationReceiver.ObservationWindowExhausted exhausted) {
      // Only read evidence exists for this item; don't retain it or advance the cursor.
      // The caller may continue the existing page under a fresh admitted budget.
      throw held();
    }
    repository.retainVerification(item, actual, before, after);
  }

  private UUID advanceFrozen(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget, UUID transfer) {
    origins.capture(transfer);
    origins.requireCaptured(transfer);
    var owner = capacity.forTransferBudget(budget);
    for (var item : repository.capture(transfer)) {
      var before = observe(item, budget);
      var dispatch = repository.fenceDispatch(item, before);
      var physical = owner.fenceForTransfer(item, dispatch, budget.absoluteDeadlineMillis());
      var after = observe(item, budget);
      repository.retainFence(item, physical, before, after);
    }
    // A verification round re-reads every retained marker, including older generations,
    // through bounded restartable pages. It never reinstalls a missing retained fence.
    long cursor = repository.verificationCursor(transfer);
    List<CanonicalGameplayRegionOwnerTransferRepository.Item> page =
        repository.page(transfer, cursor);
    for (var item : page) {
      var before = observe(item, budget);
      var actual = owner.readTransferFence(item, budget.absoluteDeadlineMillis());
      var after = observe(item, budget);
      repository.retainVerification(item, actual, before, after);
    }
    if (!repository.finishVerification(transfer)) throw held();
    return transfer;
  }

  VerifiedSuccessor install(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String leaseCorrelation,
      String ownerService,
      String ownerInstanceId,
      long deadline,
      Deadline monotonicDeadline,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      CanonicalGameplayRegionRuntimeStatusRepository.ProvisionalInstallationSource
          provisionalSource,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
          prepareCurrentSourceCheck,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant) {
    return install(
        transferId,
        source,
        prior,
        leaseCorrelation,
        ownerService,
        ownerInstanceId,
        OperationDeadline.start(clock, deadline).withLimit(monotonicDeadline),
        preparation,
        provisionalSource,
        prepareCurrentSourceCheck,
        requireCurrentGrant);
  }

  VerifiedSuccessor install(
      UUID transferId,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      String leaseCorrelation,
      String ownerService,
      String ownerInstanceId,
      OperationDeadline deadline,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      CanonicalGameplayRegionRuntimeStatusRepository.ProvisionalInstallationSource
          provisionalSource,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
          prepareCurrentSourceCheck,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant) {
    Objects.requireNonNull(preparation, "timeline preparation");
    Objects.requireNonNull(requireCurrentGrant, "current successor grant check");
    var commitMayBeSent = new AtomicBoolean();
    return installWithin(
        deadline,
        commitMayBeSent,
        budget -> {
          origins.requireCaptured(transferId);
          var first = repository.page(transferId, -1);
          boolean hasOriginItems = origins.hasItems(transferId);
          if (first.isEmpty() && !hasOriginItems) {
            var proof = repository.qualifyTerminalOnly(transferId, source, prior, budget);
            var requireCurrentSource = prepareCurrentSourceCheck.apply(budget);
            var installed =
                new CanonicalGameplayRegionRuntimeStatusRepository(
                        budget.sqlWithCommitGuard(
                            dsl,
                            () -> {
                              proof.requireFresh();
                              requireCurrentSource.run();
                              requireCurrentGrant.accept(budget);
                              proof.requireFresh();
                              commitMayBeSent.set(true);
                            }))
                    .installOwner(
                        source,
                        prior.regionEpoch(),
                        prior,
                        leaseCorrelation,
                        ownerService,
                        ownerInstanceId,
                        clock.instant(),
                        proof,
                        preparation,
                        provisionalSource);
            var completed =
                repository.completedSuccessor(transferId, ownerInstanceId, leaseCorrelation);
            if (!installed.equals(completed.status())) throw held();
            repository.requireTerminalOnlyCompletion(transferId, completed, false);
            return new VerifiedSuccessor(installed, budget.deadline());
          }
          var owner = capacity.forTransferBudget(budget);
          UUID originRound;
          List<CanonicalGameplayCapacityOriginTransferRepository.Item> firstOrigins;
          if (hasOriginItems) {
            if (!"game-session-service".equals(ownerService)) throw held();
            requireCurrentGrant.accept(budget);
            repository.prepareSuccessor(transferId, ownerInstanceId, leaseCorrelation);
            for (var item : origins.unfenced(transferId)) {
              requireCurrentGrant.accept(budget);
              long absoluteDeadline = budget.absoluteDeadlineMillis();
              var before = observeOrigin(item, budget);
              requireCurrentGrant.accept(budget);
              var actual = owner.transferOriginCustody(item, absoluteDeadline);
              var after = observeOrigin(item, budget);
              requireCurrentGrant.accept(budget);
              origins.retainFence(item, actual, before, after, budget);
            }
            originRound = origins.beginVerification(transferId);
            firstOrigins = origins.page(transferId, -1);
            if (firstOrigins.isEmpty()) throw held();
          } else {
            originRound = null;
            firstOrigins = List.of();
          }
          var verified =
              owner.withTransferReadback(reader -> {
                var before =
                    first.isEmpty()
                        ? observeOrigin(firstOrigins.getFirst(), budget)
                        : observe(first.getFirst(), budget);
                // Both inventories share the authenticated readback connection and the one budget.
                var inventory =
                    first.isEmpty()
                        ? null
                        : readProtectedInventory(
                            first,
                            ordinal -> repository.page(transferId, ordinal),
                            before,
                            budget,
                            reader);
                var originInventory =
                    firstOrigins.isEmpty()
                        ? null
                        : readOriginInventory(
                            transferId,
                            firstOrigins,
                            before.incarnationDigest(),
                            originRound,
                            budget,
                            reader);
                var after =
                    inventory == null ? originInventory.primaryAfter() : inventory.primaryAfter();
                var freshness = inventory == null ? budget.deadline() : inventory.freshness();
                if (originInventory != null)
                  freshness = freshness.withLimit(originInventory.freshness());
                var proof =
                    repository.qualify(
                        transferId,
                        before,
                        after,
                        originRound,
                        ownerInstanceId,
                        leaseCorrelation,
                        freshness);
                var requireCurrentSource = prepareCurrentSourceCheck.apply(budget);
                var installed =
                    new CanonicalGameplayRegionRuntimeStatusRepository(
                            budget.sqlWithCommitGuard(
                                dsl,
                                () -> {
                                  proof.requireFresh();
                                  reader.requireTransferReadbackConnection();
                                  requireCurrentSource.run();
                                  requireCurrentGrant.accept(budget);
                                  reader.requireTransferReadbackConnection();
                                  proof.requireFresh();
                                  commitMayBeSent.set(true);
                                }))
                        .installOwner(
                            source,
                            prior.regionEpoch(),
                            prior,
                            leaseCorrelation,
                            ownerService,
                            ownerInstanceId,
                            clock.instant(),
                            proof,
                            preparation,
                            provisionalSource);
                // Completion grants no historical-fence exemption. Recheck the exact committed
                // successor and every retained marker before returning a serving capability.
                var completed =
                    repository.completedSuccessor(transferId, ownerInstanceId, leaseCorrelation);
                if (!installed.equals(completed.status())
                    || !after.incarnationDigest().equals(completed.incarnationDigest()))
                  throw held();
                var completedFirst = repository.completedPage(transferId, -1);
                var completedOrigins = origins.page(transferId, -1);
                if (completedOrigins.isEmpty() && origins.hasItems(transferId)) throw held();
                if (completedFirst.isEmpty() && completedOrigins.isEmpty()) throw held();
                return requireCompletedInventory(
                    transferId, completed, completedFirst, completedOrigins, budget, reader, false);
              });
          repository.requireLiveObservation(verified.freshness());
          return verified;
        });
  }

  private VerifiedSuccessor installWithin(
      OperationDeadline deadline,
      AtomicBoolean commitMayBeSent,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, VerifiedSuccessor> install) {
    try {
      return repository.within(deadline, install);
    } catch (CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable unavailable) {
      // The budget rechecks cancellation and the wall cutoff after the guard, before sending
      // COMMIT. A timed-out waiter cancels before reaching this catch, so a worker which has
      // not yet reached the marker cannot send the commit afterward.
      if (!commitMayBeSent.get()) throw unavailable;
      throw new IllegalStateException("Original NEW capacity execution is indeterminate");
    }
  }

  /** Rechecks the exact completed successor. This path cannot enroll, fence or install. */
  CanonicalGameplayRegionRuntimeStatus recoverCompleted(
      UUID transferId, String ownerInstance, String correlation, long deadline) {
    return recoverCompleted(transferId, ownerInstance, correlation, deadline, null).status();
  }

  VerifiedSuccessor recoverCompleted(
      UUID transferId,
      String ownerInstance,
      String correlation,
      long deadline,
      Deadline monotonicDeadline) {
    return recoverCompleted(
        transferId,
        ownerInstance,
        correlation,
        OperationDeadline.start(clock, deadline).withLimit(monotonicDeadline));
  }

  VerifiedSuccessor recoverCompleted(
      UUID transferId, String ownerInstance, String correlation, OperationDeadline deadline) {
    return repository.within(
        deadline, budget -> readCompleted(transferId, ownerInstance, correlation, budget, null));
  }

  VerifiedSuccessor recoverCompleted(
      UUID transferId,
      String ownerInstance,
      String correlation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return repository.withinAdmitted(
        budget, admitted -> readCompleted(transferId, ownerInstance, correlation, admitted, null));
  }

  /** Rechecks a serving successor without requiring its committed tick to stay still. */
  VerifiedSuccessor recheckCommittedSuccessor(
      UUID transferId,
      String ownerInstance,
      String correlation,
      OperationDeadline deadline,
      CanonicalGameplayRegionRuntimeStatus minimumStatus) {
    Objects.requireNonNull(minimumStatus, "minimumStatus");
    return repository.within(
        deadline,
        budget -> readCompleted(transferId, ownerInstance, correlation, budget, minimumStatus));
  }

  /** Rechecks a serving successor of a committed original under the existing read budget. */
  VerifiedSuccessor recheckCommittedSuccessor(
      UUID transferId,
      String ownerInstance,
      String correlation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayRegionRuntimeStatus minimumStatus) {
    Objects.requireNonNull(minimumStatus, "minimumStatus");
    return repository.withinAdmitted(
        budget,
        admitted -> readCompleted(transferId, ownerInstance, correlation, admitted, minimumStatus));
  }

  private VerifiedSuccessor readCompleted(
      UUID transferId,
      String ownerInstance,
      String correlation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayRegionRuntimeStatus minimumStatus) {
    var completed = repository.completedSuccessor(transferId, ownerInstance, correlation);
    boolean allowCommittedProgress = minimumStatus != null;
    if (allowCommittedProgress
        && !CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
            minimumStatus, completed.status())) throw held();
    var firstPage = repository.completedPage(transferId, -1);
    var firstOrigins = origins.page(transferId, -1);
    if (firstOrigins.isEmpty() && origins.hasItems(transferId)) throw held();
    if (firstPage.isEmpty() && firstOrigins.isEmpty()) {
      return new VerifiedSuccessor(
          repository.requireTerminalOnlyCompletion(transferId, completed, allowCommittedProgress),
          budget.deadline());
    }
    var verified =
        capacity
            .forTransferBudget(budget)
            .withTransferReadback(reader ->
                requireCompletedInventory(
                    transferId,
                    completed,
                    firstPage,
                    firstOrigins,
                    budget,
                    reader,
                    allowCommittedProgress));
    repository.requireLiveObservation(verified.freshness());
    return verified;
  }

  /** Rechecks a nonempty completed transfer without mutation or a second operation budget. */
  private VerifiedSuccessor requireCompletedInventory(
      UUID transferId,
      CanonicalGameplayRegionOwnerTransferRepository.CompletedTransfer completed,
      List<CanonicalGameplayRegionOwnerTransferRepository.Item> firstPage,
      List<CanonicalGameplayCapacityOriginTransferRepository.Item> firstOrigins,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayOriginalNewCapacityExecutionOwner reader,
      boolean allowCommittedProgress) {
    var before =
        firstPage.isEmpty()
            ? observeOrigin(firstOrigins.getFirst(), budget)
            : observe(firstPage.getFirst(), budget);
    if (!before.incarnationDigest().equals(completed.incarnationDigest())) throw held();
    var inventory =
        firstPage.isEmpty()
            ? null
            : readProtectedInventory(
                firstPage,
                ordinal -> repository.completedPage(transferId, ordinal),
                before,
                budget,
                reader);
    var originInventory =
        firstOrigins.isEmpty()
            ? null
            : readOriginInventory(
                transferId, firstOrigins, completed.incarnationDigest(), null, budget, reader);
    var after = inventory == null ? originInventory.primaryAfter() : inventory.primaryAfter();
    if (!after.incarnationDigest().equals(completed.incarnationDigest())) throw held();
    var freshness = inventory == null ? budget.deadline() : inventory.freshness();
    if (originInventory != null) freshness = freshness.withLimit(originInventory.freshness());
    var current =
        repository.completedSuccessor(
            transferId,
            completed.status().ownerInstanceId(),
            completed.status().leaseTokenCorrelation());
    boolean matches =
        allowCommittedProgress
            ? Objects.equals(completed.incarnationDigest(), current.incarnationDigest())
                && CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
                    completed.status(), current.status())
            : completed.equals(current);
    if (!matches || freshness.isExpiredIncludingWallCutoff(clock)) {
      throw held();
    }
    return new VerifiedSuccessor(current.status(), freshness);
  }

  record VerifiedSuccessor(
      CanonicalGameplayRegionRuntimeStatus status, OperationDeadline freshness) {}

  private record NamespaceAnchor(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation before) {}

  private record ProtectedInventory(
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation primaryAfter,
      OperationDeadline freshness) {}

  private ProtectedInventory readProtectedInventory(
      List<CanonicalGameplayRegionOwnerTransferRepository.Item> firstPage,
      Function<Long, List<CanonicalGameplayRegionOwnerTransferRepository.Item>> nextPage,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation primaryBefore,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayOriginalNewCapacityExecutionOwner reader) {
    var primary = firstPage.getFirst();
    String primaryNamespace = primary.assignment().workloadNamespace();
    var scopes = new LinkedHashMap<String, NamespaceAnchor>();
    scopes.put(primaryNamespace, new NamespaceAnchor(primary, primaryBefore));
    var page = firstPage;
    while (!page.isEmpty()) {
      for (var item : page) {
        budget.check();
        String namespace = item.assignment().workloadNamespace();
        if (!scopes.containsKey(namespace)) {
          var before = observe(item, budget);
          if (!before.incarnationDigest().equals(primaryBefore.incarnationDigest())) throw held();
          scopes.put(namespace, new NamespaceAnchor(item, before));
        }
        // Each item still needs its exact retained SQL and physical receipt. Namespace evidence
        // brackets these reads on the same authenticated non-reconnecting Redis connection.
        repository.requireRetainedPhysical(item, reader.readTransferFence(item, budget.deadline()));
      }
      page = nextPage.apply(page.getLast().ordinal());
    }
    var freshness = budget.deadline();
    CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation primaryAfter = null;
    for (var entry : scopes.entrySet()) {
      var anchor = entry.getValue();
      var after = observe(anchor.item(), budget);
      if (!after.incarnationDigest().equals(primaryBefore.incarnationDigest())
          || !after
              .regionOwnerTransferContext()
              .equals(anchor.before().regionOwnerTransferContext())) throw held();
      freshness =
          repository.limitToObservation(
              repository.limitToObservation(freshness, anchor.before()), after);
      if (primaryNamespace.equals(entry.getKey())) primaryAfter = after;
    }
    if (freshness.isExpiredIncludingWallCutoff(clock)) throw held();
    return new ProtectedInventory(Objects.requireNonNull(primaryAfter), freshness);
  }

  private CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation observe(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var value =
        observations.observeForRegionOwnerTransfer(item.transferId(), item.ordinal(), budget);
    if (!repository
            .readCurrent(item.transferId(), item.ordinal())
            .equals(value.regionOwnerTransferContext())
        || value.ownerKind()
            != CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.REGION_OWNER_TRANSFER)
      throw held();
    return value;
  }

  /** Reads every retained origin on the shared authenticated readback connection. */
  private ProtectedInventory readOriginInventory(
      UUID transferId,
      List<CanonicalGameplayCapacityOriginTransferRepository.Item> firstPage,
      String incarnationDigest,
      UUID verificationRound,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayOriginalNewCapacityExecutionOwner reader) {
    var page = firstPage;
    var freshness = budget.deadline();
    CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation primaryAfter = null;
    while (!page.isEmpty()) {
      for (var item : page) {
        budget.check();
        var before = observeOrigin(item, budget);
        if (!before.incarnationDigest().equals(incarnationDigest)) throw held();
        long absoluteDeadline = budget.absoluteDeadlineMillis();
        var actual = reader.readOriginTransferCustody(item, absoluteDeadline);
        var after = observeOrigin(item, budget);
        if (!after.incarnationDigest().equals(incarnationDigest)
            || !after.originTransferContext().equals(before.originTransferContext())) throw held();
        freshness =
            repository.limitToObservation(repository.limitToObservation(freshness, before), after);
        repository.requireLiveObservation(freshness);
        if (verificationRound == null) {
          origins.requireRetainedPhysical(item, actual, incarnationDigest);
        } else {
          origins.retainVerification(item, verificationRound, actual, before, after, budget);
        }
        if (primaryAfter == null) primaryAfter = after;
      }
      page = origins.page(transferId, page.getLast().ordinal());
    }
    repository.requireLiveObservation(freshness);
    return new ProtectedInventory(Objects.requireNonNull(primaryAfter), freshness);
  }

  private CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation observeOrigin(
      CanonicalGameplayCapacityOriginTransferRepository.Item item,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    if (originObservations == null) throw held();
    var value =
        originObservations.observeForOriginTransfer(item.transferId(), item.ordinal(), budget);
    if (!origins.requireCurrent(item, budget).equals(value.originTransferContext())
        || value.ownerKind()
            != CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.ORIGIN_OWNER_TRANSFER)
      throw held();
    return value;
  }

  private static IllegalStateException held() {
    return new IllegalStateException(
        "Normal region handoff requires complete current transfer evidence");
  }
}
