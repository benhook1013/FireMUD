package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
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

  CanonicalGameplayRegionOwnerTransferCoordinator(
      DSLContext dsl,
      Clock clock,
      CanonicalGameplayRegionOwnerTransferRepository repository,
      CanonicalGameplayOriginalNewCapacityExecutionOwner capacity,
      CanonicalGameplayProtectedIncarnationReceiver observations) {
    this.dsl = Objects.requireNonNull(dsl);
    this.clock = Objects.requireNonNull(clock);
    this.repository = Objects.requireNonNull(repository);
    this.capacity = Objects.requireNonNull(capacity);
    this.observations = Objects.requireNonNull(observations);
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
          var owner = capacity.forTransferBudget(budget);
          for (var item : repository.capture(transfer)) {
            var before = observe(item, budget);
            var dispatch = repository.fenceDispatch(item, before);
            var physical = owner.fenceForTransfer(item, dispatch, budget.deadline(), requireGrant);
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
            var actual = owner.readTransferFence(item, budget.deadline());
            var after = observe(item, budget);
            repository.retainVerification(item, actual, before, after);
          }
          if (!repository.finishVerification(transfer)) throw held();
          return transfer;
        });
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
    return repository.within(
        deadline,
        budget -> {
          var first = repository.page(transferId, -1);
          if (first.isEmpty()) {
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
          var verified =
              owner.withTransferReadback(reader -> {
                var before = observe(first.getFirst(), budget);
                // Keep one authenticated non-reconnecting connection across verification and SQL
                // commit.
                var inventory =
                    readProtectedInventory(
                        first,
                        ordinal -> repository.page(transferId, ordinal),
                        before,
                        budget,
                        reader);
                var after = inventory.primaryAfter();
                var proof = repository.qualify(transferId, before, after, inventory.freshness());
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
                if (completedFirst.isEmpty()) throw held();
                return requireCompletedInventory(
                    transferId, completed, completedFirst, budget, reader, false);
              });
          repository.requireLiveObservation(verified.freshness());
          return verified;
        });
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
    if (firstPage.isEmpty()) {
      return new VerifiedSuccessor(
          repository.requireTerminalOnlyCompletion(transferId, completed, allowCommittedProgress),
          budget.deadline());
    }
    var verified =
        capacity
            .forTransferBudget(budget)
            .withTransferReadback(reader ->
                requireCompletedInventory(
                    transferId, completed, firstPage, budget, reader, allowCommittedProgress));
    repository.requireLiveObservation(verified.freshness());
    return verified;
  }

  /** Rechecks a nonempty completed transfer without mutation or a second operation budget. */
  private VerifiedSuccessor requireCompletedInventory(
      UUID transferId,
      CanonicalGameplayRegionOwnerTransferRepository.CompletedTransfer completed,
      List<CanonicalGameplayRegionOwnerTransferRepository.Item> firstPage,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayOriginalNewCapacityExecutionOwner reader,
      boolean allowCommittedProgress) {
    var first = firstPage.getFirst();
    var before = observe(first, budget);
    if (!before.incarnationDigest().equals(completed.incarnationDigest())) throw held();
    var inventory =
        readProtectedInventory(
            firstPage,
            ordinal -> repository.completedPage(transferId, ordinal),
            before,
            budget,
            reader);
    if (!inventory.primaryAfter().incarnationDigest().equals(completed.incarnationDigest())) {
      throw held();
    }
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
    if (!matches || inventory.freshness().isExpiredIncludingWallCutoff(clock)) {
      throw held();
    }
    return new VerifiedSuccessor(current.status(), inventory.freshness());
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

  private static IllegalStateException held() {
    return new IllegalStateException(
        "Normal region handoff requires complete current transfer evidence");
  }
}
