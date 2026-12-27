package net.firedevops.firemud.accountservice.service;

import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.at;
import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.conflict;
import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.number;
import static net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository.unavailable;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.repository.AccountTenantCapacityRepository;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginContinuation;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecutionReadGrpcCodec;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Identity;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * Unregistered Account reservation recovery. Only this owner mutates reservation outcomes. Its
 * protected selected-owner read client is a required dependency, not an automatically registered
 * source or a caller-supplied attestation. Original-NEW Game Session has a bounded exact reader;
 * World lifecycle and other action families remain unsupported. No timeout synthesizes no-commit.
 */
@SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "Private owner/source collaborators.")
public final class AccountTenantCapacityRecoveryWorker {
  public enum Disposition {
    COMMITTED,
    NOT_EXECUTED_AFTER_AUTHORIZATION,
    INDETERMINATE
  }

  public enum NoCommitAction {
    RETAIN_FOR_REARM,
    RELEASE
  }

  /**
   * An implementation must use the exact selected owner's authenticated mTLS readback and validate
   * its current owner fence and authoritative state, including durable original-attempt rejection
   * and no mutation for NOT_EXECUTED_AFTER_AUTHORIZATION. Content construction is not authority.
   * FENCE_REJECTED, FAILED, pending and ambiguous responses map only to INDETERMINATE.
   */
  public interface ExecutionReadClient {
    Observation readExact(Request request, Result reservation, Instant deadline);
  }

  /** Exact authenticated historical read, separate from the current execution source. */
  public interface HistoricalFinalReadClient {
    HistoricalObservation readHistoricalFinal(
        Request request, Result reservation, Instant deadline);
  }

  public record HistoricalObservation(
      String authenticatedOwnerWorkload,
      OriginalNewCapacityExecutionReadGrpcCodec.HistoricalFinalReadback receipt) {}

  public record Observation(
      String authenticatedOwnerWorkload,
      Result reservation,
      byte[] canonicalAttemptPayload,
      Disposition disposition,
      UUID proofId,
      long currentOwnerFence,
      String authoritativeStateDigest,
      byte[] canonicalOwnerReadback) {
    public Observation {
      Objects.requireNonNull(reservation);
      Objects.requireNonNull(disposition);
      TenantCapacityAdmission.uuid(proofId);
      if (authenticatedOwnerWorkload == null
          || currentOwnerFence <= 0
          || authoritativeStateDigest == null
          || !authoritativeStateDigest.matches("sha256:[0-9a-f]{64}")
          || canonicalAttemptPayload == null
          || canonicalAttemptPayload.length == 0
          || canonicalAttemptPayload.length > CapacityAdmissionDigest.MAX_PREIMAGE_BYTES
          || canonicalOwnerReadback == null
          || canonicalOwnerReadback.length == 0
          || canonicalOwnerReadback.length > 256 * 1024)
        throw new IllegalArgumentException("Complete owner readback required");
      canonicalAttemptPayload = canonicalAttemptPayload.clone();
      canonicalOwnerReadback = canonicalOwnerReadback.clone();
    }

    @Override
    public byte[] canonicalAttemptPayload() {
      return canonicalAttemptPayload.clone();
    }

    @Override
    public byte[] canonicalOwnerReadback() {
      return canonicalOwnerReadback.clone();
    }

    @Override
    public String toString() {
      return "CapacityOwnerObservation[redacted]";
    }
  }

  private final AccountTenantCapacityOwner owner;
  private final DSLContext dsl;
  private final AccountTenantCapacityRepository capacity;
  private final ExecutionReadClient source;
  private final HistoricalFinalReadClient historicalSource;
  private final Clock clock;
  private final UUID workerId = UUID.randomUUID();
  private final Set<Identity> inFlight = ConcurrentHashMap.newKeySet();

  public AccountTenantCapacityRecoveryWorker(
      AccountTenantCapacityOwner owner, DSLContext dsl, ExecutionReadClient source, Clock clock) {
    this(owner, dsl, source, null, clock);
  }

  public AccountTenantCapacityRecoveryWorker(
      AccountTenantCapacityOwner owner,
      DSLContext dsl,
      ExecutionReadClient source,
      HistoricalFinalReadClient historicalSource,
      Clock clock) {
    this.owner = Objects.requireNonNull(owner);
    this.dsl = Objects.requireNonNull(dsl);
    this.capacity = new AccountTenantCapacityRepository(dsl);
    this.source = Objects.requireNonNull(source);
    this.historicalSource = historicalSource;
    this.clock = Objects.requireNonNull(clock);
  }

  /** Twelve bounded observations or the original deadline quarantine the same complete hold. */
  public Result reconcile(Request request, NoCommitAction noCommitAction) {
    Objects.requireNonNull(noCommitAction);
    request.requireCommittable();
    return withExclusiveOperation(
        request.identity(),
        () -> reconcileClaim(request, noCommitAction, this::readCurrentEvidence, null));
  }

  /**
   * Settles a held reservation from an exact COMMITTED answer that this process just read. A second
   * read could fail and spend one of the reservation's bounded recovery observations.
   */
  Result reconcileCommitted(Request request, Observation committed) {
    request.requireCommittable();
    if (committed.disposition() != Disposition.COMMITTED) throw unavailable();
    return withExclusiveOperation(
        request.identity(),
        () -> reconcileClaim(request, NoCommitAction.RETAIN_FOR_REARM, null, committed));
  }

  /** Settles only an exact positive historical receipt for an existing held reservation. */
  public Result reconcileHistoricalFinal(Request request) {
    request.requireCommittable();
    if (historicalSource == null
        || request.context().owner() != TenantCapacityAdmission.Owner.GAME_SESSION) {
      throw unavailable();
    }
    return withExclusiveOperation(
        request.identity(),
        () ->
            reconcileClaim(
                request, NoCommitAction.RETAIN_FOR_REARM, this::readHistoricalEvidence, null));
  }

  private Result reconcileClaim(
      Request request,
      NoCommitAction noCommitAction,
      EvidenceReader reader,
      Observation completedCommit) {
    Claim claim = claim(request);
    if (claim.reservation().state() != State.RESERVED) return claim.reservation();
    if (claim.noCommitProof() != null) {
      if (noCommitAction == NoCommitAction.RETAIN_FOR_REARM) return claim.reservation();
      return owner.inTransaction(() -> {
        Record row = capacity.find(request.identity());
        if (row == null) throw conflict();
        Result current = capacity.exact(request, row);
        AccountTenantCapacityOwner.requireClaim(row, workerId, claim.fence(), clock.instant());
        if (!current.equals(claim.reservation())
            || !"NOT_EXECUTED_AFTER_AUTHORIZATION".equals(row.get("execution_status", String.class))
            || !Arrays.equals(claim.noCommitProof(), row.get("owner_readback", byte[].class)))
          throw conflict();
        moveUsage(request, false);
        int changed =
            dsl.execute(
                "UPDATE account_tenant_capacity_reservations SET state = 'RELEASED', reservation_fence = ?, next_reconcile_at = NULL WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND recovery_owner = ? AND recovery_claim_fence = ? AND state = 'RESERVED' AND execution_status = 'NOT_EXECUTED_AFTER_AUTHORIZATION'",
                Math.incrementExact(current.reservationFence()),
                request.identity().tenantId(),
                request.identity().requestId(),
                request.identity().admissionId(),
                workerId,
                claim.fence());
        if (changed != 1) throw conflict();
        return capacity.exact(request, Objects.requireNonNull(capacity.find(request.identity())));
      });
    }
    RecoveryEvidence candidate = null;
    if (completedCommit != null) {
      // The retirement owner has already completed its bounded FINAL read. Revalidate its exact
      // identity against the claimed reservation, but do not start a second observation deadline.
      // The same live claim and reservation checks below still fence the resulting write.
      requireExactSource(request, claim.reservation(), completedCommit);
      candidate = new RecoveryEvidence(Disposition.COMMITTED, proof(request, completedCommit));
    } else if (claim.attempts() < AccountCapacityOriginContinuation.MAX_OBSERVATIONS) {
      Instant started = clock.instant();
      boolean positiveOnly = !started.isBefore(claim.reconcileDeadline());
      Instant deadline = started.plusSeconds(AccountCapacityOriginContinuation.OBSERVATION_SECONDS);
      if (!positiveOnly && claim.reconcileDeadline().isBefore(deadline))
        deadline = claim.reconcileDeadline();
      try {
        candidate = reader.read(request, claim.reservation(), deadline);
        if (!clock.instant().isBefore(deadline)) throw unavailable();
        // A delayed first reconciliation must still recognize an exact committed effect. The
        // expired negative-evidence window never permits a late read to release the hold.
        if (positiveOnly && candidate.disposition() != Disposition.COMMITTED) throw unavailable();
      } catch (RuntimeException unavailableSource) {
        // Missing, malformed, late and failed reads are indeterminate, never no-commit proof.
        candidate = null;
      }
    }
    final RecoveryEvidence observed = candidate;
    final byte[] exactProof = observed == null ? null : observed.proof();
    return owner.inTransaction(() -> {
      Record row = capacity.find(request.identity());
      if (row == null) throw conflict();
      Result current = capacity.exact(request, row);
      AccountTenantCapacityOwner.requireClaim(row, workerId, claim.fence(), clock.instant());
      if (!current.equals(claim.reservation())) throw conflict();
      int attempt = Math.incrementExact(Math.toIntExact(number(row, "recovery_attempt_count")));
      if (attempt > AccountCapacityOriginContinuation.MAX_OBSERVATIONS) throw unavailable();
      Instant now = clock.instant();
      boolean indeterminate =
          observed == null || observed.disposition() == Disposition.INDETERMINATE;
      boolean quarantine =
          indeterminate
              && (attempt == AccountCapacityOriginContinuation.MAX_OBSERVATIONS
                  || !now.isBefore(claim.reconcileDeadline()));
      String outcome =
          quarantine
              ? State.QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION.name()
              : observed == null ? "SOURCE_UNAVAILABLE" : observed.disposition().name();
      int retained =
          dsl.execute(
              "INSERT INTO account_tenant_capacity_recovery_evidence (tenant_uuid, request_id, admission_id, admission_attempt_id, recovery_claim_fence, recovery_policy_version, recovery_attempt_number, observed_at, outcome, canonical_readback, readback_digest) VALUES (?, ?, ?, ?, ?, 'capacity-recovery/1', ?, ?::timestamptz, ?, ?, ?)",
              request.identity().tenantId(),
              request.identity().requestId(),
              request.identity().admissionId(),
              request.admissionAttemptId(),
              claim.fence(),
              attempt,
              at(now),
              outcome,
              exactProof,
              exactProof == null ? null : sha256(exactProof));
      if (retained != 1) throw unavailable();
      if (indeterminate) {
        int updated =
            dsl.execute(
                "UPDATE account_tenant_capacity_reservations SET recovery_attempt_count = ?, state = ?, recovery_escalated_at = ?::timestamptz, next_reconcile_at = ?::timestamptz WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND recovery_owner = ? AND recovery_claim_fence = ? AND state = 'RESERVED' AND execution_status = 'OWNER_EXECUTION_PENDING'",
                attempt,
                quarantine
                    ? State.QUARANTINED_REQUIRES_AUTHORITY_REMEDIATION.name()
                    : State.RESERVED.name(),
                quarantine ? at(now) : null,
                quarantine
                    ? null
                    : at(
                        now.plusSeconds(5).isBefore(claim.reconcileDeadline())
                            ? now.plusSeconds(5)
                            : claim.reconcileDeadline()),
                request.identity().tenantId(),
                request.identity().requestId(),
                request.identity().admissionId(),
                workerId,
                claim.fence());
        if (updated != 1) throw conflict();
        return capacity.exact(request, Objects.requireNonNull(capacity.find(request.identity())));
      }
      boolean committed = observed.disposition() == Disposition.COMMITTED;
      State next =
          committed
              ? State.FINALIZED
              : noCommitAction == NoCommitAction.RELEASE ? State.RELEASED : State.RESERVED;
      if (committed || next == State.RELEASED) moveUsage(request, committed);
      long reservationFence =
          next == State.RELEASED
              ? Math.incrementExact(current.reservationFence())
              : current.reservationFence();
      int changed =
          dsl.execute(
              "UPDATE account_tenant_capacity_reservations SET state = ?, execution_status = ?, owner_readback = ?, owner_readback_digest = ?, reservation_fence = ?, recovery_attempt_count = ?, next_reconcile_at = NULL "
                  + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND admission_attempt_id = ? AND mutation_digest = ? AND reservation_fence = ? AND recovery_owner = ? AND recovery_claim_fence = ? AND state = 'RESERVED' AND execution_status = 'OWNER_EXECUTION_PENDING'",
              next.name(),
              committed ? "COMMITTED" : "NOT_EXECUTED_AFTER_AUTHORIZATION",
              exactProof,
              sha256(exactProof),
              reservationFence,
              attempt,
              request.identity().tenantId(),
              request.identity().requestId(),
              request.identity().admissionId(),
              request.admissionAttemptId(),
              request.mutationDigest(),
              current.reservationFence(),
              workerId,
              claim.fence());
      if (changed != 1) throw conflict();
      return capacity.exact(request, Objects.requireNonNull(capacity.find(request.identity())));
    });
  }

  private void moveUsage(Request request, boolean committed) {
    Record usage = capacity.usage(request);
    long delta = Objects.requireNonNull(request.capacityDelta());
    capacity.updateUsage(
        request,
        usage,
        Math.subtractExact(number(usage, "held_units"), delta),
        committed
            ? Math.addExact(number(usage, "used_units"), delta)
            : number(usage, "used_units"));
  }

  public Result rearm(Request prior, Request next) {
    prior.requireCommittable();
    next.requireCommittable();
    return withExclusiveOperation(prior.identity(), () -> rearmClaim(prior, next));
  }

  private Result rearmClaim(Request prior, Request next) {
    java.util.Optional<Result> replay =
        owner.inTransaction(() -> {
          Record row = capacity.find(next.identity());
          if (row != null
              && next.admissionAttemptId().equals(row.get("admission_attempt_id", UUID.class))) {
            capacity.requirePriorHistory(prior, next);
            return java.util.Optional.of(capacity.exact(next, row));
          }
          return java.util.Optional.empty();
        });
    if (replay.isPresent()) return replay.orElseThrow();
    Claim claim = claim(prior);
    return owner.rearm(prior, next, workerId, claim.fence());
  }

  private Result withExclusiveOperation(Identity identity, Supplier<Result> operation) {
    // This worker can advance its own live claim for a sequential retry or rearm.
    if (!inFlight.add(identity)) throw unavailable();
    try {
      return operation.get();
    } finally {
      inFlight.remove(identity);
    }
  }

  private Claim claim(Request request) {
    return owner.inTransaction(() -> {
      Record row = capacity.find(request.identity());
      if (row == null) throw conflict();
      Result result = capacity.exact(request, row);
      if (result.state() != State.RESERVED)
        return new Claim(
            result,
            number(row, "recovery_claim_fence"),
            Math.toIntExact(number(row, "recovery_attempt_count")),
            AccountTenantCapacityRepository.time(row, "reconcile_deadline"),
            row.get("owner_readback", byte[].class));
      Instant now = clock.instant();
      if (row.get("recovery_owner", UUID.class) != null
          && !workerId.equals(row.get("recovery_owner", UUID.class))
          && now.isBefore(AccountTenantCapacityRepository.time(row, "recovery_claim_expires_at")))
        throw unavailable();
      long fence = Math.incrementExact(number(row, "recovery_claim_fence"));
      int changed =
          dsl.execute(
              "UPDATE account_tenant_capacity_reservations SET recovery_owner = ?, recovery_claim_fence = ?, recovery_claim_expires_at = ?::timestamptz, next_reconcile_at = LEAST(?::timestamptz, reconcile_deadline) "
                  + "WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND recovery_claim_fence = ?",
              workerId,
              fence,
              at(now.plusSeconds(15)),
              at(now.plusSeconds(5)),
              request.identity().tenantId(),
              request.identity().requestId(),
              request.identity().admissionId(),
              number(row, "recovery_claim_fence"));
      if (changed != 1) throw conflict();
      return new Claim(
          result,
          fence,
          Math.toIntExact(number(row, "recovery_attempt_count")),
          AccountTenantCapacityRepository.time(row, "reconcile_deadline"),
          row.get("owner_readback", byte[].class));
    });
  }

  private static void requireExactSource(Request request, Result expected, Observation observed) {
    if (observed == null
        || !expected.equals(observed.reservation())
        || !TenantCapacityAdmission.expectedWorkload(
                request.targetNamespace(), request.context().owner())
            .equals(observed.authenticatedOwnerWorkload())
        || !Arrays.equals(
            CapacityAdmissionDigest.preimage(request), observed.canonicalAttemptPayload()))
      throw unavailable();
  }

  private RecoveryEvidence readCurrentEvidence(
      Request request, Result reservation, Instant deadline) {
    var observation = source.readExact(request, reservation, deadline);
    requireExactSource(request, reservation, observation);
    return new RecoveryEvidence(observation.disposition(), proof(request, observation));
  }

  private RecoveryEvidence readHistoricalEvidence(
      Request request, Result reservation, Instant deadline) {
    var observation = historicalSource.readHistoricalFinal(request, reservation, deadline);
    String expectedOwner =
        TenantCapacityAdmission.expectedWorkload(
            request.targetNamespace(), request.context().owner());
    if (observation == null || !expectedOwner.equals(observation.authenticatedOwnerWorkload())) {
      throw unavailable();
    }
    var selector = new OriginalNewCapacityExecutionReadGrpcCodec.Selector(request, reservation);
    byte[] receipt =
        OriginalNewCapacityExecutionReadGrpcCodec.toHistoricalResponse(
                selector, observation.receipt())
            .toByteArray();
    return new RecoveryEvidence(
        Disposition.COMMITTED,
        framedProof(
            "account-capacity-historical-final/v1".getBytes(StandardCharsets.US_ASCII),
            expectedOwner.getBytes(StandardCharsets.US_ASCII),
            receipt));
  }

  private static byte[] proof(Request request, Observation observed) {
    // Fixed content binding includes the entire attempt and exact owner readback, not a boolean.
    return framedProof(
        "account-capacity-owner-readback/v1".getBytes(StandardCharsets.US_ASCII),
        CapacityAdmissionDigest.preimage(request),
        observed.reservation().reservationId().toString().getBytes(StandardCharsets.US_ASCII),
        Long.toString(observed.reservation().reservationFence())
            .getBytes(StandardCharsets.US_ASCII),
        observed.authenticatedOwnerWorkload().getBytes(StandardCharsets.US_ASCII),
        observed.disposition().name().getBytes(StandardCharsets.US_ASCII),
        observed.proofId().toString().getBytes(StandardCharsets.US_ASCII),
        Long.toString(observed.currentOwnerFence()).getBytes(StandardCharsets.US_ASCII),
        observed.authoritativeStateDigest().getBytes(StandardCharsets.US_ASCII),
        observed.canonicalOwnerReadback());
  }

  private static byte[] framedProof(byte[]... fields) {
    var output = new java.io.ByteArrayOutputStream();
    for (byte[] bytes : fields) {
      output.writeBytes(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
      output.write(':');
      output.writeBytes(bytes);
    }
    byte[] proof = output.toByteArray();
    if (proof.length > 1024 * 1024) throw unavailable();
    return proof;
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }

  @FunctionalInterface
  private interface EvidenceReader {
    RecoveryEvidence read(Request request, Result reservation, Instant deadline);
  }

  private record RecoveryEvidence(Disposition disposition, byte[] proof) {
    private RecoveryEvidence {
      proof = proof.clone();
    }

    @Override
    public byte[] proof() {
      return proof.clone();
    }
  }

  private record Claim(
      Result reservation,
      long fence,
      int attempts,
      Instant reconcileDeadline,
      byte[] noCommitProof) {
    private Claim {
      noCommitProof = noCommitProof == null ? null : noCommitProof.clone();
    }

    @Override
    public byte[] noCommitProof() {
      return noCommitProof == null ? null : noCommitProof.clone();
    }
  }
}
