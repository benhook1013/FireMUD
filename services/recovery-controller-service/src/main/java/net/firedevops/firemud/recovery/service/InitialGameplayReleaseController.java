package net.firedevops.firemud.recovery.service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.recovery.InitialGameplayRecoverRequest;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseConflictException;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseJournal;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseJournal.RetrySource;
import net.firedevops.firemud.recovery.journal.InitialGameplayReleaseTupleCodec;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseCommands.ContinueRecovery;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseCommands.Resume;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.EffectKind;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.EffectOutboxState;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.EffectReadback;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.InitialGameplayReleaseEvidence;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.Operation;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.OutboxEntry;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.Phase;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.PublicTransitionResult;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.PublicTransitionTuple;
import net.firedevops.firemud.recovery.model.InitialGameplayReleaseModel.TransitionVerb;
import net.firedevops.firemud.recovery.model.MaintenanceLockCredential;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEffectPort.ApplyStatus;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEffectPort.EffectApplyResult;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEffectPort.EffectReadbackResolution;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEvidenceProvider.EvidenceResolution;
import net.firedevops.firemud.recovery.service.InitialGameplayReleaseEvidenceProvider.ResolutionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Narrow initial-gameplay-release owner. It has no HTTP ingress or autonomous effect dispatcher.
 */
public final class InitialGameplayReleaseController {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(InitialGameplayReleaseController.class);

  private final InitialGameplayReleaseJournal journal;
  private final InitialGameplayReleaseTupleCodec tupleCodec;
  private final InitialGameplayReleaseEvidenceProvider evidenceProvider;
  private final InitialGameplayReleaseEffectPort effectPort;
  private final Clock clock;

  public InitialGameplayReleaseController(
      InitialGameplayReleaseJournal journal,
      InitialGameplayReleaseTupleCodec tupleCodec,
      InitialGameplayReleaseEvidenceProvider evidenceProvider,
      InitialGameplayReleaseEffectPort effectPort) {
    this(journal, tupleCodec, evidenceProvider, effectPort, Clock.systemUTC());
  }

  InitialGameplayReleaseController(
      InitialGameplayReleaseJournal journal,
      InitialGameplayReleaseTupleCodec tupleCodec,
      InitialGameplayReleaseEvidenceProvider evidenceProvider,
      InitialGameplayReleaseEffectPort effectPort,
      Clock clock) {
    this.journal = Objects.requireNonNull(journal, "journal must not be null");
    this.tupleCodec = Objects.requireNonNull(tupleCodec, "tupleCodec must not be null");
    this.evidenceProvider =
        Objects.requireNonNull(evidenceProvider, "evidenceProvider must not be null");
    this.effectPort = Objects.requireNonNull(effectPort, "effectPort must not be null");
    this.clock = Objects.requireNonNull(clock, "clock must not be null");
  }

  /**
   * Denies operation creation until Account redemption, genuine owner association/storage checks,
   * and exclusive maintenance fence/lock acquisition exist. Typed selectors grant no authority.
   */
  public RecoveryCreated recover(InitialGameplayRecoverRequest command) {
    Objects.requireNonNull(command, "command must not be null");
    throw unavailable("INITIAL_GAMEPLAY_RECOVER_AUTHORIZATION_AND_EXCLUSIVE_FENCE_UNAVAILABLE");
  }

  /** Resolves source-owned proof and durably binds the immutable readiness tuple. */
  public Operation refreshReadiness(UUID operationId, MaintenanceLockCredential maintenanceLock) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw unavailable("INITIAL_GAMEPLAY_RELEASE_READINESS_REQUIRES_NO_CALLER_TRANSACTION");
    }
    Operation operation = requireOperation(operationId);
    requireLock(operation, maintenanceLock);
    journal.requireIndependentTransaction("readiness evidence binding");
    EvidenceResolution resolution = evidenceProvider.read(operation.scope());
    if (resolution.status() != ResolutionStatus.AVAILABLE) {
      throw unavailable("INITIAL_GAMEPLAY_RELEASE_EVIDENCE_" + resolution.status().name());
    }
    InitialGameplayReleaseEvidence evidence = resolution.evidence();
    evidence.validateFor(operation.scope());
    tupleCodec.requireBoundedEvidence(evidence);
    String digest = tupleCodec.digest(evidence);
    return journal.bindVerifiedEvidence(
        operation.scope(), tupleCodec.digest(operation.scope()), evidence, digest, clock.instant());
  }

  /**
   * The only public continuation transition. It can move ready_to_reopen to awaiting_resume and
   * never releases the owner fence.
   */
  public PublicTransitionResult continueRecovery(ContinueRecovery command) {
    Objects.requireNonNull(command, "command must not be null");
    return transition(
        command.operationId(),
        command.expectedPhase(),
        command.maintenanceLock(),
        command.evidenceRef(),
        TransitionVerb.CONTINUE_RECOVERY);
  }

  /** Separately records explicit authorization from awaiting_resume to resume_authorized. */
  public PublicTransitionResult resume(Resume command) {
    Objects.requireNonNull(command, "command must not be null");
    return transition(
        command.operationId(),
        command.expectedPhase(),
        command.maintenanceLock(),
        command.evidenceRef(),
        TransitionVerb.RESUME);
  }

  /**
   * Performs one outbox attempt or reconciles its exact prior attempt by owner readback. An
   * unresolved handoff can also refresh a held preparation without redispatching either effect.
   * This method is deliberately not scheduled or exposed as a network endpoint in this source-only
   * stage. Reconciliation must run without a caller-owned transaction so a successful claim is
   * durable before an owner effect can be dispatched.
   */
  public Operation reconcileNextEffect(UUID operationId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw unavailable("INITIAL_GAMEPLAY_RELEASE_RECONCILIATION_REQUIRES_NO_CALLER_TRANSACTION");
    }
    Optional<OutboxEntry> next =
        journal.findNextEffect(Objects.requireNonNull(operationId, "operationId must not be null"));
    Operation operation = requireOperation(operationId);
    if (next.isEmpty()) {
      return operation;
    }
    OutboxEntry outbox = next.orElseThrow();
    if (outbox.state() == EffectOutboxState.PENDING
        || outbox.state() == EffectOutboxState.RETRYABLE) {
      return applyEffect(operation, outbox);
    }
    return reconcileReadback(operation, outbox);
  }

  private Operation reconcileReadback(Operation operation, OutboxEntry outbox) {
    Operation reconciled = readBackEffect(operation, outbox);
    if (outbox.effect().kind() != EffectKind.COMMIT_OWNER_AUTHORIZED_HANDOFF
        || reconciled.phase() != Phase.RELEASING) {
      return reconciled;
    }
    UUID operationId = operation.scope().operationId();
    return journal
        .findHeldPreparationForRefresh(operationId)
        .map(preparation -> readBackEffect(reconciled, preparation))
        .orElseGet(() -> requireOperation(operationId));
  }

  private Operation applyEffect(Operation operation, OutboxEntry outbox) {
    UUID attemptId = UUID.randomUUID();
    OutboxEntry dispatched =
        journal.claimEffect(
            operation.scope().operationId(), outbox.effect().effectId(), attemptId, clock::instant);
    if (dispatched.state() != EffectOutboxState.DISPATCHED
        || !attemptId.equals(dispatched.lastAttemptId())) {
      return requireOperation(operation.scope().operationId());
    }
    final EffectApplyResult applyResult;
    try {
      applyResult =
          Objects.requireNonNull(
              effectPort.apply(dispatched.effect(), attemptId, dispatched.attemptCount()),
              "applyResult");
    } catch (RuntimeException exception) {
      journal.recordAmbiguousEffectForDispatch(
          dispatched, "EFFECT_CALL_OUTCOME_UNKNOWN", clock.instant());
      return requireOperation(operation.scope().operationId());
    }
    if (applyResult.status() == ApplyStatus.NOT_DISPATCHED) {
      recordLocalNoSend(dispatched, applyResult.outcomeCode());
      return requireOperation(operation.scope().operationId());
    }
    if (applyResult.status() == ApplyStatus.RETRYABLE_NO_EFFECT) {
      Instant receivedAt = clock.instant();
      if (applyResult.rejectedAt().isAfter(receivedAt)) {
        journal.recordAmbiguousEffectForDispatch(
            dispatched, "OWNER_REJECTION_TIME_UNVERIFIED", receivedAt);
      } else {
        // A durably closed prior dispatch can be superseded while the apply call was pending.
        journal.recordRetryableEffectForDispatch(
            dispatched,
            RetrySource.OWNER_REJECTED,
            applyResult.outcomeCode(),
            applyResult.rejectedAt());
      }
      return requireOperation(operation.scope().operationId());
    }
    if (applyResult.status() == ApplyStatus.AMBIGUOUS) {
      journal.recordAmbiguousEffectForDispatch(
          dispatched, applyResult.outcomeCode(), clock.instant());
      return requireOperation(operation.scope().operationId());
    }
    return reconcileReadback(operation, dispatched);
  }

  private void recordLocalNoSend(OutboxEntry dispatch, String outcomeCode) {
    Instant observedAt = clock.instant();
    try {
      journal.recordRetryableEffectForDispatch(
          dispatch, RetrySource.NOT_DISPATCHED, outcomeCode, observedAt);
    } catch (IllegalStateException unavailable) {
      // The journal redacts storage errors. Retry only this exact local receipt, once,
      // with the same observation time. The journal rechecks custody and write qualification.
      journal.recordRetryableEffectForDispatch(
          dispatch, RetrySource.NOT_DISPATCHED, outcomeCode, observedAt);
    }
  }

  private Operation readBackEffect(Operation operation, OutboxEntry outbox) {
    tupleCodec.requireEffectMatchesOperation(outbox.effect(), operation);
    UUID attemptId = outbox.lastAttemptId();
    if (attemptId == null) {
      throw new InitialGameplayReleaseConflictException(
          "IDEMPOTENCY_CONFLICT: dispatched effect has no attempt identity");
    }
    EffectReadbackResolution resolution;
    try {
      resolution =
          Objects.requireNonNull(
              effectPort.readback(outbox.effect(), attemptId, outbox.attemptCount()),
              "readbackResolution");
    } catch (RuntimeException exception) {
      LOGGER.warn(
          "Recovery readback deferred for operation {} and effect {} ({})",
          operation.scope().operationId(),
          outbox.effect().kind(),
          exception.getClass().getSimpleName());
      return requireOperation(operation.scope().operationId());
    }
    if (resolution.status() != InitialGameplayReleaseEffectPort.ReadbackStatus.AVAILABLE) {
      return requireOperation(operation.scope().operationId());
    }
    EffectReadback readback = resolution.readback();
    Instant now = clock.instant();
    if (readback.observedAt().isAfter(now)) {
      throw new InitialGameplayReleaseConflictException("EFFECT_READBACK_OBSERVED_IN_FUTURE");
    }
    // The journal alone correlates the exact attempt and any retained finalization proof.
    return journal.recordEffectReadback(outbox, readback, now);
  }

  private PublicTransitionResult transition(
      UUID operationId,
      Phase expectedPhase,
      MaintenanceLockCredential maintenanceLock,
      String evidenceRef,
      TransitionVerb verb) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw unavailable("INITIAL_GAMEPLAY_RELEASE_TRANSITION_REQUIRES_NO_CALLER_TRANSACTION");
    }
    Operation operation = requireOperation(operationId);
    requireLock(operation, maintenanceLock);
    if (!operation.scope().evidenceRef().equals(evidenceRef)) {
      throw new InitialGameplayReleaseConflictException(
          "IDEMPOTENCY_CONFLICT: evidence reference changed");
    }
    if (operation.evidence() == null) {
      throw new OwnerBoundaryUnavailableException("INITIAL_GAMEPLAY_RELEASE_EVIDENCE_NOT_READY");
    }
    PublicTransitionTuple tuple =
        new PublicTransitionTuple(
            operationId,
            tupleCodec.digest(operation.scope()),
            verb,
            expectedPhase,
            operation.maintenanceLockIdentity(),
            evidenceRef,
            operation.evidence().evidenceIdentity(),
            tupleCodec.digest(operation.evidence()));
    Optional<PublicTransitionResult> prior = journal.findTransition(tuple);
    if (prior.isPresent()) {
      return prior.orElseThrow();
    }
    journal.requireIndependentTransaction("public transition");
    try {
      verifyFreshEvidence(
          operation, tuple.evidenceDigest(), evidenceProvider.read(operation.scope()));
    } catch (RuntimeException evidenceFailure) {
      return journal.findTransition(tuple).orElseThrow(() -> evidenceFailure);
    }
    return journal.transition(tuple, clock.instant());
  }

  private void verifyFreshEvidence(
      Operation operation, String retainedEvidenceDigest, EvidenceResolution resolution) {
    if (resolution.status() != ResolutionStatus.AVAILABLE) {
      throw unavailable("INITIAL_GAMEPLAY_RELEASE_EVIDENCE_" + resolution.status().name());
    }
    InitialGameplayReleaseEvidence currentEvidence = resolution.evidence();
    currentEvidence.validateFor(operation.scope());
    tupleCodec.requireBoundedEvidence(currentEvidence);
    if (!operation.evidence().evidenceIdentity().equals(currentEvidence.evidenceIdentity())
        || !retainedEvidenceDigest.equals(tupleCodec.digest(currentEvidence))) {
      throw new InitialGameplayReleaseConflictException(
          "IDEMPOTENCY_CONFLICT: owner evidence changed after readiness was recorded");
    }
  }

  private Operation requireOperation(UUID operationId) {
    return journal
        .find(Objects.requireNonNull(operationId, "operationId must not be null"))
        .orElseThrow(() -> new IllegalArgumentException("INITIAL_GAMEPLAY_RELEASE_NOT_FOUND"));
  }

  private static void requireLock(Operation operation, MaintenanceLockCredential maintenanceLock) {
    Objects.requireNonNull(maintenanceLock, "maintenanceLock must not be null");
    if (!operation.maintenanceLockIdentity().equals(maintenanceLock.identity())) {
      throw new InitialGameplayReleaseConflictException(
          "IDEMPOTENCY_CONFLICT: maintenance-lock identity changed");
    }
  }

  private static OwnerBoundaryUnavailableException unavailable(String code) {
    return new OwnerBoundaryUnavailableException(code);
  }

  public record RecoveryCreated(Operation operation, MaintenanceLockCredential maintenanceLock) {
    public RecoveryCreated {
      Objects.requireNonNull(operation, "operation must not be null");
      Objects.requireNonNull(maintenanceLock, "maintenanceLock must not be null");
      if (!operation.maintenanceLockIdentity().equals(maintenanceLock.identity())) {
        throw new IllegalArgumentException("issued lock does not match the stored operation");
      }
    }
  }
}
