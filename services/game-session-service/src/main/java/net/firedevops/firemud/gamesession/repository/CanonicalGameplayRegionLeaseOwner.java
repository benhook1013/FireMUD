package net.firedevops.firemud.gamesession.repository;

import io.grpc.Context;
import io.grpc.Deadline;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayActorOrigins;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventoryEntry;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingProvisionalCasEvidence;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingRegionBridgeObligation;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRuntimeActorReference;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayBindingInventoryRepository.RegionTransferTopologyCandidate;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
import net.firedevops.firemud.gamesession.service.CanonicalRegionBootstrapAssignmentResolver;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Manually composed owner for an authenticated initial-placement region assignment. It installs
 * region ownership and supplies only same-installation, same-grant capabilities to the selected
 * first-NEW session-binding bridge.
 */
final class CanonicalGameplayRegionLeaseOwner {
  static final String TRANSFER_REQUIRED =
      "Replacing an installed Game Session region owner requires the frozen transfer protocol";

  /**
   * Package-private placement port. Production reads World's authenticated initial placement; the
   * pre-v1 run-owned fixture stand-in (ADR 0185 waiver) supplies its fixture lifecycle and start
   * room instead. Either result is still revalidated at every binding gate.
   */
  @FunctionalInterface
  interface PlacementSource {
    CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolve(
        CanonicalInitialPlayerLocationRequest request, Deadline operationDeadline);

    default CanonicalRegionBootstrapAssignmentResolver.Assignment readCurrentRegion(
        CanonicalGameplayRegionRuntimeStatusRepository.Source source, Deadline deadline) {
      throw unavailable();
    }

    static PlacementSource world(CanonicalInitialPlayerLocationRegionResolver resolver) {
      Objects.requireNonNull(resolver, "worldRegionResolver");
      return new PlacementSource() {
        @Override
        public CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolve(
            CanonicalInitialPlayerLocationRequest request, Deadline deadline) {
          return deadline == null ? resolver.resolve(request) : resolver.resolve(request, deadline);
        }

        @Override
        public CanonicalRegionBootstrapAssignmentResolver.Assignment readCurrentRegion(
            CanonicalGameplayRegionRuntimeStatusRepository.Source source, Deadline deadline) {
          return resolver.resolveCurrentRegion(
              source.lifecycleRequest(), source.canonicalRegionId(), deadline);
        }
      };
    }
  }

  private final CanonicalGameplayBindingInventoryRepository bindingInventory;
  private final CanonicalGameplayRegionRuntimeStatusRepository statusRepository;
  private final CanonicalGameplayRegionLeaseRedisOwner redisOwner;
  private final CanonicalGameplayRegionIncarnationSource incarnationSource;
  private final PlacementSource placementSource;
  private final RuntimeIdentity runtimeIdentity;
  private final Duration leaseTtl;
  private final Clock clock;
  private final boolean deadlineBoundInstallation;
  private final RegionalLeaseOwner scheduler;

  /** The playable-dev scheduler owns every successor lease, including on process restart. */
  CanonicalGameplayRegionLeaseOwner scheduledBy(RegionalLeaseOwner scheduler) {
    return new CanonicalGameplayRegionLeaseOwner(
        bindingInventory,
        statusRepository,
        redisOwner,
        incarnationSource,
        placementSource,
        runtimeIdentity,
        leaseTtl,
        clock,
        deadlineBoundInstallation,
        Objects.requireNonNull(scheduler));
  }

  RegionalLeaseOwner scheduler() {
    return scheduler;
  }

  CanonicalGameplayRegionLeaseOwner(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      CanonicalGameplayRegionIncarnationSource incarnationSource,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      RuntimeIdentity runtimeIdentity,
      Duration leaseTtl,
      Clock clock) {
    this(
        bindingInventory,
        statusRepository,
        redisOwner,
        incarnationSource,
        PlacementSource.world(worldRegionResolver),
        runtimeIdentity,
        leaseTtl,
        clock,
        false);
  }

  CanonicalGameplayRegionLeaseOwner(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      CanonicalGameplayRegionIncarnationSource incarnationSource,
      CanonicalInitialPlayerLocationRegionResolver worldRegionResolver,
      RuntimeIdentity runtimeIdentity,
      Duration leaseTtl,
      Clock clock,
      boolean deadlineBoundInstallation) {
    this(
        bindingInventory,
        statusRepository,
        redisOwner,
        incarnationSource,
        PlacementSource.world(worldRegionResolver),
        runtimeIdentity,
        leaseTtl,
        clock,
        deadlineBoundInstallation);
  }

  CanonicalGameplayRegionLeaseOwner(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      CanonicalGameplayRegionIncarnationSource incarnationSource,
      PlacementSource placementSource,
      RuntimeIdentity runtimeIdentity,
      Duration leaseTtl,
      Clock clock,
      boolean deadlineBoundInstallation) {
    this(
        bindingInventory,
        statusRepository,
        redisOwner,
        incarnationSource,
        placementSource,
        runtimeIdentity,
        leaseTtl,
        clock,
        deadlineBoundInstallation,
        null);
  }

  private CanonicalGameplayRegionLeaseOwner(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      CanonicalGameplayRegionIncarnationSource incarnationSource,
      PlacementSource placementSource,
      RuntimeIdentity runtimeIdentity,
      Duration leaseTtl,
      Clock clock,
      boolean deadlineBoundInstallation,
      RegionalLeaseOwner scheduler) {
    this.scheduler = scheduler;
    this.deadlineBoundInstallation = deadlineBoundInstallation;
    this.bindingInventory = Objects.requireNonNull(bindingInventory, "bindingInventory");
    this.statusRepository = Objects.requireNonNull(statusRepository, "statusRepository");
    this.redisOwner = Objects.requireNonNull(redisOwner, "redisOwner");
    this.incarnationSource = Objects.requireNonNull(incarnationSource, "incarnationSource");
    this.placementSource = Objects.requireNonNull(placementSource, "placementSource");
    this.runtimeIdentity = Objects.requireNonNull(runtimeIdentity, "runtimeIdentity");
    this.leaseTtl = Objects.requireNonNull(leaseTtl, "leaseTtl");
    if (leaseTtl.isZero() || leaseTtl.isNegative()) {
      throw new IllegalArgumentException("leaseTtl must be positive");
    }
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /**
   * Installs a new per-region durable executor fence under a live Redis grant. No bridge ACK or
   * admission capability is returned by this operation.
   */
  Installation installForTransition(
      UUID transitionId, CanonicalInitialPlayerLocationRequest worldRequest) {
    return installForTransition(null, transitionId, worldRequest);
  }

  /** Installs another binding under a still-current private region grant. */
  Installation installForTransition(
      Installation existingRegionInstallation,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest) {
    return installForTransition(
        existingRegionInstallation, transitionId, worldRequest, null, Long.MAX_VALUE);
  }

  /**
   * Explicit normal handoff, using actual acquire/install/revalidation and transfer-purpose proof.
   */
  Installation installForTransition(
      Installation existingRegionInstallation,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long absoluteDeadlineMillis) {
    requireNoAmbientTransaction();
    if (transferOwner == null
        && !deadlineBoundInstallation
        && absoluteDeadlineMillis != Long.MAX_VALUE) {
      throw unavailable();
    }
    boolean reusesTransferredRegion =
        existingRegionInstallation != null && existingRegionInstallation.completedTransfer != null;
    if ((!deadlineBoundInstallation && !reusesTransferredRegion) || transferOwner != null) {
      OperationDeadline handoffDeadline =
          transferOwner == null ? null : OperationDeadline.start(clock, absoluteDeadlineMillis);
      return installForTransition(
          existingRegionInstallation,
          transitionId,
          worldRequest,
          transferOwner,
          handoffDeadline,
          bindingInventory,
          statusRepository,
          redisOwner,
          null);
    }
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
        clock,
        OperationDeadline.start(clock, absoluteDeadlineMillis),
        budget ->
            installForTransition(
                existingRegionInstallation,
                transitionId,
                worldRequest,
                null,
                budget.deadline(),
                bindingInventory.forBudget(budget),
                statusRepository.forBudget(budget),
                redisOwner.forInstallation(clock, budget),
                budget),
        null);
  }

  private Installation installForTransition(
      Installation existingRegionInstallation,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline handoffDeadline,
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(transitionId, "transitionId");
    Objects.requireNonNull(worldRequest, "worldRequest");
    if (handoffDeadline != null && (Context.current().isCancelled() || handoffDeadline.isExpired()))
      throw unavailable();
    // A prior advance may have retained the positive SQL result before a later observation
    // failed. Recover only its captured original, never synthetic provisional authority.
    var frozenOriginal =
        transferOwner != null && existingRegionInstallation == null
            ? transferOwner.frozenOriginal(transitionId, handoffDeadline)
            : null;
    var selectedOriginal =
        transferOwner == null || existingRegionInstallation != null
            ? new CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation(
                null, null)
            : readInstallationInventory(
                bindingInventory,
                transferOwner,
                handoffDeadline,
                inventory ->
                    frozenOriginal == null
                        ? inventory.readRegionTransferOriginal(transitionId, null)
                        : inventory.readFrozenRegionTransferOriginal(frozenOriginal));
    var transferTopologyCandidate = selectedOriginal.topologyCandidate();
    var retainedOriginal = selectedOriginal.committedSource();
    CanonicalGameplayBindingProvisionalCasEvidence evidence =
        retainedOriginal != null || transferTopologyCandidate != null
            ? null
            : readInstallationInventory(
                bindingInventory,
                transferOwner,
                handoffDeadline,
                inventory -> readCurrentProvisionalEvidence(inventory, transitionId));
    ResolvedBridgeSource initialResolved =
        retainedOriginal != null
            ? resolveExactBridgeSource(
                worldRequest,
                retainedOriginal.candidate().bindingIdentity(),
                grpcDeadline(handoffDeadline))
            : transferTopologyCandidate != null
                ? resolveExactBridgeSource(
                    worldRequest,
                    transferTopologyCandidate.candidate().bindingIdentity(),
                    grpcDeadline(handoffDeadline))
                : resolveExactBridgeSource(
                    worldRequest, evidence.candidate().identity(), grpcDeadline(handoffDeadline));
    CanonicalGameplayRegionRuntimeStatusRepository.Source source = initialResolved.source;
    CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation =
        readInstallationIncarnation(transferOwner, handoffDeadline, admittedBudget, source);
    long expectedRegionEpoch =
        exactExpectedRegionEpoch(
            retainedOriginal != null
                ? retainedOriginal.candidate().bindingIdentity().regionEpoch()
                : transferTopologyCandidate != null
                    ? transferTopologyCandidate.candidate().bindingIdentity().regionEpoch()
                    : evidence.candidate().identity().regionEpoch());
    CanonicalGameplayRegionRuntimeStatus prior =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                repository -> repository.find(source))
            .orElse(null);
    // A terminal source is topology evidence only; it cannot create a timeline or first owner.
    if ((retainedOriginal != null || transferTopologyCandidate != null) && prior == null)
      throw unavailable();
    if (prior == null && expectedRegionEpoch != 1L) throw unavailable();
    if (prior != null && (prior.paused() || prior.regionEpoch() != expectedRegionEpoch)) {
      throw unavailable();
    }
    if (retainedOriginal != null && frozenOriginal == null) {
      transferOwner.requireRetainedCommittedOriginal(retainedOriginal, prior, handoffDeadline);
    }
    if (frozenOriginal != null) {
      if (prior == null || retainedOriginal != null && retainedOriginal.finalReceipt().isEmpty()) {
        throw unavailable();
      }
      transferOwner.requireFrozenOriginal(frozenOriginal, source, prior, handoffDeadline);
    }
    CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner =
        transferOwner == null ? redisOwner : redisOwner.forHandoffDeadline(clock, handoffDeadline);
    UUID transferId = null;
    CompletedTransfer completedInstallationTransfer = null;
    OperationDeadline transferFreshness = null;
    PendingTransfer pending = null;
    CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation
        transferSource = retainedOriginal;
    CanonicalGameplayOriginalNewCandidate transferCandidate =
        retainedOriginal != null
            ? retainedOriginal.candidate()
            : transferTopologyCandidate == null ? null : transferTopologyCandidate.candidate();

    CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation;
    CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant;
    boolean reusingRegionGrant = false;
    boolean recoveringRetainedGrant = false;
    CanonicalGameplayRegionRuntimeStatus retainedRecoveryStatus = null;
    if (prior == null) {
      if (existingRegionInstallation != null) throw unavailable();
      if (transferOwner == null && admittedBudget != null) {
        requireInitialInstallationLeaseWindow(admittedBudget);
      }
      preparation =
          withTransferStatusRepository(
                  statusRepository,
                  transferOwner,
                  handoffDeadline,
                  repository -> repository.findTimelinePreparation(source))
              .orElse(null);
      // Without an owner row no tick has run and nobody was admitted. Another attempt's
      // unfinished start then gives its place to this one, and can no longer finish.
      boolean replacing = preparation != null && !preparation.transitionId().equals(transitionId);
      if (preparation == null || replacing) {
        CanonicalGameplayRegionLeaseRedisOwner.TimelineAbsenceProof absenceProof =
            replacing
                ? handoffRedisOwner.requireReplaceableStart(
                    source,
                    incarnation,
                    withTransferStatusRepository(
                        statusRepository,
                        transferOwner,
                        handoffDeadline,
                        repository -> repository.findStartLineage(source)))
                : handoffRedisOwner.requireTimelineAbsent(source, incarnation);
        preparation =
            withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                repository ->
                    repository.prepareInitialTimeline(
                        evidence,
                        worldRequest,
                        initialResolved.resolvedRegion,
                        source,
                        incarnation,
                        absenceProof,
                        clock.instant()));
      }
      if (!statusRepository.matchesTimelinePreparation(
              preparation,
              evidence,
              worldRequest,
              initialResolved.resolvedRegion,
              source,
              incarnation)
          || preparation.phase()
              == CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED
          // Redis initialized but no owner row committed. A fresh grant could never match the
          // original token, so only a later attempt can take this start's place.
          || preparation.phase()
              == CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase
                  .REDIS_INITIALIZED) {
        throw unavailable();
      }
      var lineage =
          withTransferStatusRepository(
              statusRepository,
              transferOwner,
              handoffDeadline,
              repository -> repository.findStartLineage(source));
      final UUID claimGeneration;
      try (CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization session =
          handoffRedisOwner.prepareTimelineInitialization(
              preparation, lineage, leaseTtl, runtimeIdentity)) {
        var initializationPreparation = preparation;
        // A transfer reuses the prepared session's permit for its pre-claim reads and claim;
        // ordinary installation already runs inside its own admitted budget.
        java.util.function.Function<
                CanonicalGameplayOriginalNewCapacityExecutionBudget,
                Optional<
                    CanonicalGameplayRegionRuntimeStatusRepository.InitialInitializationPermit>>
            claim =
                budget -> {
                  CanonicalGameplayBindingProvisionalCasEvidence beforeClaimEvidence =
                      readInstallationInventory(
                          bindingInventory,
                          transferOwner,
                          handoffDeadline,
                          budget,
                          inventory -> readCurrentProvisionalEvidence(inventory, transitionId));
                  bindingInventory.requireSameProvisionalSource(evidence, beforeClaimEvidence);
                  ResolvedBridgeSource beforeClaimWorld =
                      resolveExactBridgeSource(
                          worldRequest,
                          beforeClaimEvidence.candidate().identity(),
                          grpcDeadline(handoffDeadline));
                  requireSameSource(source, beforeClaimWorld.source);
                  CanonicalGameplayRegionIncarnationSource.StableEvidence beforeClaimIncarnation =
                      readInstallationIncarnation(budget == null ? admittedBudget : budget, source);
                  requireSameIncarnation(incarnation, beforeClaimIncarnation);
                  if (!statusRepository.matchesTimelinePreparation(
                      initializationPreparation,
                      beforeClaimEvidence,
                      worldRequest,
                      beforeClaimWorld.resolvedRegion,
                      source,
                      beforeClaimIncarnation)) {
                    throw unavailable();
                  }
                  return withTransferStatusRepository(
                      statusRepository,
                      transferOwner,
                      handoffDeadline,
                      budget,
                      repository ->
                          repository.beginInitialTimeline(
                              initializationPreparation,
                              clock.instant(),
                              bindingInventory,
                              beforeClaimEvidence,
                              session::requireBeforeRedisCutoff));
                };
        // The claim is single-use: any failure after it ends this attempt's start.
        var permit =
            transferOwner == null ? claim.apply(null) : session.runWithinRetainedPermit(claim);
        grant = session.initialize(permit.orElse(null));
        claimGeneration =
            permit
                .map(
                    CanonicalGameplayRegionRuntimeStatusRepository.InitialInitializationPermit
                        ::generation)
                .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
      }
      handoffRedisOwner.verifyInitializedTimeline(grant, preparation);
      requireSameIncarnation(
          incarnation,
          readInstallationIncarnation(transferOwner, handoffDeadline, admittedBudget, source));
      ResolvedBridgeSource afterInitWorld =
          resolveExactBridgeSource(
              worldRequest, evidence.candidate().identity(), grpcDeadline(handoffDeadline));
      requireSameSource(source, afterInitWorld.source);
      bindingInventory.requireSameProvisionalSource(
          evidence,
          readInstallationInventory(
              bindingInventory,
              transferOwner,
              handoffDeadline,
              inventory -> readCurrentProvisionalEvidence(inventory, transitionId)));
      var redisInitializedPreparation = preparation;
      preparation =
          withTransferStatusRepository(
              statusRepository,
              transferOwner,
              handoffDeadline,
              repository ->
                  repository.markRedisInitialized(
                      redisInitializedPreparation,
                      claimGeneration,
                      grant.tokenCorrelation(),
                      CanonicalGameplayRegionBindingBridgeProofs.initialMetaDigest(
                          redisInitializedPreparation.tenantRegionTag(),
                          redisInitializedPreparation.operationId(),
                          redisInitializedPreparation.sourceDigest()),
                      clock.instant()));
    } else {
      preparation =
          withTransferStatusRepository(
                  statusRepository,
                  transferOwner,
                  handoffDeadline,
                  repository -> repository.findTimelinePreparation(source))
              .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
      boolean sameInitializationAttempt =
          evidence != null && preparation.transitionId().equals(transitionId);
      boolean matchesInitialization =
          sameInitializationAttempt
              ? statusRepository.matchesTimelinePreparation(
                  preparation,
                  evidence,
                  worldRequest,
                  initialResolved.resolvedRegion,
                  source,
                  incarnation)
              : statusRepository.matchesInstalledTimelineInitialization(
                  preparation, source, incarnation);
      boolean installedPreparation =
          preparation.phase()
              == CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase.INSTALLED;
      // Only a generation-qualified original attempt may finish a partial installation.
      boolean recoverableOriginalPreparation =
          existingRegionInstallation == null
              && sameInitializationAttempt
              && preparation.phase()
                  == CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase
                      .REDIS_INITIALIZED
              && preparation.hasInitializationClaimGeneration();
      if (!matchesInitialization || (!installedPreparation && !recoverableOriginalPreparation)) {
        throw unavailable();
      }
      boolean mayRecoverRetainedGrant =
          existingRegionInstallation == null
              && sameInitializationAttempt
              && expectedRegionEpoch == 1L
              && runtimeIdentity.service().equals(prior.ownerService())
              && runtimeIdentity.serviceInstanceId().equals(prior.ownerInstanceId())
              && preparation.leaseTokenCorrelation().equals(prior.leaseTokenCorrelation());
      Optional<CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant> retainedGrant =
          mayRecoverRetainedGrant
              ? handoffRedisOwner.readRetainedInitialGrant(preparation, prior, runtimeIdentity)
              : Optional.empty();
      if (!installedPreparation && (!mayRecoverRetainedGrant || retainedGrant.isEmpty())) {
        throw unavailable();
      }
      if (retainedGrant.isPresent()) {
        grant = retainedGrant.orElseThrow();
        handoffRedisOwner.requireCurrent(grant);
        handoffRedisOwner.verifyInitializedTimeline(
            grant, preparation, prior.lastCommittedTickId());
        // The timeline marker follows the current owner, including a successor. Requalify any
        // retained transfer before the live token can supply an installation.
        record RetainedGrantStatus(
            CanonicalGameplayRegionRuntimeStatus status, Optional<UUID> completedTransfer) {}
        var retainedStatus =
            withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                repository -> {
                  var current =
                      repository
                          .find(source)
                          .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
                  var completed = repository.findCompletedTransfer(prior);
                  if (completed.isPresent() && !installedPreparation) throw unavailable();
                  requireInstallationStatus(prior, current, completed.isPresent());
                  return new RetainedGrantStatus(current, completed);
                });
        if (retainedStatus.completedTransfer().isPresent()) {
          if (transferOwner == null) throw unavailable();
          completedInstallationTransfer =
              new CompletedTransfer(
                  retainedStatus.completedTransfer().orElseThrow(), transferOwner);
          var verified =
              recheckServingSuccessor(
                  completedInstallationTransfer,
                  grant,
                  retainedStatus.status(),
                  handoffDeadline,
                  admittedBudget);
          transferFreshness = handoffDeadline.withLimit(verified.freshness());
          retainedRecoveryStatus = verified.status();
        }
        recoveringRetainedGrant = true;
      } else if (existingRegionInstallation == null) {
        // Compatibility calls may create the first owner or recover its exact retained live grant,
        // but replacing an installed owner requires the explicit frozen transfer protocol.
        if (transferOwner == null) throw new IllegalStateException(TRANSFER_REQUIRED);
        if (transferCandidate == null) {
          transferCandidate =
              readInstallationInventory(
                  bindingInventory,
                  transferOwner,
                  handoffDeadline,
                  inventory ->
                      inventory.readRegionTransferOriginalCandidate(transitionId, evidence));
        }
        CanonicalGameplayOriginalNewCandidate pinnedTransferCandidate = transferCandidate;
        var currentPredecessor =
            withTransferStatusRepository(
                    statusRepository,
                    transferOwner,
                    handoffDeadline,
                    repository -> repository.find(source))
                .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
        requireCurrentSuccessorOwnerStatus(source, prior, currentPredecessor);
        // For scheduled regions the scheduler already won the fresh-token acquisition.
        // Never acquire behind its back, including while it is settling an open batch.
        grant =
            scheduler == null
                ? handoffRedisOwner.acquire(source, expectedRegionEpoch, leaseTtl, runtimeIdentity)
                : awaitScheduledGrant(source, expectedRegionEpoch, handoffDeadline);
        pending =
            new PendingTransfer(
                this,
                new UnqualifiedAdvance(frozenOriginal),
                transferOwner,
                transitionId,
                worldRequest,
                evidence,
                source,
                incarnation,
                preparation,
                expectedRegionEpoch,
                currentPredecessor,
                grant,
                pinnedTransferCandidate);
        try {
          handoffRedisOwner.requireGrantScope(grant, source, expectedRegionEpoch, runtimeIdentity);
          requireSameSource(
              source,
              resolveCurrentInstallationSource(
                  bindingInventory,
                  worldRequest,
                  evidence,
                  transferSource,
                  transferTopologyCandidate,
                  transferOwner,
                  handoffDeadline));
          requireSameIncarnation(
              incarnation,
              readInstallationIncarnation(transferOwner, handoffDeadline, admittedBudget, source));
          pending = refreshPendingPredecessor(pending, handoffDeadline);
          handoffRedisOwner.verifyInitializedTimeline(
              grant, preparation, pending.prior().lastCommittedTickId());
          handoffRedisOwner.requireCurrent(grant);
          pending = qualifyPendingAdvance(pending, handoffRedisOwner, handoffDeadline);
          transferId = ((QualifiedAdvance) pending.advance()).transferId();
          requirePreEnrollmentAdvance(transferTopologyCandidate, transferId);
        } catch (RuntimeException failure) {
          throw new FrozenTransferUnconfirmed(pending, failure);
        }
        // A frozen or terminal original can supply topology without bridge admission authority.
        try {
          pending = pinPendingFrozenOriginal(pending, handoffDeadline);
          var observed = readPendingTransferOriginal(pending, handoffDeadline);
          transferTopologyCandidate = observed.topologyCandidate();
          transferSource = observed.committedSource();
        } catch (RuntimeException failure) {
          throw new FrozenTransferUnconfirmed(pending, failure);
        }
      } else {
        requireReusableRegionGrant(
            existingRegionInstallation,
            source,
            incarnation,
            prior,
            expectedRegionEpoch,
            statusRepository,
            transferOwner,
            handoffDeadline,
            handoffRedisOwner);
        grant = existingRegionInstallation.grant;
        completedInstallationTransfer = existingRegionInstallation.completedTransfer;
        reusingRegionGrant = true;
      }
    }
    boolean reusingServingSuccessor =
        reusingRegionGrant && completedInstallationTransfer != null && !recoveringRetainedGrant;
    CanonicalGameplayRegionRuntimeStatus reusedStatus =
        retainedRecoveryStatus == null ? prior : retainedRecoveryStatus;
    try {
      if (reusingRegionGrant) {
        handoffRedisOwner.requireGrantScope(
            grant, existingRegionInstallation.source, expectedRegionEpoch, runtimeIdentity);
      } else {
        handoffRedisOwner.requireGrantScope(grant, source, expectedRegionEpoch, runtimeIdentity);
      }
      CanonicalGameplayRegionRuntimeStatusRepository.Source afterAcquire =
          resolveCurrentInstallationSource(
              bindingInventory,
              worldRequest,
              evidence,
              transferSource,
              transferTopologyCandidate,
              transferOwner,
              handoffDeadline);
      requireSameSource(source, afterAcquire);
      // Response and SQL latency consume the renewed grant, never extend its authority.
      var installDeadline =
          transferOwner == null ? handoffDeadline : renewedInstallationDeadline(handoffDeadline);
      if (!recoveringRetainedGrant) {
        if (transferOwner == null && prior == null && admittedBudget != null) {
          // Redis begins renewal after this observation, so its earliest expiry must
          // cover the entire bounded initial SQL installation.
          requireInitialInstallationLeaseWindow(admittedBudget);
        }
        if (reusingServingSuccessor) {
          var verified =
              recheckServingSuccessor(
                  completedInstallationTransfer, grant, prior, handoffDeadline, admittedBudget);
          transferFreshness = handoffDeadline.withLimit(verified.freshness());
          reusedStatus = verified.status();
          handoffRedisOwner.renew(grant, leaseTtl, clock, transferFreshness);
        } else if (pending != null && scheduler != null) {
          requireScheduledGrant(grant, installDeadline);
          handoffRedisOwner
              .withGrantDeadline(clock, installDeadline)
              .renewForTransfer(grant, leaseTtl);
        } else {
          handoffRedisOwner.renew(grant, leaseTtl);
        }
      }
      handoffRedisOwner.requireCurrent(grant);
      requireSameIncarnation(
          incarnation,
          readInstallationIncarnation(transferOwner, handoffDeadline, admittedBudget, source));
      if (pending != null) pending = refreshPendingPredecessor(pending, handoffDeadline);
      var installationPrior = pending == null ? reusedStatus : pending.prior();
      handoffRedisOwner.verifyInitializedTimeline(
          grant,
          preparation,
          installationPrior == null ? -1L : installationPrior.lastCommittedTickId());

      if (handoffDeadline != null && handoffDeadline.isExpired()) throw unavailable();
      var prepareCurrentSourceCheck =
          prepareInstallationSourceCheck(
              worldRequest, evidence, source, transferSource, transferTopologyCandidate);
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant =
          budget -> handoffRedisOwner.forInstallation(clock, budget).requireCurrent(grant);
      boolean replacingOwner =
          prior != null && !prior.leaseTokenCorrelation().equals(grant.tokenCorrelation());
      // The first owner and its finished start commit together.
      var handoffPreparation =
          pending != null || replacingOwner || prior == null ? preparation : null;
      var provisionalSource =
          transferOwner != null
              ? provisionalInstallationSource(evidence, transferSource, transferTopologyCandidate)
              : null;
      CanonicalGameplayRegionRuntimeStatus installed;
      if (transferId != null) {
        var successor =
            transferOwner.install(
                transferId,
                source,
                installationPrior,
                grant.tokenCorrelation(),
                grant.ownerService(),
                grant.ownerInstanceId(),
                installDeadline,
                preparation,
                provisionalSource,
                prepareCurrentSourceCheck,
                requireCurrentGrant);
        installed = successor.status();
        completedInstallationTransfer = new CompletedTransfer(transferId, transferOwner);
        transferFreshness = successor.freshness();
      } else {
        installed =
            recoveringRetainedGrant || completedInstallationTransfer != null
                ? installationPrior
                : withInstallationStatusRepository(
                    statusRepository,
                    transferOwner,
                    installDeadline,
                    prepareCurrentSourceCheck,
                    requireCurrentGrant,
                    repository ->
                        repository.installOwner(
                            source,
                            expectedRegionEpoch,
                            installationPrior,
                            grant.tokenCorrelation(),
                            grant.ownerService(),
                            grant.ownerInstanceId(),
                            clock.instant(),
                            null,
                            handoffPreparation,
                            provisionalSource));
      }
      if (pending != null && scheduler != null) requireScheduledGrant(grant, installDeadline);
      // A terminal (committed or aborted) source is topology only and carries no provisional
      // evidence into the installation.
      return verifyInstallation(
              bindingInventory,
              statusRepository,
              redisOwner,
              transitionId,
              worldRequest,
              transferTopologyCandidate == null && transferSource == null ? evidence : null,
              source,
              incarnation,
              preparation,
              grant,
              installed,
              transferSource,
              transferTopologyCandidate,
              transferOwner,
              completedInstallationTransfer,
              handoffPreparation != null
                  || reusingRegionGrant
                  || completedInstallationTransfer != null,
              transferFreshness,
              recoveringRetainedGrant ? handoffDeadline : installDeadline,
              admittedBudget,
              reusingServingSuccessor
                  ? InstallationVerification.SERVING_SUCCESSOR
                  : recoveringRetainedGrant
                      ? completedInstallationTransfer == null
                          ? InstallationVerification.RETAINED_GRANT
                          : InstallationVerification.RECOVERED_TRANSFER
                      : InstallationVerification.EXACT)
          .installation();
    } catch (RuntimeException failure) {
      if (pending == null) throw failure;
      throw new TransferCompletionUnconfirmed(pending, failure);
    }
  }

  /** A readiness check only. No player binding or authority survives this call. */
  void awaitRestart(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long epoch,
      Deadline deadline,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant held) {
    if (scheduler == null) return;
    var limit = OperationDeadline.start(clock, Long.MAX_VALUE).withLimit(deadline);
    requestDiscovery(source, epoch, limit);
    // A handed-off PLAY grant can be active but can never be lent for a fresh transfer.
    awaitScheduledGrant(
        clock,
        limit,
        () ->
            held != null && held.regionEpoch() == epoch && scheduler.isActive(held)
                ? Optional.of(held)
                : scheduler.forTransfer(source, epoch, runtimeIdentity));
  }

  private CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant awaitScheduledGrant(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long epoch,
      OperationDeadline limit) {
    requestDiscovery(source, epoch, limit);
    return awaitScheduledGrant(
        clock, limit, () -> scheduler.forTransfer(source, epoch, runtimeIdentity));
  }

  private void requestDiscovery(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      long epoch,
      OperationDeadline limit) {
    if (limit.isExpiredIncludingWallCutoff(clock) || Context.current().isCancelled())
      throw new OrdinaryGameplayAdmissionOwner.RegionStartingException();
    scheduler.requestTransfer(source, epoch);
  }

  /** Discovery and settlement can take several ticks. Never extend the original PLAY deadline. */
  static CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant awaitScheduledGrant(
      Clock clock,
      OperationDeadline limit,
      Supplier<Optional<CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant>> lookup) {
    return schedulerRead(
        clock,
        limit,
        () -> pollGrant(clock, limit, lookup),
        OrdinaryGameplayAdmissionOwner.RegionStartingException::new);
  }

  private void requireScheduledGrant(
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant, OperationDeadline limit) {
    if (!schedulerRead(clock, limit, () -> scheduler.isActive(grant))) throw unavailable();
  }

  static <T> T schedulerRead(Clock clock, OperationDeadline limit, Supplier<T> read) {
    return schedulerRead(clock, limit, read, CanonicalGameplayRegionLeaseOwner::unavailable);
  }

  private static <T> T schedulerRead(
      Clock clock,
      OperationDeadline limit,
      Supplier<T> read,
      Supplier<? extends RuntimeException> expired) {
    requireNoAmbientTransaction();
    var context = Context.current();
    if (limit.isExpiredIncludingWallCutoff(clock) || context.isCancelled()) throw expired.get();
    // The read-only probe can itself wait for a connection, SQL or Redis. Never join a late
    // provider after cancellation. Only this caller can use the returned grant.
    var probe =
        new FutureTask<>(() -> {
          if (limit.isExpiredIncludingWallCutoff(clock) || context.isCancelled())
            throw expired.get();
          return read.get();
        });
    Context.CancellationListener cancel = ignored -> probe.cancel(true);
    context.addListener(cancel, Runnable::run);
    try {
      Thread.ofVirtual().name("regional-play-readiness").start(context.wrap(probe));
      var result =
          probe.get(
              limit.toGrpcDeadline(clock).timeRemaining(TimeUnit.NANOSECONDS),
              TimeUnit.NANOSECONDS);
      if (!limit.isExpiredIncludingWallCutoff(clock) && !context.isCancelled()) return result;
    } catch (TimeoutException | CancellationException cancelled) {
      // Preserve the refusal for this phase of PLAY.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw unavailable();
    } catch (ExecutionException failure) {
      if (failure.getCause() instanceof RuntimeException problem) throw problem;
      if (failure.getCause() instanceof Error error) throw error;
      throw unavailable();
    } finally {
      context.removeListener(cancel);
      probe.cancel(true);
    }
    throw expired.get();
  }

  private static CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant pollGrant(
      Clock clock,
      OperationDeadline limit,
      Supplier<Optional<CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant>> lookup) {
    while (!limit.isExpiredIncludingWallCutoff(clock) && !Context.current().isCancelled()) {
      var grant = lookup.get();
      if (limit.isExpiredIncludingWallCutoff(clock) || Context.current().isCancelled()) break;
      if (grant.isPresent()) return grant.orElseThrow();
      long remaining = limit.remainingNanos();
      if (remaining <= 0) break;
      try {
        TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(25)));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw unavailable();
      }
    }
    throw new OrdinaryGameplayAdmissionOwner.RegionStartingException();
  }

  private PendingTransfer refreshPendingPredecessor(
      PendingTransfer pending, OperationDeadline deadline) {
    var current =
        withTransferStatusRepository(
                statusRepository,
                pending.transferOwner(),
                deadline,
                repository -> repository.find(pending.source()))
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    requireCurrentSuccessorOwnerStatus(pending.source(), pending.prior(), current);
    return pending.withPrior(current);
  }

  private static void requirePreEnrollmentAdvance(
      RegionTransferTopologyCandidate topology, UUID advancedTransferId) {
    if (topology != null
        && topology.preEnrollmentTransferId() != null
        && !topology.preEnrollmentTransferId().equals(advancedTransferId)) {
      throw unavailable();
    }
  }

  private PendingTransfer qualifyPendingAdvance(
      PendingTransfer pending,
      CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner,
      OperationDeadline deadline) {
    var original = ((UnqualifiedAdvance) pending.advance()).original();
    var transferOwner = pending.transferOwner();
    Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, OperationDeadline> requireGrant =
        budget -> {
          // This runs at SQL freeze commit admission as well as before later
          // transfer steps. A successful but late token read is not currentness.
          var grantDeadline =
              handoffRedisOwner
                  .forInstallation(clock, budget)
                  .requireCurrentDeadline(pending.grant());
          if (grantDeadline.isExpiredIncludingWallCutoff(clock)) throw unavailable();
          return grantDeadline;
        };
    var transferId =
        original == null
            ? transferOwner.advanceWithSuccessorGrant(
                pending.source(), pending.prior(), deadline, requireGrant)
            : transferOwner.resumeWithSuccessorGrant(
                original, pending.source(), pending.prior(), deadline, requireGrant);
    return pending.afterQualifiedAdvance(transferId);
  }

  /** Resumes the same process's still-current grant after an unconfirmed transfer step. */
  Installation resumeCompletedTransfer(
      TransferCompletionUnconfirmed interrupted, long absoluteDeadlineMillis) {
    requireNoAmbientTransaction();
    var pending = Objects.requireNonNull(interrupted, "interrupted").pending;
    if (pending == null || pending.owner() != this) throw unavailable();
    try {
      return resumePendingTransfer(pending, absoluteDeadlineMillis, false);
    } catch (TransferCompletionUnconfirmed exactContinuation) {
      throw exactContinuation;
    } catch (RuntimeException retryFailure) {
      throw new TransferCompletionUnconfirmed(pending, retryFailure);
    }
  }

  /** Resumes only the same current private grant and its exact still-frozen original. */
  Installation resumeFrozenTransfer(
      TransferCompletionUnconfirmed interrupted, long absoluteDeadlineMillis) {
    requireNoAmbientTransaction();
    var pending = Objects.requireNonNull(interrupted, "interrupted").pending;
    if (pending == null || pending.owner() != this) throw unavailable();
    try {
      return resumePendingTransfer(pending, absoluteDeadlineMillis, true);
    } catch (TransferCompletionUnconfirmed exactContinuation) {
      throw exactContinuation;
    } catch (RuntimeException retryFailure) {
      throw new FrozenTransferUnconfirmed(pending, retryFailure);
    }
  }

  private Installation resumePendingTransfer(
      PendingTransfer pending, long absoluteDeadlineMillis, boolean frozenOnly) {
    var deadline = OperationDeadline.start(clock, absoluteDeadlineMillis);
    if (Context.current().isCancelled() || deadline.isExpiredIncludingWallCutoff(clock))
      throw unavailable();
    if (scheduler != null) requireScheduledGrant(pending.grant(), deadline);
    CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner =
        redisOwner.forHandoffDeadline(clock, deadline);
    handoffRedisOwner.requireGrantScope(
        pending.grant(), pending.source(), pending.expectedRegionEpoch(), runtimeIdentity);
    handoffRedisOwner.requireCurrent(pending.grant());
    handoffRedisOwner.verifyInitializedTimeline(
        pending.grant(), pending.preparation(), pending.prior().lastCommittedTickId());
    requireSameIncarnation(
        pending.incarnation(),
        readInstallationIncarnation(pending.transferOwner(), deadline, null, pending.source()));
    var transferOwner = pending.transferOwner();
    var pendingSource = pending.source();
    long expectedRegionEpoch = pending.expectedRegionEpoch();
    var current =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                deadline,
                repository -> repository.find(pendingSource))
            .filter(status -> status.regionEpoch() == expectedRegionEpoch && !status.paused())
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    var grant = pending.grant();
    boolean installedForGrant =
        current.leaseTokenCorrelation().equals(grant.tokenCorrelation())
            && current.ownerService().equals(grant.ownerService())
            && current.ownerInstanceId().equals(grant.ownerInstanceId());
    if (!installedForGrant) {
      if (frozenOnly && !pending.prior().equals(current)) throw unavailable();
      requireCurrentSuccessorOwnerStatus(pending.source(), pending.prior(), current);
      handoffRedisOwner.verifyInitializedTimeline(
          grant, pending.preparation(), current.lastCommittedTickId());
      pending = pinPendingFrozenOriginal(pending.withPrior(current), deadline);
    }
    if (frozenOnly) {
      var original = pending.frozenOriginal();
      if (installedForGrant) throw unavailable();
      // A freeze interrupted before capture has no pinned original yet. Only that unqualified
      // advance may continue, and it re-qualifies under the same grant's freeze admission below.
      if (original == null) {
        if (!(pending.advance() instanceof UnqualifiedAdvance)) throw unavailable();
      } else {
        transferOwner.requireFrozenOriginal(original, pending.source(), pending.prior(), deadline);
      }
    }
    var observed = readPendingTransferOriginal(pending, deadline);
    var transferSource = observed.committedSource();
    requireSameSource(
        pending.source(),
        resolveCurrentInstallationSource(
            bindingInventory,
            pending.worldRequest(),
            pending.evidence(),
            transferSource,
            observed.topologyCandidate(),
            transferOwner,
            deadline));
    handoffRedisOwner.requireCurrent(grant);
    var continuation = pending;
    boolean requalifyEmptyAdvance =
        pending.advance() instanceof QualifiedAdvance advance
            && advance.transferId() == null
            && !installedForGrant;
    if (pending.advance() instanceof UnqualifiedAdvance || requalifyEmptyAdvance) {
      if (installedForGrant) throw unavailable();
      var qualification =
          pending.advance() instanceof UnqualifiedAdvance
              ? pending
              : pending.requalifyEmptyAdvance();
      var original = ((UnqualifiedAdvance) qualification.advance()).original();
      if (transferSource != null && original == null) {
        transferOwner.requireRetainedCommittedOriginal(transferSource, current, deadline);
      }
      handoffRedisOwner.requireCurrent(grant);
      try {
        continuation = qualifyPendingAdvance(qualification, handoffRedisOwner, deadline);
        requirePreEnrollmentAdvance(
            observed.topologyCandidate(), ((QualifiedAdvance) continuation.advance()).transferId());
      } catch (RuntimeException failure) {
        throw new TransferCompletionUnconfirmed(pending, failure);
      }
    }
    try {
      if (continuation != pending) {
        // Qualification may have captured the original or observed its terminal lifecycle.
        continuation = pinPendingFrozenOriginal(continuation, deadline);
        observed = readPendingTransferOriginal(continuation, deadline);
      }
      return finishResumedTransfer(
          continuation,
          current,
          observed,
          handoffRedisOwner,
          installedForGrant,
          frozenOnly,
          deadline);
    } catch (RuntimeException failure) {
      if (continuation == pending) throw failure;
      // A later failure must retain the successful advance, including an exact empty result.
      throw new TransferCompletionUnconfirmed(continuation, failure);
    }
  }

  private PendingTransfer pinPendingFrozenOriginal(
      PendingTransfer pending, OperationDeadline deadline) {
    if (pending.frozenOriginal() != null || pending.transferCandidate() == null) return pending;
    if (pending.advance() instanceof QualifiedAdvance qualified && qualified.transferId() == null) {
      return pending;
    }
    var owner = pending.transferOwner();
    var retained = owner.frozenOriginal(pending.transitionId(), deadline);
    if (retained == null) return pending;
    if (!pending.transferCandidate().equals(retained.candidate())
        || (pending.advance() instanceof QualifiedAdvance qualified
            && !qualified.transferId().equals(retained.transferId()))) {
      throw unavailable();
    }
    owner.requireFrozenOriginal(retained, pending.source(), pending.prior(), deadline);
    return pending.withFrozenOriginal(retained);
  }

  private CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation
      readPendingTransferOriginal(PendingTransfer pending, OperationDeadline deadline) {
    var frozen = pending.frozenOriginal();
    return readInstallationInventory(
        bindingInventory,
        pending.transferOwner(),
        deadline,
        inventory ->
            frozen == null
                ? inventory.readRegionTransferOriginal(
                    pending.transitionId(), pending.transferCandidate())
                : inventory.readFrozenRegionTransferOriginal(frozen));
  }

  private Installation finishResumedTransfer(
      PendingTransfer pending,
      CanonicalGameplayRegionRuntimeStatus current,
      CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation observed,
      CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner,
      boolean installedForGrant,
      boolean frozenOnly,
      OperationDeadline deadline) {
    var transferOwner = pending.transferOwner();
    var transferId = ((QualifiedAdvance) pending.advance()).transferId();
    var grant = pending.grant();
    var transferSource = observed.committedSource();
    var transferTopologyCandidate = observed.topologyCandidate();
    CanonicalGameplayRegionRuntimeStatus installed;
    OperationDeadline transferFreshness = null;
    OperationDeadline verificationDeadline = deadline;
    if (installedForGrant) {
      // Recover the exact committed successor without reopening enrollment or renewing its grant.
      if (transferId == null) {
        installed = current;
      } else {
        var recovered =
            transferOwner.recheckCommittedSuccessor(
                transferId, grant.ownerInstanceId(), grant.tokenCorrelation(), deadline, current);
        installed = recovered.status();
        transferFreshness = recovered.freshness();
      }
    } else {
      // Install rechecks the qualified transfer ID, phase and complete inventory before replacing
      // the predecessor. A qualified empty advance follows the ordinary guarded install.
      var installDeadline = renewedInstallationDeadline(deadline);
      verificationDeadline = installDeadline;
      var installRedisOwner = redisOwner.forHandoffDeadline(clock, installDeadline);
      if (scheduler == null) {
        installRedisOwner.renew(grant, leaseTtl);
      } else {
        requireScheduledGrant(grant, installDeadline);
        installRedisOwner.renewForTransfer(grant, leaseTtl);
      }
      requireSameSource(
          pending.source(),
          resolveCurrentInstallationSource(
              bindingInventory,
              pending.worldRequest(),
              pending.evidence(),
              transferSource,
              transferTopologyCandidate,
              transferOwner,
              installDeadline));
      installRedisOwner.requireCurrent(grant);
      var prepareCurrentSourceCheck =
          prepareInstallationSourceCheck(
              pending.worldRequest(),
              pending.evidence(),
              pending.source(),
              transferSource,
              transferTopologyCandidate);
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant =
          budget -> installRedisOwner.forInstallation(clock, budget).requireCurrent(grant);
      var provisionalSource =
          provisionalInstallationSource(
              pending.evidence(), transferSource, transferTopologyCandidate);
      var installationPrior = refreshPendingPredecessor(pending, installDeadline).prior();
      installRedisOwner.verifyInitializedTimeline(
          grant, pending.preparation(), installationPrior.lastCommittedTickId());
      try {
        if (transferId == null) {
          requireSameIncarnation(
              pending.incarnation(),
              readInstallationIncarnation(transferOwner, installDeadline, null, pending.source()));
          installRedisOwner.requireCurrent(grant);
          installed =
              withInstallationStatusRepository(
                  statusRepository,
                  transferOwner,
                  installDeadline,
                  prepareCurrentSourceCheck,
                  requireCurrentGrant,
                  repository ->
                      repository.installOwner(
                          pending.source(),
                          pending.expectedRegionEpoch(),
                          installationPrior,
                          grant.tokenCorrelation(),
                          grant.ownerService(),
                          grant.ownerInstanceId(),
                          clock.instant(),
                          null,
                          pending.preparation(),
                          provisionalSource));
        } else {
          var successor =
              transferOwner.install(
                  transferId,
                  pending.source(),
                  installationPrior,
                  grant.tokenCorrelation(),
                  grant.ownerService(),
                  grant.ownerInstanceId(),
                  installDeadline,
                  pending.preparation(),
                  provisionalSource,
                  prepareCurrentSourceCheck,
                  requireCurrentGrant);
          installed = successor.status();
          transferFreshness = successor.freshness();
        }
      } catch (RuntimeException installFailure) {
        if (transferId == null || frozenOnly) throw installFailure;
        try {
          var recovered =
              transferOwner.recoverCompleted(
                  transferId, grant.ownerInstanceId(), grant.tokenCorrelation(), deadline);
          installed = recovered.status();
          transferFreshness = recovered.freshness();
        } catch (RuntimeException completedRecoveryFailure) {
          installFailure.addSuppressed(completedRecoveryFailure);
          throw installFailure;
        }
      }
    }
    if (deadline.isExpired()) throw unavailable();
    if (transferSource == null && transferTopologyCandidate == null) {
      // A terminal Account outcome may have arrived before independent verification.
      var terminal = readPendingTransferOriginal(pending, deadline);
      transferTopologyCandidate = terminal.topologyCandidate();
      transferSource = terminal.committedSource();
    }
    // A recovered installation did not renew its lease. Limit verification and return to
    // the expiry of this exact grant, not only to the new operation or transfer proof.
    if (installedForGrant) {
      verificationDeadline =
          redisOwner.forHandoffDeadline(clock, verificationDeadline).requireCurrentDeadline(grant);
    }
    // Empty advances have no transfer receipt and still require the exact installed timeline.
    return verifyInstallation(
            bindingInventory,
            statusRepository,
            redisOwner,
            pending.transitionId(),
            pending.worldRequest(),
            transferTopologyCandidate == null && transferSource == null ? pending.evidence() : null,
            pending.source(),
            pending.incarnation(),
            pending.preparation(),
            pending.grant(),
            installed,
            transferSource,
            transferTopologyCandidate,
            pending.transferOwner(),
            transferId == null ? null : new CompletedTransfer(transferId, transferOwner),
            true,
            transferFreshness,
            verificationDeadline,
            null,
            !installedForGrant
                ? InstallationVerification.EXACT
                : transferId == null
                    ? InstallationVerification.RETAINED_GRANT
                    : InstallationVerification.RECOVERED_TRANSFER)
        .installation();
  }

  private enum InstallationVerification {
    EXACT,
    RETAINED_GRANT,
    RECOVERED_TRANSFER,
    SERVING_SUCCESSOR
  }

  private record VerifiedInstallation(Installation installation, OperationDeadline grantDeadline) {}

  private VerifiedInstallation verifyInstallation(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus installed,
      CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation
          transferSource,
      RegionTransferTopologyCandidate transferTopologyCandidate,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      CompletedTransfer completedTransfer,
      boolean requireInstalledTimeline,
      OperationDeadline transferFreshness,
      OperationDeadline handoffDeadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget,
      InstallationVerification verification) {
    boolean allowCommittedProgress =
        verification == InstallationVerification.RECOVERED_TRANSFER
            || verification == InstallationVerification.SERVING_SUCCESSOR;
    CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner =
        transferOwner == null ? redisOwner : redisOwner.forHandoffDeadline(clock, handoffDeadline);
    handoffRedisOwner.requireCurrent(grant);
    handoffRedisOwner.verifyInitializedTimeline(
        grant, preparation, installed.lastCommittedTickId());
    CanonicalGameplayRegionRuntimeStatus observed =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                repository -> repository.find(source))
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    requireInstallationStatus(installed, observed, allowCommittedProgress);
    CanonicalGameplayRegionRuntimeStatusRepository.Source afterInstall =
        resolveCurrentInstallationSource(
            bindingInventory,
            worldRequest,
            evidence,
            transferSource,
            transferTopologyCandidate,
            transferOwner,
            handoffDeadline);
    requireSameSource(source, afterInstall);
    handoffRedisOwner.requireCurrent(grant);
    requireSameIncarnation(
        incarnation,
        readInstallationIncarnation(transferOwner, handoffDeadline, admittedBudget, source));
    handoffRedisOwner.verifyInitializedTimeline(grant, preparation, observed.lastCommittedTickId());
    if (requireInstalledTimeline) {
      if (!withTransferStatusRepository(
          statusRepository,
          transferOwner,
          handoffDeadline,
          repository -> repository.hasExactInstalledTimeline(preparation, installed))) {
        throw unavailable();
      }
    } else {
      withTransferStatusRepository(
          statusRepository,
          transferOwner,
          handoffDeadline,
          repository -> repository.markTimelineInstalled(preparation, installed, clock.instant()));
    }
    handoffRedisOwner.requireCurrent(grant);
    requireSameIncarnation(
        incarnation,
        readInstallationIncarnation(transferOwner, handoffDeadline, admittedBudget, source));
    requireSameSource(
        source,
        resolveCurrentInstallationSource(
            bindingInventory,
            worldRequest,
            evidence,
            transferSource,
            transferTopologyCandidate,
            transferOwner,
            handoffDeadline));
    CanonicalGameplayRegionRuntimeStatus finalStatus =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                repository -> repository.find(source))
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    requireInstallationStatus(observed, finalStatus, allowCommittedProgress);
    if (handoffDeadline != null && handoffDeadline.isExpired()) throw unavailable();
    if (completedTransfer != null) {
      // The earlier readback qualified its own observation. Recheck the protected inventory after
      // the final World, incarnation and status reads, within the original handoff budget.
      if (allowCommittedProgress) {
        var verified =
            recheckServingSuccessor(
                completedTransfer, grant, finalStatus, handoffDeadline, admittedBudget);
        transferFreshness = handoffDeadline.withLimit(verified.freshness());
        finalStatus = verified.status();
      } else {
        transferFreshness =
            requireCurrentCompletedTransfer(
                completedTransfer, grant, finalStatus, handoffDeadline, admittedBudget);
      }
    }
    // The final World/incarnation/SQL reads may outlive a short Redis lease. Recheck using
    // the same bounded owner and original deadline; never return a stale installation grant.
    var finalRedisOwner = handoffRedisOwner;
    OperationDeadline finalGrantDeadline = null;
    // Bound both the exact grant read and the timeline read by any transfer proof already held.
    // Unbounded compatibility recovery keeps the exact live-grant read.
    if (handoffDeadline != null
        && (verification != InstallationVerification.EXACT || transferFreshness != null)) {
      if (transferFreshness != null) {
        finalRedisOwner = finalRedisOwner.withGrantDeadline(clock, transferFreshness);
      }
      finalGrantDeadline = finalRedisOwner.requireCurrentDeadline(grant);
      finalRedisOwner = finalRedisOwner.withGrantDeadline(clock, finalGrantDeadline);
    } else {
      finalRedisOwner.requireCurrent(grant);
    }
    finalRedisOwner.verifyInitializedTimeline(
        grant, preparation, finalStatus.lastCommittedTickId());
    requireLiveTransferFreshness(finalGrantDeadline);
    requireLiveTransferFreshness(handoffDeadline);
    requireLiveTransferFreshness(transferFreshness);
    return new VerifiedInstallation(
        new Installation(
            transitionId,
            worldRequest,
            evidence,
            source,
            incarnation,
            preparation,
            grant,
            finalStatus,
            completedTransfer),
        finalGrantDeadline);
  }

  private static void requireInstallationStatus(
      CanonicalGameplayRegionRuntimeStatus expected,
      CanonicalGameplayRegionRuntimeStatus current,
      boolean allowCommittedProgress) {
    boolean matches =
        allowCommittedProgress
            ? CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
                expected, current)
            : expected.equals(current) && !current.paused();
    if (!matches) throw unavailable();
  }

  private CanonicalGameplayRegionOwnerTransferCoordinator.VerifiedSuccessor recheckServingSuccessor(
      CompletedTransfer transfer,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus minimumStatus,
      OperationDeadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget) {
    CanonicalGameplayRegionOwnerTransferRepository.requireLive(deadline);
    return admittedBudget == null
        ? transfer
            .owner()
            .recheckCommittedSuccessor(
                transfer.id(),
                grant.ownerInstanceId(),
                grant.tokenCorrelation(),
                deadline,
                minimumStatus)
        : transfer
            .owner()
            .recheckCommittedSuccessor(
                transfer.id(),
                grant.ownerInstanceId(),
                grant.tokenCorrelation(),
                admittedBudget,
                minimumStatus);
  }

  private OperationDeadline requireCurrentCompletedTransfer(
      CompletedTransfer completedTransfer,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus expectedStatus,
      OperationDeadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget) {
    CanonicalGameplayRegionOwnerTransferRepository.requireLive(deadline);
    var recovered =
        admittedBudget == null
            ? completedTransfer
                .owner()
                .recoverCompleted(
                    completedTransfer.id(),
                    grant.ownerInstanceId(),
                    grant.tokenCorrelation(),
                    deadline)
            : completedTransfer
                .owner()
                .recoverCompleted(
                    completedTransfer.id(),
                    grant.ownerInstanceId(),
                    grant.tokenCorrelation(),
                    admittedBudget);
    if (!expectedStatus.equals(recovered.status())) throw unavailable();
    return deadline.withLimit(recovered.freshness());
  }

  private OperationDeadline requireCurrentCompletedTransfer(
      Installation installation, CanonicalGameplayRegionRuntimeStatus observed) {
    if (installation.completedTransfer == null) return null;
    var freshness =
        requireCurrentCompletedTransfer(
            installation.completedTransfer,
            installation.grant,
            observed,
            OperationDeadline.start(clock, Long.MAX_VALUE),
            null);
    redisOwner.forHandoffDeadline(clock, freshness).requireCurrent(installation.grant);
    requireLiveTransferFreshness(freshness);
    return freshness;
  }

  private OperationDeadline requireCurrentFinalTransfer(
      Installation installation,
      CanonicalGameplayRegionRuntimeStatus observed,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var transfer = installation.completedTransfer;
    if (transfer == null) return null;
    var grant = installation.grant;
    var recovered =
        transfer
            .owner()
            .recheckCommittedSuccessor(
                transfer.id(), grant.ownerInstanceId(), grant.tokenCorrelation(), budget, observed);
    requireCurrentSuccessorOwnerStatus(installation.source, observed, recovered.status());
    redisOwner
        .forHandoffDeadline(clock, recovered.freshness())
        .forInstallation(clock, budget)
        .requireCurrent(grant);
    requireLiveTransferFreshness(recovered.freshness());
    return recovered.freshness();
  }

  private void requireReusableRegionGrant(
      Installation existing,
      CanonicalGameplayRegionRuntimeStatusRepository.Source candidateSource,
      CanonicalGameplayRegionIncarnationSource.StableEvidence currentIncarnation,
      CanonicalGameplayRegionRuntimeStatus currentStatus,
      long expectedRegionEpoch,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline handoffDeadline,
      CanonicalGameplayRegionLeaseRedisOwner grantOwner) {
    if (existing == null
        || !existing.owner.equals(this)
        || !CanonicalGameplayRegionRuntimeStatusRepository.sameRegionSource(
            existing.source, candidateSource)
        || existing.status == null
        || existing.status.regionEpoch() != expectedRegionEpoch) {
      throw unavailable();
    }
    requireCurrentSuccessorOwnerStatus(candidateSource, existing.status, currentStatus);
    requireSameIncarnation(existing.incarnation, currentIncarnation);
    CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation persistedPreparation =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                repository -> repository.findTimelinePreparation(existing.preparation.source()))
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    if (!statusRepository.matchesCurrentInstalledTimelineInitialization(
        existing.preparation,
        persistedPreparation,
        candidateSource,
        currentIncarnation,
        currentStatus)) {
      throw unavailable();
    }
    grantOwner.requireGrantScope(
        existing.grant, existing.source, expectedRegionEpoch, runtimeIdentity);
    grantOwner.requireCurrent(existing.grant);
    grantOwner.verifyInitializedTimeline(
        existing.grant, persistedPreparation, currentStatus.lastCommittedTickId());
  }

  /**
   * Extends the exact live private grant between player operations. The durable owner, epoch, fence
   * and storage incarnation must still match; a lapsed or replaced grant is refused. A paused
   * region keeps its grant so that resuming needs no owner transfer, unless it was itself taken
   * over by a transfer: that successor is only proven while it runs. This is custody only: every
   * later install, bridge, FINAL and movement repeats its own checks, including the pause.
   */
  void renewRegionGrant(Installation installation) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(installation, "installation");
    if (installation.owner != this) throw unavailable();
    var source = installation.source;
    var deadline = OperationDeadline.start(clock, Long.MAX_VALUE);
    CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
        clock,
        deadline,
        budget -> {
          var current =
              statusRepository
                  .forBudget(budget)
                  .find(source)
                  .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
          var held = installation.status;
          if (current.regionEpoch() != held.regionEpoch()
              || !current.executorFence().equals(held.executorFence())
              || !current.leaseTokenCorrelation().equals(held.leaseTokenCorrelation())
              || !current.ownerService().equals(held.ownerService())
              || !current.ownerInstanceId().equals(held.ownerInstanceId())) {
            throw unavailable();
          }
          requireSameIncarnation(
              installation.incarnation, readInstallationIncarnation(budget, source));
          var owner = redisOwner.forInstallation(clock, budget);
          owner.requireGrantScope(
              installation.grant, source, installation.status.regionEpoch(), runtimeIdentity);
          if (installation.completedTransfer == null) {
            owner.renew(installation.grant, leaseTtl);
          } else {
            var verified =
                recheckServingSuccessor(
                    installation.completedTransfer, installation.grant, current, deadline, budget);
            owner.renew(
                installation.grant, leaseTtl, clock, deadline.withLimit(verified.freshness()));
          }
          return null;
        },
        null);
  }

  /**
   * Reads whether the exact grant is still live. An unreachable Redis throws, so only an actual
   * negative read may be treated as loss. The read ends by the caller's deadline.
   */
  boolean isRegionGrantLive(Installation installation, long absoluteDeadlineMillis) {
    if (Objects.requireNonNull(installation, "installation").owner != this) throw unavailable();
    return isGrantLive(installation.grant, absoluteDeadlineMillis);
  }

  /** Reads whether an interrupted transfer still holds the exact grant it must resume with. */
  boolean isRegionGrantLive(
      TransferCompletionUnconfirmed interrupted, long absoluteDeadlineMillis) {
    var pending = Objects.requireNonNull(interrupted, "interrupted").pending;
    if (pending == null || pending.owner() != this) throw unavailable();
    return isGrantLive(pending.grant(), absoluteDeadlineMillis);
  }

  private boolean isGrantLive(
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant, long absoluteDeadlineMillis) {
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
        clock,
        OperationDeadline.start(clock, absoluteDeadlineMillis),
        budget -> redisOwner.forInstallation(clock, budget).isCurrent(grant),
        null);
  }

  /**
   * Revalidates the same SQL source, World assignment and acquired lease before any later bridge.
   */
  void revalidateBeforeBridge(Installation installation) {
    currentBridgeContext(installation);
  }

  private void requireMovementExecutor(
      Installation installation,
      UUID tenantId,
      UUID gameInstanceId,
      UUID regionId,
      long regionEpoch,
      long expectedFence) {
    requireNoAmbientTransaction();
    var source = installation.source;
    if (source.runOwnedFixture()
        || !source.tenantId().equals(tenantId)
        || !source.gameInstanceId().equals(gameInstanceId)
        || !source.regionId().equals(regionId)) {
      throw unavailable();
    }
    var status =
        statusRepository.find(source).orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    if (status.paused()
        || status.regionEpoch() != regionEpoch
        || !status.executorFence().equals(BigInteger.valueOf(expectedFence))
        || !status.executorFence().equals(installation.status.executorFence())
        || !status.leaseTokenCorrelation().equals(installation.status.leaseTokenCorrelation())
        || !status.ownerService().equals(installation.status.ownerService())
        || !status.ownerInstanceId().equals(installation.status.ownerInstanceId())) {
      throw unavailable();
    }
    // Movement may have changed the actor's original location. Read the live region lease and
    // storage incarnation without using the first-placement read as current location authority.
    requireSameIncarnation(installation.incarnation, readInstallationIncarnation(null, source));
    redisOwner.requireGrantScope(installation.grant, source, regionEpoch, runtimeIdentity);
    redisOwner.requireCurrent(installation.grant);
  }

  /**
   * The movement view of this owner's own live grant, available only after the installation's
   * original transition has committed. It is the same grant and fence: nothing is acquired, renewed
   * or transferred, and the ledger proves World, SQL and Redis currentness again on every use.
   */
  private Installation servingInstallation(Installation installation) {
    requireNoAmbientTransaction();
    var source = installation.source;
    if (source.runOwnedFixture()) throw unavailable();
    if (installation.evidence == null) return installation;
    if (bindingInventory
            .readRegionTransferOriginal(installation.transitionId, null)
            .committedSource()
        == null) {
      throw unavailable();
    }
    var current =
        statusRepository.find(source).orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    requireCurrentSuccessorOwnerStatus(source, installation.status, current);
    redisOwner.requireGrantScope(
        installation.grant, source, current.regionEpoch(), runtimeIdentity);
    redisOwner.requireCurrent(installation.grant);
    return new Installation(
        installation.transitionId,
        installation.worldRequest,
        null,
        source,
        installation.incarnation,
        installation.preparation,
        installation.grant,
        current,
        installation.completedTransfer);
  }

  // The ordinary operation uses the existing private live grant, authored World currentness,
  // and an exact durable/physical ledger observation. It never renews admission.
  private CanonicalGameplayRegionExecutionCurrentness.Ledger observeOrdinaryMovementLedger(
      Installation installation,
      CanonicalMovementBatchRepository batches,
      CanonicalGameplayRegionExecutionCurrentness.Phase phase,
      CanonicalMovementBatchRepository.Batch expected,
      OperationDeadline deadline) {
    Objects.requireNonNull(batches);
    Objects.requireNonNull(phase);
    Objects.requireNonNull(deadline);
    UUID tenantId = installation.status.tenantId();
    UUID gameInstanceId = installation.status.gameInstanceId();
    UUID regionId = installation.status.regionId();
    long regionEpoch = installation.status.regionEpoch();
    long expectedFence = installation.status.executorFence().longValueExact();
    requireNoAmbientTransaction();
    var source = installation.source;
    // The installation is region custody, not actor authority: an ordinary first or later player's
    // installation keeps the provisional evidence it was installed with. The receiving owner and
    // the
    // batch repository separately require the moving actor's own COMMITTED original.
    if (installation.owner != this
        || source.runOwnedFixture()
        || !source.tenantId().equals(tenantId)
        || !source.gameInstanceId().equals(gameInstanceId)
        || !source.regionId().equals(regionId)
        || installation.status.regionEpoch() != regionEpoch
        || !installation.status.executorFence().equals(BigInteger.valueOf(expectedFence))) {
      throw unavailable();
    }
    // The original preparation supplies historical evidence only. Do not request first-init
    // qualification again after a committed actor has started moving.
    var ledger =
        CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
            clock,
            deadline,
            budget -> {
              CanonicalGameplayRegionExecutionCurrentness.requireSameAssignment(
                  source, placementSource.readCurrentRegion(source, grpcDeadline(deadline)));
              var repository = statusRepository.forBudget(budget);
              var owner = redisOwner.forInstallation(clock, budget);
              var current =
                  repository
                      .find(source)
                      .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
              requireCurrentSuccessorOwnerStatus(source, installation.status, current);
              OperationDeadline transferFreshness = null;
              if (installation.completedTransfer != null) {
                // Keep the existing protected transfer currentness contract unchanged.
                var verified =
                    recheckServingSuccessor(
                        installation.completedTransfer,
                        installation.grant,
                        current,
                        deadline,
                        budget);
                transferFreshness = deadline.withLimit(verified.freshness());
                current = verified.status();
                owner = owner.withGrantDeadline(clock, transferFreshness);
              }
              var currentIncarnation = readInstallationIncarnation(budget, source);
              requireSameIncarnation(installation.incarnation, currentIncarnation);
              var preparation =
                  repository
                      .findTimelinePreparation(source)
                      .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
              if (!repository.matchesCurrentInstalledTimelineInitialization(
                  installation.preparation, preparation, source, currentIncarnation, current)) {
                throw unavailable();
              }
              owner.requireGrantScope(installation.grant, source, regionEpoch, runtimeIdentity);
              var initialGrantDeadline = owner.requireCurrentDeadline(installation.grant);
              owner = owner.withGrantDeadline(clock, initialGrantDeadline);
              owner.verifyInitializedTimeline(
                  installation.grant, preparation, current.lastCommittedTickId());
              var durable = movementBatchOwner(current);
              budget.check();
              var boundedBatches = batches.forBudget(budget);
              var before = boundedBatches.read(durable);
              if (phase != CanonicalGameplayRegionExecutionCurrentness.Phase.READ
                  && (expected == null || !expected.equals(before.active()))) throw unavailable();
              budget.check();
              var pending =
                  switch (phase) {
                    case READ ->
                        owner.readMovementPending(
                            installation.grant,
                            current,
                            preparation.operationId(),
                            preparation.sourceDigest(),
                            before);
                    case STAGE ->
                        owner.stageMovementPending(
                            installation.grant,
                            current,
                            preparation.operationId(),
                            preparation.sourceDigest(),
                            before);
                    case CLEANUP ->
                        owner.cleanupCommittedMovement(
                            installation.grant,
                            current,
                            preparation.operationId(),
                            preparation.sourceDigest(),
                            before);
                  };
              var after =
                  repository
                      .find(source)
                      .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
              requireCurrentSuccessorOwnerStatus(source, current, after);
              if (!durable.equals(movementBatchOwner(after))
                  || current.lastCommittedTickId() != after.lastCommittedTickId()
                  || !Objects.equals(
                      current.lastCommittedTickBatchId(), after.lastCommittedTickBatchId())
                  || !before.equals(boundedBatches.read(durable))) throw unavailable();
              requireSameIncarnation(
                  currentIncarnation, readInstallationIncarnation(budget, source));
              // The final exact-grant reply must still be live when its consumer receives it.
              // The earlier observation bounds the whole Redis proof; neither sample renews
              // custody.
              var finalGrantDeadline = owner.requireCurrentDeadline(installation.grant);
              requireLiveTransferFreshness(transferFreshness);
              budget.check();
              return new CanonicalGameplayRegionExecutionCurrentness.Ledger(
                  durable, before, pending, finalGrantDeadline, clock);
            },
            null);
    ledger.requireLive();
    return ledger;
  }

  private static CanonicalMovementBatchRepository.Owner movementBatchOwner(
      CanonicalGameplayRegionRuntimeStatus status) {
    return new CanonicalMovementBatchRepository.Owner(
        status.tenantId(),
        status.gameInstanceId(),
        status.regionId(),
        status.regionEpoch(),
        status.executorFence().longValueExact(),
        status.leaseTokenCorrelation(),
        status.ownerService(),
        status.ownerInstanceId());
  }

  private boolean boundedBridge() {
    // A grant shared with the scheduler can change hands during PLAY. Every bridge proof
    // needs an operation deadline even when the Redis client opens a connection per check.
    return scheduler != null || redisOwner.requiresHeldTransport();
  }

  BridgeContext currentBridgeContext(Installation installation) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(installation, "installation");
    if (!installation.owner.equals(this) || installation.evidence == null) throw unavailable();
    CanonicalGameplayBindingProvisionalCasEvidence evidence =
        readCurrentProvisionalEvidence(installation.transitionId);
    bindingInventory.requireSameProvisionalSource(installation.evidence, evidence);
    ResolvedBridgeSource resolved = resolveExactBridgeSource(installation.worldRequest, evidence);
    CanonicalGameplayRegionRuntimeStatusRepository.Source currentSource = resolved.source;
    requireSameSource(installation.source, currentSource);
    requireSameIncarnation(
        installation.incarnation, readInstallationIncarnation(null, currentSource));
    CanonicalGameplayRegionRuntimeStatus current =
        statusRepository
            .find(currentSource)
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    requireCurrentSuccessorOwnerStatus(currentSource, installation.status, current);
    OperationDeadline transferFreshness = null;
    if (installation.completedTransfer != null) {
      var transfer = installation.completedTransfer;
      var deadline = OperationDeadline.start(clock, Long.MAX_VALUE);
      var verified =
          transfer
              .owner()
              .recheckCommittedSuccessor(
                  transfer.id(),
                  installation.grant.ownerInstanceId(),
                  installation.grant.tokenCorrelation(),
                  deadline,
                  current);
      transferFreshness = deadline.withLimit(verified.freshness());
      current = verified.status();
      redisOwner.forHandoffDeadline(clock, transferFreshness).requireCurrent(installation.grant);
      requireLiveTransferFreshness(transferFreshness);
    }
    OperationDeadline bridgeDeadline =
        transferFreshness == null && boundedBridge()
            ? OperationDeadline.start(clock, Long.MAX_VALUE)
                .withElapsedLimit(
                    Duration.ofMillis(
                        CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_OPERATION_MILLIS))
            : transferFreshness;
    OperationDeadline grantDeadline =
        bridgeDeadline == null ? null : renewedInstallationDeadline(bridgeDeadline);
    var grantRedisOwner =
        grantDeadline == null ? redisOwner : redisOwner.forHandoffDeadline(clock, grantDeadline);
    grantRedisOwner.renew(installation.grant, leaseTtl);
    grantRedisOwner.requireCurrent(installation.grant);
    grantRedisOwner.verifyInitializedTimeline(
        installation.grant, installation.preparation, current.lastCommittedTickId());
    var checkedIncarnation =
        transferFreshness == null
            ? readInstallationIncarnation(null, currentSource)
            : readInstallationIncarnation(
                installation.completedTransfer.owner(), grantDeadline, null, currentSource);
    requireSameIncarnation(installation.incarnation, checkedIncarnation);
    grantRedisOwner.requireCurrent(installation.grant);
    requireLiveTransferFreshness(grantDeadline);
    return new BridgeContext(
        evidence,
        currentSource,
        current,
        resolved.resolvedRegion,
        transferFreshness,
        grantDeadline);
  }

  /** Requalifies successor topology and returns the exact observed grant cutoff. */
  OperationDeadline requireCurrentTransferredOriginal(
      Installation installation,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource original,
      OperationDeadline operation) {
    if (!installation.owner.equals(this)
        || installation.evidence != null
        || !installation.transitionId.equals(original.candidate().bindingDecisionId())
        || original.finalReceipt().isEmpty()
        || installation
                .status
                .executorFence()
                .compareTo(original.regionAcknowledgement().executorFence())
            <= 0) {
      throw unavailable();
    }
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        operation,
        budget -> {
          var inventory = bindingInventory.forBudget(budget);
          var topology =
              inventory.readRegionTransferOriginalSource(installation.transitionId, original);
          var currentStatus =
              statusRepository
                  .forBudget(budget)
                  .find(installation.source)
                  .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
          requireCurrentSuccessorOwnerStatus(
              installation.source, installation.status, currentStatus);
          var verified =
              verifyInstallation(
                  inventory,
                  statusRepository.forBudget(budget),
                  redisOwner.forInstallation(clock, budget),
                  installation.transitionId,
                  installation.worldRequest,
                  null,
                  installation.source,
                  installation.incarnation,
                  installation.preparation,
                  installation.grant,
                  currentStatus,
                  topology,
                  null,
                  null,
                  installation.completedTransfer,
                  true,
                  null,
                  budget.deadline(),
                  budget,
                  InstallationVerification.SERVING_SUCCESSOR);
          var grantDeadline = verified.grantDeadline();
          if (grantDeadline == null) throw unavailable();
          budget.checkIncludingWallCutoff();
          return grantDeadline;
        });
  }

  static void requireCurrentSuccessorOwnerStatus(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus installed,
      CanonicalGameplayRegionRuntimeStatus current) {
    if (current.paused()
        || current.lastCommittedTickId() < installed.lastCommittedTickId()
        || current.lastCommittedTickId() == installed.lastCommittedTickId()
            && !Objects.equals(
                current.lastCommittedTickBatchId(), installed.lastCommittedTickBatchId())
        || !CanonicalGameplayRegionOwnerTransferRepository.sourceDigest(source, installed)
            .equals(CanonicalGameplayRegionOwnerTransferRepository.sourceDigest(source, current))) {
      throw unavailable();
    }
  }

  /**
   * Revalidates a retained original-NEW bridge using only this owner's live private grant. The SQL
   * source is historical candidate proof; it supplies no lease or Redis authority.
   */
  OriginalNewFinalBindingCurrentness revalidateOriginalNewFinalBinding(
      Installation installation,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
          finalAdmissionSource,
      CanonicalGameplayRuntimeActorReference reference,
      long deadline,
      Deadline operationDeadline) {
    return revalidateOriginalNewFinalBinding(
        installation, finalAdmissionSource, reference, edgeDeadline(deadline, operationDeadline));
  }

  OriginalNewFinalBindingCurrentness revalidateOriginalNewFinalBinding(
      Installation installation,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
          finalAdmissionSource,
      CanonicalGameplayRuntimeActorReference reference,
      OperationDeadline deadline) {
    requireNoAmbientTransaction();
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(finalAdmissionSource, "finalAdmissionSource");
    Objects.requireNonNull(reference, "runtimeReference");
    if (!installation.owner.equals(this) || installation.evidence == null) throw unavailable();

    if (deadline == null && scheduler == null) {
      var proof =
          readOriginalNewFinalBindingProof(
              installation, finalAdmissionSource, reference, null, redisOwner);
      var transferFreshness = requireCurrentCompletedTransfer(installation, proof.status);
      var grantDeadline =
          renewQualifiedFinalGrant(installation, proof, transferFreshness, redisOwner);
      return new OriginalNewFinalBindingCurrentness(proof, grantDeadline);
    }
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        deadline == null ? OperationDeadline.start(clock, Long.MAX_VALUE) : deadline,
        budget -> {
          var proof =
              redisOwner.onOneConnection(
                  clock,
                  budget,
                  scoped ->
                      readOriginalNewFinalBindingProof(
                          installation, finalAdmissionSource, reference, budget, scoped));
          var transferFreshness = requireCurrentFinalTransfer(installation, proof.status, budget);
          var grantDeadline =
              renewQualifiedFinalGrant(
                  installation,
                  proof,
                  transferFreshness,
                  redisOwner.forInstallation(clock, budget));
          return new OriginalNewFinalBindingCurrentness(proof, grantDeadline);
        });
  }

  private OperationDeadline renewQualifiedFinalGrant(
      Installation installation,
      OriginalNewFinalBindingCurrentProof proof,
      OperationDeadline transferFreshness,
      CanonicalGameplayRegionLeaseRedisOwner renewalOwner) {
    if (transferFreshness == null) {
      CanonicalGameplayRegionOwnerTransferRepository.requireLive(proof.ordinaryGrantDeadline);
      return proof.ordinaryGrantDeadline;
    }
    var grantDeadline = renewedInstallationDeadline(transferFreshness);
    var boundedRenewalOwner = renewalOwner.withGrantDeadline(clock, grantDeadline);
    boundedRenewalOwner.renew(installation.grant, leaseTtl);
    boundedRenewalOwner.requireCurrent(installation.grant);
    requireLiveTransferFreshness(grantDeadline);
    return grantDeadline;
  }

  void requireCurrentFinalBindingOwner(
      Installation installation,
      OriginalNewFinalBindingCurrentness currentness,
      OperationDeadline deadline) {
    var proof = currentness.proof();
    CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        deadline,
        budget -> {
          var status =
              statusRepository
                  .forBudget(budget)
                  .find(proof.source)
                  .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
          requireCurrentSuccessorOwnerStatus(proof.source, proof.status, status);
          redisOwner
              .forInstallation(clock, budget)
              .verifyInitializedTimeline(
                  installation.grant, installation.preparation, status.lastCommittedTickId());
          requireSameIncarnation(
              proof.incarnation, readInstallationIncarnation(budget, proof.source));
          budget.checkIncludingWallCutoff();
          return null;
        });
    requireLiveTransferFreshness(currentness.grantDeadline());
  }

  private OperationDeadline edgeDeadline(long deadline, Deadline nativeDeadline) {
    if (deadline == Long.MAX_VALUE && nativeDeadline == null) return null;
    return OperationDeadline.start(clock, deadline).withLimit(nativeDeadline);
  }

  private void requireLiveTransferFreshness(OperationDeadline transferFreshness) {
    if (transferFreshness != null && transferFreshness.isExpiredIncludingWallCutoff(clock)) {
      throw unavailable();
    }
  }

  private OriginalNewFinalBindingCurrentProof readOriginalNewFinalBindingProof(
      Installation installation,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
          finalAdmissionSource,
      CanonicalGameplayRuntimeActorReference reference,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget,
      CanonicalGameplayRegionLeaseRedisOwner scopedRedisOwner) {
    var scopedStatusRepository =
        budget == null ? statusRepository : statusRepository.forBudget(budget);
    CanonicalGameplayOriginalNewCandidate candidate = finalAdmissionSource.candidate();
    CanonicalGameplayBindingRegionBridgeObligation acknowledgement =
        finalAdmissionSource.regionAcknowledgement();
    requireOriginalNewFinalSourceMatchesInstallation(
        installation, finalAdmissionSource, candidate, acknowledgement);

    ResolvedBridgeSource resolved =
        resolveExactBridgeSource(
            installation.worldRequest,
            installation.evidence.candidate().identity(),
            budget == null ? null : budget.deadline().toGrpcDeadline(clock));
    CanonicalGameplayRegionRuntimeStatusRepository.Source currentSource = resolved.source;
    requireSameSource(installation.source, currentSource);
    CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation =
        readInstallationIncarnation(budget, currentSource);
    requireSameIncarnation(installation.incarnation, incarnation);
    CanonicalGameplayRegionRuntimeStatus currentStatus =
        scopedStatusRepository
            .find(currentSource)
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    long expectedRegionEpoch = exactExpectedRegionEpoch(candidate.bindingIdentity().regionEpoch());
    requireReusableRegionGrant(
        installation,
        currentSource,
        incarnation,
        currentStatus,
        expectedRegionEpoch,
        scopedStatusRepository,
        null,
        budget == null ? null : budget.deadline(),
        scopedRedisOwner);
    OperationDeadline ordinaryGrantDeadline = null;
    if (installation.completedTransfer == null) {
      var enclosingDeadline =
          budget == null ? OperationDeadline.start(clock, Long.MAX_VALUE) : budget.deadline();
      ordinaryGrantDeadline = renewedInstallationDeadline(enclosingDeadline);
      scopedRedisOwner.renew(installation.grant, leaseTtl);
    }
    scopedRedisOwner.requireCurrent(installation.grant);

    String worldSourceDigest =
        CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
            installation.worldRequest, resolved.resolvedRegion);
    requireFinalAcknowledgementWorldCurrent(
        acknowledgement, currentSource, currentStatus, worldSourceDigest);
    String entityReferenceDigest =
        requireFinalAcknowledgementEntityCurrent(
            installation, candidate, acknowledgement, reference);

    CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation currentPreparation =
        scopedStatusRepository
            .findTimelinePreparation(installation.preparation.source())
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    if (!scopedStatusRepository.matchesCurrentInstalledTimelineInitialization(
        installation.preparation, currentPreparation, currentSource, incarnation, currentStatus)) {
      throw unavailable();
    }
    scopedRedisOwner.requireCurrent(installation.grant);
    scopedRedisOwner.verifyInitializedTimeline(
        installation.grant, currentPreparation, currentStatus.lastCommittedTickId());

    CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readback =
        scopedRedisOwner.readBackSessionBinding(
            installation.grant,
            currentStatus,
            reference.runtimeEntityId(),
            candidate.bindingIdentity().sessionId(),
            candidate.transition().bindingGeneration());
    requireFinalAcknowledgementReadback(
        acknowledgement, reference, candidate, currentStatus, readback);

    ResolvedBridgeSource afterReadback =
        resolveExactBridgeSource(
            installation.worldRequest,
            installation.evidence.candidate().identity(),
            budget == null ? null : budget.deadline().toGrpcDeadline(clock));
    requireSameSource(currentSource, afterReadback.source);
    String afterReadbackWorldDigest =
        CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
            installation.worldRequest, afterReadback.resolvedRegion);
    if (!worldSourceDigest.equals(afterReadbackWorldDigest)) throw unavailable();
    CanonicalGameplayRegionIncarnationSource.StableEvidence afterReadbackIncarnation =
        readInstallationIncarnation(budget, currentSource);
    requireSameIncarnation(incarnation, afterReadbackIncarnation);
    CanonicalGameplayRegionRuntimeStatus afterReadbackStatus =
        scopedStatusRepository
            .find(currentSource)
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    requireCurrentSuccessorOwnerStatus(currentSource, currentStatus, afterReadbackStatus);
    scopedRedisOwner.requireCurrent(installation.grant);
    scopedRedisOwner.verifyInitializedTimeline(
        installation.grant, currentPreparation, afterReadbackStatus.lastCommittedTickId());

    return new OriginalNewFinalBindingCurrentProof(
        candidate,
        finalAdmissionSource.candidateDigest(),
        acknowledgement,
        currentSource,
        afterReadbackStatus,
        afterReadbackIncarnation,
        worldSourceDigest,
        entityReferenceDigest,
        readback,
        ordinaryGrantDeadline);
  }

  private static void requireOriginalNewFinalSourceMatchesInstallation(
      Installation installation,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayBindingRegionBridgeObligation acknowledgement) {
    var identity = candidate.bindingIdentity();
    if (source.candidateInstallationProvenance()
            != CanonicalGameplayBindingInventoryRepository
                .OriginalNewCandidateInstallationProvenance.HISTORICAL_READBACK_CONFIRMED
        || !candidate.bindingDecisionId().equals(installation.transitionId)
        || !candidate.transition().transitionId().equals(installation.transitionId)
        || !candidate.matchesProvisionalSources(installation.evidence)
        || !identity.equals(installation.evidence.candidate().identity())
        || !candidate.targetEvidence().canonicalTenantId().equals(identity.tenantId())
        || !candidate.targetEvidence().canonicalGameInstanceId().equals(identity.gameInstanceId())
        || !candidate
            .targetEvidence()
            .playableStateNamespaceId()
            .equals(identity.playableStateNamespaceId())
        || !candidate.targetEvidence().playableStateScope().equals(identity.playableStateScope())
        || !acknowledgement.transitionId().equals(installation.transitionId)
        || !acknowledgement.bindingRef().equals(candidate.transition().bindingRef())
        || !acknowledgement.bindingGeneration().equals(candidate.transition().bindingGeneration())
        || !acknowledgement.accountId().equals(identity.accountId())
        || !acknowledgement.tenantId().equals(identity.tenantId())
        || !acknowledgement.gameInstanceId().equals(identity.gameInstanceId())
        || acknowledgement.runtimeGameInstanceId() != identity.runtimeGameInstanceId()
        || !acknowledgement.sessionId().equals(identity.sessionId())
        || !acknowledgement.regionId().equals(identity.regionId())
        || !acknowledgement.regionEpoch().equals(identity.regionEpoch())
        || !matchesWorldRequestTarget(candidate, installation.worldRequest)) {
      throw unavailable();
    }
  }

  private static boolean matchesWorldRequestTarget(
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalInitialPlayerLocationRequest request) {
    var source = candidate.targetEvidence();
    var target = request.getExpectedTarget();
    String scope =
        switch (target.getPlayableStateScope()) {
          case PLAYABLE_STATE_SCOPE_SHARED -> "SHARED";
          case PLAYABLE_STATE_SCOPE_ISOLATED -> "ISOLATED";
          default -> "";
        };
    return source.canonicalTenantId().toString().equals(target.getCanonicalTenantUuid())
        && source.realmId().toString().equals(target.getRealmUuid())
        && source.worldSlug().equals(target.getWorldSlug())
        && source.realmSlug().equals(target.getRealmSlug())
        && source.canonicalGameInstanceId().toString().equals(target.getGameInstanceId())
        && source.catalogRevision() == target.getCatalogRevision()
        && source.canonicalVersionId().toString().equals(target.getCanonicalVersionUuid())
        && source
            .playableStateNamespaceId()
            .toString()
            .equals(target.getPlayableStateNamespaceUuid())
        && source.playableStateScope().equals(scope)
        && source.activeWorldEpoch() == request.getActiveLifecycleEpoch()
        && source.initialAdmissionRequestId().equals(request.getInitialAdmissionRequestId())
        && source.initialAdmissionRequestDigest().equals(request.getInitialAdmissionRequestDigest())
        && source.pointerVersion() == request.getCommittedPointerVersion()
        && source.holdId().toString().equals(request.getInitialAdmissionHoldUuid())
        && source.holdFence().toString().equals(request.getInitialAdmissionHoldFence())
        && source.auditEventId() == request.getAuditEventId()
        && source.ownerProofDigest().equals(request.getTerminalProofDigest());
  }

  private static void requireFinalAcknowledgementWorldCurrent(
      CanonicalGameplayBindingRegionBridgeObligation acknowledgement,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus status,
      String worldSourceDigest) {
    if (acknowledgement.status()
            != CanonicalGameplayBindingRegionBridgeObligation.Status.ACKNOWLEDGED
        || !acknowledgement.tenantId().equals(source.tenantId())
        || !acknowledgement.gameInstanceId().equals(source.gameInstanceId())
        || !acknowledgement.regionId().equals(source.regionId())
        || !acknowledgement.canonicalRegionId().equals(source.canonicalRegionId())
        || acknowledgement.worldLifecycleEpoch() != source.lifecycleEpoch()
        || acknowledgement.worldLifecycleRowVersion() != source.lifecycleRowVersion()
        || !Objects.equals(acknowledgement.worldCaptureId(), source.captureId())
        || !Objects.equals(acknowledgement.worldGraphSha256(), source.graphSha256())
        || !acknowledgement.worldPreparationInputDigest().equals(source.preparationInputDigest())
        || !acknowledgement.worldSourceDigest().equals(worldSourceDigest)
        || !acknowledgement.regionEpoch().equals(BigInteger.valueOf(status.regionEpoch()))
        || !acknowledgement.executorFence().equals(status.executorFence())
        || !acknowledgement.leaseTokenCorrelation().equals(status.leaseTokenCorrelation())) {
      throw unavailable();
    }
  }

  private static String requireFinalAcknowledgementEntityCurrent(
      Installation installation,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayBindingRegionBridgeObligation acknowledgement,
      CanonicalGameplayRuntimeActorReference reference) {
    var identity = candidate.bindingIdentity();
    if (!reference.runtimeEntityId().tenantId().equals(identity.tenantId())
        || !reference
            .runtimeEntityId()
            .gameInstanceId()
            .equals(identity.gameInstanceId().toString())
        || reference.runtimeEntityId().value() != acknowledgement.runtimeEntityId()
        || !reference.origin().equals(acknowledgement.actorOrigin())
        || !reference.matchesWorldRequest(installation.worldRequest)
        || !acknowledgement
            .actorOrigin()
            .equals(CanonicalGameplayActorOrigins.fromWorldRequest(installation.worldRequest))
        || !reference.canonicalAccountUuid().equals(identity.accountId())
        || !reference.characterUuid().equals(identity.characterId())
        || !reference.playableStateNamespaceId().equals(identity.playableStateNamespaceId())
        || reference.projectionGeneration() != acknowledgement.entityProjectionGeneration()
        || reference.projectionFence() != acknowledgement.entityProjectionFence()
        || !reference.workloadNamespace().equals(acknowledgement.entityWorkloadNamespace())) {
      throw unavailable();
    }
    String digest = CanonicalGameplayRegionBindingBridgeProofs.entityReferenceDigest(reference);
    if (!acknowledgement.entityReferenceDigest().equals(digest)) throw unavailable();
    return digest;
  }

  private static void requireFinalAcknowledgementReadback(
      CanonicalGameplayBindingRegionBridgeObligation acknowledgement,
      CanonicalGameplayRuntimeActorReference reference,
      CanonicalGameplayOriginalNewCandidate candidate,
      CanonicalGameplayRegionRuntimeStatus status,
      CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readback) {
    if (!readback.runtimeEntityId().equals(reference.runtimeEntityId())
        || !readback.sessionId().equals(candidate.bindingIdentity().sessionId())
        || !readback.bindingGeneration().equals(candidate.transition().bindingGeneration())
        || readback.regionEpoch() != status.regionEpoch()
        || !readback.executorFence().equals(status.executorFence())
        || !readback.leaseTokenCorrelation().equals(status.leaseTokenCorrelation())
        || !acknowledgement.executorFence().equals(readback.executorFence())
        || !acknowledgement.leaseTokenCorrelation().equals(readback.leaseTokenCorrelation())
        || !acknowledgement.regionEpoch().equals(BigInteger.valueOf(readback.regionEpoch()))
        || !acknowledgement.redisReadbackDigest().equals(readback.digest())) {
      throw unavailable();
    }
  }

  CanonicalGameplayBindingRegionBridgeObligation prepareBridge(
      Installation installation,
      RegionBridgePreimage preimage,
      CanonicalGameplayRuntimeActorReference reference) {
    return prepareBridge(installation, preimage, reference, false);
  }

  CanonicalGameplayBindingRegionBridgeObligation prepareBridgeAfterReadback(
      Installation installation,
      RegionBridgePreimage preimage,
      CanonicalGameplayRuntimeActorReference reference) {
    return prepareBridge(installation, preimage, reference, true);
  }

  private CanonicalGameplayBindingRegionBridgeObligation prepareBridge(
      Installation installation,
      RegionBridgePreimage preimage,
      CanonicalGameplayRuntimeActorReference reference,
      boolean afterReadback) {
    Objects.requireNonNull(preimage, "preimage");
    BridgeContext context = preimage.context();
    requireOwnedContext(installation, context);
    return bindingInventory.prepareRegionBridge(
        context.evidence,
        installation.worldRequest,
        context.resolvedRegion,
        reference,
        context.status,
        preimage.redisPreimage(),
        afterReadback);
  }

  private CanonicalGameplayRegionLeaseRedisOwner redisForBridgeRead(BridgeContext context) {
    var deadline = context.grantDeadline();
    if (deadline != null) {
      return redisOwner.forHandoffDeadline(clock, deadline);
    }
    if (boundedBridge()) throw unavailable();
    return redisOwner;
  }

  RegionBridgePreimage probeRegionSessionBinding(
      Installation installation, CanonicalGameplayRuntimeActorReference reference) {
    BridgeContext context = currentBridgeContext(installation);
    CanonicalGameplayRegionLeaseRedisOwner.BindingPreimage redisPreimage =
        redisForBridgeRead(context)
            .probeSessionBinding(
                installation.grant,
                context.status,
                reference.runtimeEntityId(),
                installation.evidence.candidate().identity().sessionId(),
                installation.evidence.candidate().bindingGeneration());
    return new RegionBridgePreimage(context, redisPreimage);
  }

  void applyRegionSessionBinding(
      Installation installation,
      CanonicalGameplayRuntimeActorReference reference,
      String preparedWorldSourceDigest) {
    BridgeContext context = currentBridgeContext(installation);
    var freshness = boundedBridge() ? context.grantDeadline() : context.transferFreshness();
    requireLiveTransferFreshness(freshness);
    var currentWorld =
        resolveExactBridgeSource(
            installation.worldRequest,
            context.evidence().candidate().identity(),
            freshness == null ? null : freshness.toGrpcDeadline(clock));
    requireSameSource(context.source(), currentWorld.source());
    if (!CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
            installation.worldRequest, currentWorld.resolvedRegion())
        .equals(preparedWorldSourceDigest)) {
      throw unavailable();
    }
    requireLiveTransferFreshness(freshness);
    if (freshness == null) {
      applyRegionSessionBinding(redisOwner, installation, reference, context.status(), false);
      return;
    }
    CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        freshness,
        budget -> {
          applyRegionSessionBinding(
              redisOwner.forInstallation(clock, budget),
              installation,
              reference,
              context.status(),
              true);
          return null;
        });
  }

  private void applyRegionSessionBinding(
      CanonicalGameplayRegionLeaseRedisOwner owner,
      Installation installation,
      CanonicalGameplayRuntimeActorReference reference,
      CanonicalGameplayRegionRuntimeStatus currentStatus,
      boolean deadlineBound) {
    var identity = installation.evidence.candidate().identity();
    if (deadlineBound) {
      owner.applySessionBindingWithinHandoff(
          installation.grant,
          currentStatus,
          reference.runtimeEntityId(),
          identity.sessionId(),
          installation.evidence.candidate().bindingGeneration());
    } else {
      owner.applySessionBinding(
          installation.grant,
          currentStatus,
          reference.runtimeEntityId(),
          identity.sessionId(),
          installation.evidence.candidate().bindingGeneration());
    }
  }

  CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readBackRegionSessionBinding(
      Installation installation,
      CanonicalGameplayRegionRuntimeStatus currentStatus,
      CanonicalGameplayRuntimeActorReference reference) {
    BridgeContext context = currentBridgeContext(installation);
    requireCurrentSuccessorOwnerStatus(context.source, currentStatus, context.status);
    return redisForBridgeRead(context)
        .readBackSessionBinding(
            installation.grant,
            context.status,
            reference.runtimeEntityId(),
            installation.evidence.candidate().identity().sessionId(),
            installation.evidence.candidate().bindingGeneration());
  }

  CanonicalGameplayBindingInventoryRepository.RegionBridgeAcknowledgement acknowledgeBridge(
      Installation installation,
      CanonicalGameplayBindingRegionBridgeObligation prepared,
      BridgeContext context,
      CanonicalGameplayRuntimeActorReference reference,
      CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readback) {
    requireOwnedContext(installation, context);
    BridgeContext finalContext = currentBridgeContext(installation);
    requireOwnedContext(installation, finalContext);
    if (!context.source.equals(finalContext.source)
        || !CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
                installation.worldRequest, context.resolvedRegion)
            .equals(
                CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
                    installation.worldRequest, finalContext.resolvedRegion))) {
      throw unavailable();
    }
    requireCurrentSuccessorOwnerStatus(finalContext.source, context.status, finalContext.status);
    java.util.function.Function<
            CanonicalGameplayBindingInventoryRepository,
            CanonicalGameplayBindingInventoryRepository.RegionBridgeAcknowledgement>
        acknowledge =
            inventory ->
                inventory.acknowledgeRegionBridge(
                    prepared,
                    installation.worldRequest,
                    finalContext.resolvedRegion,
                    reference,
                    finalContext.status,
                    readback,
                    clock.instant());
    var ackDeadline = finalContext.grantDeadline();
    if (ackDeadline == null) return acknowledge.apply(bindingInventory);
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        ackDeadline,
        budget ->
            acknowledge.apply(
                bindingInventory.forBudgetWithCommitGuard(
                    budget,
                    () -> {
                      if (ackDeadline.isExpiredIncludingWallCutoff(clock)) throw unavailable();
                    })));
  }

  private void requireOwnedContext(Installation installation, BridgeContext context) {
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(context, "bridgeContext");
    if (!installation.owner.equals(this)
        || !installation.source.equals(context.source)
        || !installation.transitionId.equals(context.evidence.transition().transitionId())
        || context.resolvedRegion == null) {
      throw unavailable();
    }
    requireCurrentSuccessorOwnerStatus(context.source, installation.status, context.status);
    bindingInventory.requireSameProvisionalSource(installation.evidence, context.evidence);
  }

  private CanonicalGameplayBindingProvisionalCasEvidence readCurrentProvisionalEvidence(
      UUID transitionId) {
    return readCurrentProvisionalEvidence(bindingInventory, transitionId);
  }

  private CanonicalGameplayBindingProvisionalCasEvidence readCurrentProvisionalEvidence(
      CanonicalGameplayBindingInventoryRepository inventory, UUID transitionId) {
    requireNoAmbientTransaction();
    CanonicalGameplayBindingProvisionalCasEvidence evidence =
        inventory.readProvisionalCasEvidence(transitionId);
    if (evidence.transition().status()
            != CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL
        || evidence.candidate().lifecycle()
            != CanonicalGameplayBindingInventoryEntry.Lifecycle.PROVISIONAL
        || evidence.expectedPrior() != null
        || evidence.transition().expectedPriorBindingRef() != null
        || evidence.transition().expectedPriorBindingGeneration() != null
        || !evidence.transition().transitionId().equals(transitionId)
        || !evidence.candidate().transitionId().equals(transitionId)) {
      throw unavailable();
    }
    return evidence;
  }

  private CanonicalGameplayRegionRuntimeStatusRepository.Source resolveCurrentInstallationSource(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalInitialPlayerLocationRequest request,
      CanonicalGameplayBindingProvisionalCasEvidence original,
      CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation
          transferSource,
      RegionTransferTopologyCandidate transferTopologyCandidate,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline handoffDeadline) {
    var identity =
        readInstallationInventory(
            bindingInventory,
            transferOwner,
            handoffDeadline,
            inventory ->
                readCurrentInstallationIdentity(
                    inventory, original, transferSource, transferTopologyCandidate));
    return resolveExactBridgeSource(request, identity, grpcDeadline(handoffDeadline)).source;
  }

  private CanonicalGameplayRegionRuntimeStatusRepository.ProvisionalInstallationSource
      provisionalInstallationSource(
          CanonicalGameplayBindingProvisionalCasEvidence original,
          CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation
              transferSource,
          RegionTransferTopologyCandidate transferTopologyCandidate) {
    if (transferSource != null) return null;
    if (transferTopologyCandidate != null) {
      // The frozen predecessor alone may resume enrollment, never install a successor.
      if (transferTopologyCandidate.preEnrollmentTransferId() != null) throw unavailable();
      var frozen = transferTopologyCandidate.frozenProvisional();
      return frozen == null
          ? null
          : new CanonicalGameplayRegionRuntimeStatusRepository.ProvisionalInstallationSource(
              bindingInventory, frozen);
    }
    return new CanonicalGameplayRegionRuntimeStatusRepository.ProvisionalInstallationSource(
        bindingInventory, Objects.requireNonNull(original, "provisional source"));
  }

  private Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
      prepareInstallationSourceCheck(
          CanonicalInitialPlayerLocationRequest request,
          CanonicalGameplayBindingProvisionalCasEvidence original,
          CanonicalGameplayRegionRuntimeStatusRepository.Source source,
          CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation
              transferSource,
          RegionTransferTopologyCandidate transferTopologyCandidate) {
    return budget -> {
      var identity =
          bindingInventory.withinTransferRead(
              budget,
              inventory ->
                  readCurrentInstallationIdentity(
                      inventory, original, transferSource, transferTopologyCandidate));
      // Keep the final World observation at COMMIT admission without opening another SQL
      // connection while the guarded owner transaction holds its locks.
      return () -> {
        requireSameSource(
            source,
            resolveExactBridgeSource(request, identity, budget.deadline().toGrpcDeadline(clock))
                .source);
        budget.check();
      };
    };
  }

  private CanonicalGameplayBindingIdentity readCurrentInstallationIdentity(
      CanonicalGameplayBindingInventoryRepository inventory,
      CanonicalGameplayBindingProvisionalCasEvidence original,
      CanonicalGameplayBindingInventoryRepository.OriginalNewRegionTopologyObservation
          transferSource,
      RegionTransferTopologyCandidate transferTopologyCandidate) {
    if (transferSource != null) {
      return inventory
          .readRegionTransferOriginalSource(
              transferSource.candidate().bindingDecisionId(), transferSource)
          .candidate()
          .bindingIdentity();
    }
    if (transferTopologyCandidate != null) {
      if (transferTopologyCandidate.preEnrollmentTransferId() != null) {
        return inventory.rereadPreEnrollmentTopology(transferTopologyCandidate).bindingIdentity();
      }
      var frozen = transferTopologyCandidate.frozenProvisional();
      if (frozen != null) {
        return inventory.readFrozenProvisionalRegionTransferCandidate(frozen).bindingIdentity();
      }
      var aborted = transferTopologyCandidate.candidate();
      return inventory.readRegionTransferAbortedSource(aborted).candidate().bindingIdentity();
    }
    if (original == null) throw unavailable();
    return readCurrentProvisionalEvidence(inventory, original.transition().transitionId())
        .candidate()
        .identity();
  }

  private <T> T readInstallationInventory(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline handoffDeadline,
      java.util.function.Function<CanonicalGameplayBindingInventoryRepository, T> read) {
    return transferOwner == null
        ? read.apply(bindingInventory)
        : bindingInventory.withinTransferRead(clock, handoffDeadline, read);
  }

  <T> T readInstallationInventory(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget,
      java.util.function.Function<CanonicalGameplayBindingInventoryRepository, T> read) {
    return readInstallationInventory(
        bindingInventory,
        transferOwner,
        OperationDeadline.start(clock, handoffDeadline),
        retainedBudget,
        read);
  }

  <T> T readInstallationInventory(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline handoffDeadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget,
      java.util.function.Function<CanonicalGameplayBindingInventoryRepository, T> read) {
    if (retainedBudget != null) {
      // Do not wrap the ordinary caller's already-budgeted provider: the companion
      // must own its connections independently until its retained lifetime ends.
      return this.bindingInventory.withinTransferRead(retainedBudget, read);
    }
    return transferOwner == null
        ? read.apply(bindingInventory)
        : bindingInventory.withinTransferRead(clock, handoffDeadline, read);
  }

  private <T> T withTransferStatusRepository(
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline handoffDeadline,
      java.util.function.Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return transferOwner == null
        ? operation.apply(statusRepository)
        : transferOwner.withStatusRepository(handoffDeadline, operation);
  }

  <T> T withTransferStatusRepository(
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget,
      java.util.function.Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return withTransferStatusRepository(
        statusRepository,
        transferOwner,
        OperationDeadline.start(clock, handoffDeadline),
        retainedBudget,
        operation);
  }

  <T> T withTransferStatusRepository(
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline handoffDeadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget,
      java.util.function.Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    if (retainedBudget != null) {
      return transferOwner == null
          ? operation.apply(this.statusRepository.forBudget(retainedBudget))
          : transferOwner.withStatusRepository(retainedBudget, operation);
    }
    return transferOwner == null
        ? operation.apply(statusRepository)
        : transferOwner.withStatusRepository(handoffDeadline, operation);
  }

  private ResolvedBridgeSource resolveExactBridgeSource(
      CanonicalInitialPlayerLocationRequest request,
      CanonicalGameplayBindingProvisionalCasEvidence evidence) {
    return resolveExactBridgeSource(request, evidence.candidate().identity(), null);
  }

  private Deadline grpcDeadline(OperationDeadline deadline) {
    return deadline == null ? null : deadline.toGrpcDeadline(clock);
  }

  private ResolvedBridgeSource resolveExactBridgeSource(
      CanonicalInitialPlayerLocationRequest request,
      CanonicalGameplayBindingIdentity identity,
      Deadline operationDeadline) {
    requireNoAmbientTransaction();
    var target = request.getExpectedTarget();
    if (!identity.accountId().toString().equals(request.getCanonicalAccountUuid())
        || !identity.characterId().toString().equals(request.getCharacterUuid())
        || !identity.tenantId().toString().equals(target.getCanonicalTenantUuid())
        || !identity.gameInstanceId().toString().equals(target.getGameInstanceId())
        || !identity
            .playableStateNamespaceId()
            .toString()
            .equals(target.getPlayableStateNamespaceUuid())
        || !"SHARED".equals(identity.playableStateScope())) {
      throw unavailable();
    }

    CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolved =
        placementSource.resolve(request, operationDeadline);
    if (resolved == null) throw unavailable();
    var assignment = resolved.lifecycleAssignment();
    if (!identity.tenantId().equals(assignment.request().canonicalTenantId())
        || !identity.gameInstanceId().equals(assignment.request().canonicalGameInstanceId())
        || !identity.regionId().equals(assignment.operationalRegionId())) {
      throw unavailable();
    }
    return new ResolvedBridgeSource(
        new CanonicalGameplayRegionRuntimeStatusRepository.Source(
            identity.tenantId(),
            identity.gameInstanceId(),
            assignment.canonicalRegionId(),
            assignment.operationalRegionId(),
            assignment.lifecycleEpoch(),
            assignment.lifecycleRowVersion(),
            assignment.request(),
            assignment.captureId(),
            assignment.graphSha256(),
            assignment.preparationInputDigest(),
            resolved.runOwnedFixture()
                ? CanonicalGameplayRegionRuntimeStatusRepository.RUN_OWNED_FIXTURE_SOURCE_KIND
                : CanonicalGameplayRegionRuntimeStatusRepository.HUMAN_CAPTURE_SOURCE_KIND),
        resolved);
  }

  CanonicalGameplayRegionIncarnationSource.StableEvidence readInstallationIncarnation(
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    return readInstallationIncarnation(
        transferOwner, OperationDeadline.start(clock, handoffDeadline), null, source);
  }

  private CanonicalGameplayRegionIncarnationSource.StableEvidence readInstallationIncarnation(
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline deadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    if (transferOwner == null) return readInstallationIncarnation(admittedBudget, source);
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
        clock, deadline, budget -> readInstallationIncarnation(budget, source), null);
  }

  /** Reuses the prepared initialization worker instead of acquiring a third background permit. */
  CanonicalGameplayRegionIncarnationSource.StableEvidence readInstallationIncarnation(
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    // The legacy non-deadline preparation has no resource permit to reuse.
    if (retainedBudget != null) retainedBudget.check();
    requireNoAmbientTransaction();
    CanonicalGameplayRegionIncarnationSource.RegionScope scope =
        CanonicalGameplayRegionIncarnationSource.RegionScope.from(source);
    CanonicalGameplayRegionIncarnationSource.StableEvidence current =
        retainedBudget == null
            ? incarnationSource.readCurrent(scope)
            : incarnationSource.readCurrent(scope, retainedBudget);
    if (retainedBudget != null) retainedBudget.check();
    if (current == null
        || !scope.equals(current.scope())
        || !current.timelineInitializationQualification().matches(scope, current.digest())) {
      throw unavailable();
    }
    return current;
  }

  private static void requireSameIncarnation(
      CanonicalGameplayRegionIncarnationSource.StableEvidence expected,
      CanonicalGameplayRegionIncarnationSource.StableEvidence actual) {
    if (expected == null
        || actual == null
        || !expected.scope().equals(actual.scope())
        || !java.util.Arrays.equals(expected.scopeBytes(), actual.scopeBytes())
        || !java.util.Arrays.equals(expected.canonicalBytes(), actual.canonicalBytes())) {
      throw unavailable();
    }
  }

  OperationDeadline renewedInstallationDeadline(OperationDeadline deadline) {
    // Anchor before sending renew so response latency cannot restart its SQL commit window.
    long ttlMillis = leaseTtl.toMillis();
    if (ttlMillis <= 0L) throw unavailable();
    return deadline.withElapsedLimit(Duration.ofMillis(ttlMillis));
  }

  private static <T> T withInstallationStatusRepository(
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      OperationDeadline deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
          prepareCurrentSourceCheck,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant,
      java.util.function.Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return transferOwner == null
        ? operation.apply(statusRepository)
        : transferOwner.withInstallationStatusRepository(
            deadline, prepareCurrentSourceCheck, requireCurrentGrant, operation);
  }

  private void requireInitialInstallationLeaseWindow(
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    Deadline guaranteedRenewal = Deadline.after(leaseTtl.toMillis(), TimeUnit.MILLISECONDS);
    if (!budget.deadline().toGrpcDeadline().isBefore(guaranteedRenewal)) throw unavailable();
  }

  static long renewedGrantDeadline(long renewalStartedAt, Duration leaseTtl, long deadline) {
    try {
      long ttlMillis = leaseTtl.toMillis();
      if (ttlMillis <= 0L) throw unavailable();
      return Math.min(deadline, Math.addExact(renewalStartedAt, ttlMillis));
    } catch (ArithmeticException invalid) {
      throw unavailable();
    }
  }

  private static long exactExpectedRegionEpoch(BigInteger value) {
    Objects.requireNonNull(value, "regionEpoch");
    try {
      long result = value.longValueExact();
      if (result <= 0L) throw unavailable();
      return result;
    } catch (ArithmeticException invalid) {
      throw unavailable();
    }
  }

  private static void requireSameSource(
      CanonicalGameplayRegionRuntimeStatusRepository.Source expected,
      CanonicalGameplayRegionRuntimeStatusRepository.Source actual) {
    if (!expected.equals(actual)) throw unavailable();
  }

  private static void requireNoAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw unavailable();
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException(
        "Canonical Game Session region owner requires current exact assignment and lease evidence");
  }

  private sealed interface TransferAdvance permits UnqualifiedAdvance, QualifiedAdvance {}

  private record UnqualifiedAdvance(FrozenOriginal original) implements TransferAdvance {}

  private record QualifiedAdvance(UUID transferId, FrozenOriginal original)
      implements TransferAdvance {}

  private record PendingTransfer(
      CanonicalGameplayRegionLeaseOwner owner,
      TransferAdvance advance,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
      CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
      long expectedRegionEpoch,
      CanonicalGameplayRegionRuntimeStatus prior,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
      CanonicalGameplayOriginalNewCandidate transferCandidate) {
    private FrozenOriginal frozenOriginal() {
      return advance instanceof QualifiedAdvance qualified
          ? qualified.original()
          : ((UnqualifiedAdvance) advance).original();
    }

    private PendingTransfer withFrozenOriginal(FrozenOriginal original) {
      return withAdvance(
          advance instanceof QualifiedAdvance qualified
              ? new QualifiedAdvance(qualified.transferId(), original)
              : new UnqualifiedAdvance(original));
    }

    private PendingTransfer afterQualifiedAdvance(UUID transferId) {
      return withAdvance(new QualifiedAdvance(transferId, frozenOriginal()));
    }

    private PendingTransfer requalifyEmptyAdvance() {
      if (!(advance instanceof QualifiedAdvance qualified) || qualified.transferId() != null) {
        throw unavailable();
      }
      return withAdvance(new UnqualifiedAdvance(null));
    }

    private PendingTransfer withAdvance(TransferAdvance replacement) {
      return withAdvanceAndPrior(replacement, prior);
    }

    private PendingTransfer withPrior(CanonicalGameplayRegionRuntimeStatus predecessor) {
      return withAdvanceAndPrior(advance, predecessor);
    }

    private PendingTransfer withAdvanceAndPrior(
        TransferAdvance replacement, CanonicalGameplayRegionRuntimeStatus predecessor) {
      return new PendingTransfer(
          owner,
          replacement,
          transferOwner,
          transitionId,
          worldRequest,
          evidence,
          source,
          incarnation,
          preparation,
          expectedRegionEpoch,
          predecessor,
          grant,
          transferCandidate);
    }
  }

  static sealed class TransferCompletionUnconfirmed extends IllegalStateException
      permits FrozenTransferUnconfirmed {
    private static final long serialVersionUID = 1L;
    private final transient PendingTransfer pending;

    private TransferCompletionUnconfirmed(PendingTransfer pending, RuntimeException cause) {
      this("Normal region handoff completion requires current exact verification", pending, cause);
    }

    private TransferCompletionUnconfirmed(
        String message, PendingTransfer pending, RuntimeException cause) {
      super(message, cause);
      this.pending = pending;
    }
  }

  static final class FrozenTransferUnconfirmed extends TransferCompletionUnconfirmed {
    private static final long serialVersionUID = 1L;

    private FrozenTransferUnconfirmed(PendingTransfer pending, RuntimeException cause) {
      super(
          "Frozen region transfer continuation requires the same current owner grant",
          pending,
          cause);
    }
  }

  private record CompletedTransfer(
      UUID id, CanonicalGameplayRegionOwnerTransferCoordinator owner) {}

  /** Private construction prevents caller-created installation/readback objects. */
  final class Installation {
    private final CanonicalGameplayRegionLeaseOwner owner;
    final UUID transitionId;
    final CanonicalInitialPlayerLocationRequest worldRequest;
    final CanonicalGameplayBindingProvisionalCasEvidence evidence;
    final CanonicalGameplayRegionRuntimeStatusRepository.Source source;
    final CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation;
    final CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation;
    final CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant;
    final CanonicalGameplayRegionRuntimeStatus status;
    private final CompletedTransfer completedTransfer;

    private Installation(
        UUID transitionId,
        CanonicalInitialPlayerLocationRequest worldRequest,
        CanonicalGameplayBindingProvisionalCasEvidence evidence,
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
        CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation,
        CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
        CanonicalGameplayRegionRuntimeStatus status,
        CompletedTransfer completedTransfer) {
      this.owner = CanonicalGameplayRegionLeaseOwner.this;
      this.transitionId = transitionId;
      this.worldRequest = worldRequest;
      this.evidence = evidence;
      this.source = source;
      this.incarnation = incarnation;
      this.preparation = preparation;
      this.grant = grant;
      this.status = status;
      this.completedTransfer = completedTransfer;
    }

    CanonicalGameplayRegionExecutionCurrentness.Ledger observeMovementLedger(
        CanonicalMovementBatchRepository batches,
        CanonicalGameplayRegionExecutionCurrentness.Phase phase,
        OperationDeadline deadline) {
      return owner.observeOrdinaryMovementLedger(this, batches, phase, null, deadline);
    }

    CanonicalGameplayRegionExecutionCurrentness.Ledger observeMovementLedger(
        CanonicalMovementBatchRepository batches,
        CanonicalGameplayRegionExecutionCurrentness.Phase phase,
        CanonicalMovementBatchRepository.Batch expected,
        OperationDeadline deadline) {
      return owner.observeOrdinaryMovementLedger(this, batches, phase, expected, deadline);
    }

    /** See {@link CanonicalGameplayRegionLeaseOwner#servingInstallation}. */
    Installation serving() {
      return owner.servingInstallation(this);
    }

    /**
     * True only when Redis positively answered that this exact grant is gone. An unreachable Redis
     * throws instead: that proves neither possession nor loss.
     */
    boolean leaseLost() {
      requireNoAmbientTransaction();
      return owner.redisOwner.isLost(grant);
    }

    OperationDeadline movementDeadline() {
      return OperationDeadline.start(owner.clock, Long.MAX_VALUE);
    }

    <T> T withMovementBudget(
        OperationDeadline deadline,
        Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> operation) {
      return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
          owner.clock, deadline, operation, null);
    }

    long requireMovementPlanning(CanonicalGameplayBindingIdentity identity) {
      long fence = status.executorFence().longValueExact();
      owner.requireMovementExecutor(
          this,
          identity.tenantId(),
          identity.gameInstanceId(),
          identity.regionId(),
          identity.regionEpoch().longValueExact(),
          fence);
      return fence;
    }

    void requireMovementExecutor(CanonicalMovementPlan plan) {
      requireMovementFence(plan, plan.executorFence());
    }

    long requireMovementReceiptRecovery(CanonicalMovementPlan original) {
      long currentFence = status.executorFence().longValueExact();
      if (currentFence <= original.executorFence()) throw unavailable();
      requireMovementFence(original, currentFence);
      return currentFence;
    }

    private void requireMovementFence(CanonicalMovementPlan plan, long fence) {
      owner.requireMovementExecutor(
          this, plan.tenantId(), plan.gameInstanceId(), plan.regionId(), plan.regionEpoch(), fence);
    }
  }

  record BridgeContext(
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus status,
      CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolvedRegion,
      OperationDeadline transferFreshness,
      OperationDeadline grantDeadline) {}

  record RegionBridgePreimage(
      BridgeContext context,
      CanonicalGameplayRegionLeaseRedisOwner.BindingPreimage redisPreimage) {}

  record OriginalNewFinalBindingCurrentness(
      OriginalNewFinalBindingCurrentProof proof, OperationDeadline grantDeadline) {}

  /**
   * Read-only proof that this private owner, World source, Entity reference, and Redis binding
   * still match the retained original-NEW acknowledgement. It grants no admission authority.
   */
  static final class OriginalNewFinalBindingCurrentProof {
    private final CanonicalGameplayOriginalNewCandidate candidate;
    private final String candidateDigest;
    private final CanonicalGameplayBindingRegionBridgeObligation acknowledgement;
    private final CanonicalGameplayRegionRuntimeStatusRepository.Source source;
    private final CanonicalGameplayRegionRuntimeStatus status;
    private final CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation;
    private final String worldSourceDigest;
    private final String entityReferenceDigest;
    private final CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readback;
    private final OperationDeadline ordinaryGrantDeadline;

    private OriginalNewFinalBindingCurrentProof(
        CanonicalGameplayOriginalNewCandidate candidate,
        String candidateDigest,
        CanonicalGameplayBindingRegionBridgeObligation acknowledgement,
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        CanonicalGameplayRegionRuntimeStatus status,
        CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
        String worldSourceDigest,
        String entityReferenceDigest,
        CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readback,
        OperationDeadline ordinaryGrantDeadline) {
      this.candidate = candidate;
      this.candidateDigest = candidateDigest;
      this.acknowledgement = acknowledgement;
      this.source = source;
      this.status = status;
      this.incarnation = incarnation;
      this.worldSourceDigest = worldSourceDigest;
      this.entityReferenceDigest = entityReferenceDigest;
      this.readback = readback;
      this.ordinaryGrantDeadline = ordinaryGrantDeadline;
    }

    boolean matchesCurrentEntityReference(CanonicalGameplayRuntimeActorReference reference) {
      return reference != null
          && entityReferenceDigest.equals(
              CanonicalGameplayRegionBindingBridgeProofs.entityReferenceDigest(reference));
    }

    boolean sameRetainedBindingEvidenceAs(OriginalNewFinalBindingCurrentProof other) {
      return other != null
          && candidateDigest.equals(other.candidateDigest)
          && candidate.equals(other.candidate)
          && acknowledgement.equals(other.acknowledgement)
          && source.equals(other.source)
          && CanonicalGameplayRegionOwnerTransferRepository.isCurrentSuccessorStatus(
              status, other.status)
          && Arrays.equals(incarnation.canonicalBytes(), other.incarnation.canonicalBytes())
          && worldSourceDigest.equals(other.worldSourceDigest)
          && entityReferenceDigest.equals(other.entityReferenceDigest)
          && readback.digest().equals(other.readback.digest());
    }
  }

  private record ResolvedBridgeSource(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolvedRegion) {}
}
