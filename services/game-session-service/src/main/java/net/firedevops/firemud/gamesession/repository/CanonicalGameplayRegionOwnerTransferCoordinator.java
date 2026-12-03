package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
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
    return frozenOriginal(transitionId, deadline, null);
  }

  CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal frozenOriginal(
      UUID transitionId, long deadline, Deadline monotonicDeadline) {
    return repository.within(
        deadline, monotonicDeadline, ignored -> repository.frozenOriginal(transitionId));
  }

  void requireRetainedCommittedOriginal(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline) {
    repository.within(
        deadline,
        monotonicDeadline,
        budget -> {
          capacity.forTransferBudget(budget).requireRetainedCommittedOriginal(source, prior);
          return null;
        });
  }

  /** Runs one lease-owner status operation through the same frozen handoff deadline. */
  <T> T withStatusRepository(
      long deadline, Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return withStatusRepository(deadline, null, operation);
  }

  <T> T withStatusRepository(
      long wallDeadline,
      Deadline monotonicDeadline,
      Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    Objects.requireNonNull(operation, "operation");
    return repository.within(
        wallDeadline,
        monotonicDeadline,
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
    return repository.within(
        wallDeadline,
        monotonicDeadline,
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
      long deadline,
      Deadline monotonicDeadline) {
    repository.within(
        deadline,
        monotonicDeadline,
        ignored -> {
          repository.requireFrozenOriginal(original, source, prior);
          return null;
        });
  }

  UUID resume(
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline) {
    return resume(original, source, prior, deadline, null);
  }

  UUID resume(
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline) {
    return advance(source, prior, deadline, monotonicDeadline, original, null);
  }

  UUID resumeWithSuccessorGrant(
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentSuccessorGrant) {
    return advance(
        source,
        prior,
        deadline,
        monotonicDeadline,
        Objects.requireNonNull(original),
        Objects.requireNonNull(requireCurrentSuccessorGrant));
  }

  /** A bounded step; incomplete progress remains durable and the caller must resume this intent. */
  UUID advance(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline) {
    return advance(source, prior, deadline, null);
  }

  UUID advance(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline) {
    return advance(source, prior, deadline, monotonicDeadline, null, null);
  }

  UUID advanceWithSuccessorGrant(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentSuccessorGrant) {
    return advance(
        source,
        prior,
        deadline,
        monotonicDeadline,
        null,
        Objects.requireNonNull(requireCurrentSuccessorGrant));
  }

  private UUID advance(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus prior,
      long deadline,
      Deadline monotonicDeadline,
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentSuccessorGrant) {
    return repository.within(
        deadline,
        monotonicDeadline,
        budget -> {
          if (original != null) repository.requireFrozenOriginal(original, source, prior);
          Runnable requireGrant =
              requireCurrentSuccessorGrant == null
                  ? null
                  : () -> requireCurrentSuccessorGrant.accept(budget);
          UUID transfer =
              original == null
                  ? repository.begin(source, prior, requireGrant)
                  : original.transferId();
          if (transfer == null) return null;
          var owner = capacity.forTransferBudget(budget);
          for (var item : repository.capture(transfer)) {
            var before = observe(item, budget);
            var dispatch = repository.fenceDispatch(item, before);
            var physical =
                owner.fenceForTransfer(
                    item, dispatch, budget.absoluteDeadlineMillis(), requireGrant);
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
    Objects.requireNonNull(preparation, "timeline preparation");
    return repository.within(
        deadline,
        monotonicDeadline,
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
            repository.requireTerminalOnlyCompletion(transferId, completed);
            return new VerifiedSuccessor(
                installed,
                CanonicalGameplayRegionOwnerTransferRepository.Freshness.forOperation(budget));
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
                return new VerifiedSuccessor(
                    installed,
                    requireCompletedInventory(
                        transferId, completed, completedFirst, budget, reader));
              });
          verified.freshness().requireLive(clock);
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
    return repository.within(
        deadline,
        monotonicDeadline,
        budget -> readCompleted(transferId, ownerInstance, correlation, budget));
  }

  VerifiedSuccessor recoverCompleted(
      UUID transferId,
      String ownerInstance,
      String correlation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    return repository.withinAdmitted(
        budget, admitted -> readCompleted(transferId, ownerInstance, correlation, admitted));
  }

  private VerifiedSuccessor readCompleted(
      UUID transferId,
      String ownerInstance,
      String correlation,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var completed = repository.completedSuccessor(transferId, ownerInstance, correlation);
    var firstPage = repository.completedPage(transferId, -1);
    if (firstPage.isEmpty()) {
      repository.requireTerminalOnlyCompletion(transferId, completed);
      return new VerifiedSuccessor(
          completed.status(),
          CanonicalGameplayRegionOwnerTransferRepository.Freshness.forOperation(budget));
    }
    var freshness =
        capacity
            .forTransferBudget(budget)
            .withTransferReadback(reader ->
                requireCompletedInventory(transferId, completed, firstPage, budget, reader));
    freshness.requireLive(clock);
    return new VerifiedSuccessor(completed.status(), freshness);
  }

  /** Rechecks a nonempty completed transfer without mutation or a second operation budget. */
  private CanonicalGameplayRegionOwnerTransferRepository.Freshness requireCompletedInventory(
      UUID transferId,
      CanonicalGameplayRegionOwnerTransferRepository.CompletedTransfer completed,
      List<CanonicalGameplayRegionOwnerTransferRepository.Item> firstPage,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayOriginalNewCapacityExecutionOwner reader) {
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
    if (!inventory.primaryAfter().incarnationDigest().equals(completed.incarnationDigest())
        || !completed.equals(
            repository.completedSuccessor(
                transferId,
                completed.status().ownerInstanceId(),
                completed.status().leaseTokenCorrelation()))
        || inventory.freshness().isExpired(clock)) {
      throw held();
    }
    return inventory.freshness();
  }

  record VerifiedSuccessor(
      CanonicalGameplayRegionRuntimeStatus status,
      CanonicalGameplayRegionOwnerTransferRepository.Freshness freshness) {}

  private record NamespaceAnchor(
      CanonicalGameplayRegionOwnerTransferRepository.Item item,
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation before) {}

  private record ProtectedInventory(
      CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation primaryAfter,
      CanonicalGameplayRegionOwnerTransferRepository.Freshness freshness) {}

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
        repository.requireRetainedPhysical(
            item, reader.readTransferFence(item, budget.absoluteDeadlineMillis()));
      }
      page = nextPage.apply(page.getLast().ordinal());
    }
    var freshness = CanonicalGameplayRegionOwnerTransferRepository.Freshness.forOperation(budget);
    CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation primaryAfter = null;
    for (var entry : scopes.entrySet()) {
      var anchor = entry.getValue();
      var after = observe(anchor.item(), budget);
      if (!after.incarnationDigest().equals(primaryBefore.incarnationDigest())
          || !after
              .regionOwnerTransferContext()
              .equals(anchor.before().regionOwnerTransferContext())) throw held();
      freshness = freshness.limitTo(anchor.before()).limitTo(after);
      if (primaryNamespace.equals(entry.getKey())) primaryAfter = after;
    }
    if (freshness.isExpired(clock)) throw held();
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
