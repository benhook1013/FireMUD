package net.firedevops.firemud.gamesession.repository;

import static net.firedevops.firemud.common.persistence.jooq.JooqPersistenceSupport.toInstant;
import static net.firedevops.firemud.common.persistence.jooq.JooqPersistenceSupport.toLocalDateTime;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.gamesession.dto.CanonicalClosedAdmissionPointerSnapshot;
import net.firedevops.firemud.gamesession.dto.CanonicalGameInstanceLaunchAssociation;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionLaunchTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionOwnerProof;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionRequest;
import net.firedevops.firemud.gamesession.dto.CanonicalInitialAdmissionWorldProof;
import net.firedevops.firemud.gamesession.dto.CanonicalPlayableTarget;
import net.firedevops.firemud.gamesession.dto.CanonicalRealmCatalogSnapshot;
import net.firedevops.firemud.gamesession.repository.AccountInitialAdmissionProtectionBindingRepository.ValidatedSource;
import net.firedevops.firemud.gamesession.repository.GameSessionCanonicalAdmissionPointerRepository.ExpectedClosedEvidence;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Exact Game Session owner readback for one canonical first-OPEN bind; Human writes remain closed.
 */
public class CanonicalInitialAdmissionRepository {
  private static final String COMMITTED = "COMMITTED";
  private static final String PENDING = "PENDING";
  private static final String ABORTED = "ABORTED";
  private static final String AUDIT_ACTOR = "game-session-canonical-initial-admission";
  private static final String AUDIT_REASON = "World-held initial admission";
  private static final String COMMIT_PROOF_DOMAIN =
      "gs-canonical-initial-admission-commit-proof/v1";
  private static final String ABORT_PROOF_DOMAIN = "gs-canonical-initial-admission-abort-proof/v1";
  private static final String OPERATION_TABLE = "game_session_canonical_initial_admission_attempt";

  private final DSLContext dsl;
  private final GameSessionCanonicalRealmCatalogRepository catalogRepository;
  private final GameSessionCanonicalAdmissionPointerRepository pointerRepository;

  /** One exact current pointer row plus its validated owner result and GS-owned snapshot digest. */
  public record CurrentOpenSnapshot(
      CanonicalInitialAdmissionOwnerProof ownerProof, String admissionPointerSnapshotDigest) {
    private static final java.util.regex.Pattern SNAPSHOT_DIGEST =
        java.util.regex.Pattern.compile("[0-9a-f]{64}");

    public CurrentOpenSnapshot {
      Objects.requireNonNull(ownerProof, "ownerProof");
      if (!ownerProof.provesCommit()
          || admissionPointerSnapshotDigest == null
          || !SNAPSHOT_DIGEST.matcher(admissionPointerSnapshotDigest).matches()) {
        throw new IllegalArgumentException(
            "Current OPEN snapshot requires committed owner proof and raw SHA-256 digest");
      }
    }
  }

  @SuppressFBWarnings(
      value = "CT_CONSTRUCTOR_THROW",
      justification =
          "Injected owner collaborators are validated before use; construction acquires no resources.")
  public CanonicalInitialAdmissionRepository(
      DSLContext dsl,
      GameSessionCanonicalRealmCatalogRepository catalogRepository,
      GameSessionCanonicalAdmissionPointerRepository pointerRepository) {
    this.dsl = Objects.requireNonNull(dsl, "dsl");
    this.catalogRepository = Objects.requireNonNull(catalogRepository, "catalogRepository");
    this.pointerRepository = Objects.requireNonNull(pointerRepository, "pointerRepository");
  }

  /** Denies fresh Human intent before owner effects while Account protection is unavailable. */
  public void reserve(CanonicalInitialAdmissionRequest request) {
    Objects.requireNonNull(request, "request");
    throw unavailableHumanAdmissionProtection();
  }

  /**
   * Denies Human commit before pointer, audit, or terminal owner effects while Account protection
   * remains unavailable.
   */
  public void commit(
      CanonicalInitialAdmissionRequest request, CanonicalInitialAdmissionWorldProof worldProof) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(worldProof, "worldProof");
    worldProof.requireMatches(request);
    throw unavailableHumanAdmissionProtection();
  }

  /** Denies Human abort before owner effects while Account terminal protection is unavailable. */
  public void abort(CanonicalInitialAdmissionRequest request, String reason) {
    Objects.requireNonNull(request, "request");
    requireText(reason, "reason", 500);
    throw unavailableHumanAdmissionProtection();
  }

  /** Point-in-time fresh-abort eligibility only; reserves nothing across the Account call. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void requireStartingTargetForFreshProtectedAbort(
      CanonicalInitialAdmissionRequest request) {
    Objects.requireNonNull(request, "request");
    requireWritableReadCommittedOwnerTransaction();
    lockTarget(request);
    CanonicalRealmCatalogSnapshot catalog = lockCatalog(request);
    CanonicalInitialAdmissionLaunchTarget launch = lockStartingLaunchTarget(request);
    requireRequestMatchesCatalogAndLaunch(request, catalog, launch);
  }

  /**
   * Lower-level owner reservation for an already acquired, fully retained Account protection. This
   * method is intentionally not used by the public Human path.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void reserveProtected(
      CanonicalInitialAdmissionRequest request,
      AccountStartSessionAdmissionProtectionEvidence accountProtection) {
    reserveProtected(request, accountProtection, false);
  }

  /**
   * Purpose-specific protected reservation that fences abort before Human STARTING completion. It
   * creates no pointer, audit, terminal outcome, or RUNNING state.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void reserveProtectedStartingForRuntimeCompletion(
      CanonicalInitialAdmissionRequest request,
      AccountStartSessionAdmissionProtectionEvidence accountProtection) {
    reserveProtected(request, accountProtection, true);
  }

  private void reserveProtected(
      CanonicalInitialAdmissionRequest request,
      AccountStartSessionAdmissionProtectionEvidence accountProtection,
      boolean requireStarting) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(accountProtection, "accountProtection");
    requireWritableReadCommittedOwnerTransaction();
    lockTarget(request);
    Attempt existing =
        findAttempt(request.targetNamespace(), request.initialAdmissionRequestId(), true);
    if (existing != null) {
      requireHumanAttempt(existing);
    }
    if (existing != null && !PENDING.equals(existing.status())) {
      requireSameRequestIdentity(existing, request);
      requireTerminalProtectionReplay(existing, accountProtection);
      return;
    }
    CanonicalRealmCatalogSnapshot catalog = lockCatalog(request);
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER) {
      lockAllAdmissionRepresentationsForNoPrior();
    }
    CanonicalInitialAdmissionLaunchTarget launchTarget =
        requireStarting ? lockStartingLaunchTarget(request) : lockLaunchTarget(request, true);
    requireRequestMatchesCatalogAndLaunch(request, catalog, launchTarget);
    if (existing != null) {
      requireSameRequest(existing, request, launchTarget);
    }
    ValidatedSource source = protectionRepository().requireExactSource(request, accountProtection);
    if (existing != null) {
      protectionRepository()
          .requireExactPendingReservation(
              request.targetNamespace(), request.initialAdmissionRequestId(), accountProtection);
      return;
    }
    Attempt otherPending = findPendingForRealm(request, true);
    if (otherPending != null) {
      throw new CanonicalInitialAdmissionConflictException(
          "Another initial-admission request already owns the pending realm attempt");
    }
    requireOriginStillCurrent(request, catalog, launchTarget);

    Instant now = databaseTimestamp();
    int inserted =
        dsl.execute(
            "INSERT INTO "
                + OPERATION_TABLE
                + " (target_namespace, initial_admission_request_id, request_digest, "
                + "canonical_tenant_id, world_slug, realm_id, playable_state_namespace_id, "
                + "playable_state_scope, canonical_game_instance_id, game_session_tenant_id, "
                + "game_instance_id, canonical_version_id, runtime_version_id, "
                + "expected_catalog_revision, origin_kind, expected_prior_pointer_version, "
                + "active_lifecycle_epoch, hold_id, hold_fence, hold_binding_digest, status, "
                + "account_protection_evidence_version, account_protection_id, "
                + "account_protection_fence, original_owner_attempt_id, "
                + "original_owner_mutation_id, original_owner_fence, "
                + "account_protection_evidence_bytes, created_at, updated_at) VALUES (?, ?, ?, ?, "
                + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', 1, ?, ?, ?, ?, ?, "
                + "?, CAST(? AS TIMESTAMPTZ), CAST(? AS TIMESTAMPTZ)) "
                + "ON CONFLICT DO NOTHING",
            request.targetNamespace(),
            request.initialAdmissionRequestId(),
            request.requestDigest(),
            request.canonicalTenantId(),
            request.worldSlug(),
            request.realmId(),
            request.playableStateNamespaceId(),
            request.playableStateScope(),
            request.canonicalGameInstanceId(),
            launchTarget.association().gameSessionTenantId(),
            launchTarget.gameInstanceId(),
            request.canonicalVersionId(),
            launchTarget.runtimeVersionId(),
            request.expectedCatalogRevision(),
            request.originKind().name(),
            request.expectedPriorPointerVersion(),
            request.activeLifecycleEpoch(),
            request.holdId(),
            request.holdFence(),
            request.holdBindingDigest(),
            source.accountProtectionId(),
            source.accountProtectionFence(),
            source.originalOwnerAttemptId(),
            source.originalOwnerMutationId(),
            source.originalOwnerFence(),
            source.protectionBytes(),
            utc(now),
            utc(now));
    Attempt reserved =
        findAttempt(request.targetNamespace(), request.initialAdmissionRequestId(), true);
    if (reserved == null) {
      throw new CanonicalInitialAdmissionConflictException(
          "Protected initial-admission reservation conflicted with durable owner state");
    }
    requireSameRequest(reserved, request, launchTarget);
    if (PENDING.equals(reserved.status())) {
      protectionRepository()
          .requireExactPendingReservation(
              request.targetNamespace(), request.initialAdmissionRequestId(), accountProtection);
    } else if (inserted == 0) {
      requireTerminalProtectionReplay(reserved, accountProtection);
    }
  }

  /**
   * Atomically writes the pointer, append-only audit, protection-bound terminal, and intent
   * terminal after a separately authenticated exact World ACTIVE/hold proof.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void commitProtected(
      CanonicalInitialAdmissionRequest request,
      AccountStartSessionAdmissionProtectionEvidence accountProtection,
      CanonicalInitialAdmissionWorldProof worldProof) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(accountProtection, "accountProtection");
    Objects.requireNonNull(worldProof, "worldProof");
    worldProof.requireMatches(request);
    requireWritableReadCommittedOwnerTransaction();
    lockTarget(request);
    Attempt attempt = requireAttemptForUpdate(request);
    requireHumanAttempt(attempt);
    if (!PENDING.equals(attempt.status())) {
      if (!COMMITTED.equals(attempt.status())) {
        throw new CanonicalInitialAdmissionConflictException(
            "A definitively ABORTED initial admission cannot later commit");
      }
      requireTerminalProtectionReplay(attempt, accountProtection);
      return;
    }
    CanonicalRealmCatalogSnapshot catalog = lockCatalog(request);
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER) {
      lockAllAdmissionRepresentationsForNoPrior();
    }
    CanonicalInitialAdmissionLaunchTarget launchTarget = lockLaunchTarget(request, true);
    requireRequestMatchesCatalogAndLaunch(request, catalog, launchTarget);
    requireSameRequest(attempt, request, launchTarget);
    protectionRepository().requireExactSource(request, accountProtection);
    protectionRepository()
        .requireExactPendingReservation(
            request.targetNamespace(), request.initialAdmissionRequestId(), accountProtection);
    writeCommit(request, attempt, catalog, launchTarget);
  }

  /** Writes the pointer, audit, attempt terminal and intent terminal for one locked attempt. */
  private void writeCommit(
      CanonicalInitialAdmissionRequest request,
      Attempt attempt,
      CanonicalRealmCatalogSnapshot catalog,
      CanonicalInitialAdmissionLaunchTarget launchTarget) {
    ExpectedClosedEvidence closedOrigin = lockExpectedClosedOrigin(request);
    if (closedOrigin == null) {
      requireNoPriorPointer(request, catalog, launchTarget);
    }
    long pointerVersion =
        request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER
            ? 1L
            : Math.addExact(request.expectedPriorPointerVersion(), 1L);
    Instant terminalAt = nextTerminalTimestamp(request, attempt.updatedAt());
    long pointerId = writeOpenPointer(request, catalog, launchTarget, pointerVersion, terminalAt);
    long auditEventId =
        new GameplayAdmissionPointerEventRepository(dsl)
            .appendCanonicalInitialAdmissionOpen(
                request,
                catalog,
                launchTarget,
                pointerVersion,
                catalog.catalogRevision(),
                terminalAt);
    int updated =
        dsl.execute(
            "UPDATE "
                + OPERATION_TABLE
                + " SET status = 'COMMITTED', pointer_id = ?, pointer_version = ?, "
                + "audit_event_id = ?, prior_pointer_request_id = ?, "
                + "prior_pointer_request_digest = ?, prior_pointer_audit_event_id = ?, "
                + "updated_at = CAST(? AS TIMESTAMPTZ), "
                + "terminal_at = CAST(? AS TIMESTAMPTZ) WHERE target_namespace = ? "
                + "AND initial_admission_request_id = ? AND status = 'PENDING'",
            pointerId,
            pointerVersion,
            auditEventId,
            closedOrigin == null ? null : closedOrigin.originalRequestId(),
            closedOrigin == null ? null : closedOrigin.requestDigest(),
            closedOrigin == null ? null : closedOrigin.auditEventId(),
            utc(terminalAt),
            utc(terminalAt),
            request.targetNamespace(),
            request.initialAdmissionRequestId());
    if (updated != 1) {
      throw new CanonicalInitialAdmissionConflictException(
          "Initial-admission attempt changed before pointer commit");
    }
    terminalizeIntent(request, terminalAt);
  }

  /**
   * Reserves the run-owned fixture attempt before its STARTING runtime completes. The fixture has
   * no Account protection; the attempt retains the launch's fixture provenance digest instead.
   * Returns true when this call inserted the reservation and false for an exact replay.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public boolean reserveFixtureStarting(CanonicalInitialAdmissionRequest request) {
    Objects.requireNonNull(request, "request");
    requireWritableReadCommittedOwnerTransaction();
    lockTarget(request);
    Attempt existing =
        findAttempt(request.targetNamespace(), request.initialAdmissionRequestId(), true);
    if (existing != null) {
      requireFixtureAttempt(existing);
      requireSameRequestIdentity(existing, request);
      if (!PENDING.equals(existing.status())) {
        return false;
      }
    }
    CanonicalRealmCatalogSnapshot catalog = lockCatalog(request);
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER) {
      lockFixtureAdmissionRepresentationsForNoPrior();
    }
    // A pending replay may follow fixture runtime completion; a fresh reservation needs STARTING.
    CanonicalInitialAdmissionLaunchTarget launchTarget =
        existing != null ? lockLaunchTarget(request, false) : lockFixtureStartingLaunch(request);
    requireRequestMatchesCatalogAndLaunch(request, catalog, launchTarget);
    String provenance = requireFixtureLaunch(launchTarget);
    if (existing != null) {
      requireSameRequest(existing, request, launchTarget);
      if (!provenance.equals(existing.fixtureProvenanceDigest())) {
        throw new CanonicalInitialAdmissionConflictException(
            "Fixture initial-admission replay changed its fixture provenance");
      }
      return false;
    }
    requireAttachedFixtureIntent(request, provenance);
    if (findPendingForRealm(request, true) != null) {
      throw new CanonicalInitialAdmissionConflictException(
          "Another initial-admission request already owns the pending realm attempt");
    }
    requireOriginStillCurrent(request, catalog, launchTarget);

    Instant now = databaseTimestamp();
    int inserted =
        dsl.execute(
            "INSERT INTO "
                + OPERATION_TABLE
                + " (target_namespace, initial_admission_request_id, request_digest, "
                + "canonical_tenant_id, world_slug, realm_id, playable_state_namespace_id, "
                + "playable_state_scope, canonical_game_instance_id, game_session_tenant_id, "
                + "game_instance_id, canonical_version_id, runtime_version_id, "
                + "expected_catalog_revision, origin_kind, expected_prior_pointer_version, "
                + "active_lifecycle_epoch, hold_id, hold_fence, hold_binding_digest, status, "
                + "fixture_provenance_digest, created_at, updated_at) VALUES (?, ?, ?, ?, "
                + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, "
                + "CAST(? AS TIMESTAMPTZ), CAST(? AS TIMESTAMPTZ)) ON CONFLICT DO NOTHING",
            request.targetNamespace(),
            request.initialAdmissionRequestId(),
            request.requestDigest(),
            request.canonicalTenantId(),
            request.worldSlug(),
            request.realmId(),
            request.playableStateNamespaceId(),
            request.playableStateScope(),
            request.canonicalGameInstanceId(),
            launchTarget.association().gameSessionTenantId(),
            launchTarget.gameInstanceId(),
            request.canonicalVersionId(),
            launchTarget.runtimeVersionId(),
            request.expectedCatalogRevision(),
            request.originKind().name(),
            request.expectedPriorPointerVersion(),
            request.activeLifecycleEpoch(),
            request.holdId(),
            request.holdFence(),
            request.holdBindingDigest(),
            provenance,
            utc(now),
            utc(now));
    Attempt reserved =
        findAttempt(request.targetNamespace(), request.initialAdmissionRequestId(), true);
    if (inserted != 1 || reserved == null) {
      throw new CanonicalInitialAdmissionConflictException(
          "Fixture initial-admission reservation conflicted with durable owner state");
    }
    requireFixtureAttempt(reserved);
    requireSameRequest(reserved, request, launchTarget);
    if (!PENDING.equals(reserved.status())
        || !provenance.equals(reserved.fixtureProvenanceDigest())) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Fixture initial-admission reservation readback differs from its insert");
    }
    return true;
  }

  /**
   * Atomically writes the fixture pointer, append-only audit, fixture-provenance terminal and
   * intent terminal after the exact World ACTIVE/hold proof and the retained fixture RUNNING
   * completion. Returns true when this call committed and false for an exact COMMITTED replay.
   */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public boolean commitFixture(
      CanonicalInitialAdmissionRequest request, CanonicalInitialAdmissionWorldProof worldProof) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(worldProof, "worldProof");
    worldProof.requireMatches(request);
    requireWritableReadCommittedOwnerTransaction();
    lockTarget(request);
    Attempt attempt = requireAttemptForUpdate(request);
    requireFixtureAttempt(attempt);
    if (!PENDING.equals(attempt.status())) {
      if (!COMMITTED.equals(attempt.status())) {
        throw new CanonicalInitialAdmissionConflictException(
            "A definitively ABORTED initial admission cannot later commit");
      }
      return false;
    }
    CanonicalRealmCatalogSnapshot catalog = lockCatalog(request);
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER) {
      lockFixtureAdmissionRepresentationsForNoPrior();
    }
    CanonicalInitialAdmissionLaunchTarget launchTarget = lockLaunchTarget(request, true);
    requireRequestMatchesCatalogAndLaunch(request, catalog, launchTarget);
    requireSameRequest(attempt, request, launchTarget);
    String provenance = requireFixtureLaunch(launchTarget);
    if (!provenance.equals(attempt.fixtureProvenanceDigest())) {
      throw new CanonicalInitialAdmissionConflictException(
          "Fixture initial-admission commit changed its fixture provenance");
    }
    requireAttachedFixtureIntent(request, provenance);
    requireFixtureRuntimeCompletion(request, provenance, launchTarget);
    writeCommit(request, attempt, catalog, launchTarget);
    return true;
  }

  /** Records one immutable protection-bound abort without creating pointer or audit evidence. */
  @Transactional(isolation = Isolation.READ_COMMITTED)
  public void abortProtected(
      CanonicalInitialAdmissionRequest request,
      AccountStartSessionAdmissionProtectionEvidence accountProtection,
      String reason) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(accountProtection, "accountProtection");
    requireText(reason, "reason", 500);
    requireWritableReadCommittedOwnerTransaction();
    lockTarget(request);
    Attempt attempt = requireAttemptForUpdate(request);
    requireHumanAttempt(attempt);
    if (!PENDING.equals(attempt.status())) {
      if (!ABORTED.equals(attempt.status()) || !reason.equals(attempt.abortReason())) {
        throw new CanonicalInitialAdmissionConflictException(
            "Protected initial admission already has a different terminal result");
      }
      requireTerminalProtectionReplay(attempt, accountProtection);
      return;
    }
    CanonicalRealmCatalogSnapshot catalog = lockCatalog(request);
    CanonicalInitialAdmissionLaunchTarget launchTarget = lockLaunchTarget(request, false);
    requireRequestMatchesCatalogAndLaunch(request, catalog, launchTarget);
    requireSameRequest(attempt, request, launchTarget);
    protectionRepository().requireExactSourceForProtectedAbort(request, accountProtection);
    protectionRepository()
        .requireExactPendingReservation(
            request.targetNamespace(), request.initialAdmissionRequestId(), accountProtection);

    CanonicalClosedAdmissionPointerSnapshot closedOrigin =
        request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER
            ? null
            : pointerRepository.lockOriginalClosedOriginForRealm(
                request.targetNamespace(),
                request.canonicalTenantId(),
                request.realmId(),
                request.expectedPriorPointerVersion(),
                request.expectedCatalogRevision());
    // A negative terminal retains its original origin; it never claims or rewrites a pointer
    // independently created after this reservation. The positive commit still proves absence.
    Instant terminalAt = nextTerminalTimestamp(request, attempt.updatedAt());
    int updated =
        dsl.execute(
            "UPDATE "
                + OPERATION_TABLE
                + " SET status = 'ABORTED', prior_pointer_request_id = ?, "
                + "prior_pointer_request_digest = ?, prior_pointer_audit_event_id = ?, "
                + "abort_reason = ?, "
                + "updated_at = CAST(? AS TIMESTAMPTZ), terminal_at = CAST(? AS TIMESTAMPTZ) "
                + "WHERE target_namespace = ? AND initial_admission_request_id = ? "
                + "AND status = 'PENDING'",
            closedOrigin == null ? null : closedOrigin.requestId(),
            closedOrigin == null ? null : closedOrigin.requestDigest(),
            closedOrigin == null ? null : closedOrigin.auditEventId(),
            reason,
            utc(terminalAt),
            utc(terminalAt),
            request.targetNamespace(),
            request.initialAdmissionRequestId());
    if (updated != 1) {
      throw new CanonicalInitialAdmissionConflictException(
          "Protected initial-admission attempt changed before abort");
    }
    terminalizeIntent(request, terminalAt);
  }

  /** Reads the exact durable result only after the owner transaction has committed. */
  @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
  public Optional<CanonicalInitialAdmissionOwnerProof> read(
      String targetNamespace, String initialAdmissionRequestId) {
    requireOutsideTransaction();
    Record row = findAttemptRecord(targetNamespace, initialAdmissionRequestId);
    if (row == null) {
      return Optional.empty();
    }
    Attempt attempt = toAttempt(row);
    return readRetainedOutcome(attempt);
  }

  /** Reads only terminal evidence from an attempt with retained run-owned fixture provenance. */
  @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
  public Optional<CanonicalInitialAdmissionOwnerProof> readRunOwnedFixtureTerminal(
      String targetNamespace, String initialAdmissionRequestId) {
    requireOutsideTransaction();
    Record row = findAttemptRecord(targetNamespace, initialAdmissionRequestId);
    if (row == null) {
      return Optional.empty();
    }
    Attempt attempt = toAttempt(row);
    if (!attempt.isRunOwnedFixture() || PENDING.equals(attempt.status())) {
      return Optional.empty();
    }
    return readRetainedOutcome(attempt);
  }

  private Optional<CanonicalInitialAdmissionOwnerProof> readRetainedOutcome(Attempt attempt) {
    if (PENDING.equals(attempt.status())) {
      return Optional.of(toProof(attempt, CanonicalInitialAdmissionOwnerProof.Outcome.PENDING));
    }
    if (COMMITTED.equals(attempt.status())) {
      verifyCommittedReadback(attempt);
      return Optional.of(toProof(attempt, CanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED));
    }
    if (ABORTED.equals(attempt.status())) {
      verifyAbortReadback(attempt);
      return Optional.of(toProof(attempt, CanonicalInitialAdmissionOwnerProof.Outcome.ABORTED));
    }
    throw new CanonicalInitialAdmissionReconciliationRequiredException(
        "Persisted initial-admission attempt has an unsupported owner outcome");
  }

  /**
   * Reads the current canonical OPEN pointer and its exact committed initial-admission proof. This
   * is a point-in-time owner read, not an authorization held through a later mutation.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
  public CanonicalInitialAdmissionOwnerProof readCurrentOpenForRealm(
      String targetNamespace, UUID canonicalTenantUuid, UUID realmUuid) {
    return readCurrentOpenSnapshotForRealm(targetNamespace, canonicalTenantUuid, realmUuid)
        .ownerProof();
  }

  /**
   * Reads the exact current canonical OPEN pointer and its committed proof as one owner snapshot.
   * The digest commits to the validated current pointer projection, not the owner's commit-proof
   * digest or a caller-provided echo.
   */
  @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
  public CurrentOpenSnapshot readCurrentOpenSnapshotForRealm(
      String targetNamespace, UUID canonicalTenantUuid, UUID realmUuid) {
    requireOutsideTransaction();
    requireCurrentOpenReadSelector(targetNamespace, canonicalTenantUuid, realmUuid);

    CurrentOpenPointer before =
        readCurrentOpenPointer(targetNamespace, canonicalTenantUuid, realmUuid);
    before.requireCanonicalOpen(targetNamespace, canonicalTenantUuid, realmUuid);
    String requestId = before.initialAdmissionRequestId();
    if (requestId == null || requestId.isBlank()) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Current canonical OPEN pointer has no initial-admission request identity");
    }

    CanonicalInitialAdmissionOwnerProof proof =
        read(targetNamespace, requestId)
            .orElseThrow(() ->
                new CanonicalInitialAdmissionReconciliationRequiredException(
                    "Current canonical OPEN pointer has no durable owner attempt"));
    if (!proof.provesCommit() || !before.matches(proof)) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Current canonical OPEN pointer does not match its exact committed owner proof");
    }

    CurrentOpenPointer after =
        readCurrentOpenPointer(targetNamespace, canonicalTenantUuid, realmUuid);
    if (!before.equals(after)) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Current canonical OPEN pointer changed during owner readback");
    }
    return new CurrentOpenSnapshot(proof, snapshotDigestOrReconciliation(before, proof));
  }

  /**
   * Complete current public pointer content, independently qualified by its committed owner proof.
   */
  public record CurrentOpenSource(
      CurrentOpenSnapshot snapshot,
      UUID tenantId,
      UUID realmId,
      String worldSlug,
      String realmSlug,
      String admissionState,
      UUID canonicalGameInstanceId,
      long pointerVersion,
      long catalogRevision,
      Instant updatedAt) {}

  /** Reads exact pointer content without deriving timestamps from a terminal proof. */
  @Transactional(propagation = Propagation.NOT_SUPPORTED, readOnly = true)
  public CurrentOpenSource readCurrentOpenSourceForRealm(
      String targetNamespace, UUID canonicalTenantUuid, UUID realmUuid) {
    requireOutsideTransaction();
    requireCurrentOpenReadSelector(targetNamespace, canonicalTenantUuid, realmUuid);
    CurrentOpenPointer before =
        readCurrentOpenPointer(targetNamespace, canonicalTenantUuid, realmUuid);
    CurrentOpenSnapshot qualified =
        readCurrentOpenSnapshotForRealm(targetNamespace, canonicalTenantUuid, realmUuid);
    CurrentOpenPointer pointer =
        readCurrentOpenPointer(targetNamespace, canonicalTenantUuid, realmUuid);
    pointer.requireCanonicalOpen(targetNamespace, canonicalTenantUuid, realmUuid);
    if (!before.equals(pointer)
        || !pointer.matches(qualified.ownerProof())
        || !qualified
            .admissionPointerSnapshotDigest()
            .equals(snapshotDigestOrReconciliation(pointer, qualified.ownerProof()))) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Current OPEN pointer changed during complete source read");
    }
    return new CurrentOpenSource(
        qualified,
        pointer.value("canonical_tenant_id", UUID.class),
        pointer.value("realm_id", UUID.class),
        pointer.value("world_slug", String.class),
        pointer.value("realm_slug", String.class),
        pointer.value("admission_state", String.class),
        pointer.value("canonical_game_instance_id", UUID.class),
        pointer.value("pointer_version", Long.class),
        pointer.value("catalog_revision", Long.class),
        pointer.updatedAt());
  }

  /**
   * Revalidates an already committed outside-transaction snapshot under exact owner row locks. This
   * grants no new admission authority and never calls a remote owner from SQL.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public CurrentOpenSnapshot lockExactCurrentOpenSnapshot(CurrentOpenSnapshot qualified) {
    Objects.requireNonNull(qualified, "qualified");
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
        || !"read committed"
            .equals(dsl.fetchSingle("SHOW transaction_isolation").get(0, String.class))) {
      throw new IllegalStateException(
          "Exact current OPEN lock requires a joined writable READ COMMITTED owner transaction");
    }
    dsl.connectionResult(connection -> {
      if (connection.getAutoCommit()) {
        throw new IllegalStateException(
            "Exact current OPEN lock requires the DSL connection to join the owner transaction");
      }
      if (connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
        throw new IllegalStateException(
            "Exact current OPEN lock requires READ COMMITTED isolation");
      }
      return null;
    });
    if (!"off"
        .equalsIgnoreCase(
            dsl.fetchSingle("SHOW transaction_read_only").get(0, String.class).trim())) {
      throw new IllegalStateException(
          "Exact current OPEN lock requires a writable owner transaction");
    }
    var expected = qualified.ownerProof();
    CanonicalRealmCatalogSnapshot lockedCatalog =
        catalogRepository.lockCurrentOpenAdmissionTargetForShare(
            expected.targetNamespace(),
            expected.canonicalTenantId(),
            expected.realmId(),
            expected.expectedCatalogRevision());
    CurrentOpenPointer pointer =
        lockCurrentOpenPointer(
            expected.targetNamespace(), expected.canonicalTenantId(), expected.realmId());
    Record row =
        dsl.fetchOne(
            "SELECT * FROM "
                + OPERATION_TABLE
                + " WHERE target_namespace = ? AND initial_admission_request_id = ? FOR SHARE",
            expected.targetNamespace(),
            expected.initialAdmissionRequestId());
    if (row == null)
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Exact committed initial-admission attempt is unavailable under owner lock");
    Attempt attempt = toAttempt(row);
    if (!COMMITTED.equals(attempt.status()))
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Exact initial-admission attempt is no longer committed");
    verifyCommittedReadback(attempt, lockedCatalog, true);
    var proof = toProof(attempt, CanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED);
    var actual = new CurrentOpenSnapshot(proof, snapshotDigestOrReconciliation(pointer, proof));
    if (!pointer.matches(proof) || !actual.equals(qualified)) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Current OPEN target changed after committed qualification");
    }
    return actual;
  }

  /**
   * Fixture binding publication owns this jOOQ transaction. Acquire the realm fence, then the
   * catalog, OPEN pointer, and attempt in fixture-drain order before locking inventory or runtime.
   * This only verifies retained authority; it does not publish or change the OPEN source.
   */
  static void requireFixtureBindingCurrentOpen(
      DSLContext transaction, CanonicalPlayableTarget expected) {
    transaction.connectionResult(connection -> {
      if (connection.getAutoCommit()
          || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
        throw new IllegalStateException(
            "Fixture OPEN binding requires a joined READ COMMITTED transaction");
      }
      return null;
    });
    if (!"off".equals(transaction.fetchSingle("SHOW transaction_read_only").get(0, String.class))) {
      throw new IllegalStateException("Fixture OPEN binding requires a writable transaction");
    }
    var catalog = new GameSessionCanonicalRealmCatalogRepository(transaction);
    var pointers =
        new GameSessionCanonicalAdmissionPointerRepository(
            transaction, catalog, new GameplayAdmissionPointerEventRepository(transaction));
    var owner = new CanonicalInitialAdmissionRepository(transaction, catalog, pointers);
    owner.lockTarget(expected.targetNamespace(), expected.canonicalTenantId(), expected.realmId());
    var lockedCatalog =
        catalog.lockCurrentOpenAdmissionTargetInTransaction(
            expected.targetNamespace(),
            expected.canonicalTenantId(),
            expected.realmId(),
            expected.catalogRevision());
    CurrentOpenPointer pointer =
        owner.lockCurrentOpenPointer(
            expected.targetNamespace(), expected.canonicalTenantId(), expected.realmId());
    Attempt attempt =
        owner.findAttempt(expected.targetNamespace(), expected.initialAdmissionRequestId(), true);
    if (attempt == null
        || !COMMITTED.equals(attempt.status())
        || !attempt.isRunOwnedFixture()
        || !expected.canonicalTenantId().equals(attempt.canonicalTenantId())
        || !expected.realmId().equals(attempt.realmId())
        || expected.catalogRevision() != attempt.expectedCatalogRevision()) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Exact committed fixture initial-admission attempt is unavailable under owner lock");
    }
    owner.verifyCommittedReadback(
        attempt,
        lockedCatalog,
        true,
        () ->
            pointers.readImmutableOriginalClosedOrigin(
                attempt.targetNamespace(), attempt.priorPointerRequestId()));
    var proof = toProof(attempt, CanonicalInitialAdmissionOwnerProof.Outcome.COMMITTED);
    if (!pointer.matches(proof)
        || !expected
            .admissionPointerSnapshotDigest()
            .equals(snapshotDigestOrReconciliation(pointer, proof))) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Fixture binding does not match the exact current OPEN snapshot");
    }
  }

  private CurrentOpenPointer lockCurrentOpenPointer(
      String targetNamespace, UUID canonicalTenantId, UUID realmId) {
    var rows =
        dsl.fetch(
            "SELECT * FROM gameplay_admission_pointer WHERE target_namespace = ? "
                + "AND canonical_tenant_id = ? AND realm_id = ? AND representation_version = 3 "
                + "AND admission_state = 'OPEN' FOR SHARE",
            targetNamespace,
            canonicalTenantId,
            realmId);
    if (rows.size() != 1) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Exact current OPEN pointer is unavailable under owner lock");
    }
    CurrentOpenPointer pointer = CurrentOpenPointer.from(rows.getFirst());
    pointer.requireCanonicalOpen(targetNamespace, canonicalTenantId, realmId);
    return pointer;
  }

  /** Package-private same-package test seam for malformed persisted projection evidence. */
  @SuppressFBWarnings(
      value = "DCN_NULLPOINTER_EXCEPTION",
      justification =
          "Canonical projection validation rejects missing persisted fields with NullPointerException;"
              + " this narrow readback boundary translates that rejection into required reconciliation.")
  static String snapshotDigestOrReconciliation(
      CurrentOpenPointer pointer, CanonicalInitialAdmissionOwnerProof proof) {
    try {
      return pointer.snapshotDigest(proof);
    } catch (IllegalArgumentException | NullPointerException malformed) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Current canonical OPEN snapshot contains malformed persisted projection evidence",
          malformed);
    }
  }

  private CurrentOpenPointer readCurrentOpenPointer(
      String targetNamespace, UUID canonicalTenantId, UUID realmId) {
    List<Record> rows =
        dsl.fetch(
            "SELECT * FROM gameplay_admission_pointer "
                + "WHERE target_namespace = ? AND canonical_tenant_id = ? AND realm_id = ? "
                + "AND representation_version = 3 AND admission_state = 'OPEN'",
            targetNamespace,
            canonicalTenantId,
            realmId);
    if (rows.size() != 1) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Canonical realm must have exactly one current representation-version-3 OPEN pointer");
    }
    return CurrentOpenPointer.from(rows.get(0));
  }

  private static void requireCurrentOpenReadSelector(
      String targetNamespace, UUID canonicalTenantId, UUID realmId) {
    if (targetNamespace == null || !GrpcPeerIdentity.isValidNamespace(targetNamespace)) {
      throw new IllegalArgumentException("targetNamespace is not a canonical owner selector");
    }
    requireNonNil(canonicalTenantId, "canonicalTenantId");
    requireNonNil(realmId, "realmId");
  }

  /** No callable Account owner acquires and settles canonical Human terminal protection. */
  public static CanonicalHumanAdmissionProtectionUnavailableException
      unavailableHumanAdmissionProtection() {
    return new CanonicalHumanAdmissionProtectionUnavailableException(
        "Canonical Human initial admission requires unavailable Account terminal protection");
  }

  public static final class CanonicalHumanAdmissionProtectionUnavailableException
      extends IllegalStateException {
    public CanonicalHumanAdmissionProtectionUnavailableException(String message) {
      super(message);
    }
  }

  private static void requireNonNil(UUID value, String label) {
    Objects.requireNonNull(value, label);
    if (new UUID(0L, 0L).equals(value)) {
      throw new IllegalArgumentException(label + " must be a non-nil UUID");
    }
  }

  private AccountInitialAdmissionProtectionBindingRepository protectionRepository() {
    return new AccountInitialAdmissionProtectionBindingRepository(dsl);
  }

  private CanonicalInitialAdmissionLaunchTarget lockLaunchTarget(
      CanonicalInitialAdmissionRequest request, boolean requireRunning) {
    CanonicalInitialAdmissionLaunchTarget launch =
        new CanonicalGameInstanceLaunchAssociationRepository(dsl, request.targetNamespace())
            .lockForInitialAdmission(
                request.targetNamespace(),
                request.canonicalTenantId(),
                request.realmId(),
                request.canonicalGameInstanceId(),
                requireRunning);
    requireLaunchMatchesRequest(
        request,
        launch,
        "Canonical launch association does not match the exact initial-admission request");
    return launch;
  }

  private CanonicalInitialAdmissionLaunchTarget lockStartingLaunchTarget(
      CanonicalInitialAdmissionRequest request) {
    CanonicalInitialAdmissionLaunchTarget launch =
        new CanonicalGameInstanceLaunchAssociationRepository(dsl, request.targetNamespace())
            .lockStartingForHumanRuntimeCompletion(
                request.targetNamespace(),
                request.canonicalTenantId(),
                request.realmId(),
                request.canonicalGameInstanceId());
    requireLaunchMatchesRequest(
        request,
        launch,
        "Canonical STARTING launch does not match the exact Human completion request");
    return launch;
  }

  private CanonicalInitialAdmissionLaunchTarget lockFixtureStartingLaunch(
      CanonicalInitialAdmissionRequest request) {
    CanonicalInitialAdmissionLaunchTarget launch =
        new CanonicalGameInstanceLaunchAssociationRepository(dsl, request.targetNamespace())
            .lockStartingForFixtureRuntimeCompletion(
                request.targetNamespace(),
                request.canonicalTenantId(),
                request.realmId(),
                request.canonicalGameInstanceId());
    requireLaunchMatchesRequest(
        request,
        launch,
        "Canonical fixture STARTING launch does not match the exact initial-admission request");
    return launch;
  }

  private static String requireFixtureLaunch(CanonicalInitialAdmissionLaunchTarget launch) {
    if (!launch.association().isRunOwnedFixture()) {
      throw new CanonicalInitialAdmissionConflictException(
          "Run-owned fixture admission cannot use a Human launch");
    }
    return launch.association().attestationDigest();
  }

  private static void requireFixtureAttempt(Attempt attempt) {
    if (!attempt.isRunOwnedFixture()) {
      throw new CanonicalInitialAdmissionConflictException(
          "Run-owned fixture admission cannot settle a Human attempt");
    }
  }

  private static void requireHumanAttempt(Attempt attempt) {
    if (attempt.isRunOwnedFixture()) {
      throw new CanonicalInitialAdmissionConflictException(
          "Protected Human admission cannot settle a run-owned fixture attempt");
    }
  }

  /** The exact attached intent whose attestation slot holds this fixture's provenance digest. */
  private void requireAttachedFixtureIntent(
      CanonicalInitialAdmissionRequest request, String provenance) {
    Record intent =
        dsl.fetchOne(
            "SELECT state, hold_identity_bytes, release_attestation_digest, "
                + "original_start_session_tuple FROM game_session_canonical_initial_admission_intent "
                + "WHERE target_namespace = ? AND initial_admission_request_id = ? "
                + "AND request_digest = ? FOR UPDATE",
            request.targetNamespace(),
            request.initialAdmissionRequestId(),
            request.requestDigest());
    if (intent == null
        || !"HOLD_ATTACHED".equals(intent.get("state", String.class))
        || intent.get("original_start_session_tuple", byte[].class) != null
        || !provenance.equals(intent.get("release_attestation_digest", String.class))) {
      throw new CanonicalInitialAdmissionConflictException(
          "Fixture initial admission requires its exact attached fixture intent");
    }
    final net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity
        identity;
    try {
      identity =
          net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity
              .fromStored(intent.get("hold_identity_bytes", byte[].class));
    } catch (RuntimeException malformed) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Fixture intent retains a malformed World hold identity", malformed);
    }
    if (!identity.holdId().equals(request.holdId())
        || !identity.holdFence().equals(request.holdFence())
        || !identity.holdBindingDigest().equals(request.holdBindingDigest())) {
      throw new CanonicalInitialAdmissionConflictException(
          "Fixture initial admission differs from its attached World hold identity");
    }
  }

  private void requireFixtureRuntimeCompletion(
      CanonicalInitialAdmissionRequest request,
      String provenance,
      CanonicalInitialAdmissionLaunchTarget launch) {
    Record completion =
        dsl.fetchOne(
            "SELECT 1 FROM game_session_run_owned_fixture_runtime_completion "
                + "WHERE target_namespace = ? AND initial_admission_request_id = ? "
                + "AND request_digest = ? AND hold_id = ? AND hold_fence = ? "
                + "AND canonical_game_instance_id = ? AND canonical_version_id = ? "
                + "AND game_session_tenant_id = ? AND game_instance_id = ? "
                + "AND completed_running_row_version <= ? AND fixture_provenance_digest = ?",
            request.targetNamespace(),
            request.initialAdmissionRequestId(),
            request.requestDigest(),
            request.holdId(),
            request.holdFence(),
            request.canonicalGameInstanceId(),
            request.canonicalVersionId(),
            launch.association().gameSessionTenantId(),
            launch.gameInstanceId(),
            launch.association().currentRowVersion(),
            provenance);
    if (completion == null) {
      throw new CanonicalInitialAdmissionConflictException(
          "Fixture first OPEN requires its retained exact RUNNING completion");
    }
  }

  /** V1006 terminal framing with the fixture provenance digest in the protection slot. */
  private static String fixtureTerminalProofDigest(Attempt attempt) {
    return AccountInitialAdmissionProtectionBindingRepository.terminalDigest(
        attempt.fixtureProvenanceDigest().getBytes(StandardCharsets.UTF_8),
        attempt.requestDigest(),
        attempt.status(),
        attempt.pointerId(),
        attempt.pointerVersion(),
        attempt.auditEventId(),
        attempt.terminalAt(),
        attempt.abortReason());
  }

  private CanonicalRealmCatalogSnapshot lockCatalog(CanonicalInitialAdmissionRequest request) {
    CanonicalRealmCatalogSnapshot catalog =
        catalogRepository.lockInitialAdmissionTarget(
            request.targetNamespace(),
            request.canonicalTenantId(),
            request.realmId(),
            request.expectedCatalogRevision());
    requireRequestMatchesCatalog(request, catalog);
    return catalog;
  }

  private static void requireRequestMatchesCatalogAndLaunch(
      CanonicalInitialAdmissionRequest request,
      CanonicalRealmCatalogSnapshot catalog,
      CanonicalInitialAdmissionLaunchTarget launch) {
    requireRequestMatchesCatalog(request, catalog);
    requireLaunchMatchesRequest(
        request,
        launch,
        "Canonical catalog and launch do not match the exact initial-admission request");
  }

  private static void requireLaunchMatchesRequest(
      CanonicalInitialAdmissionRequest request,
      CanonicalInitialAdmissionLaunchTarget launch,
      String message) {
    CanonicalGameInstanceLaunchAssociation association = launch.association();
    if (!request.targetNamespace().equals(association.targetNamespace())
        || !request.canonicalTenantId().equals(association.canonicalTenantId())
        || !request.worldSlug().equals(association.worldSlug())
        || !request.realmId().equals(launch.realmId())
        || !request.playableStateNamespaceId().equals(association.playableStateNamespaceId())
        || !request.playableStateScope().equals(association.playableStateScope().name())
        || !request.canonicalGameInstanceId().equals(association.gameInstanceUuid())
        || !request.canonicalVersionId().equals(launch.canonicalVersionId())
        || !association.publicProduction()) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(message);
    }
  }

  private void lockTarget(CanonicalInitialAdmissionRequest request) {
    lockTarget(request.targetNamespace(), request.canonicalTenantId(), request.realmId());
  }

  private void lockTarget(String targetNamespace, UUID canonicalTenantId, UUID realmId) {
    dsl.fetchOne(
        "SELECT pg_advisory_xact_lock(hashtextextended(? || ':' || ? || ':' || ?, 0))",
        targetNamespace,
        canonicalTenantId.toString(),
        realmId.toString());
  }

  // Acquire the catalog row first, matching CLOSED creation's catalog -> pointer-write order.
  private void lockAllAdmissionRepresentationsForNoPrior() {
    dsl.execute(
        "LOCK TABLE gameplay_admission_pointer, gameplay_admission_pointer_event, "
            + "game_session_canonical_closed_admission_pointer_request, "
            + "gameplay_initial_admission_bind_catalog, gameplay_initial_admission_bind_attempt "
            + "IN SHARE ROW EXCLUSIVE MODE");
  }

  private void lockFixtureAdmissionRepresentationsForNoPrior() {
    boolean firstOpenRole =
        Boolean.TRUE.equals(
            dsl.fetchSingle("SELECT current_user = 'game_session_first_open'")
                .get(0, Boolean.class));
    if (firstOpenRole) {
      // The fixture role can acquire the owner locks without writing the legacy tables.
      dsl.execute(
          "SELECT game_session_first_open_fixture.lock_run_owned_first_open_admission_representations()");
      return;
    }
    lockAllAdmissionRepresentationsForNoPrior();
  }

  private Attempt findAttempt(String namespace, String requestId, boolean forUpdate) {
    Record row =
        dsl.fetchOne(
            "SELECT * FROM "
                + OPERATION_TABLE
                + " WHERE target_namespace = ? AND initial_admission_request_id = ?"
                + (forUpdate ? " FOR UPDATE" : ""),
            namespace,
            requestId);
    return row == null ? null : toAttempt(row);
  }

  private Attempt requireAttemptForUpdate(CanonicalInitialAdmissionRequest request) {
    Attempt attempt =
        findAttempt(request.targetNamespace(), request.initialAdmissionRequestId(), true);
    if (attempt == null) {
      throw new CanonicalInitialAdmissionConflictException(
          "Protected initial admission must be reserved before terminal settlement");
    }
    requireSameRequestIdentity(attempt, request);
    return attempt;
  }

  private Attempt findPendingForRealm(CanonicalInitialAdmissionRequest request, boolean forUpdate) {
    Record row =
        dsl.fetchOne(
            "SELECT * FROM "
                + OPERATION_TABLE
                + " WHERE target_namespace = ? AND canonical_tenant_id = ? AND realm_id = ? "
                + "AND status = 'PENDING'"
                + (forUpdate ? " FOR UPDATE" : ""),
            request.targetNamespace(),
            request.canonicalTenantId(),
            request.realmId());
    return row == null ? null : toAttempt(row);
  }

  private void requireSameRequest(
      Attempt attempt,
      CanonicalInitialAdmissionRequest request,
      CanonicalInitialAdmissionLaunchTarget launch) {
    requireSameRequestIdentity(attempt, request);
    if (attempt.runtimeVersionId() != launch.runtimeVersionId()
        || attempt.gameSessionTenantId() != launch.association().gameSessionTenantId()
        || attempt.gameInstanceId() != launch.gameInstanceId()) {
      throw new CanonicalInitialAdmissionConflictException(
          "Initial-admission request identity was reused with a changed launch owner");
    }
  }

  private static void requireSameRequestIdentity(
      Attempt attempt, CanonicalInitialAdmissionRequest request) {
    if (!attempt.asRequest().equals(request)) {
      throw new CanonicalInitialAdmissionConflictException(
          "Initial-admission request identity was reused with changed input or fence");
    }
  }

  private void requireTerminalProtectionReplay(
      Attempt attempt, AccountStartSessionAdmissionProtectionEvidence protection) {
    AccountInitialAdmissionProtectionBindingRepository.RetainedProtection retained =
        protectionRepository()
            .read(attempt.targetNamespace(), attempt.initialAdmissionRequestId())
            .orElseThrow(() ->
                new CanonicalInitialAdmissionConflictException(
                    "Terminal admission has no complete protected association"));
    if (!java.util.Arrays.equals(
        retained.protection().canonicalBytes(), protection.canonicalBytes())) {
      throw new CanonicalInitialAdmissionConflictException(
          "Terminal initial-admission replay changed Account protection bytes or fence");
    }
  }

  private ExpectedClosedEvidence lockExpectedClosedOrigin(
      CanonicalInitialAdmissionRequest request) {
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER) {
      return null;
    }
    ExpectedClosedEvidence evidence =
        pointerRepository.lockExpectedClosedForRealm(
            request.targetNamespace(),
            request.canonicalTenantId(),
            request.realmId(),
            request.expectedPriorPointerVersion(),
            request.expectedCatalogRevision());
    if (!evidence.targetNamespace().equals(request.targetNamespace())
        || !evidence.canonicalTenantId().equals(request.canonicalTenantId())
        || !evidence.realmId().equals(request.realmId())
        || evidence.pointerVersion() != request.expectedPriorPointerVersion()
        || evidence.catalogRevision() != request.expectedCatalogRevision()) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Locked original CLOSED authority does not match the tagged request origin");
    }
    return evidence;
  }

  private void requireOriginStillCurrent(
      CanonicalInitialAdmissionRequest request,
      CanonicalRealmCatalogSnapshot catalog,
      CanonicalInitialAdmissionLaunchTarget launch) {
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER) {
      requireNoPriorPointer(request, catalog, launch);
    } else {
      lockExpectedClosedOrigin(request);
    }
  }

  private void requireNoPriorPointer(
      CanonicalInitialAdmissionRequest request,
      CanonicalRealmCatalogSnapshot catalog,
      CanonicalInitialAdmissionLaunchTarget launch) {
    pointerRepository.requireNoAdmissionPointerRepresentations(
        request.targetNamespace(),
        request.canonicalTenantId(),
        request.realmId(),
        request.worldSlug(),
        catalog.realmSlug(),
        launch.association().gameSessionTenantId(),
        launch.gameInstanceId());
  }

  private void terminalizeIntent(CanonicalInitialAdmissionRequest request, Instant terminalAt) {
    int updated =
        dsl.execute(
            "UPDATE game_session_canonical_initial_admission_intent "
                + "SET state = 'TERMINAL', updated_at = CAST(? AS TIMESTAMPTZ), "
                + "terminal_at = CAST(? AS TIMESTAMPTZ) WHERE target_namespace = ? "
                + "AND initial_admission_request_id = ? AND request_digest = ? "
                + "AND state = 'HOLD_ATTACHED' AND hold_identity_bytes IS NOT NULL",
            utc(terminalAt),
            utc(terminalAt),
            request.targetNamespace(),
            request.initialAdmissionRequestId(),
            request.requestDigest());
    if (updated != 1) {
      throw new CanonicalInitialAdmissionConflictException(
          "Exact attached initial-admission intent changed before terminal settlement");
    }
  }

  private long writeOpenPointer(
      CanonicalInitialAdmissionRequest request,
      CanonicalRealmCatalogSnapshot catalog,
      CanonicalInitialAdmissionLaunchTarget launch,
      long pointerVersion,
      Instant updatedAt) {
    CanonicalGameInstanceLaunchAssociation association = launch.association();
    Record pointer;
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.NO_PRIOR_POINTER) {
      pointer =
          dsl.fetchOne(
              "INSERT INTO gameplay_admission_pointer (world_slug, realm_slug, world_display_name, "
                  + "realm_display_name, tenant_id, game_instance_id, pointer_version, visible, "
                  + "requires_character_selection, state_scope, character_creation_policy, "
                  + "last_updated_by, last_update_reason, created_at, updated_at, "
                  + "public_production_realm, catalog_revision, realm_id, "
                  + "playable_state_namespace_id, representation_version, target_namespace, "
                  + "canonical_tenant_id, admission_state, canonical_game_instance_id, "
                  + "canonical_version_id, runtime_version_id, initial_admission_request_id, "
                  + "initial_admission_request_digest, initial_admission_origin_kind, "
                  + "initial_admission_prior_pointer_version, initial_admission_active_epoch, "
                  + "initial_admission_hold_id, initial_admission_hold_fence, "
                  + "initial_admission_hold_binding_digest) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, "
                  + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 3, ?, ?, 'OPEN', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                  + "RETURNING id",
              catalog.worldSlug(),
              catalog.realmSlug(),
              catalog.sourceIntakeReceipt().source().worldDisplayName(),
              catalog.realmDisplayName(),
              association.gameSessionTenantId(),
              launch.gameInstanceId(),
              pointerVersion,
              catalog.visible(),
              catalog.stateScope(),
              catalog.characterCreationPolicy(),
              AUDIT_ACTOR,
              AUDIT_REASON,
              toLocalDateTime(updatedAt),
              toLocalDateTime(updatedAt),
              catalog.publicProduction(),
              catalog.catalogRevision(),
              catalog.realmId(),
              catalog.playableStateNamespaceId(),
              request.targetNamespace(),
              request.canonicalTenantId(),
              request.canonicalGameInstanceId(),
              request.canonicalVersionId(),
              launch.runtimeVersionId(),
              request.initialAdmissionRequestId(),
              request.requestDigest(),
              request.originKind().name(),
              request.expectedPriorPointerVersion(),
              request.activeLifecycleEpoch(),
              request.holdId(),
              request.holdFence(),
              request.holdBindingDigest());
    } else {
      pointer =
          dsl.fetchOne(
              "UPDATE gameplay_admission_pointer SET world_slug = ?, realm_slug = ?, "
                  + "world_display_name = ?, realm_display_name = ?, tenant_id = ?, "
                  + "game_instance_id = ?, pointer_version = ?, visible = ?, "
                  + "requires_character_selection = NULL, state_scope = ?, "
                  + "character_creation_policy = ?, last_updated_by = ?, last_update_reason = ?, "
                  + "updated_at = ?, public_production_realm = ?, catalog_revision = ?, "
                  + "playable_state_namespace_id = ?, representation_version = 3, "
                  + "admission_state = 'OPEN', canonical_game_instance_id = ?, "
                  + "canonical_version_id = ?, runtime_version_id = ?, "
                  + "initial_admission_request_id = ?, initial_admission_request_digest = ?, "
                  + "initial_admission_origin_kind = ?, initial_admission_prior_pointer_version = ?, "
                  + "initial_admission_active_epoch = ?, initial_admission_hold_id = ?, "
                  + "initial_admission_hold_fence = ?, initial_admission_hold_binding_digest = ? "
                  + "WHERE representation_version = 2 AND target_namespace = ? "
                  + "AND canonical_tenant_id = ? AND realm_id = ? AND admission_state = 'CLOSED' "
                  + "AND pointer_version = ? AND catalog_revision = ? RETURNING id",
              catalog.worldSlug(),
              catalog.realmSlug(),
              catalog.sourceIntakeReceipt().source().worldDisplayName(),
              catalog.realmDisplayName(),
              association.gameSessionTenantId(),
              launch.gameInstanceId(),
              pointerVersion,
              catalog.visible(),
              catalog.stateScope(),
              catalog.characterCreationPolicy(),
              AUDIT_ACTOR,
              AUDIT_REASON,
              toLocalDateTime(updatedAt),
              catalog.publicProduction(),
              catalog.catalogRevision(),
              catalog.playableStateNamespaceId(),
              request.canonicalGameInstanceId(),
              request.canonicalVersionId(),
              launch.runtimeVersionId(),
              request.initialAdmissionRequestId(),
              request.requestDigest(),
              request.originKind().name(),
              request.expectedPriorPointerVersion(),
              request.activeLifecycleEpoch(),
              request.holdId(),
              request.holdFence(),
              request.holdBindingDigest(),
              request.targetNamespace(),
              request.canonicalTenantId(),
              request.realmId(),
              request.expectedPriorPointerVersion(),
              request.expectedCatalogRevision());
    }
    if (pointer == null || pointer.get("id", Long.class) == null) {
      throw new CanonicalInitialAdmissionConflictException(
          "Canonical initial OPEN pointer write returned no exact owner row");
    }
    return pointer.get("id", Long.class);
  }

  private Instant databaseTimestamp() {
    return dsl.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant();
  }

  private Instant nextTerminalTimestamp(
      CanonicalInitialAdmissionRequest request, Instant previous) {
    // Keep the attached intent locked until its terminal uses this same microsecond timestamp.
    // GREATEST ignores a missing intent; terminalizeIntent still enforces exact attached ownership.
    return dsl.fetchSingle(
            "SELECT GREATEST(clock_timestamp(), CAST(? AS TIMESTAMPTZ) + INTERVAL '1 microsecond', "
                + "(SELECT updated_at + INTERVAL '1 microsecond' "
                + "FROM game_session_canonical_initial_admission_intent "
                + "WHERE target_namespace = ? AND initial_admission_request_id = ? FOR UPDATE))",
            utc(previous),
            request.targetNamespace(),
            request.initialAdmissionRequestId())
        .get(0, OffsetDateTime.class)
        .toInstant();
  }

  private static OffsetDateTime utc(Instant value) {
    return OffsetDateTime.ofInstant(value, ZoneOffset.UTC);
  }

  private void requireWritableReadCommittedOwnerTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException(
          "Canonical initial-admission owner mutation requires a writable transaction");
    }
    dsl.connectionResult(connection -> {
      if (connection.getAutoCommit()
          || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
        throw new IllegalStateException(
            "Canonical initial-admission owner mutation requires READ COMMITTED isolation");
      }
      return null;
    });
    Record isolation =
        dsl.fetchOne(
            "SELECT current_setting('transaction_isolation') AS isolation, "
                + "current_setting('transaction_read_only') AS read_only");
    if (isolation == null
        || !"read committed".equals(isolation.get("isolation", String.class))
        || !"off".equals(isolation.get("read_only", String.class))) {
      throw new IllegalStateException(
          "Canonical initial-admission owner mutation requires writable READ COMMITTED isolation");
    }
  }

  private void verifyCommittedReadback(Attempt attempt) {
    verifyCommittedReadback(attempt, readExactCatalog(attempt.asRequest()), false);
  }

  private void verifyCommittedReadback(
      Attempt attempt, CanonicalRealmCatalogSnapshot catalog, boolean ownerLocked) {
    verifyCommittedReadback(
        attempt, catalog, ownerLocked, () -> readOriginalClosedOrigin(attempt, ownerLocked));
  }

  private void verifyCommittedReadback(
      Attempt attempt,
      CanonicalRealmCatalogSnapshot catalog,
      boolean ownerLocked,
      Supplier<Optional<CanonicalClosedAdmissionPointerSnapshot>> originalClosedOrigin) {
    CanonicalInitialAdmissionRequest request = attempt.asRequest();
    requireRequestMatchesCatalog(request, catalog);
    String pointerSource = "gameplay_admission_pointer";
    if (!ownerLocked && attempt.fixtureProvenanceDigest() != null) {
      pointerSource =
          """
          (SELECT live_pointer.* FROM gameplay_admission_pointer live_pointer
           WHERE live_pointer.representation_version=3
           UNION ALL
           SELECT original.* FROM gameplay_admission_pointer closed
           JOIN game_session_run_owned_fixture_drain drain ON drain.pointer_id=closed.id
           CROSS JOIN LATERAL jsonb_populate_record(
               NULL::gameplay_admission_pointer, drain.original_open_pointer) original
           WHERE closed.representation_version=4 AND closed.admission_state='CLOSED'
               AND original.id=closed.id AND original.target_namespace=closed.target_namespace
               AND original.canonical_tenant_id=closed.canonical_tenant_id AND original.realm_id=closed.realm_id
               AND original.pointer_version+1=closed.pointer_version)
          """;
    }
    Record evidence =
        dsl.fetchOne(
            "SELECT pointer.*, pointer.updated_at AS pointer_updated_at, "
                + "event.id AS committed_audit_event_id, event.occurred_at AS audit_at, "
                + "event.actor_principal AS audit_actor, event.reason AS audit_reason, "
                + "event.target_namespace AS audit_target_namespace, "
                + "event.canonical_tenant_id AS audit_canonical_tenant_id, "
                + "event.world_slug AS audit_world_slug, event.realm_id AS audit_realm_id, "
                + "event.world_display_name AS audit_world_display_name, "
                + "event.realm_slug AS audit_realm_slug, "
                + "event.realm_display_name AS audit_realm_display_name, "
                + "event.playable_state_namespace_id AS audit_playable_state_namespace_id, "
                + "event.state_scope AS audit_state_scope, "
                + "event.visible AS audit_visible, "
                + "event.public_production_realm AS audit_public_production_realm, "
                + "event.character_creation_policy AS audit_character_creation_policy, "
                + "event.requires_character_selection AS audit_requires_character_selection, "
                + "event.canonical_game_instance_id AS audit_canonical_game_instance_id, "
                + "event.initial_admission_request_digest AS audit_request_digest, "
                + "event.initial_admission_request_id AS audit_request_id, "
                + "event.canonical_version_id AS audit_canonical_version_id, "
                + "event.runtime_version_id AS audit_runtime_version_id, "
                + "event.initial_admission_origin_kind AS audit_origin_kind, "
                + "event.initial_admission_prior_pointer_version AS audit_prior_pointer_version, "
                + "event.initial_admission_active_epoch AS audit_active_epoch, "
                + "event.initial_admission_hold_id AS audit_hold_id, "
                + "event.initial_admission_hold_fence AS audit_hold_fence, "
                + "event.initial_admission_hold_binding_digest AS audit_hold_binding_digest, "
                + "event.tenant_id AS audit_game_session_tenant_id, "
                + "event.game_instance_id AS audit_game_instance_id, "
                + "event.pointer_version AS audit_pointer_version, "
                + "event.catalog_revision AS audit_catalog_revision, "
                + "event.control_plane_request_id AS audit_control_plane_request_id, "
                + "event.admission_state AS audit_admission_state "
                + "FROM "
                + pointerSource
                + " pointer JOIN gameplay_admission_pointer_event event "
                + "ON event.id = ? AND event.representation_version = 3 "
                + "AND event.target_namespace = pointer.target_namespace "
                + "AND event.canonical_tenant_id = pointer.canonical_tenant_id "
                + "AND event.realm_id = pointer.realm_id "
                + "AND event.pointer_version = pointer.pointer_version "
                + "AND event.initial_admission_request_id = pointer.initial_admission_request_id "
                + "WHERE pointer.id = ? AND pointer.representation_version = 3",
            attempt.auditEventId(),
            attempt.pointerId());
    if (evidence == null
        || !attempt.targetNamespace().equals(evidence.get("target_namespace", String.class))
        || !attempt.targetNamespace().equals(evidence.get("audit_target_namespace", String.class))
        || !attempt
            .initialAdmissionRequestId()
            .equals(evidence.get("initial_admission_request_id", String.class))
        || !attempt
            .initialAdmissionRequestId()
            .equals(evidence.get("audit_request_id", String.class))
        || !attempt
            .requestDigest()
            .equals(evidence.get("initial_admission_request_digest", String.class))
        || !attempt.requestDigest().equals(evidence.get("audit_request_digest", String.class))
        || !attempt.canonicalTenantId().equals(evidence.get("canonical_tenant_id", UUID.class))
        || !attempt
            .canonicalTenantId()
            .equals(evidence.get("audit_canonical_tenant_id", UUID.class))
        || !attempt.worldSlug().equals(evidence.get("audit_world_slug", String.class))
        || !attempt.realmId().equals(evidence.get("realm_id", UUID.class))
        || !attempt.realmId().equals(evidence.get("audit_realm_id", UUID.class))
        || !catalog
            .sourceIntakeReceipt()
            .source()
            .worldDisplayName()
            .equals(evidence.get("world_display_name", String.class))
        || !catalog
            .sourceIntakeReceipt()
            .source()
            .worldDisplayName()
            .equals(evidence.get("audit_world_display_name", String.class))
        || !catalog.realmSlug().equals(evidence.get("audit_realm_slug", String.class))
        || !catalog.realmDisplayName().equals(evidence.get("realm_display_name", String.class))
        || !catalog
            .realmDisplayName()
            .equals(evidence.get("audit_realm_display_name", String.class))
        || !attempt
            .playableStateNamespaceId()
            .equals(evidence.get("playable_state_namespace_id", UUID.class))
        || !attempt
            .playableStateNamespaceId()
            .equals(evidence.get("audit_playable_state_namespace_id", UUID.class))
        || !attempt.playableStateScope().equals(evidence.get("state_scope", String.class))
        || !attempt.playableStateScope().equals(evidence.get("audit_state_scope", String.class))
        || !Boolean.valueOf(catalog.visible()).equals(evidence.get("visible", Boolean.class))
        || !Boolean.valueOf(catalog.visible()).equals(evidence.get("audit_visible", Boolean.class))
        || !Boolean.valueOf(catalog.publicProduction())
            .equals(evidence.get("public_production_realm", Boolean.class))
        || !Boolean.valueOf(catalog.publicProduction())
            .equals(evidence.get("audit_public_production_realm", Boolean.class))
        || !catalog
            .characterCreationPolicy()
            .equals(evidence.get("character_creation_policy", String.class))
        || !catalog
            .characterCreationPolicy()
            .equals(evidence.get("audit_character_creation_policy", String.class))
        || evidence.get("requires_character_selection", Boolean.class) != null
        || evidence.get("audit_requires_character_selection", Boolean.class) != null
        || !attempt
            .canonicalGameInstanceId()
            .equals(evidence.get("canonical_game_instance_id", UUID.class))
        || !attempt
            .canonicalGameInstanceId()
            .equals(evidence.get("audit_canonical_game_instance_id", UUID.class))
        || !attempt.canonicalVersionId().equals(evidence.get("canonical_version_id", UUID.class))
        || attempt.runtimeVersionId() != evidence.get("runtime_version_id", Long.class)
        || !attempt
            .canonicalVersionId()
            .equals(evidence.get("audit_canonical_version_id", UUID.class))
        || attempt.runtimeVersionId() != evidence.get("audit_runtime_version_id", Long.class)
        || attempt.gameSessionTenantId() != evidence.get("tenant_id", Long.class)
        || attempt.gameSessionTenantId() != evidence.get("audit_game_session_tenant_id", Long.class)
        || attempt.gameInstanceId() != evidence.get("game_instance_id", Long.class)
        || attempt.gameInstanceId() != evidence.get("audit_game_instance_id", Long.class)
        || !pointerVersionMatches(
            attempt.pointerVersion(), evidence.get("pointer_version", Long.class))
        || !pointerVersionMatches(
            attempt.pointerVersion(), evidence.get("audit_pointer_version", Long.class))
        || attempt.expectedCatalogRevision() != evidence.get("catalog_revision", Long.class)
        || attempt.expectedCatalogRevision() != evidence.get("audit_catalog_revision", Long.class)
        || !"OPEN".equals(evidence.get("admission_state", String.class))
        || !"OPEN".equals(evidence.get("audit_admission_state", String.class))
        || attempt.originKind()
            != CanonicalInitialAdmissionRequest.OriginKind.valueOf(
                evidence.get("initial_admission_origin_kind", String.class))
        || attempt.originKind()
            != CanonicalInitialAdmissionRequest.OriginKind.valueOf(
                evidence.get("audit_origin_kind", String.class))
        || !Objects.equals(
            attempt.expectedPriorPointerVersion(),
            evidence.get("initial_admission_prior_pointer_version", Long.class))
        || !Objects.equals(
            attempt.expectedPriorPointerVersion(),
            evidence.get("audit_prior_pointer_version", Long.class))
        || attempt.activeLifecycleEpoch()
            != evidence.get("initial_admission_active_epoch", Long.class)
        || attempt.activeLifecycleEpoch() != evidence.get("audit_active_epoch", Long.class)
        || !attempt.holdId().equals(evidence.get("initial_admission_hold_id", UUID.class))
        || !attempt.holdId().equals(evidence.get("audit_hold_id", UUID.class))
        || !attempt.holdFence().equals(evidence.get("initial_admission_hold_fence", UUID.class))
        || !attempt.holdFence().equals(evidence.get("audit_hold_fence", UUID.class))
        || !attempt
            .holdBindingDigest()
            .equals(evidence.get("initial_admission_hold_binding_digest", String.class))
        || !AUDIT_ACTOR.equals(evidence.get("audit_actor", String.class))
        || !AUDIT_REASON.equals(evidence.get("audit_reason", String.class))
        || !attempt
            .holdBindingDigest()
            .equals(evidence.get("audit_hold_binding_digest", String.class))
        || !attempt
            .initialAdmissionRequestId()
            .equals(evidence.get("audit_control_plane_request_id", String.class))
        || !attempt
            .terminalAt()
            .equals(toInstant(evidence.get("pointer_updated_at", java.time.LocalDateTime.class)))
        || !attempt
            .terminalAt()
            .equals(toInstant(evidence.get("audit_at", java.time.LocalDateTime.class)))
        || !catalog.worldSlug().equals(evidence.get("world_slug", String.class))
        || !catalog.realmSlug().equals(evidence.get("realm_slug", String.class))
        || !catalog
            .playableStateNamespaceId()
            .equals(evidence.get("playable_state_namespace_id", UUID.class))) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Committed initial-admission pointer, audit, request and catalog readback disagree");
    }
    if (request.originKind() == CanonicalInitialAdmissionRequest.OriginKind.EXPECT_CLOSED) {
      verifyOriginalClosedOrigin(attempt, originalClosedOrigin);
    }
    String expectedProof =
        protectedTerminalProofDigest(attempt)
            .orElseGet(() ->
                commitProofDigest(
                    attempt,
                    attempt.pointerVersion(),
                    attempt.auditEventId(),
                    attempt.terminalAt(),
                    attempt.priorPointerRequestId(),
                    attempt.priorPointerRequestDigest(),
                    attempt.priorPointerAuditEventId()));
    if (!expectedProof.equals(attempt.commitProofDigest())) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Committed initial-admission proof digest does not match the durable result");
    }
  }

  private void verifyAbortReadback(Attempt attempt) {
    readExactCatalog(attempt.asRequest());
    if (attempt.pointerId() != null
        || attempt.pointerVersion() != null
        || attempt.auditEventId() != null
        || attempt.abortProofDigest() == null
        || attempt.commitProofDigest() != null) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Durable ABORTED attempt contains contradictory pointer evidence");
    }
    if (hasAttemptPointerEvidence(attempt)) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "ABORTED initial-admission request unexpectedly has pointer or audit evidence");
    }
    if (attempt.originKind() == CanonicalInitialAdmissionRequest.OriginKind.EXPECT_CLOSED) {
      // The ABORTED terminal result is historical. A later distinct request may legitimately open
      // this route; retain and verify the original CLOSED request/event without mistaking the later
      // OPEN row for the terminal result of this aborted request.
      verifyOriginalClosedOrigin(attempt);
    }
    String expectedProof =
        protectedTerminalProofDigest(attempt)
            .orElseGet(() ->
                abortProofDigest(
                    attempt,
                    attempt.abortReason(),
                    attempt.terminalAt(),
                    attempt.priorPointerRequestId(),
                    attempt.priorPointerRequestDigest(),
                    attempt.priorPointerAuditEventId()));
    if (!expectedProof.equals(attempt.abortProofDigest())) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Durable ABORTED proof digest does not match the fenced result");
    }
  }

  private Optional<String> protectedTerminalProofDigest(Attempt attempt) {
    if (attempt.isRunOwnedFixture()) {
      return Optional.of(fixtureTerminalProofDigest(attempt));
    }
    try {
      return new AccountInitialAdmissionProtectionBindingRepository(dsl)
          .read(attempt.targetNamespace(), attempt.initialAdmissionRequestId())
          .map(
              AccountInitialAdmissionProtectionBindingRepository.RetainedProtection
                  ::terminalProofDigest);
    } catch (IllegalArgumentException | IllegalStateException invalidProtectedAssociation) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Protection-bound terminal association is incomplete or inconsistent",
          invalidProtectedAssociation);
    }
  }

  private void verifyOriginalClosedOrigin(Attempt attempt) {
    verifyOriginalClosedOrigin(attempt, () -> readOriginalClosedOrigin(attempt, false));
  }

  private Optional<CanonicalClosedAdmissionPointerSnapshot> readOriginalClosedOrigin(
      Attempt attempt, boolean ownerLocked) {
    return ownerLocked
        ? pointerRepository.lockOriginalClosedOrigin(
            attempt.targetNamespace(), attempt.priorPointerRequestId())
        : pointerRepository.readOriginalClosedOrigin(
            attempt.targetNamespace(), attempt.priorPointerRequestId());
  }

  private void verifyOriginalClosedOrigin(
      Attempt attempt,
      Supplier<Optional<CanonicalClosedAdmissionPointerSnapshot>> originalClosedOrigin) {
    if (attempt.priorPointerRequestId() == null
        || attempt.priorPointerRequestDigest() == null
        || attempt.priorPointerAuditEventId() == null
        || !Long.valueOf(1L).equals(attempt.expectedPriorPointerVersion())) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "EXPECT_CLOSED terminal result has no exact original CLOSED origin identity");
    }
    CanonicalClosedAdmissionPointerSnapshot origin =
        originalClosedOrigin
            .get()
            .orElseThrow(() ->
                new CanonicalInitialAdmissionReconciliationRequiredException(
                    "Immutable original CLOSED request/event evidence is unavailable"));
    if (!origin.canonicalTenantId().equals(attempt.canonicalTenantId())
        || !origin.realmId().equals(attempt.realmId())
        || !origin.requestDigest().equals(attempt.priorPointerRequestDigest())
        || origin.auditEventId() != attempt.priorPointerAuditEventId()
        || origin.pointerVersion() != attempt.expectedPriorPointerVersion()
        || origin.catalogRevision() != attempt.expectedCatalogRevision()) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Original CLOSED request/event proof changed or no longer matches the attempt");
    }
  }

  static boolean pointerVersionMatches(Long attemptVersion, Long storedVersion) {
    return Objects.equals(attemptVersion, storedVersion);
  }

  private boolean hasAttemptPointerEvidence(Attempt attempt) {
    Record exists =
        dsl.fetchOne(
            "SELECT EXISTS ("
                + "SELECT 1 FROM gameplay_admission_pointer WHERE representation_version = 3 "
                + "AND target_namespace = ? AND initial_admission_request_id = ? "
                + "UNION ALL SELECT 1 FROM gameplay_admission_pointer_event "
                + "WHERE representation_version = 3 AND target_namespace = ? "
                + "AND initial_admission_request_id = ?) AS represented",
            attempt.targetNamespace(),
            attempt.initialAdmissionRequestId(),
            attempt.targetNamespace(),
            attempt.initialAdmissionRequestId());
    return exists == null || !Boolean.FALSE.equals(exists.get("represented", Boolean.class));
  }

  private CanonicalRealmCatalogSnapshot readExactCatalog(CanonicalInitialAdmissionRequest request) {
    CanonicalRealmCatalogSnapshot catalog =
        catalogRepository
            .readByRealm(request.targetNamespace(), request.canonicalTenantId(), request.realmId())
            .orElseThrow(() ->
                new CanonicalInitialAdmissionReconciliationRequiredException(
                    "Exact canonical realm catalog is unavailable for owner readback"));
    requireRequestMatchesCatalog(request, catalog);
    return catalog;
  }

  private static void requireRequestMatchesCatalog(
      CanonicalInitialAdmissionRequest request, CanonicalRealmCatalogSnapshot catalog) {
    if (!request.targetNamespace().equals(catalog.targetNamespace())
        || !request.canonicalTenantId().equals(catalog.tenantId())
        || !request.worldSlug().equals(catalog.worldSlug())
        || !request.realmId().equals(catalog.realmId())
        || !request.playableStateNamespaceId().equals(catalog.playableStateNamespaceId())
        || !request.playableStateScope().equals(catalog.stateScope())
        || request.expectedCatalogRevision() != catalog.catalogRevision()
        || !catalog.visible()
        || !catalog.publicProduction()) {
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Canonical realm catalog does not match the exact initial-admission request");
    }
  }

  private Record findAttemptRecord(String targetNamespace, String requestId) {
    if (targetNamespace == null || requestId == null || requestId.isBlank()) {
      throw new IllegalArgumentException("Initial-admission read selector is incomplete");
    }
    return dsl.fetchOne(
        "SELECT * FROM "
            + OPERATION_TABLE
            + " WHERE target_namespace = ? AND initial_admission_request_id = ?",
        targetNamespace,
        requestId);
  }

  private static Attempt toAttempt(Record row) {
    return new Attempt(
        row.get("target_namespace", String.class),
        row.get("initial_admission_request_id", String.class),
        row.get("request_digest", String.class),
        row.get("canonical_tenant_id", UUID.class),
        row.get("world_slug", String.class),
        row.get("realm_id", UUID.class),
        row.get("playable_state_namespace_id", UUID.class),
        row.get("playable_state_scope", String.class),
        row.get("canonical_game_instance_id", UUID.class),
        row.get("canonical_version_id", UUID.class),
        row.get("game_session_tenant_id", Long.class),
        row.get("game_instance_id", Long.class),
        row.get("runtime_version_id", Long.class),
        row.get("hold_binding_digest", String.class),
        row.get("expected_catalog_revision", Long.class),
        CanonicalInitialAdmissionRequest.OriginKind.valueOf(row.get("origin_kind", String.class)),
        row.get("expected_prior_pointer_version", Long.class),
        row.get("active_lifecycle_epoch", Long.class),
        row.get("hold_id", UUID.class),
        row.get("hold_fence", UUID.class),
        row.get("status", String.class),
        row.get("pointer_id", Long.class),
        row.get("pointer_version", Long.class),
        row.get("audit_event_id", Long.class),
        row.get("prior_pointer_request_id", UUID.class),
        row.get("prior_pointer_request_digest", String.class),
        row.get("prior_pointer_audit_event_id", Long.class),
        row.get("commit_proof_digest", String.class),
        row.get("abort_proof_digest", String.class),
        row.get("abort_reason", String.class),
        row.get("created_at", OffsetDateTime.class).toInstant(),
        row.get("updated_at", OffsetDateTime.class).toInstant(),
        row.get("terminal_at", OffsetDateTime.class) == null
            ? null
            : row.get("terminal_at", OffsetDateTime.class).toInstant(),
        row.field("fixture_provenance_digest") == null
            ? null
            : row.get("fixture_provenance_digest", String.class));
  }

  private static CanonicalInitialAdmissionOwnerProof toProof(
      Attempt attempt, CanonicalInitialAdmissionOwnerProof.Outcome outcome) {
    return new CanonicalInitialAdmissionOwnerProof(
        outcome,
        attempt.initialAdmissionRequestId(),
        attempt.requestDigest(),
        attempt.targetNamespace(),
        attempt.canonicalTenantId(),
        attempt.worldSlug(),
        attempt.realmId(),
        attempt.playableStateNamespaceId(),
        attempt.playableStateScope(),
        attempt.canonicalGameInstanceId(),
        attempt.canonicalVersionId(),
        attempt.activeLifecycleEpoch(),
        attempt.expectedCatalogRevision(),
        attempt.originKind(),
        attempt.expectedPriorPointerVersion(),
        attempt.holdId(),
        attempt.holdFence(),
        attempt.holdBindingDigest(),
        attempt.pointerVersion(),
        attempt.auditEventId(),
        COMMITTED.equals(attempt.status())
            ? attempt.commitProofDigest()
            : ABORTED.equals(attempt.status()) ? attempt.abortProofDigest() : null,
        ABORTED.equals(attempt.status()),
        attempt.terminalAt());
  }

  private static String commitProofDigest(
      Attempt attempt,
      long pointerVersion,
      long auditEventId,
      Instant terminalAt,
      UUID priorRequestId,
      String priorRequestDigest,
      Long priorAuditEventId) {
    return digest(
        List.of(
            COMMIT_PROOF_DOMAIN,
            attempt.requestDigest(),
            attempt.initialAdmissionRequestId(),
            attempt.targetNamespace(),
            attempt.canonicalTenantId().toString(),
            attempt.worldSlug(),
            attempt.realmId().toString(),
            attempt.playableStateNamespaceId().toString(),
            attempt.playableStateScope(),
            attempt.canonicalGameInstanceId().toString(),
            attempt.canonicalVersionId().toString(),
            Long.toString(attempt.runtimeVersionId()),
            Long.toString(attempt.activeLifecycleEpoch()),
            Long.toString(attempt.expectedCatalogRevision()),
            attempt.originKind().name(),
            attempt.expectedPriorPointerVersion() == null
                ? ""
                : attempt.expectedPriorPointerVersion().toString(),
            attempt.holdId().toString(),
            attempt.holdFence().toString(),
            attempt.holdBindingDigest(),
            Long.toString(pointerVersion),
            Long.toString(auditEventId),
            priorRequestId == null ? "" : priorRequestId.toString(),
            priorRequestDigest == null ? "" : priorRequestDigest,
            priorAuditEventId == null ? "" : priorAuditEventId.toString(),
            terminalAt.toString()));
  }

  private static String abortProofDigest(
      Attempt attempt,
      String reason,
      Instant terminalAt,
      UUID priorRequestId,
      String priorRequestDigest,
      Long priorAuditEventId) {
    return digest(
        List.of(
            ABORT_PROOF_DOMAIN,
            attempt.requestDigest(),
            attempt.initialAdmissionRequestId(),
            attempt.targetNamespace(),
            attempt.canonicalTenantId().toString(),
            attempt.worldSlug(),
            attempt.realmId().toString(),
            attempt.playableStateNamespaceId().toString(),
            attempt.playableStateScope(),
            attempt.canonicalGameInstanceId().toString(),
            attempt.canonicalVersionId().toString(),
            Long.toString(attempt.runtimeVersionId()),
            Long.toString(attempt.activeLifecycleEpoch()),
            Long.toString(attempt.expectedCatalogRevision()),
            attempt.originKind().name(),
            attempt.expectedPriorPointerVersion() == null
                ? ""
                : attempt.expectedPriorPointerVersion().toString(),
            attempt.holdId().toString(),
            attempt.holdFence().toString(),
            attempt.holdBindingDigest(),
            reason,
            priorRequestId == null ? "" : priorRequestId.toString(),
            priorRequestDigest == null ? "" : priorRequestDigest,
            priorAuditEventId == null ? "" : priorAuditEventId.toString(),
            terminalAt.toString()));
  }

  private static String digest(List<String> fields) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      for (String field : fields) {
        byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
      }
      return "sha256:" + HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  private static void requireOutsideTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Canonical initial-admission owner proof requires a committed readback");
    }
  }

  private static void requireText(String value, String label, int maxLength) {
    Objects.requireNonNull(value, label);
    if (value.isBlank() || value.length() > maxLength) {
      throw new IllegalArgumentException(label + " must contain 1.." + maxLength + " characters");
    }
  }

  /**
   * Full persisted pointer-row identity used to detect any before/after read drift.
   *
   * <p>Package-private test seam keeps projection validation directly testable without reflection.
   */
  record CurrentOpenPointer(Map<String, Object> fields) {
    CurrentOpenPointer {
      fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    private static CurrentOpenPointer from(Record row) {
      return new CurrentOpenPointer(row.intoMap());
    }

    private String initialAdmissionRequestId() {
      return value("initial_admission_request_id", String.class);
    }

    private void requireCanonicalOpen(
        String targetNamespace, UUID canonicalTenantId, UUID realmId) {
      if (!Integer.valueOf(3).equals(value("representation_version", Integer.class))
          || !"OPEN".equals(value("admission_state", String.class))
          || !targetNamespace.equals(value("target_namespace", String.class))
          || !canonicalTenantId.equals(value("canonical_tenant_id", UUID.class))
          || !realmId.equals(value("realm_id", UUID.class))
          || !Boolean.TRUE.equals(value("visible", Boolean.class))
          || !Boolean.TRUE.equals(value("public_production_realm", Boolean.class))
          || value("requires_character_selection", Boolean.class) != null
          || !"SHARED".equals(value("state_scope", String.class))
          || !AUDIT_ACTOR.equals(value("last_updated_by", String.class))
          || !AUDIT_REASON.equals(value("last_update_reason", String.class))
          || value("prepared_version_upgrade_id", String.class) != null
          || !text(value("character_creation_policy", String.class))
          || !positive(value("id", Long.class))
          || !positive(value("pointer_version", Long.class))
          || !positive(value("catalog_revision", Long.class))
          || !positive(value("tenant_id", Long.class))
          || !positive(value("game_instance_id", Long.class))
          || !positive(value("runtime_version_id", Long.class))
          || !positive(value("initial_admission_active_epoch", Long.class))
          || !nonNil(value("playable_state_namespace_id", UUID.class))
          || !nonNil(value("canonical_game_instance_id", UUID.class))
          || !nonNil(value("canonical_version_id", UUID.class))
          || !nonNil(value("initial_admission_hold_id", UUID.class))
          || !nonNil(value("initial_admission_hold_fence", UUID.class))
          || !text(value("world_slug", String.class))
          || !text(value("realm_slug", String.class))
          || !text(value("initial_admission_request_id", String.class))
          || !matchesDigest(value("initial_admission_request_digest", String.class))
          || !text(value("initial_admission_origin_kind", String.class))
          || !matchesProofDigest(value("initial_admission_hold_binding_digest", String.class))) {
        throw new CanonicalInitialAdmissionReconciliationRequiredException(
            "Current realm pointer is not a complete canonical OPEN representation");
      }
    }

    private boolean matches(CanonicalInitialAdmissionOwnerProof proof) {
      return proof.provesCommit()
          && proof.targetNamespace().equals(value("target_namespace", String.class))
          && proof.canonicalTenantId().equals(value("canonical_tenant_id", UUID.class))
          && proof.worldSlug().equals(value("world_slug", String.class))
          && proof.realmId().equals(value("realm_id", UUID.class))
          && proof
              .playableStateNamespaceId()
              .equals(value("playable_state_namespace_id", UUID.class))
          && proof.playableStateScope().equals(value("state_scope", String.class))
          && proof.canonicalGameInstanceId().equals(value("canonical_game_instance_id", UUID.class))
          && proof.canonicalVersionId().equals(value("canonical_version_id", UUID.class))
          && proof.expectedCatalogRevision() == value("catalog_revision", Long.class)
          && proof.committedPointerVersion().equals(value("pointer_version", Long.class))
          && proof
              .initialAdmissionRequestId()
              .equals(value("initial_admission_request_id", String.class))
          && proof.requestDigest().equals(value("initial_admission_request_digest", String.class))
          && proof.originKind().name().equals(value("initial_admission_origin_kind", String.class))
          && Objects.equals(
              proof.expectedPriorPointerVersion(),
              value("initial_admission_prior_pointer_version", Long.class))
          && proof.activeLifecycleEpoch() == value("initial_admission_active_epoch", Long.class)
          && proof.holdId().equals(value("initial_admission_hold_id", UUID.class))
          && proof.holdFence().equals(value("initial_admission_hold_fence", UUID.class))
          && proof
              .holdBindingDigest()
              .equals(value("initial_admission_hold_binding_digest", String.class))
          && proof.auditEventId() != null
          && proof.auditEventId() > 0L;
    }

    private String snapshotDigest(CanonicalInitialAdmissionOwnerProof proof) {
      return CanonicalCurrentOpenPointerSnapshotDigest.digest(
          new CanonicalCurrentOpenPointerSnapshotDigest.Projection(
              value("representation_version", Integer.class),
              value("target_namespace", String.class),
              value("canonical_tenant_id", UUID.class),
              value("world_slug", String.class),
              value("world_display_name", String.class),
              value("realm_id", UUID.class),
              value("realm_slug", String.class),
              value("realm_display_name", String.class),
              value("playable_state_namespace_id", UUID.class),
              value("state_scope", String.class),
              value("catalog_revision", Long.class),
              value("pointer_version", Long.class),
              value("admission_state", String.class),
              value("visible", Boolean.class),
              value("public_production_realm", Boolean.class),
              value("requires_character_selection", Boolean.class),
              value("character_creation_policy", String.class),
              value("canonical_game_instance_id", UUID.class),
              value("canonical_version_id", UUID.class),
              value("initial_admission_request_id", String.class),
              value("initial_admission_request_digest", String.class),
              CanonicalInitialAdmissionRequest.OriginKind.valueOf(
                  value("initial_admission_origin_kind", String.class)),
              value("initial_admission_prior_pointer_version", Long.class),
              value("initial_admission_active_epoch", Long.class),
              value("initial_admission_hold_id", UUID.class),
              value("initial_admission_hold_fence", UUID.class),
              value("initial_admission_hold_binding_digest", String.class),
              value("last_updated_by", String.class),
              value("last_update_reason", String.class),
              value("prepared_version_upgrade_id", String.class),
              proof.proofDigest(),
              proof.auditEventId(),
              proof.terminalAt()));
    }

    private Instant updatedAt() {
      Object value = fields.get("updated_at");
      // This owner column is TIMESTAMP WITHOUT TIME ZONE. Plain JDBC SQL returns Timestamp;
      // generated jOOQ projections may expose LocalDateTime. Both retain the same UTC wall time.
      if (value instanceof java.sql.Timestamp timestamp)
        return toInstant(timestamp.toLocalDateTime());
      if (value instanceof java.time.LocalDateTime timestamp) return toInstant(timestamp);
      throw new CanonicalInitialAdmissionReconciliationRequiredException(
          "Current realm pointer updated_at is not an owning SQL timestamp: "
              + (value == null ? "null" : value.getClass().getName()));
    }

    private <T> T value(String key, Class<T> type) {
      Object value = fields.get(key);
      if (value == null) {
        return null;
      }
      if (!type.isInstance(value)) {
        throw new CanonicalInitialAdmissionReconciliationRequiredException(
            "Current realm pointer contains an invalid persisted field type: " + key);
      }
      return type.cast(value);
    }

    private static boolean positive(Long value) {
      return value != null && value > 0L;
    }

    private static boolean nonNil(UUID value) {
      return value != null && !new UUID(0L, 0L).equals(value);
    }

    private static boolean text(String value) {
      return value != null && !value.isBlank() && value.equals(value.trim());
    }

    private static boolean matchesDigest(String value) {
      return value != null && value.matches("[0-9a-f]{64}");
    }

    private static boolean matchesProofDigest(String value) {
      return value != null && value.matches("sha256:[0-9a-f]{64}");
    }
  }

  private record Attempt(
      String targetNamespace,
      String initialAdmissionRequestId,
      String requestDigest,
      UUID canonicalTenantId,
      String worldSlug,
      UUID realmId,
      UUID playableStateNamespaceId,
      String playableStateScope,
      UUID canonicalGameInstanceId,
      UUID canonicalVersionId,
      long gameSessionTenantId,
      long gameInstanceId,
      long runtimeVersionId,
      String holdBindingDigest,
      long expectedCatalogRevision,
      CanonicalInitialAdmissionRequest.OriginKind originKind,
      Long expectedPriorPointerVersion,
      long activeLifecycleEpoch,
      UUID holdId,
      UUID holdFence,
      String status,
      Long pointerId,
      Long pointerVersion,
      Long auditEventId,
      UUID priorPointerRequestId,
      String priorPointerRequestDigest,
      Long priorPointerAuditEventId,
      String commitProofDigest,
      String abortProofDigest,
      String abortReason,
      Instant createdAt,
      Instant updatedAt,
      Instant terminalAt,
      String fixtureProvenanceDigest) {
    private boolean isRunOwnedFixture() {
      return fixtureProvenanceDigest != null;
    }

    private CanonicalInitialAdmissionRequest asRequest() {
      return new CanonicalInitialAdmissionRequest(
          targetNamespace,
          canonicalTenantId,
          worldSlug,
          realmId,
          playableStateNamespaceId,
          playableStateScope,
          canonicalGameInstanceId,
          canonicalVersionId,
          activeLifecycleEpoch,
          expectedCatalogRevision,
          originKind,
          expectedPriorPointerVersion,
          initialAdmissionRequestId,
          requestDigest,
          holdId,
          holdFence,
          holdBindingDigest);
    }
  }

  public static class CanonicalInitialAdmissionConflictException extends IllegalStateException {
    public CanonicalInitialAdmissionConflictException(String message) {
      super(message);
    }
  }

  public static class CanonicalInitialAdmissionReconciliationRequiredException
      extends IllegalStateException {
    public CanonicalInitialAdmissionReconciliationRequiredException(String message) {
      super(message);
    }

    public CanonicalInitialAdmissionReconciliationRequiredException(
        String message, Throwable cause) {
      super(message, cause);
    }
  }
}
