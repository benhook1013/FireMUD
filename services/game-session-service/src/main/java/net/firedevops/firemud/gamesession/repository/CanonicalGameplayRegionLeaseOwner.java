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
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.runtime.RuntimeIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayActorOrigins;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingInventoryEntry;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingProvisionalCasEvidence;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingRegionBridgeObligation;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.CanonicalGameplayRuntimeActorReference;
import net.firedevops.firemud.gamesession.entity.CanonicalGameplayRegionRuntimeStatus;
import net.firedevops.firemud.gamesession.service.CanonicalInitialPlayerLocationRegionResolver;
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

  private final CanonicalGameplayBindingInventoryRepository bindingInventory;
  private final CanonicalGameplayRegionRuntimeStatusRepository statusRepository;
  private final CanonicalGameplayRegionLeaseRedisOwner redisOwner;
  private final CanonicalGameplayRegionIncarnationSource incarnationSource;
  private final CanonicalInitialPlayerLocationRegionResolver worldRegionResolver;
  private final RuntimeIdentity runtimeIdentity;
  private final Duration leaseTtl;
  private final Clock clock;
  private final boolean deadlineBoundInstallation;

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
        worldRegionResolver,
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
    this.deadlineBoundInstallation = deadlineBoundInstallation;
    this.bindingInventory = Objects.requireNonNull(bindingInventory, "bindingInventory");
    this.statusRepository = Objects.requireNonNull(statusRepository, "statusRepository");
    this.redisOwner = Objects.requireNonNull(redisOwner, "redisOwner");
    this.incarnationSource = Objects.requireNonNull(incarnationSource, "incarnationSource");
    this.worldRegionResolver = Objects.requireNonNull(worldRegionResolver, "worldRegionResolver");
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
    if (!deadlineBoundInstallation || transferOwner != null) {
      return installForTransition(
          existingRegionInstallation,
          transitionId,
          worldRequest,
          transferOwner,
          absoluteDeadlineMillis,
          bindingInventory,
          statusRepository,
          redisOwner,
          null);
    }
    long maximum = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_OPERATION_MILLIS;
    Deadline monotonicDeadline = Deadline.after(maximum, TimeUnit.MILLISECONDS);
    long installationDeadline = Math.min(absoluteDeadlineMillis, deadlineAfter(clock, maximum));
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
        clock,
        installationDeadline,
        monotonicDeadline,
        budget ->
            installForTransition(
                existingRegionInstallation,
                transitionId,
                worldRequest,
                null,
                budget.absoluteDeadlineMillis(),
                bindingInventory.forBudget(budget),
                statusRepository.forBudget(budget),
                redisOwner.forInstallation(clock, budget),
                budget),
        null);
  }

  private static long deadlineAfter(Clock clock, long millis) {
    if (millis <= 0) throw unavailable();
    try {
      return Math.addExact(clock.millis(), millis);
    } catch (ArithmeticException invalid) {
      throw unavailable();
    }
  }

  private Installation installForTransition(
      Installation existingRegionInstallation,
      UUID transitionId,
      CanonicalInitialPlayerLocationRequest worldRequest,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long absoluteDeadlineMillis,
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionLeaseRedisOwner redisOwner,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget) {
    requireNoAmbientTransaction();
    Deadline admittedDeadline = admittedBudget == null ? null : admittedBudget.operationDeadline();
    Objects.requireNonNull(transitionId, "transitionId");
    Objects.requireNonNull(worldRequest, "worldRequest");
    // Freeze the existing five-second transfer budget once, not once per inventory read.
    // Anchor the monotonic World deadline with the entry wall-clock sample.
    Deadline enteredAt = Deadline.after(0, TimeUnit.NANOSECONDS);
    long startedAt = clock.millis();
    long requestedDeadline = absoluteDeadlineMillis;
    if (transferOwner != null || deadlineBoundInstallation) {
      if (Context.current().isCancelled()) throw unavailable();
      if (Context.current().getDeadline() != null) {
        long remaining = Context.current().getDeadline().timeRemaining(TimeUnit.MILLISECONDS);
        if (remaining <= 0) throw unavailable();
        requestedDeadline =
            Math.min(requestedDeadline, Math.addExact(startedAt, Math.min(5000L, remaining)));
      }
    }
    final long handoffDeadline =
        transferOwner == null && !deadlineBoundInstallation
            ? requestedDeadline
            : Math.min(requestedDeadline, Math.addExact(startedAt, 5_000L));
    Deadline scopedWorldDeadline = worldDeadline(enteredAt, startedAt, handoffDeadline);
    Deadline worldDeadline =
        admittedDeadline == null
            ? scopedWorldDeadline
            : admittedDeadline.minimum(scopedWorldDeadline);
    // A prior advance may have retained the positive SQL result before a later observation
    // failed. Recover only its captured original, never synthetic provisional authority.
    var frozenOriginal =
        transferOwner != null && existingRegionInstallation == null
            ? transferOwner.frozenOriginal(transitionId, handoffDeadline, worldDeadline)
            : null;
    var selectedOriginal =
        transferOwner == null || existingRegionInstallation != null
            ? new CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation(
                null, null)
            : readInstallationInventory(
                bindingInventory,
                transferOwner,
                handoffDeadline,
                worldDeadline,
                inventory ->
                    inventory.readRegionTransferOriginal(
                        transitionId, frozenOriginal == null ? null : frozenOriginal.candidate()));
    var transferTopologyCandidate = selectedOriginal.abortedCandidate();
    var retainedOriginal = selectedOriginal.committedSource();
    CanonicalGameplayBindingProvisionalCasEvidence evidence =
        retainedOriginal != null || transferTopologyCandidate != null
            ? null
            : readInstallationInventory(
                bindingInventory,
                transferOwner,
                handoffDeadline,
                worldDeadline,
                inventory -> readCurrentProvisionalEvidence(inventory, transitionId));
    ResolvedBridgeSource initialResolved =
        retainedOriginal != null
            ? resolveExactBridgeSource(
                worldRequest, retainedOriginal.candidate().bindingIdentity(), worldDeadline)
            : transferTopologyCandidate != null
                ? resolveExactBridgeSource(
                    worldRequest, transferTopologyCandidate.bindingIdentity(), worldDeadline)
                : resolveExactBridgeSource(
                    worldRequest, evidence.candidate().identity(), worldDeadline);
    CanonicalGameplayRegionRuntimeStatusRepository.Source source = initialResolved.source;
    CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation =
        readInstallationIncarnation(transferOwner, handoffDeadline, worldDeadline, source);
    long expectedRegionEpoch =
        exactExpectedRegionEpoch(
            retainedOriginal != null
                ? retainedOriginal.candidate().bindingIdentity().regionEpoch()
                : transferTopologyCandidate != null
                    ? transferTopologyCandidate.bindingIdentity().regionEpoch()
                    : evidence.candidate().identity().regionEpoch());
    CanonicalGameplayRegionRuntimeStatus prior =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                worldDeadline,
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
      transferOwner.requireRetainedCommittedOriginal(
          retainedOriginal, prior, handoffDeadline, worldDeadline);
    }
    if (frozenOriginal != null) {
      if (prior == null || retainedOriginal != null && retainedOriginal.finalReceipt().isEmpty()) {
        throw unavailable();
      }
      transferOwner.requireFrozenOriginal(
          frozenOriginal, source, prior, handoffDeadline, worldDeadline);
    }
    CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner =
        transferOwner == null
            ? redisOwner
            : redisOwner.forHandoffDeadline(clock, handoffDeadline, worldDeadline);
    UUID transferId = null;
    CompletedTransfer completedInstallationTransfer = null;
    CanonicalGameplayRegionOwnerTransferRepository.Freshness transferFreshness = null;
    PendingTransfer pending = null;
    CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource transferSource =
        retainedOriginal;
    CanonicalGameplayOriginalNewCandidate transferCandidate =
        retainedOriginal != null ? retainedOriginal.candidate() : transferTopologyCandidate;

    CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation preparation;
    CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant;
    boolean reusingRegionGrant = false;
    boolean recoveringRetainedGrant = false;
    if (prior == null) {
      if (existingRegionInstallation != null) throw unavailable();
      preparation =
          withTransferStatusRepository(
                  statusRepository,
                  transferOwner,
                  handoffDeadline,
                  worldDeadline,
                  repository -> repository.findTimelinePreparation(source))
              .orElse(null);
      if (preparation == null) {
        CanonicalGameplayRegionLeaseRedisOwner.TimelineAbsenceProof absenceProof =
            handoffRedisOwner.requireTimelineAbsent(source, incarnation);
        preparation =
            withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                worldDeadline,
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
          // Redis initialized but no owner row committed: held. Lost-completion recovery
          // needs the owner row, and a fresh grant could never match the original token.
          || preparation.phase()
              == CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparationPhase
                  .REDIS_INITIALIZED) {
        throw unavailable();
      }
      try (CanonicalGameplayRegionLeaseRedisOwner.PreparedTimelineInitialization session =
          handoffRedisOwner.prepareTimelineInitialization(preparation, leaseTtl, runtimeIdentity)) {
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
                          worldRequest, beforeClaimEvidence.candidate().identity(), worldDeadline);
                  requireSameSource(source, beforeClaimWorld.source);
                  CanonicalGameplayRegionIncarnationSource.StableEvidence beforeClaimIncarnation =
                      readInstallationIncarnation(budget, source);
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
        // The claim is single-use: any failure after it leaves INITIALIZING held.
        var permit =
            transferOwner == null ? claim.apply(null) : session.runWithinRetainedPermit(claim);
        grant = session.initialize(permit.orElse(null));
      }
      handoffRedisOwner.verifyInitializedTimeline(grant, preparation);
      requireSameIncarnation(
          incarnation,
          readInstallationIncarnation(transferOwner, handoffDeadline, worldDeadline, source));
      ResolvedBridgeSource afterInitWorld =
          resolveExactBridgeSource(worldRequest, evidence.candidate().identity(), worldDeadline);
      requireSameSource(source, afterInitWorld.source);
      bindingInventory.requireSameProvisionalSource(
          evidence,
          readInstallationInventory(
              bindingInventory,
              transferOwner,
              handoffDeadline,
              worldDeadline,
              inventory -> readCurrentProvisionalEvidence(inventory, transitionId)));
      var redisInitializedPreparation = preparation;
      preparation =
          withTransferStatusRepository(
              statusRepository,
              transferOwner,
              handoffDeadline,
              worldDeadline,
              repository ->
                  repository.markRedisInitialized(
                      redisInitializedPreparation,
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
                  worldDeadline,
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
        handoffRedisOwner.verifyInitializedTimeline(grant, preparation);
        // The timeline marker follows the current owner, including a successor. Requalify any
        // retained transfer before the live token can supply an installation.
        var completedTransfer =
            withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                worldDeadline,
                repository -> {
                  if (repository.find(source).filter(prior::equals).isEmpty()) throw unavailable();
                  return repository.findCompletedTransfer(prior);
                });
        if (completedTransfer.isPresent()) {
          if (transferOwner == null) throw unavailable();
          completedInstallationTransfer =
              new CompletedTransfer(completedTransfer.orElseThrow(), transferOwner);
          transferFreshness =
              requireCurrentCompletedTransfer(
                  completedInstallationTransfer,
                  grant,
                  prior,
                  handoffDeadline,
                  worldDeadline,
                  admittedBudget);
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
                  worldDeadline,
                  inventory ->
                      inventory.readRegionTransferOriginalCandidate(transitionId, evidence));
        }
        CanonicalGameplayOriginalNewCandidate pinnedTransferCandidate = transferCandidate;
        // A fresh-token acquire establishes scoped lease absence and refuses all live grants.
        grant = handoffRedisOwner.acquire(source, expectedRegionEpoch, leaseTtl, runtimeIdentity);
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
                prior,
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
                  handoffDeadline,
                  worldDeadline));
          requireSameIncarnation(
              incarnation,
              readInstallationIncarnation(transferOwner, handoffDeadline, worldDeadline, source));
          handoffRedisOwner.verifyInitializedTimeline(grant, preparation);
          handoffRedisOwner.requireCurrent(grant);
          pending =
              qualifyPendingAdvance(pending, handoffRedisOwner, handoffDeadline, worldDeadline);
          transferId = ((QualifiedAdvance) pending.advance()).transferId();
        } catch (RuntimeException failure) {
          throw new TransferCompletionUnconfirmed(pending, failure);
        }
        // Keep the original's terminal topology separate from provisional bridge authority.
        try {
          var observed =
              readInstallationInventory(
                  bindingInventory,
                  transferOwner,
                  handoffDeadline,
                  worldDeadline,
                  inventory ->
                      inventory.readRegionTransferOriginal(transitionId, pinnedTransferCandidate));
          transferTopologyCandidate = observed.abortedCandidate();
          transferSource = observed.committedSource();
        } catch (RuntimeException failure) {
          throw new TransferCompletionUnconfirmed(pending, failure);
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
            worldDeadline,
            handoffRedisOwner);
        grant = existingRegionInstallation.grant;
        completedInstallationTransfer = existingRegionInstallation.completedTransfer;
        reusingRegionGrant = true;
      }
    }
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
              handoffDeadline,
              worldDeadline);
      requireSameSource(source, afterAcquire);
      // Response and SQL latency consume the renewed grant, never extend its authority.
      var installDeadline =
          transferOwner == null
              ? new InstallationDeadline(handoffDeadline, null)
              : renewedInstallationDeadline(handoffDeadline, worldDeadline);
      if (!recoveringRetainedGrant) {
        if (transferOwner == null && prior == null && admittedDeadline != null) {
          // Redis begins renewal after this observation, so its earliest expiry must
          // cover the entire bounded initial SQL installation.
          Deadline guaranteedRenewal = Deadline.after(leaseTtl.toMillis(), TimeUnit.MILLISECONDS);
          if (!admittedDeadline.isBefore(guaranteedRenewal)) throw unavailable();
        }
        if (reusingRegionGrant && completedInstallationTransfer != null) {
          transferFreshness =
              requireCurrentCompletedTransfer(
                  completedInstallationTransfer,
                  grant,
                  prior,
                  handoffDeadline,
                  worldDeadline,
                  admittedBudget);
          handoffRedisOwner.renew(grant, leaseTtl, clock, transferFreshness);
        } else {
          handoffRedisOwner.renew(grant, leaseTtl);
        }
      }
      handoffRedisOwner.requireCurrent(grant);
      requireSameIncarnation(
          incarnation,
          readInstallationIncarnation(transferOwner, handoffDeadline, worldDeadline, source));
      handoffRedisOwner.verifyInitializedTimeline(grant, preparation);

      if ((transferOwner != null || deadlineBoundInstallation) && clock.millis() >= handoffDeadline)
        throw unavailable();
      var prepareCurrentSourceCheck =
          prepareInstallationSourceCheck(
              worldRequest, evidence, source, transferSource, transferTopologyCandidate);
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant =
          budget -> handoffRedisOwner.forInstallation(clock, budget).requireCurrent(grant);
      var handoffPreparation =
          pending != null || transferOwner != null && prior == null ? preparation : null;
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
                prior,
                grant.tokenCorrelation(),
                grant.ownerService(),
                grant.ownerInstanceId(),
                installDeadline.wallMillis(),
                installDeadline.monotonic(),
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
                ? prior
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
                            prior,
                            grant.tokenCorrelation(),
                            grant.ownerService(),
                            grant.ownerInstanceId(),
                            clock.instant(),
                            null,
                            handoffPreparation,
                            provisionalSource));
      }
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
          handoffPreparation != null || reusingRegionGrant || completedInstallationTransfer != null,
          transferFreshness,
          handoffDeadline,
          worldDeadline,
          admittedBudget);
    } catch (RuntimeException failure) {
      if (pending == null) throw failure;
      throw new TransferCompletionUnconfirmed(pending, failure);
    }
  }

  private PendingTransfer qualifyPendingAdvance(
      PendingTransfer pending,
      CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner,
      long deadline,
      Deadline worldDeadline) {
    var original = ((UnqualifiedAdvance) pending.advance()).original();
    var transferOwner = pending.transferOwner();
    java.util.function.Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireGrant =
        budget -> handoffRedisOwner.forInstallation(clock, budget).requireCurrent(pending.grant());
    var transferId =
        original == null
            ? transferOwner.advanceWithSuccessorGrant(
                pending.source(), pending.prior(), deadline, worldDeadline, requireGrant)
            : transferOwner.resumeWithSuccessorGrant(
                original, pending.source(), pending.prior(), deadline, worldDeadline, requireGrant);
    return pending.afterQualifiedAdvance(transferId);
  }

  /** Resumes the same process's still-current grant after an unconfirmed transfer step. */
  Installation resumeCompletedTransfer(
      TransferCompletionUnconfirmed interrupted, long absoluteDeadlineMillis) {
    requireNoAmbientTransaction();
    var pending = Objects.requireNonNull(interrupted, "interrupted").pending;
    if (pending == null || pending.owner() != this) throw unavailable();
    try {
      return resumePendingTransfer(pending, absoluteDeadlineMillis);
    } catch (TransferCompletionUnconfirmed exactContinuation) {
      throw exactContinuation;
    } catch (RuntimeException retryFailure) {
      throw new TransferCompletionUnconfirmed(pending, retryFailure);
    }
  }

  private Installation resumePendingTransfer(PendingTransfer pending, long absoluteDeadlineMillis) {
    // Anchor the monotonic World deadline with the entry wall-clock sample.
    Deadline enteredAt = Deadline.after(0, TimeUnit.NANOSECONDS);
    long startedAt = clock.millis();
    long deadline = Math.min(absoluteDeadlineMillis, Math.addExact(startedAt, 5_000L));
    if (startedAt >= deadline) throw unavailable();
    Deadline retryDeadline = worldDeadline(enteredAt, startedAt, deadline);
    Deadline callerDeadline = Context.current().getDeadline();
    Deadline worldDeadline =
        callerDeadline == null ? retryDeadline : retryDeadline.minimum(callerDeadline);
    CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner =
        redisOwner.forHandoffDeadline(clock, deadline, worldDeadline);
    handoffRedisOwner.requireGrantScope(
        pending.grant(), pending.source(), pending.expectedRegionEpoch(), runtimeIdentity);
    handoffRedisOwner.requireCurrent(pending.grant());
    handoffRedisOwner.verifyInitializedTimeline(pending.grant(), pending.preparation());
    requireSameIncarnation(
        pending.incarnation(),
        readInstallationIncarnation(
            pending.transferOwner(), deadline, worldDeadline, pending.source()));
    var transferOwner = pending.transferOwner();
    var current =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                deadline,
                worldDeadline,
                repository -> repository.find(pending.source()))
            .filter(
                status -> status.regionEpoch() == pending.expectedRegionEpoch() && !status.paused())
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    var grant = pending.grant();
    boolean installedForGrant =
        current.leaseTokenCorrelation().equals(grant.tokenCorrelation())
            && current.ownerService().equals(grant.ownerService())
            && current.ownerInstanceId().equals(grant.ownerInstanceId());
    var observed = readPendingTransferOriginal(pending, deadline, worldDeadline);
    var transferSource = observed.committedSource();
    requireSameSource(
        pending.source(),
        resolveCurrentInstallationSource(
            bindingInventory,
            pending.worldRequest(),
            pending.evidence(),
            transferSource,
            observed.abortedCandidate(),
            transferOwner,
            deadline,
            worldDeadline));
    handoffRedisOwner.requireCurrent(grant);
    var continuation = pending;
    boolean requalifyEmptyAdvance =
        pending.advance() instanceof QualifiedAdvance advance
            && advance.transferId() == null
            && !installedForGrant;
    if (pending.advance() instanceof UnqualifiedAdvance || requalifyEmptyAdvance) {
      if (installedForGrant || !matchesPendingPredecessor(pending, current)) throw unavailable();
      var qualification =
          pending.advance() instanceof UnqualifiedAdvance
              ? pending
              : pending.requalifyEmptyAdvance();
      var original = ((UnqualifiedAdvance) qualification.advance()).original();
      if (transferSource != null && original == null) {
        transferOwner.requireRetainedCommittedOriginal(
            transferSource, current, deadline, worldDeadline);
      }
      handoffRedisOwner.requireCurrent(grant);
      try {
        continuation =
            qualifyPendingAdvance(qualification, handoffRedisOwner, deadline, worldDeadline);
      } catch (RuntimeException failure) {
        throw new TransferCompletionUnconfirmed(pending, failure);
      }
    }
    try {
      if (continuation != pending) {
        // Qualification may have observed a terminal lifecycle under the same original identity.
        observed = readPendingTransferOriginal(continuation, deadline, worldDeadline);
      }
      return finishResumedTransfer(
          continuation,
          current,
          observed,
          handoffRedisOwner,
          installedForGrant,
          deadline,
          worldDeadline);
    } catch (RuntimeException failure) {
      if (continuation == pending) throw failure;
      // A later failure must retain the successful advance, including an exact empty result.
      throw new TransferCompletionUnconfirmed(continuation, failure);
    }
  }

  private CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation
      readPendingTransferOriginal(PendingTransfer pending, long deadline, Deadline worldDeadline) {
    return readInstallationInventory(
        bindingInventory,
        pending.transferOwner(),
        deadline,
        worldDeadline,
        inventory ->
            inventory.readRegionTransferOriginal(
                pending.transitionId(), pending.transferCandidate()));
  }

  private static boolean matchesPendingPredecessor(
      PendingTransfer pending, CanonicalGameplayRegionRuntimeStatus current) {
    return CanonicalGameplayRegionOwnerTransferRepository.sourceDigest(
            pending.source(), pending.prior())
        .equals(
            CanonicalGameplayRegionOwnerTransferRepository.sourceDigest(pending.source(), current));
  }

  private Installation finishResumedTransfer(
      PendingTransfer pending,
      CanonicalGameplayRegionRuntimeStatus current,
      CanonicalGameplayBindingInventoryRepository.RegionTransferOriginalObservation observed,
      CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner,
      boolean installedForGrant,
      long deadline,
      Deadline worldDeadline) {
    var transferOwner = pending.transferOwner();
    var transferId = ((QualifiedAdvance) pending.advance()).transferId();
    var grant = pending.grant();
    var transferSource = observed.committedSource();
    var transferTopologyCandidate = observed.abortedCandidate();
    CanonicalGameplayRegionRuntimeStatus installed;
    CanonicalGameplayRegionOwnerTransferRepository.Freshness transferFreshness = null;
    if (installedForGrant) {
      // Recover the exact committed successor without reopening enrollment or renewing its grant.
      if (transferId == null) {
        installed = current;
      } else {
        var recovered =
            transferOwner.recoverCompleted(
                transferId,
                grant.ownerInstanceId(),
                grant.tokenCorrelation(),
                deadline,
                worldDeadline);
        installed = recovered.status();
        transferFreshness = recovered.freshness();
      }
    } else {
      if (!matchesPendingPredecessor(pending, current)) throw unavailable();
      // Install rechecks the qualified transfer ID, phase and complete inventory before replacing
      // the predecessor. A qualified empty advance follows the ordinary guarded install.
      var installDeadline = renewedInstallationDeadline(deadline, worldDeadline);
      var installRedisOwner =
          redisOwner.forHandoffDeadline(
              clock, installDeadline.wallMillis(), installDeadline.monotonic());
      installRedisOwner.renew(grant, leaseTtl);
      requireSameSource(
          pending.source(),
          resolveCurrentInstallationSource(
              bindingInventory,
              pending.worldRequest(),
              pending.evidence(),
              transferSource,
              transferTopologyCandidate,
              transferOwner,
              deadline,
              worldDeadline));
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
      try {
        if (transferId == null) {
          requireSameIncarnation(
              pending.incarnation(),
              readInstallationIncarnation(
                  transferOwner, deadline, worldDeadline, pending.source()));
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
                          current,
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
                  current,
                  grant.tokenCorrelation(),
                  grant.ownerService(),
                  grant.ownerInstanceId(),
                  installDeadline.wallMillis(),
                  installDeadline.monotonic(),
                  pending.preparation(),
                  provisionalSource,
                  prepareCurrentSourceCheck,
                  requireCurrentGrant);
          installed = successor.status();
          transferFreshness = successor.freshness();
        }
      } catch (RuntimeException installFailure) {
        if (transferId == null) throw installFailure;
        try {
          var recovered =
              transferOwner.recoverCompleted(
                  transferId,
                  grant.ownerInstanceId(),
                  grant.tokenCorrelation(),
                  deadline,
                  worldDeadline);
          installed = recovered.status();
          transferFreshness = recovered.freshness();
        } catch (RuntimeException completedRecoveryFailure) {
          installFailure.addSuppressed(completedRecoveryFailure);
          throw installFailure;
        }
      }
    }
    if (clock.millis() >= deadline) throw unavailable();
    if (transferSource == null && transferTopologyCandidate == null) {
      // A terminal Account outcome may have arrived before independent verification.
      var terminal = readPendingTransferOriginal(pending, deadline, worldDeadline);
      transferTopologyCandidate = terminal.abortedCandidate();
      transferSource = terminal.committedSource();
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
        deadline,
        worldDeadline,
        null);
  }

  private Installation verifyInstallation(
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
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource transferSource,
      CanonicalGameplayOriginalNewCandidate transferTopologyCandidate,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      CompletedTransfer completedTransfer,
      boolean requireInstalledTimeline,
      CanonicalGameplayRegionOwnerTransferRepository.Freshness transferFreshness,
      long handoffDeadline,
      Deadline worldDeadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget) {
    CanonicalGameplayRegionLeaseRedisOwner handoffRedisOwner =
        transferOwner == null
            ? redisOwner
            : redisOwner.forHandoffDeadline(clock, handoffDeadline, worldDeadline);
    handoffRedisOwner.requireCurrent(grant);
    handoffRedisOwner.verifyInitializedTimeline(grant, preparation);
    CanonicalGameplayRegionRuntimeStatus observed =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                worldDeadline,
                repository -> repository.find(source))
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    if (!installed.equals(observed) || observed.paused()) throw unavailable();
    CanonicalGameplayRegionRuntimeStatusRepository.Source afterInstall =
        resolveCurrentInstallationSource(
            bindingInventory,
            worldRequest,
            evidence,
            transferSource,
            transferTopologyCandidate,
            transferOwner,
            handoffDeadline,
            worldDeadline);
    requireSameSource(source, afterInstall);
    handoffRedisOwner.requireCurrent(grant);
    requireSameIncarnation(
        incarnation,
        readInstallationIncarnation(transferOwner, handoffDeadline, worldDeadline, source));
    handoffRedisOwner.verifyInitializedTimeline(grant, preparation);
    if (requireInstalledTimeline) {
      if (!withTransferStatusRepository(
          statusRepository,
          transferOwner,
          handoffDeadline,
          worldDeadline,
          repository -> repository.hasExactInstalledTimeline(preparation, installed))) {
        throw unavailable();
      }
    } else {
      withTransferStatusRepository(
          statusRepository,
          transferOwner,
          handoffDeadline,
          worldDeadline,
          repository -> repository.markTimelineInstalled(preparation, installed, clock.instant()));
    }
    handoffRedisOwner.requireCurrent(grant);
    handoffRedisOwner.verifyInitializedTimeline(grant, preparation);
    requireSameIncarnation(
        incarnation,
        readInstallationIncarnation(transferOwner, handoffDeadline, worldDeadline, source));
    requireSameSource(
        source,
        resolveCurrentInstallationSource(
            bindingInventory,
            worldRequest,
            evidence,
            transferSource,
            transferTopologyCandidate,
            transferOwner,
            handoffDeadline,
            worldDeadline));
    CanonicalGameplayRegionRuntimeStatus finalStatus =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                worldDeadline,
                repository -> repository.find(source))
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    if (!installed.equals(finalStatus)
        || finalStatus.paused()
        || transferOwner != null && clock.millis() >= handoffDeadline) throw unavailable();
    if (completedTransfer != null) {
      // The earlier readback qualified its own observation. Recheck the protected inventory after
      // the final World, incarnation and status reads, within the original handoff budget.
      transferFreshness =
          requireCurrentCompletedTransfer(
              completedTransfer,
              grant,
              finalStatus,
              handoffDeadline,
              worldDeadline,
              admittedBudget);
    }
    // The final World/incarnation/SQL reads may outlive a short Redis lease. Recheck using
    // the same bounded owner and original deadline; never return a stale installation grant.
    handoffRedisOwner.requireCurrent(grant);
    if (transferFreshness != null) transferFreshness.requireLive(clock);
    return new Installation(
        transitionId,
        worldRequest,
        evidence,
        source,
        incarnation,
        preparation,
        grant,
        installed,
        completedTransfer);
  }

  private CanonicalGameplayRegionOwnerTransferRepository.Freshness requireCurrentCompletedTransfer(
      CompletedTransfer completedTransfer,
      CanonicalGameplayRegionLeaseRedisOwner.LeaseGrant grant,
      CanonicalGameplayRegionRuntimeStatus expectedStatus,
      long handoffDeadline,
      Deadline operationDeadline,
      CanonicalGameplayOriginalNewCapacityExecutionBudget admittedBudget) {
    if (admittedBudget != null) {
      if (operationDeadline.isExpired() || clock.millis() >= handoffDeadline) throw unavailable();
      var recovered =
          completedTransfer
              .owner()
              .recoverCompleted(
                  completedTransfer.id(),
                  grant.ownerInstanceId(),
                  grant.tokenCorrelation(),
                  admittedBudget);
      if (!expectedStatus.equals(recovered.status())) throw unavailable();
      return new CanonicalGameplayRegionOwnerTransferRepository.Freshness(
          Math.min(handoffDeadline, recovered.freshness().expiresAtEpochMillis()),
          operationDeadline.minimum(recovered.freshness().deadline()));
    }
    Deadline enteredAt = Deadline.after(0, TimeUnit.NANOSECONDS);
    long startedAt = clock.millis();
    long deadline = Math.min(handoffDeadline, Math.addExact(startedAt, 5_000L));
    Deadline boundedDeadline = worldDeadline(enteredAt, startedAt, deadline);
    Deadline callerDeadline = Context.current().getDeadline();
    if (callerDeadline != null) boundedDeadline = boundedDeadline.minimum(callerDeadline);
    if (operationDeadline != null) boundedDeadline = boundedDeadline.minimum(operationDeadline);
    var recovered =
        completedTransfer
            .owner()
            .recoverCompleted(
                completedTransfer.id(),
                grant.ownerInstanceId(),
                grant.tokenCorrelation(),
                deadline,
                boundedDeadline);
    if (!expectedStatus.equals(recovered.status())) throw unavailable();
    return recovered.freshness();
  }

  private CanonicalGameplayRegionOwnerTransferRepository.Freshness requireCurrentCompletedTransfer(
      Installation installation) {
    if (installation.completedTransfer == null) return null;
    var freshness =
        requireCurrentCompletedTransfer(
            installation.completedTransfer,
            installation.grant,
            installation.status,
            Long.MAX_VALUE,
            null,
            null);
    redisOwner.requireCurrent(installation.grant);
    freshness.requireLive(clock);
    return freshness;
  }

  private CanonicalGameplayRegionOwnerTransferRepository.Freshness requireCurrentFinalTransfer(
      Installation installation, CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var transfer = installation.completedTransfer;
    if (transfer == null) return null;
    var grant = installation.grant;
    var recovered =
        transfer
            .owner()
            .recoverCompleted(
                transfer.id(), grant.ownerInstanceId(), grant.tokenCorrelation(), budget);
    if (!installation.status.equals(recovered.status())) throw unavailable();
    redisOwner.forInstallation(clock, budget).requireCurrent(grant);
    recovered.freshness().requireLive(clock);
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
      long handoffDeadline,
      Deadline worldDeadline,
      CanonicalGameplayRegionLeaseRedisOwner grantOwner) {
    if (existing == null
        || !existing.owner.equals(this)
        || !CanonicalGameplayRegionRuntimeStatusRepository.sameRegionSource(
            existing.source, candidateSource)
        || existing.status == null
        || !existing.status.equals(currentStatus)
        || currentStatus.paused()
        || existing.status.regionEpoch() != expectedRegionEpoch) {
      throw unavailable();
    }
    requireSameIncarnation(existing.incarnation, currentIncarnation);
    CanonicalGameplayRegionRuntimeStatusRepository.TimelinePreparation persistedPreparation =
        withTransferStatusRepository(
                statusRepository,
                transferOwner,
                handoffDeadline,
                worldDeadline,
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
    grantOwner.verifyInitializedTimeline(existing.grant, persistedPreparation);
  }

  /**
   * Revalidates the same SQL source, World assignment and acquired lease before any later bridge.
   */
  void revalidateBeforeBridge(Installation installation) {
    currentBridgeContext(installation);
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
    requireSameIncarnation(installation.incarnation, readCurrentIncarnation(currentSource));
    CanonicalGameplayRegionRuntimeStatus current =
        statusRepository
            .find(currentSource)
            .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable);
    if (!installation.status.equals(current) || current.paused()) throw unavailable();
    var transferFreshness = requireCurrentCompletedTransfer(installation);
    if (transferFreshness == null) redisOwner.renew(installation.grant, leaseTtl);
    else redisOwner.renew(installation.grant, leaseTtl, clock, transferFreshness);
    redisOwner.requireCurrent(installation.grant);
    redisOwner.verifyInitializedTimeline(installation.grant, installation.preparation);
    requireSameIncarnation(installation.incarnation, readCurrentIncarnation(currentSource));
    redisOwner.requireCurrent(installation.grant);
    requireLiveTransferFreshness(transferFreshness);
    return new BridgeContext(
        evidence, currentSource, current, resolved.resolvedRegion, transferFreshness);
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
    requireNoAmbientTransaction();
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(finalAdmissionSource, "finalAdmissionSource");
    Objects.requireNonNull(reference, "runtimeReference");
    if (!installation.owner.equals(this) || installation.evidence == null) throw unavailable();

    Deadline proofDeadline = finalProofDeadline(deadline, operationDeadline);
    if (proofDeadline == null) {
      var proof =
          readOriginalNewFinalBindingProof(installation, finalAdmissionSource, reference, null);
      var transferFreshness = requireCurrentCompletedTransfer(installation);
      renewQualifiedFinalTransfer(installation, transferFreshness, redisOwner);
      return new OriginalNewFinalBindingCurrentness(proof, transferFreshness);
    }
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        deadline,
        proofDeadline,
        budget -> {
          var proof =
              readOriginalNewFinalBindingProof(
                  installation, finalAdmissionSource, reference, budget);
          var transferFreshness = requireCurrentFinalTransfer(installation, budget);
          renewQualifiedFinalTransfer(
              installation, transferFreshness, redisOwner.forInstallation(clock, budget));
          return new OriginalNewFinalBindingCurrentness(proof, transferFreshness);
        });
  }

  private void renewQualifiedFinalTransfer(
      Installation installation,
      CanonicalGameplayRegionOwnerTransferRepository.Freshness freshness,
      CanonicalGameplayRegionLeaseRedisOwner renewalOwner) {
    if (freshness == null) return;
    renewalOwner.renew(installation.grant, leaseTtl, clock, freshness);
    renewalOwner.requireCurrent(installation.grant);
    freshness.requireLive(clock);
  }

  void requireCurrentFinalBindingGrant(
      Installation installation,
      CanonicalGameplayRegionOwnerTransferRepository.Freshness transferFreshness,
      long deadline,
      Deadline operationDeadline) {
    var proofDeadline = finalProofDeadline(deadline, operationDeadline);
    if (proofDeadline == null) {
      redisOwner.requireCurrent(installation.grant);
    } else {
      CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
          clock,
          deadline,
          proofDeadline,
          budget -> {
            redisOwner.forInstallation(clock, budget).requireCurrent(installation.grant);
            return null;
          });
    }
    requireLiveTransferFreshness(transferFreshness);
  }

  private Deadline finalProofDeadline(long deadline, Deadline operationDeadline) {
    if (operationDeadline != null || deadline == Long.MAX_VALUE) return operationDeadline;
    Deadline enteredAt = Deadline.after(0, TimeUnit.NANOSECONDS);
    return worldDeadline(enteredAt, clock.millis(), deadline);
  }

  private void requireLiveTransferFreshness(
      CanonicalGameplayRegionOwnerTransferRepository.Freshness transferFreshness) {
    if (transferFreshness != null) transferFreshness.requireLive(clock);
  }

  private OriginalNewFinalBindingCurrentProof readOriginalNewFinalBindingProof(
      Installation installation,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
          finalAdmissionSource,
      CanonicalGameplayRuntimeActorReference reference,
      CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
    var scopedStatusRepository =
        budget == null ? statusRepository : statusRepository.forBudget(budget);
    var scopedRedisOwner = budget == null ? redisOwner : redisOwner.forInstallation(clock, budget);
    CanonicalGameplayOriginalNewCandidate candidate = finalAdmissionSource.candidate();
    CanonicalGameplayBindingRegionBridgeObligation acknowledgement =
        finalAdmissionSource.regionAcknowledgement();
    requireOriginalNewFinalSourceMatchesInstallation(
        installation, finalAdmissionSource, candidate, acknowledgement);

    ResolvedBridgeSource resolved =
        resolveExactBridgeSource(
            installation.worldRequest,
            installation.evidence.candidate().identity(),
            budget == null ? null : budget.operationDeadline());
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
        Long.MAX_VALUE,
        null,
        scopedRedisOwner);
    if (installation.completedTransfer == null)
      scopedRedisOwner.renew(installation.grant, leaseTtl);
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
    scopedRedisOwner.verifyInitializedTimeline(installation.grant, currentPreparation);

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
            budget == null ? null : budget.operationDeadline());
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
    if (!currentStatus.equals(afterReadbackStatus) || afterReadbackStatus.paused()) {
      throw unavailable();
    }
    scopedRedisOwner.requireCurrent(installation.grant);
    scopedRedisOwner.verifyInitializedTimeline(installation.grant, currentPreparation);

    return new OriginalNewFinalBindingCurrentProof(
        candidate,
        finalAdmissionSource.candidateDigest(),
        acknowledgement,
        currentSource,
        currentStatus,
        afterReadbackIncarnation,
        worldSourceDigest,
        entityReferenceDigest,
        readback);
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
        || !acknowledgement.worldCaptureId().equals(source.captureId())
        || !acknowledgement.worldGraphSha256().equals(source.graphSha256())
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
    Objects.requireNonNull(preimage, "preimage");
    BridgeContext context = preimage.context();
    requireOwnedContext(installation, context);
    return bindingInventory.prepareRegionBridge(
        context.evidence,
        installation.worldRequest,
        context.resolvedRegion,
        reference,
        context.status,
        preimage.redisPreimage());
  }

  RegionBridgePreimage probeRegionSessionBinding(
      Installation installation, CanonicalGameplayRuntimeActorReference reference) {
    BridgeContext context = currentBridgeContext(installation);
    CanonicalGameplayRegionLeaseRedisOwner.BindingPreimage redisPreimage =
        redisOwner.probeSessionBinding(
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
    var currentWorld = resolveExactBridgeSource(installation.worldRequest, context.evidence());
    requireSameSource(context.source(), currentWorld.source());
    if (!CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
            installation.worldRequest, currentWorld.resolvedRegion())
        .equals(preparedWorldSourceDigest)) {
      throw unavailable();
    }
    var freshness = context.transferFreshness();
    if (freshness == null) {
      applyRegionSessionBinding(redisOwner, installation, reference, context.status(), 0L);
      return;
    }
    CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        freshness.expiresAtEpochMillis(),
        freshness.deadline(),
        budget -> {
          applyRegionSessionBinding(
              redisOwner.forInstallation(clock, budget),
              installation,
              reference,
              context.status(),
              freshness.expiresAtEpochMillis());
          return null;
        });
  }

  private void applyRegionSessionBinding(
      CanonicalGameplayRegionLeaseRedisOwner owner,
      Installation installation,
      CanonicalGameplayRuntimeActorReference reference,
      CanonicalGameplayRegionRuntimeStatus currentStatus,
      long deadline) {
    owner.applySessionBinding(
        installation.grant,
        currentStatus,
        reference.runtimeEntityId(),
        installation.evidence.candidate().identity().sessionId(),
        installation.evidence.candidate().bindingGeneration(),
        deadline);
  }

  CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readBackRegionSessionBinding(
      Installation installation,
      CanonicalGameplayRegionRuntimeStatus currentStatus,
      CanonicalGameplayRuntimeActorReference reference) {
    BridgeContext context = currentBridgeContext(installation);
    if (!context.status.equals(currentStatus)) throw unavailable();
    return redisOwner.readBackSessionBinding(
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
    if (!context.status.equals(finalContext.status)
        || !context.source.equals(finalContext.source)
        || !CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
                installation.worldRequest, context.resolvedRegion)
            .equals(
                CanonicalGameplayRegionBindingBridgeProofs.worldSourceDigest(
                    installation.worldRequest, finalContext.resolvedRegion))) {
      throw unavailable();
    }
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
    var freshness = finalContext.transferFreshness();
    if (freshness == null) return acknowledge.apply(bindingInventory);
    return CanonicalGameplayOriginalNewCapacityExecutionBudget.runWithin(
        clock,
        freshness.expiresAtEpochMillis(),
        freshness.deadline(),
        budget ->
            acknowledge.apply(
                bindingInventory.forBudgetWithCommitGuard(
                    budget, () -> freshness.requireLive(clock))));
  }

  private void requireOwnedContext(Installation installation, BridgeContext context) {
    Objects.requireNonNull(installation, "installation");
    Objects.requireNonNull(context, "bridgeContext");
    if (!installation.owner.equals(this)
        || !installation.source.equals(context.source)
        || !installation.status.equals(context.status)
        || !installation.transitionId.equals(context.evidence.transition().transitionId())
        || context.resolvedRegion == null) {
      throw unavailable();
    }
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
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource transferSource,
      CanonicalGameplayOriginalNewCandidate transferTopologyCandidate,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
      Deadline worldDeadline) {
    var identity =
        readInstallationInventory(
            bindingInventory,
            transferOwner,
            handoffDeadline,
            worldDeadline,
            inventory ->
                readCurrentInstallationIdentity(
                    inventory, original, transferSource, transferTopologyCandidate));
    return resolveExactBridgeSource(request, identity, worldDeadline).source;
  }

  private CanonicalGameplayRegionRuntimeStatusRepository.ProvisionalInstallationSource
      provisionalInstallationSource(
          CanonicalGameplayBindingProvisionalCasEvidence original,
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
              transferSource,
          CanonicalGameplayOriginalNewCandidate transferTopologyCandidate) {
    if (transferSource != null || transferTopologyCandidate != null) return null;
    return new CanonicalGameplayRegionRuntimeStatusRepository.ProvisionalInstallationSource(
        bindingInventory, Objects.requireNonNull(original, "provisional source"));
  }

  private Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
      prepareInstallationSourceCheck(
          CanonicalInitialPlayerLocationRequest request,
          CanonicalGameplayBindingProvisionalCasEvidence original,
          CanonicalGameplayRegionRuntimeStatusRepository.Source source,
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
              transferSource,
          CanonicalGameplayOriginalNewCandidate transferTopologyCandidate) {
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
            source, resolveExactBridgeSource(request, identity, budget.operationDeadline()).source);
        budget.check();
      };
    };
  }

  private CanonicalGameplayBindingIdentity readCurrentInstallationIdentity(
      CanonicalGameplayBindingInventoryRepository inventory,
      CanonicalGameplayBindingProvisionalCasEvidence original,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource transferSource,
      CanonicalGameplayOriginalNewCandidate transferTopologyCandidate) {
    if (transferSource != null) {
      return inventory
          .readRegionTransferOriginalSource(
              transferSource.candidate().bindingDecisionId(), transferSource)
          .candidate()
          .bindingIdentity();
    }
    if (transferTopologyCandidate != null) {
      return inventory
          .readRegionTransferAbortedCandidate(
              transferTopologyCandidate.bindingDecisionId(), transferTopologyCandidate)
          .orElseThrow(CanonicalGameplayRegionLeaseOwner::unavailable)
          .bindingIdentity();
    }
    if (original == null) throw unavailable();
    return readCurrentProvisionalEvidence(inventory, original.transition().transitionId())
        .candidate()
        .identity();
  }

  private <T> T readInstallationInventory(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
      Deadline enclosingDeadline,
      java.util.function.Function<CanonicalGameplayBindingInventoryRepository, T> read) {
    return transferOwner == null
        ? read.apply(bindingInventory)
        : bindingInventory.withinTransferRead(clock, handoffDeadline, enclosingDeadline, read);
  }

  <T> T readInstallationInventory(
      CanonicalGameplayBindingInventoryRepository bindingInventory,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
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
      long handoffDeadline,
      Deadline worldDeadline,
      java.util.function.Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return transferOwner == null
        ? operation.apply(statusRepository)
        : transferOwner.withStatusRepository(handoffDeadline, worldDeadline, operation);
  }

  <T> T withTransferStatusRepository(
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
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

  private static Deadline worldDeadline(
      Deadline enteredAt, long startedAt, long absoluteDeadlineMillis) {
    if (absoluteDeadlineMillis == Long.MAX_VALUE) return null;
    // Offset the entry anchor, so a pause after sampling cannot extend the World deadline.
    return enteredAt.offset(
        absoluteDeadlineMillis <= startedAt ? 0 : absoluteDeadlineMillis - startedAt,
        TimeUnit.MILLISECONDS);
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
        operationDeadline == null
            ? worldRegionResolver.resolve(request)
            : worldRegionResolver.resolve(request, operationDeadline);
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
            assignment.preparationInputDigest()),
        resolved);
  }

  private CanonicalGameplayRegionIncarnationSource.StableEvidence readCurrentIncarnation(
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    requireNoAmbientTransaction();
    CanonicalGameplayRegionIncarnationSource.RegionScope scope =
        CanonicalGameplayRegionIncarnationSource.RegionScope.from(source);
    CanonicalGameplayRegionIncarnationSource.StableEvidence current =
        incarnationSource.readCurrent(scope);
    if (current == null
        || !scope.equals(current.scope())
        || !current.timelineInitializationQualification().matches(scope, current.digest())) {
      throw unavailable();
    }
    return current;
  }

  CanonicalGameplayRegionIncarnationSource.StableEvidence readInstallationIncarnation(
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    return readInstallationIncarnation(transferOwner, handoffDeadline, null, source);
  }

  private CanonicalGameplayRegionIncarnationSource.StableEvidence readInstallationIncarnation(
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      long handoffDeadline,
      Deadline monotonicDeadline,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    if (transferOwner == null) return readCurrentIncarnation(source);
    java.util.function.Function<
            CanonicalGameplayOriginalNewCapacityExecutionBudget,
            CanonicalGameplayRegionIncarnationSource.StableEvidence>
        read = budget -> readInstallationIncarnation(budget, source);
    return monotonicDeadline == null
        ? CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
            clock, handoffDeadline, read)
        : CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
            clock, handoffDeadline, monotonicDeadline, read, null);
  }

  /** Reuses the prepared initialization worker instead of acquiring a third background permit. */
  CanonicalGameplayRegionIncarnationSource.StableEvidence readInstallationIncarnation(
      CanonicalGameplayOriginalNewCapacityExecutionBudget retainedBudget,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source) {
    // The legacy non-deadline preparation has no resource permit to reuse.
    if (retainedBudget != null) retainedBudget.check();
    return readCurrentIncarnation(source);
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

  record InstallationDeadline(long wallMillis, Deadline monotonic) {}

  InstallationDeadline renewedInstallationDeadline(
      long handoffDeadline, Deadline handoffMonotonicDeadline) {
    // Sample before the wall clock and before sending renew. Neither response latency nor a
    // backward wall step can restart the lease budget when SQL begins.
    Deadline renewalStarted = Deadline.after(0, TimeUnit.NANOSECONDS);
    long renewalStartedAt = clock.millis();
    long wallDeadline = renewedGrantDeadline(renewalStartedAt, leaseTtl, handoffDeadline);
    Deadline renewalCutoff =
        renewalStarted.offset(
            wallDeadline <= renewalStartedAt ? 0L : wallDeadline - renewalStartedAt,
            TimeUnit.MILLISECONDS);
    return new InstallationDeadline(
        wallDeadline,
        handoffMonotonicDeadline == null
            ? renewalCutoff
            : renewalCutoff.minimum(handoffMonotonicDeadline));
  }

  private static <T> T withInstallationStatusRepository(
      CanonicalGameplayRegionRuntimeStatusRepository statusRepository,
      CanonicalGameplayRegionOwnerTransferCoordinator transferOwner,
      InstallationDeadline deadline,
      Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, Runnable>
          prepareCurrentSourceCheck,
      Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> requireCurrentGrant,
      java.util.function.Function<CanonicalGameplayRegionRuntimeStatusRepository, T> operation) {
    return transferOwner == null
        ? operation.apply(statusRepository)
        : transferOwner.withInstallationStatusRepository(
            deadline.wallMillis(),
            deadline.monotonic(),
            prepareCurrentSourceCheck,
            requireCurrentGrant,
            operation);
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

  private record UnqualifiedAdvance(
      CanonicalGameplayRegionOwnerTransferRepository.FrozenOriginal original)
      implements TransferAdvance {}

  private record QualifiedAdvance(UUID transferId) implements TransferAdvance {}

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
    private PendingTransfer afterQualifiedAdvance(UUID transferId) {
      return new PendingTransfer(
          owner,
          new QualifiedAdvance(transferId),
          transferOwner,
          transitionId,
          worldRequest,
          evidence,
          source,
          incarnation,
          preparation,
          expectedRegionEpoch,
          prior,
          grant,
          transferCandidate);
    }

    private PendingTransfer requalifyEmptyAdvance() {
      if (!(advance instanceof QualifiedAdvance qualified) || qualified.transferId() != null) {
        throw unavailable();
      }
      return new PendingTransfer(
          owner,
          new UnqualifiedAdvance(null),
          transferOwner,
          transitionId,
          worldRequest,
          evidence,
          source,
          incarnation,
          preparation,
          expectedRegionEpoch,
          prior,
          grant,
          transferCandidate);
    }
  }

  static final class TransferCompletionUnconfirmed extends IllegalStateException {
    private static final long serialVersionUID = 1L;
    private final transient PendingTransfer pending;

    private TransferCompletionUnconfirmed(PendingTransfer pending, RuntimeException cause) {
      super("Normal region handoff completion requires current exact verification", cause);
      this.pending = pending;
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
  }

  record BridgeContext(
      CanonicalGameplayBindingProvisionalCasEvidence evidence,
      CanonicalGameplayRegionRuntimeStatusRepository.Source source,
      CanonicalGameplayRegionRuntimeStatus status,
      CanonicalInitialPlayerLocationRegionResolver.ResolvedRegion resolvedRegion,
      CanonicalGameplayRegionOwnerTransferRepository.Freshness transferFreshness) {}

  record RegionBridgePreimage(
      BridgeContext context,
      CanonicalGameplayRegionLeaseRedisOwner.BindingPreimage redisPreimage) {}

  record OriginalNewFinalBindingCurrentness(
      OriginalNewFinalBindingCurrentProof proof,
      CanonicalGameplayRegionOwnerTransferRepository.Freshness transferFreshness) {}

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

    private OriginalNewFinalBindingCurrentProof(
        CanonicalGameplayOriginalNewCandidate candidate,
        String candidateDigest,
        CanonicalGameplayBindingRegionBridgeObligation acknowledgement,
        CanonicalGameplayRegionRuntimeStatusRepository.Source source,
        CanonicalGameplayRegionRuntimeStatus status,
        CanonicalGameplayRegionIncarnationSource.StableEvidence incarnation,
        String worldSourceDigest,
        String entityReferenceDigest,
        CanonicalGameplayRegionLeaseRedisOwner.BindingReadback readback) {
      this.candidate = candidate;
      this.candidateDigest = candidateDigest;
      this.acknowledgement = acknowledgement;
      this.source = source;
      this.status = status;
      this.incarnation = incarnation;
      this.worldSourceDigest = worldSourceDigest;
      this.entityReferenceDigest = entityReferenceDigest;
      this.readback = readback;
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
          && status.equals(other.status)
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
