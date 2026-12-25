package net.firedevops.firemud.gamesession.repository;

import io.grpc.Deadline;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalFinalAdmissionConfirmation;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredential;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.Selector;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayAdmissionDecision;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingRegionBridgeObligation;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingTransitionSnapshot;
import net.firedevops.firemud.gamesession.client.AccountGameplayAdmissionLeaseClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.CapacityRefusedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Manual, unregistered composer for the already-installed original-NEW final-admission boundary.
 *
 * <p>It consumes only the original SQL candidate and native acknowledgements. Each owner retains
 * its own authority; this class sequences their currentness checks and exact retries without
 * creating credentials, leases, barriers, or cleanup receipts of its own.
 */
final class CanonicalGameplayOriginalNewFinalAdmissionCoordinator {
  private static final Logger LOG =
      LoggerFactory.getLogger(CanonicalGameplayOriginalNewFinalAdmissionCoordinator.class);
  private static final long MAX_SESSION_DURATION_MILLIS =
      CanonicalGameplayOriginalNewAuthenticatedSession.MAX_CANONICAL_SESSION_DURATION_MILLIS;

  private final CanonicalGameplayBindingInventoryRepository inventory;
  private final AccountGameplayAdmissionLeaseClient accountClient;
  private final CanonicalGameplayAccountInitialBarrierRedisOwner accountBarrier;
  private final CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuerBarrier;
  private final CanonicalGameplayRegionBindingBridgeOwner regionBridge;
  private final CanonicalGameplayOriginalNewBoundCredentialVerifier credentialVerifier;
  private final CanonicalGameplayOriginalNewFinalAdmissionRedisOwner finalRedis;
  private final Clock clock;
  private final AccountTenantCapacityClient capacityClient;
  private final CanonicalGameplayOriginalNewCapacityExecutionOwner capacityExecution;
  private final boolean originReceiving;
  private Consumer<String> steps = step -> {};

  CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
      CanonicalGameplayBindingInventoryRepository inventory,
      AccountGameplayAdmissionLeaseClient accountClient,
      CanonicalGameplayAccountInitialBarrierRedisOwner accountBarrier,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuerBarrier,
      CanonicalGameplayRegionBindingBridgeOwner regionBridge,
      CanonicalGameplayOriginalNewBoundCredentialVerifier credentialVerifier,
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner finalRedis,
      Clock clock,
      AccountTenantCapacityClient capacityClient,
      CanonicalGameplayOriginalNewCapacityExecutionOwner capacityExecution) {
    this(
        inventory,
        accountClient,
        accountBarrier,
        issuerBarrier,
        regionBridge,
        credentialVerifier,
        finalRedis,
        clock,
        capacityClient,
        capacityExecution,
        false);
  }

  /** Explicit private receiving composition; no bean, default registration or live activation. */
  CanonicalGameplayOriginalNewFinalAdmissionCoordinator(
      CanonicalGameplayBindingInventoryRepository inventory,
      AccountGameplayAdmissionLeaseClient accountClient,
      CanonicalGameplayAccountInitialBarrierRedisOwner accountBarrier,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner issuerBarrier,
      CanonicalGameplayRegionBindingBridgeOwner regionBridge,
      CanonicalGameplayOriginalNewBoundCredentialVerifier credentialVerifier,
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner finalRedis,
      Clock clock,
      AccountTenantCapacityClient capacityClient,
      CanonicalGameplayOriginalNewCapacityExecutionOwner capacityExecution,
      boolean originReceiving) {
    this.originReceiving = originReceiving;
    this.capacityClient =
        Objects.requireNonNull(capacityClient, "Account capacity client is required");
    this.capacityExecution =
        Objects.requireNonNull(capacityExecution, "Capacity execution owner is required");
    this.inventory = Objects.requireNonNull(inventory, "Game Session inventory is required");
    this.accountClient = Objects.requireNonNull(accountClient, "Account lease client is required");
    this.accountBarrier =
        Objects.requireNonNull(accountBarrier, "Account INITIAL owner is required");
    this.issuerBarrier =
        Objects.requireNonNull(issuerBarrier, "Issuer admission owner is required");
    this.regionBridge = Objects.requireNonNull(regionBridge, "Region bridge owner is required");
    this.credentialVerifier =
        Objects.requireNonNull(credentialVerifier, "Bound credential verifier is required");
    this.finalRedis = Objects.requireNonNull(finalRedis, "Final admission Redis owner is required");
    this.clock = Objects.requireNonNull(clock, "Clock is required");
  }

  /** Reports the name of each completed step; it carries no admission evidence. */
  CanonicalGameplayOriginalNewFinalAdmissionCoordinator reportingSteps(Consumer<String> observer) {
    steps = Objects.requireNonNull(observer, "Step observer is required");
    return this;
  }

  /**
   * Completes one already-installed original NEW candidate and returns only a redacted internal
   * receipt. Uncertainty preserves the owners' retryable evidence and never invents cleanup.
   */
  FinalAdmissionResult completeOriginalNew(
      CanonicalGameplayAdmissionDecision originalDecision,
      String originalLoginJwt,
      CanonicalGameplayRegionLeaseOwner.Installation privateRegionInstallation,
      long canonicalSessionDurationMillis,
      long absoluteDeadlineMillis,
      TenantCapacityAdmission.Request capacityRequest) {
    requireNoAmbientSql();
    if (capacityRequest == null) throw unavailable();
    capacityRequest.requireStructurallyValid();
    Objects.requireNonNull(originalDecision, "Original Account decision is required");
    Objects.requireNonNull(
        privateRegionInstallation, "This owner's private region grant is required");
    if (originalLoginJwt == null || originalLoginJwt.isBlank()) {
      throw new IllegalArgumentException("Original LOGIN credential is required");
    }
    if (canonicalSessionDurationMillis <= 0
        || canonicalSessionDurationMillis > MAX_SESSION_DURATION_MILLIS) {
      throw new IllegalArgumentException("Canonical session duration is outside its bound");
    }
    OperationDeadline operation =
        OperationDeadline.startFinalAdmission(clock, absoluteDeadlineMillis);
    requireDeadline(operation);

    byte[] originalLeaseBytes = null;
    try {
      String exactLeaseJson = originalDecision.leaseEvidenceJson();
      originalLeaseBytes = exactLeaseJson.getBytes(StandardCharsets.UTF_8);
      if (!Arrays.equals(
          originalLeaseBytes,
          originalDecision.leaseEvidence().canonicalJson().getBytes(StandardCharsets.UTF_8))) {
        throw unavailable();
      }

      // Do not let transferred/retained early returns bypass the ordinary custody exclusion.
      if (!originReceiving) {
        capacityExecution.requireOrdinaryAdmission(capacityRequest, operation);
      }
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source;
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selectedOwner;
      try {
        source = inventory.readOriginalNewFinalAdmissionSource(originalDecision, clock, operation);
        requireOriginalSource(source, originalDecision);
        if (source.finalReceipt().isPresent() && privateRegionInstallation.evidence == null) {
          return confirmTransferredOriginal(
              source,
              originalDecision,
              originalLoginJwt,
              originalLeaseBytes,
              privateRegionInstallation,
              capacityRequest,
              canonicalSessionDurationMillis,
              operation);
        }
        selectedOwner = capacityExecution.requireRequestBinding(source, capacityRequest, operation);
      } catch (CanonicalGameplayBindingInventoryConflictException
          | IllegalStateException staleSourceOrOwner) {
        throw reconcileAbortedDenialOrOriginalFailure(
            originalDecision,
            capacityRequest,
            privateRegionInstallation,
            operation,
            staleSourceOrOwner);
      }
      steps.accept("original_source");
      CanonicalGameplayCapacityEvidenceBudget.RetainedCharge priorCharge = null;
      TenantCapacityAdmission.Result retainedReservation = null;
      if (source.transitionStatus() == CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL
          && capacityRequest.evidence().permitsCreation()) {
        try {
          priorCharge =
              capacityExecution.findExistingCharge(
                  source, capacityRequest, selectedOwner, operation);
        } catch (RuntimeException lookupFailure) {
          // The original can abort between the source read and the exact charge lookup.
          throw reconcileAbortedDenialOrOriginalFailure(
              originalDecision,
              capacityRequest,
              privateRegionInstallation,
              operation,
              lookupFailure);
        }
        if (priorCharge != null) {
          requireDenialScope(source, privateRegionInstallation, selectedOwner);
          requireDeadline(operation);
          if (priorCharge.accountDenial() != null) {
            throw CapacityRefusedException.retainedAdmissionDenial(priorCharge.accountDenial());
          }
        }
      }
      if (!originReceiving && priorCharge != null && priorCharge.possibleSend()) {
        try {
          // The authenticated read can settle a durable denial without waiting for Redis.
          // A positive result is only retained evidence until OPEN and currentness are proved.
          retainedReservation =
              capacityClient.readRetainedAdmissionOutcomeWithinCaller(capacityRequest, operation);
        } catch (CapacityRefusedException refusal) {
          // Settlement is deadline-bounded and best effort; the authenticated refusal is kept.
          // Only a durable denial can settle the charge; any other refusal is rethrown as is.
          if (refusal.code().supportsDurableDenial() && refusal.durableDenialId() != null) {
            settleAuthenticatedDenial(
                source,
                capacityRequest,
                selectedOwner,
                new Refusal(refusal.code(), refusal.durableDenialId()),
                operation);
          }
          throw refusal;
        } catch (RuntimeException outcomeReadFailure) {
          throw reconcileAbortedDenialOrOriginalFailure(
              originalDecision,
              capacityRequest,
              privateRegionInstallation,
              operation,
              outcomeReadFailure);
        }
        requireDeadline(operation);
      }
      steps.accept("prior_charge");
      Currentness beforeEffects;
      try {
        var accountOpen = readAccountOpen(source, operation);
        beforeEffects = firstCurrentness(source, privateRegionInstallation, accountOpen, operation);
        source = readSameSource(source, originalDecision, false, operation);
      } catch (RuntimeException staleSource) {
        throw reconcileAbortedDenialOrOriginalFailure(
            originalDecision, capacityRequest, privateRegionInstallation, operation, staleSource);
      }

      CanonicalGameplayOriginalNewCapacityExecutionOwner.CommittedCapacitySource committedCapacity =
          null;
      OriginalFinalAdmissionConfirmation recoveredConfirmation = null;
      if (source.transitionStatus()
          == CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED) {
        // Account confirmation must recover a committed-but-unconfirmed result before issue can
        // return the unchanged ACTIVE credential and handle.
        requireDeadline(operation);
        committedCapacity =
            capacityExecution.requireCommittedRequest(source, capacityRequest, operation);
        requireDeadline(operation);
        recoveredConfirmation =
            accountClient.confirmOriginalNewGameplayAdmission(
                originalLoginJwt,
                originalLeaseBytes,
                accountConfirmationDeadline(beforeEffects, operation),
                committedCapacity.selector());
        requireDeadline(operation);
        requireConfirmation(source, recoveredConfirmation, null, originalDecision);
        steps.accept("recovered_confirmation");
        Currentness afterRecovery =
            currentness(source, privateRegionInstallation, beforeEffects, operation);
        requireSameCurrentness(beforeEffects, afterRecovery);
        source = readSameSource(source, originalDecision, false, operation);
        beforeEffects = afterRecovery;
      }

      try (OriginalNewCredential credential =
          accountClient.issueOriginalNewBoundGameplayCredential(
              originalLoginJwt, originalLeaseBytes, accountWriteDeadline(operation))) {
        requireDeadline(operation);
        requireCredentialLease(source, originalDecision, credential);
        steps.accept("credential");
        try (CanonicalGameplayOriginalNewAuthenticatedSession.Template template =
            CanonicalGameplayOriginalNewAuthenticatedSession.template(
                source.candidate(),
                credential,
                credentialVerifier,
                canonicalSessionDurationMillis)) {
          Currentness beforeFinalCas;
          boolean precharge;
          OperationDeadline creatingSendDeadline;
          CanonicalGameplayCapacityEvidenceBudget.RetainedCharge retainedCharge;
          try {
            source = readSameSource(source, originalDecision, false, operation);
            beforeFinalCas =
                currentness(source, privateRegionInstallation, beforeEffects, operation);
            requireSameCurrentness(beforeEffects, beforeFinalCas);
            requireDeadline(operation);

            // This is the actual final owner boundary, after all original player evidence and
            // credential/currentness checks. The Account commitment is never a quota preflight.
            if (!selectedOwner.equals(
                capacityExecution.requireRequestBinding(source, capacityRequest, operation)))
              throw unavailable();
            precharge =
                capacityRequest.evidence().permitsCreation()
                    && source.transitionStatus()
                        != CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED;
            creatingSendDeadline =
                operation
                    .withLimit(beforeFinalCas.accountOpen.observationDeadline())
                    .withWallLimit(clock, beforeFinalCas.accountOpen.expiresAtEpochMillis())
                    .withLimit(beforeFinalCas.regionCurrent.grantDeadline());
            retainedCharge =
                precharge
                    ? capacityExecution.precharge(
                        source, capacityRequest, selectedOwner, creatingSendDeadline)
                    : null;
          } catch (RuntimeException staleSourceOrCharge) {
            throw reconcileAbortedDenialOrOriginalFailure(
                originalDecision,
                capacityRequest,
                privateRegionInstallation,
                operation,
                staleSourceOrCharge);
          }
          steps.accept("precharge");
          if (retainedCharge != null && retainedCharge.accountDenial() != null)
            throw CapacityRefusedException.retainedAdmissionDenial(retainedCharge.accountDenial());
          var origin =
              originReceiving
                  ? capacityExecution.prepareOrigin(source, capacityRequest, creatingSendDeadline)
                  : null;
          final TenantCapacityAdmission.Result reservation;
          try {
            if (recoveredConfirmation != null) {
              reservation = recoveredConfirmation.committedCapacityResult();
            } else if (retainedReservation != null) {
              if (retainedCharge == null) throw unavailable();
              reservation = retainedReservation;
            } else if (precharge) {
              var sendSource = source;
              reservation =
                  capacityClient.commitWithOwnedSendBoundary(
                      capacityRequest,
                      creatingSendDeadline,
                      sendDeadline ->
                          capacityExecution.authorizeAccountSendOwned(
                              sendSource, capacityRequest, selectedOwner, sendDeadline, origin));
            } else {
              reservation = capacityClient.commit(capacityRequest, operation);
            }
          } catch (CapacityRefusedException refusal) {
            if (refusal.code().supportsDurableDenial() && refusal.durableDenialId() != null) {
              if (origin != null) {
                try {
                  capacityExecution.retireQuotaDeniedOrigin(
                      origin, new Refusal(refusal.code(), refusal.durableDenialId()), operation);
                } catch (RuntimeException retirementFailure) {
                  // Keep the authenticated Account outcome; uncertain local custody stays held.
                  LOG.warn("Original NEW Account denial received; origin retirement unconfirmed");
                }
                throw refusal;
              }
              if (precharge) {
                settleAuthenticatedDenial(
                    source,
                    capacityRequest,
                    selectedOwner,
                    new Refusal(refusal.code(), refusal.durableDenialId()),
                    operation);
              }
            }
            throw refusal;
          } catch (RuntimeException sendFailure) {
            if (!precharge) throw sendFailure;
            throw reconcileAbortedDenialOrOriginalFailure(
                originalDecision,
                capacityRequest,
                privateRegionInstallation,
                operation,
                sendFailure);
          }
          steps.accept("capacity_commit");
          var execution =
              capacityExecution.bind(
                  source, capacityRequest, reservation, operation, selectedOwner);
          if (committedCapacity != null
              && !execution.digest().equals(committedCapacity.executionDigest())) {
            throw unavailable();
          }
          try (var boundTemplate = template.bindCapacityExecution(execution)) {
            capacityExecution.authorizeWithOrigin(
                source,
                boundTemplate,
                beforeFinalCas.accountOpen,
                beforeFinalCas.issuerOpen,
                execution,
                operation,
                origin);
            steps.accept("capacity_authorize");
            // Account commitment and capacity installation may outlive the prior grant check.
            // Revalidate immediately before dispatch; durable execution custody excludes owner
            // replacement throughout the residual lease-loss race and result reconciliation.
            Currentness atDispatch =
                currentness(source, privateRegionInstallation, beforeFinalCas, operation);
            requireSameCurrentness(beforeFinalCas, atDispatch);
            requireDeadline(operation);
            var exactFinalOwner =
                origin == null
                    ? finalRedis
                    : capacityExecution.bindFinalOwnerToOrigin(finalRedis, origin, operation);
            try (CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.Readback finalReadback =
                exactFinalOwner.finalizeOriginalNewOnce(
                    source,
                    boundTemplate,
                    requireAccountOpen(atDispatch.accountOpen, source.candidate()),
                    atDispatch.issuerOpen,
                    execution,
                    operation,
                    atDispatch.regionCurrent)) {
              requireFinalReadback(
                  source, finalReadback, credential, canonicalSessionDurationMillis);
              steps.accept("final_write");
              // Retain the verified effect within this operation before checking currentness.
              // An interrupted retention leaves the exact effect for the separate recovery path.
              boolean committedByThisAttempt =
                  source.transitionStatus()
                      == CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL;
              if (committedByThisAttempt) {
                inventory.commitOriginalNewFinalAdmission(finalReadback, clock, operation);
                CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
                    committedSource = readSameSource(source, originalDecision, true, operation);
                if (committedSource.transitionStatus()
                    != CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED) {
                  throw unavailable();
                }
                source = committedSource;
              }

              CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionReceipt
                  finalReceipt =
                      source
                          .finalReceipt()
                          .orElseThrow(
                              CanonicalGameplayOriginalNewFinalAdmissionCoordinator::unavailable);
              requireReadbackMatchesReceipt(finalReadback, finalReceipt);
              if (!committedByThisAttempt) {
                capacityExecution.retainCommitted(finalReadback, operation);
              }
              steps.accept("final_receipt");
              Currentness beforeConfirmation =
                  currentness(source, privateRegionInstallation, atDispatch, operation);
              requireSameCurrentness(atDispatch, beforeConfirmation, committedByThisAttempt);

              requireDeadline(operation);
              OriginalFinalAdmissionConfirmation confirmation =
                  accountClient.confirmOriginalNewGameplayAdmission(
                      originalLoginJwt,
                      originalLeaseBytes,
                      accountConfirmationDeadline(beforeConfirmation, operation),
                      committedCapacity == null ? null : committedCapacity.selector());
              requireDeadline(operation);
              requireConfirmation(source, confirmation, credential, originalDecision);
              steps.accept("confirmation");

              CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
                  afterConfirmation = readSameSource(source, originalDecision, false, operation);
              Currentness afterConfirmationCurrentness =
                  currentness(
                      afterConfirmation,
                      privateRegionInstallation,
                      beforeConfirmation,
                      operation);
              requireSameCurrentness(beforeConfirmation, afterConfirmationCurrentness);
              source = afterConfirmation;
              if (recoveredConfirmation != null) {
                if (!sameConfirmation(recoveredConfirmation, confirmation)) throw unavailable();
                var finalExecution =
                    new OriginalNewCapacityExecution(
                        capacityRequest,
                        confirmation.committedCapacityResult(),
                        execution.transitionId(),
                        execution.candidateDigest(),
                        execution.selectedOwnerId(),
                        execution.selectedOwnerFence());
                if (!execution.digest().equals(finalExecution.digest())) throw unavailable();
              }
              requireDeadline(operation);
              return new FinalAdmissionResult(
                  confirmation.lineageId(),
                  source.candidate().bindingDecisionId(),
                  finalReadback.admissionAtMillis(),
                  finalReadback.continuityExpiresAtMillis(),
                  finalReadback.canonicalSessionDurationMillis(),
                  finalReadback.finalSessionSha256(),
                  finalReadback.finalAdmissionReadSelector());
            }
          }
        }
      }
    } catch (AccountTenantCapacityClient.CapacityRefusedException refused) {
      throw refused;
    } catch (RuntimeException uncertain) {
      throw unavailable(uncertain);
    } finally {
      wipe(originalLeaseBytes);
    }
  }

  /** Settles only a typed Account denial for the exact still-fenced predecessor charge. */
  Refusal settlePredecessorDenial(
      CanonicalGameplayAdmissionDecision originalDecision,
      TenantCapacityAdmission.Request request,
      long absoluteDeadlineMillis) {
    requireNoAmbientSql();
    OperationDeadline operation = OperationDeadline.start(clock, absoluteDeadlineMillis);
    requireDeadline(operation);
    OriginalNewCapacityExecution.requireOriginalNewRequest(request);
    var source = inventory.readOriginalNewFinalAdmissionSource(originalDecision, clock, operation);
    requireOriginalSource(source, originalDecision);
    if (source.transitionStatus()
        != CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL) {
      throw unavailable();
    }
    var selected = capacityExecution.requireRequestBinding(source, request, operation);
    capacityExecution.requireClaimedDenialSource(source, request, selected, operation);
    Refusal denial = capacityClient.readRetainedAdmissionDenial(request, operation);
    capacityExecution.settleClaimedDeniedCharge(source, request, selected, denial, operation);
    return denial;
  }

  private RuntimeException reconcileAbortedDenialOrOriginalFailure(
      CanonicalGameplayAdmissionDecision decision,
      TenantCapacityAdmission.Request request,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      OperationDeadline operation,
      RuntimeException originalFailure) {
    if (!request.evidence().permitsCreation()) return originalFailure;
    try {
      // Only a settled exact denial may replay after abort or a concurrent owner replacement.
      var charge =
          capacityExecution.reconcileAbortedDenial(decision, request, installation, operation);
      return charge != null && charge.accountDenial() != null
          ? CapacityRefusedException.retainedAdmissionDenial(charge.accountDenial())
          : originalFailure;
    } catch (RuntimeException reconciliationFailure) {
      if (reconciliationFailure != originalFailure) {
        originalFailure.addSuppressed(reconciliationFailure);
      }
      return originalFailure;
    }
  }

  private static void requireDenialScope(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selectedOwner) {
    var candidate = source.candidate();
    if (!candidate.bindingDecisionId().equals(installation.transitionId)
        || !candidate.matchesProvisionalSources(installation.evidence)
        || !selectedOwner.instanceId().equals(installation.status.ownerInstanceId())
        || selectedOwner.fence() != installation.status.executorFence().longValueExact()) {
      throw unavailable();
    }
  }

  private void settleAuthenticatedDenial(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      TenantCapacityAdmission.Request request,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selectedOwner,
      Refusal denial,
      OperationDeadline operation) {
    try {
      capacityExecution.settleDeniedCharge(source, request, selectedOwner, denial, operation);
    } catch (RuntimeException settlementFailure) {
      // Keep the authenticated Account outcome. The exact request can retry local settlement.
      LOG.warn("Original NEW Account denial received; local evidence settlement unconfirmed");
    }
  }

  private CanonicalGameplayAccountInitialOpenProof.CurrentOpen readAccountOpen(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      OperationDeadline operation) {
    requireNoAmbientSql();
    var candidate = source.candidate();
    CanonicalGameplayBindingIdentity identity = candidate.bindingIdentity();
    CanonicalGameplayAccountInitialOpenProof proof =
        accountBarrier.verifyCurrentOpenForTarget(
            identity.accountId(),
            identity.tenantId(),
            identity.playableStateNamespaceId(),
            clock,
            operation);
    if (!(proof instanceof CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen)
        || !accountOpen.accountId().equals(identity.accountId())
        || !accountOpen.tenantId().equals(identity.tenantId())
        || !accountOpen.playableStateNamespaceId().equals(identity.playableStateNamespaceId())
        || !"OPEN".equals(accountOpen.exactFields().get("state"))) {
      throw unavailable();
    }
    return accountOpen;
  }

  private FinalAdmissionResult confirmTransferredOriginal(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayAdmissionDecision originalDecision,
      String originalLoginJwt,
      byte[] originalLeaseBytes,
      CanonicalGameplayRegionLeaseOwner.Installation installation,
      TenantCapacityAdmission.Request request,
      long sessionDurationMillis,
      OperationDeadline operation) {
    var receipt =
        source
            .finalReceipt()
            .orElseThrow(CanonicalGameplayOriginalNewFinalAdmissionCoordinator::unavailable);
    if (receipt.sessionDurationMillis() != sessionDurationMillis) throw unavailable();

    var committed = capacityExecution.requireCommittedRequest(source, request, operation);
    var initial = readAccountOpen(source, operation);
    OperationDeadline before = openDeadline(initial, operation);
    var issuer = readExistingIssuerOpen(source, before);
    var successorDeadline =
        regionBridge.requireCurrentTransferredOriginal(installation, source, before);
    requireDeadline(before);

    var confirmation =
        accountClient.confirmOriginalNewGameplayAdmission(
            originalLoginJwt,
            originalLeaseBytes,
            accountWriteDeadline(before.withLimit(successorDeadline)),
            committed.selector());
    requireConfirmation(source, confirmation, null, originalDecision);
    committed.selector().requireExactResult(confirmation.committedCapacityResult());

    var current = readSameSource(source, originalDecision, false, operation);
    if (!committed.equals(capacityExecution.requireCommittedRequest(current, request, operation))) {
      throw unavailable();
    }
    var afterOpen = readAccountOpen(current, operation);
    OperationDeadline after = openDeadline(afterOpen, operation);
    var afterIssuer = readExistingIssuerOpen(current, after);
    if (!sameAccountOpen(initial, afterOpen)
        || !Arrays.equals(issuer.exactBytes(), afterIssuer.exactBytes())) {
      throw unavailable();
    }
    regionBridge.requireCurrentTransferredOriginal(installation, current, after);
    requireDeadline(after);
    return new FinalAdmissionResult(
        confirmation.lineageId(),
        source.candidate().bindingDecisionId(),
        receipt.admissionAtMillis(),
        receipt.continuityExpiresAtMillis(),
        receipt.sessionDurationMillis(),
        receipt.finalSessionSha256(),
        null);
  }

  /** Makes sure the issuer's OPEN exists; each later round only reads that same OPEN again. */
  private Currentness firstCurrentness(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayRegionLeaseOwner.Installation privateRegionInstallation,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      OperationDeadline operation) {
    steps.accept("current_account");
    var currentOpen = openDeadline(accountOpen, operation);
    var issuerOpen = readIssuerOpen(source, currentOpen);
    return withRegion(
        source, privateRegionInstallation, accountOpen, issuerOpen, currentOpen);
  }

  /**
   * Reads everything again. OPEN was confirmed by the {@code earlier} round, so this one needs no
   * claim, write or record of it: the stored initializer, the physical value and then a fresh
   * issuer read must still give exactly the earlier OPEN.
   */
  private Currentness currentness(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayRegionLeaseOwner.Installation privateRegionInstallation,
      Currentness earlier,
      OperationDeadline operation) {
    var accountOpen = readAccountOpen(source, operation);
    steps.accept("current_account");
    var currentOpen = openDeadline(accountOpen, operation);
    var open = readExistingIssuerOpen(source, currentOpen);
    if (!Arrays.equals(open.exactBytes(), earlier.issuerOpen.exactPhysicalPayload())) {
      throw unavailable();
    }
    return withRegion(
        source, privateRegionInstallation, accountOpen, earlier.issuerOpen, currentOpen);
  }

  private Currentness withRegion(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayRegionLeaseOwner.Installation privateRegionInstallation,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
      OperationDeadline currentOpen) {
    steps.accept("current_issuer");
    var regionCurrent =
        regionBridge.revalidateOriginalNewFinalBinding(
            privateRegionInstallation, source, currentOpen, clock);
    steps.accept("current_region");
    return new Currentness(accountOpen, issuerOpen, regionCurrent);
  }

  private OperationDeadline openDeadline(
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      OperationDeadline operation) {
    requireCurrentOpenWindow(accountOpen);
    var currentOpen =
        operation
            .withWallLimit(clock, accountOpen.expiresAtEpochMillis())
            .withLimit(accountOpen.observationDeadline());
    requireDeadline(currentOpen);
    return currentOpen;
  }

  private CanonicalGameplayIssuerAdmissionBarrierValue readExistingIssuerOpen(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      OperationDeadline deadline) {
    var acknowledgement = source.issuerAcknowledgement();
    requireNativeIssuerAcknowledgement(source, acknowledgement);
    var value = issuerBarrier.readExistingOpen(acknowledgement.operationId(), clock, deadline);
    requireIssuerOpenTarget(source, value);
    return value;
  }

  private CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback readIssuerOpen(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      OperationDeadline currentOpen) {
    CanonicalGameplayIssuerBindingLocalAcknowledgement issuerAcknowledgement =
        source.issuerAcknowledgement();
    requireNativeIssuerAcknowledgement(source, issuerAcknowledgement);
    CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen =
        issuerBarrier.initializeAndRead(issuerAcknowledgement.operationId(), clock, currentOpen);
    CanonicalGameplayIssuerAdmissionBarrierValue issuerValue = issuerOpen.value();
    requireIssuerOpenTarget(source, issuerValue);
    byte[] expectedPayload = issuerValue.exactBytes();
    byte[] observedPayload = issuerOpen.exactPhysicalPayload();
    try {
      if (!Arrays.equals(expectedPayload, observedPayload)) {
        throw unavailable();
      }
    } finally {
      wipe(expectedPayload);
      wipe(observedPayload);
    }

    return issuerOpen;
  }

  private static void requireIssuerOpenTarget(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayIssuerAdmissionBarrierValue value) {
    var identity = source.candidate().bindingIdentity();
    if (value.state() != CanonicalGameplayIssuerAdmissionBarrierValue.State.OPEN
        || value.initializer() == null
        || !identity.issuerId().equals(value.issuerId())
        || !identity.tenantId().equals(value.tenantId())
        || !identity.playableStateNamespaceId().equals(value.playableStateNamespaceId())) {
      throw unavailable();
    }
  }

  private CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource
      readSameSource(
          CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource expected,
          CanonicalGameplayAdmissionDecision originalDecision,
          boolean allowProvisionalToCommitted,
          OperationDeadline operation) {
    CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource current =
        inventory.readOriginalNewFinalAdmissionSource(originalDecision, clock, operation);
    requireSameSource(expected, current, allowProvisionalToCommitted);
    return current;
  }

  private static void requireOriginalSource(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayAdmissionDecision originalDecision) {
    CanonicalGameplayOriginalNewCandidate candidate = source.candidate();
    byte[] candidateBytes = candidate.canonicalBytes();
    try {
      if (source.candidateInstallationProvenance()
              != CanonicalGameplayBindingInventoryRepository
                  .OriginalNewCandidateInstallationProvenance.HISTORICAL_READBACK_CONFIRMED
          || !candidate.matchesOriginalDecision(originalDecision)
          || !candidate.bindingDecisionId().equals(originalDecision.bindingDecisionId())
          || !candidate.exactlyMatches(candidateBytes)
          || !source
              .candidateDigest()
              .equals(CanonicalGameplayIssuerMemberV2Codec.sha256(candidateBytes))
          || !source.originalCandidateReadbackDigest().matches("sha256:[0-9a-f]{64}")
          || candidate.leaseEvidence().leaseKind()
              != net.firedevops.firemud.common.account.admission
                  .AccountGameplayAdmissionLeaseEvidence.LeaseKind.NEW_BINDING
          || !"PUBLIC_PRODUCTION".equals(candidate.leaseEvidence().carrier().get("mode"))) {
        throw unavailable();
      }
      requireNativeIssuerAcknowledgement(source, source.issuerAcknowledgement());
      if ((source.transitionStatus() == CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED)
          != source.finalReceipt().isPresent()) {
        throw unavailable();
      }
    } finally {
      wipe(candidateBytes);
    }
  }

  private static void requireNativeIssuerAcknowledgement(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayIssuerBindingLocalAcknowledgement acknowledgement) {
    var evidence = acknowledgement.evidence();
    CanonicalGameplayOriginalNewCandidate candidate = source.candidate();
    if (!acknowledgement.operationId().equals(evidence.operationId())
        || !evidence.transitionId().equals(candidate.transition().transitionId())
        || !evidence.issuerId().equals(candidate.bindingIdentity().issuerId())
        || !Arrays.equals(evidence.bindingRef(), candidate.bindingIdentity().bindingRef().bytes())
        || !evidence.bindingGeneration().equals(candidate.transition().bindingGeneration())
        || !evidence.reservation().reservationId().equals(candidate.reservation().reservationId())
        || !evidence
            .reservation()
            .reservationFence()
            .equals(candidate.reservation().reservationFence())
        || !"RESERVED".equals(evidence.reservation().lifecycle())
        || acknowledgement.digest() == null
        || !acknowledgement.digest().matches("sha256:[0-9a-f]{64}")) {
      throw unavailable();
    }
  }

  private static void requireSameSource(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource expected,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource current,
      boolean allowProvisionalToCommitted) {
    CanonicalGameplayBindingTransitionSnapshot.Status expectedStatus = expected.transitionStatus();
    CanonicalGameplayBindingTransitionSnapshot.Status currentStatus = current.transitionStatus();
    boolean statusMatches =
        expectedStatus == currentStatus
            || (allowProvisionalToCommitted
                && expectedStatus == CanonicalGameplayBindingTransitionSnapshot.Status.PROVISIONAL
                && currentStatus == CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED);
    if (!statusMatches
        || !expected.candidate().equals(current.candidate())
        || !expected.candidateDigest().equals(current.candidateDigest())
        || !expected
            .originalCandidateReadbackDigest()
            .equals(current.originalCandidateReadbackDigest())
        || !sameRegionAcknowledgement(
            expected.regionAcknowledgement(),
            current.regionAcknowledgement(),
            allowProvisionalToCommitted)
        || !Arrays.equals(
            expected.issuerAcknowledgement().exactBytes(),
            current.issuerAcknowledgement().exactBytes())
        || (expected.finalReceipt().isPresent()
            && !expected.finalReceipt().equals(current.finalReceipt()))) {
      throw unavailable();
    }
    if (expectedStatus == CanonicalGameplayBindingTransitionSnapshot.Status.COMMITTED
        && !expected.finalReceipt().equals(current.finalReceipt())) {
      throw unavailable();
    }
  }

  static boolean sameRegionAcknowledgement(
      CanonicalGameplayBindingRegionBridgeObligation left,
      CanonicalGameplayBindingRegionBridgeObligation right,
      boolean allowCommitRevisionAdvance) {
    if (!allowCommitRevisionAdvance || left.inventoryRevision().equals(right.inventoryRevision())) {
      return left.equals(right);
    }
    // The inventory clock is global: another binding may advance it before this commit.
    if (right.inventoryRevision().compareTo(left.inventoryRevision()) <= 0) {
      return false;
    }
    var normalized =
        new CanonicalGameplayBindingRegionBridgeObligation(
            left.transitionId(),
            left.bindingRef(),
            left.bindingGeneration(),
            left.accountId(),
            left.tenantId(),
            left.gameInstanceId(),
            left.runtimeGameInstanceId(),
            left.sessionId(),
            left.regionId(),
            left.regionEpoch(),
            left.status(),
            right.inventoryRevision(),
            left.bridgeOperationId(),
            left.bridgePreimageState(),
            left.runtimeEntityId(),
            left.entityProjectionGeneration(),
            left.entityProjectionFence(),
            left.entityWorkloadNamespace(),
            left.actorOrigin(),
            left.entityReferenceDigest(),
            left.worldSourceDigest(),
            left.canonicalRegionId(),
            left.worldLifecycleEpoch(),
            left.worldLifecycleRowVersion(),
            left.worldCaptureId(),
            left.worldGraphSha256(),
            left.worldPreparationInputDigest(),
            left.executorFence(),
            left.leaseTokenCorrelation(),
            left.redisReadbackDigest(),
            left.acknowledgedAt());
    return normalized.equals(right);
  }

  private CanonicalGameplayAccountInitialOpenProof.CurrentOpen requireAccountOpen(
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
      CanonicalGameplayOriginalNewCandidate candidate) {
    if (!accountOpen.accountId().equals(candidate.bindingIdentity().accountId())
        || !accountOpen.tenantId().equals(candidate.bindingIdentity().tenantId())
        || !accountOpen
            .playableStateNamespaceId()
            .equals(candidate.bindingIdentity().playableStateNamespaceId())) {
      throw unavailable();
    }
    requireCurrentOpenWindow(accountOpen);
    return accountOpen;
  }

  private static void requireCredentialLease(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayAdmissionDecision originalDecision,
      OriginalNewCredential credential) {
    if (!credential.originalLeaseId().equals(originalDecision.leaseId())
        || credential.originalLeaseFence() != originalDecision.leaseFence().longValueExact()
        || !source.candidate().leaseEvidence().hasSameIdentity(originalDecision.leaseEvidence())) {
      throw unavailable();
    }
  }

  private static void requireFinalReadback(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.Readback readback,
      OriginalNewCredential credential,
      long canonicalSessionDurationMillis) {
    var session = readback.session();
    if (!source.candidate().equals(session.originalCandidate())
        || !source.candidate().equals(readback.source().candidate())
        || !source.candidateDigest().equals(readback.source().candidateDigest())
        || !source
            .originalCandidateReadbackDigest()
            .equals(readback.source().originalCandidateReadbackDigest())
        || !credential.tokenSha256().equals(session.authTokenHash())
        || !Long.toString(credential.issuanceFence()).equals(session.issuanceFence())
        || !"1".equals(session.tokenGeneration())
        || readback.canonicalSessionDurationMillis() != canonicalSessionDurationMillis
        || session.canonicalSessionDurationMillis() != canonicalSessionDurationMillis
        || readback.admissionAtMillis() <= 0
        || readback.continuityExpiresAtMillis()
            != readback.admissionAtMillis() + canonicalSessionDurationMillis) {
      throw unavailable();
    }
  }

  private static void requireReadbackMatchesReceipt(
      CanonicalGameplayOriginalNewFinalAdmissionRedisOwner.Readback readback,
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionReceipt receipt) {
    if (!receipt.finalSessionSha256().equals(readback.finalSessionSha256())
        || receipt.admissionAtMillis() != readback.admissionAtMillis()
        || receipt.continuityExpiresAtMillis() != readback.continuityExpiresAtMillis()
        || receipt.sessionDurationMillis() != readback.canonicalSessionDurationMillis()) {
      throw unavailable();
    }
  }

  private static void requireConfirmation(
      CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionSource source,
      OriginalFinalAdmissionConfirmation confirmation,
      OriginalNewCredential credential,
      CanonicalGameplayAdmissionDecision originalDecision) {
    CanonicalGameplayBindingInventoryRepository.OriginalNewFinalAdmissionReceipt receipt =
        source
            .finalReceipt()
            .orElseThrow(CanonicalGameplayOriginalNewFinalAdmissionCoordinator::unavailable);
    // Account's confirmation digest binds its final-read and ACTIVE-registry evidence in
    // Account's own domain; it is not the digest of the physical Game Session payload.
    if (!confirmation.originalLeaseId().equals(originalDecision.leaseId())
        || confirmation.originalLeaseFence() != originalDecision.leaseFence().longValueExact()
        || confirmation.admissionAtMillis() != receipt.admissionAtMillis()
        || confirmation.continuityExpiresAtMillis() != receipt.continuityExpiresAtMillis()
        || (credential != null && !confirmation.lineageId().equals(credential.lineageId()))) {
      throw unavailable();
    }
  }

  private static boolean sameConfirmation(
      OriginalFinalAdmissionConfirmation left, OriginalFinalAdmissionConfirmation right) {
    return left.lineageId().equals(right.lineageId())
        && left.originalLeaseId().equals(right.originalLeaseId())
        && left.originalLeaseFence() == right.originalLeaseFence()
        && left.admissionAtMillis() == right.admissionAtMillis()
        && left.continuityExpiresAtMillis() == right.continuityExpiresAtMillis()
        && left.confirmationReadbackSha256().equals(right.confirmationReadbackSha256());
  }

  private static void requireSameCurrentness(Currentness expected, Currentness current) {
    requireSameCurrentness(expected, current, false);
  }

  private static void requireSameCurrentness(
      Currentness expected, Currentness current, boolean allowCommitRevisionAdvance) {
    if (!sameAccountOpen(expected.accountOpen, current.accountOpen)
        || !Arrays.equals(
            expected.issuerOpen.exactPhysicalPayload(), current.issuerOpen.exactPhysicalPayload())
        || (!allowCommitRevisionAdvance
            && !expected
                .regionCurrent
                .proof()
                .sameRetainedBindingEvidenceAs(current.regionCurrent.proof()))) {
      throw unavailable();
    }
  }

  private static boolean sameAccountOpen(
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen left,
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen right) {
    return left.accountId().equals(right.accountId())
        && left.tenantId().equals(right.tenantId())
        && left.playableStateNamespaceId().equals(right.playableStateNamespaceId())
        && left.key().equals(right.key())
        && left.initializerId().equals(right.initializerId())
        && left.originalRequestId().equals(right.originalRequestId())
        && left.originalCallerContextId().equals(right.originalCallerContextId())
        && left.originalAttemptFence() == right.originalAttemptFence()
        && left.sourceControlEpoch().equals(right.sourceControlEpoch())
        && left.accountLoginEvidenceDigest().equals(right.accountLoginEvidenceDigest())
        && left.sourceControlDigest().equals(right.sourceControlDigest())
        && left.incarnationDigest().equals(right.incarnationDigest())
        && left.exactFields().equals(right.exactFields());
  }

  private void requireCurrentOpenWindow(
      CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen) {
    long now = clock.millis();
    if (now < accountOpen.issuedAtEpochMillis() || now >= accountOpen.expiresAtEpochMillis()) {
      throw unavailable();
    }
  }

  private Deadline accountConfirmationDeadline(Currentness current, OperationDeadline operation) {
    return accountWriteDeadline(
        openDeadline(current.accountOpen, operation)
            .withLimit(current.regionCurrent.grantDeadline()));
  }

  private Deadline accountWriteDeadline(OperationDeadline operation) {
    Deadline deadline = operation.toGrpcDeadline(clock);
    if (deadline.isExpired()) throw unavailable();
    return deadline;
  }

  private void requireDeadline(OperationDeadline operation) {
    if (operation.isExpiredIncludingWallCutoff(clock)) throw unavailable();
  }

  private static void requireNoAmbientSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Original NEW final admission requires no ambient SQL scope");
    }
  }

  private static void wipe(byte[] bytes) {
    if (bytes != null) Arrays.fill(bytes, (byte) 0);
  }

  private static IllegalStateException unavailable() {
    return unavailable(null);
  }

  private static IllegalStateException unavailable(Throwable cause) {
    return new IllegalStateException(
        "Original NEW final admission could not be safely confirmed; retry the exact original"
            + " operation",
        cause);
  }

  private static final class Currentness {
    private final CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen;
    private final CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen;
    private final CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness
        regionCurrent;

    private Currentness(
        CanonicalGameplayAccountInitialOpenProof.CurrentOpen accountOpen,
        CanonicalGameplayIssuerAdmissionBarrierRedisOwner.Readback issuerOpen,
        CanonicalGameplayRegionLeaseOwner.OriginalNewFinalBindingCurrentness regionCurrent) {
      this.accountOpen = accountOpen;
      this.issuerOpen = issuerOpen;
      this.regionCurrent = regionCurrent;
    }
  }

  /** Minimal owner-internal result; credential bytes and the opaque handle never escape here. */
  static final class FinalAdmissionResult {
    private final UUID lineageId;
    private final UUID transitionId;
    private final long admissionAtMillis;
    private final long continuityExpiresAtMillis;
    private final long canonicalSessionDurationMillis;
    private final String finalSessionSha256;
    private final Selector finalReadSelector;

    private FinalAdmissionResult(
        UUID lineageId,
        UUID transitionId,
        long admissionAtMillis,
        long continuityExpiresAtMillis,
        long canonicalSessionDurationMillis,
        String finalSessionSha256,
        Selector finalReadSelector) {
      this.lineageId = Objects.requireNonNull(lineageId, "lineageId");
      this.transitionId = Objects.requireNonNull(transitionId, "transitionId");
      this.admissionAtMillis = admissionAtMillis;
      this.continuityExpiresAtMillis = continuityExpiresAtMillis;
      this.canonicalSessionDurationMillis = canonicalSessionDurationMillis;
      this.finalSessionSha256 = Objects.requireNonNull(finalSessionSha256, "finalSessionSha256");
      this.finalReadSelector = finalReadSelector;
    }

    UUID transitionId() {
      return transitionId;
    }

    long admissionAtMillis() {
      return admissionAtMillis;
    }

    long continuityExpiresAtMillis() {
      return continuityExpiresAtMillis;
    }

    long canonicalSessionDurationMillis() {
      return canonicalSessionDurationMillis;
    }

    String finalSessionSha256() {
      return finalSessionSha256;
    }

    Selector finalReadSelector() {
      // Transferred confirmation proves the original receipt without the local session readback.
      if (finalReadSelector == null) throw unavailable();
      return finalReadSelector;
    }

    /** Account-confirmed lineage of this admission, from non-secret identities and digests only. */
    OriginalNewLineage lineage() {
      Selector selector = finalReadSelector();
      return new OriginalNewLineage(
          lineageId,
          selector.originalLeaseId(),
          selector.originalLeaseFence(),
          selector.originalLeaseEvidenceSha256(),
          selector.tokenSha256(),
          selector.tokenGeneration(),
          selector.issuanceFence());
    }

    @Override
    public String toString() {
      return "CanonicalGameplayOriginalNewFinalAdmissionCoordinator.FinalAdmissionResult[confirmed,redacted]";
    }
  }
}
