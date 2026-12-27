package net.firedevops.firemud.accountservice.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.account.authority.RuntimePlayerAdmissionEntitlementEvidence;
import net.firedevops.firemud.common.account.capacity.AccountCapacityOriginContinuation;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionDigest;
import net.firedevops.firemud.common.account.capacity.FinalizedCapacityTerminalReceipt;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Evidence;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Identity;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Result;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.State;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Account-local primitives only, always in the owning writable transaction. No bean or seed API.
 */
@SuppressFBWarnings(
    value = "EI_EXPOSE_REP2",
    justification = "Private owner transaction collaborator.")
public final class AccountTenantCapacityRepository {
  private static final String FIND_RESERVATION =
      "SELECT * FROM account_tenant_capacity_reservations WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?";
  private final DSLContext dsl;

  public AccountTenantCapacityRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  /** Called by the actual Account player evaluator before its final source transaction commits. */
  public void retainPlayerEvaluation(
      RuntimePlayerAdmissionEntitlementEvidence source, Instant originalPaidCutoff) {
    transaction();
    Evidence evidence = Evidence.player(source);
    OffsetDateTime cutoff = originalPaidCutoff == null ? null : at(originalPaidCutoff);
    requirePaidCutoff(evidence, cutoff);
    int inserted =
        dsl.execute(
            "INSERT INTO account_tenant_capacity_evaluations "
                + "(evaluation_identity, snapshot_identity, tenant_uuid, caller_workload, owner_service, canonical_evidence, evaluated_at, expires_at, original_paid_cutoff) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz, ?::timestamptz) ON CONFLICT (evaluation_identity) DO NOTHING",
            evidence.evaluationIdentity(),
            evidence.snapshotIdentity(),
            evidence.tenantId(),
            evidence.callerWorkload(),
            evidence.owner().service(),
            evidence.canonicalBytes(),
            at(evidence.evaluatedAt()),
            at(evidence.expiresAt()),
            cutoff);
    if (inserted != 0 && inserted != 1) throw unavailable();
    OffsetDateTime retained =
        retainedEvaluation(evidence).get("original_paid_cutoff", OffsetDateTime.class);
    if (!Objects.equals(toInstant(cutoff), toInstant(retained))) throw unavailable();
  }

  /** Returns the retained application-clock cutoff. The caller must check evaluation freshness. */
  public Instant requireRetained(Evidence evidence) {
    OffsetDateTime cutoff =
        retainedEvaluation(evidence).get("original_paid_cutoff", OffsetDateTime.class);
    if ("PAID_HOSTING".equals(evidence.fields().get("sourceKind"))
        && cutoff == null
        && !evidence.hasSeparatePaidDeadline()) {
      throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
    }
    requirePaidCutoff(evidence, cutoff);
    return toInstant(cutoff);
  }

  public Instant requireRetainedOriginalPaidCutoff(Evidence evidence) {
    return requireRetained(evidence);
  }

  private static void requirePaidCutoff(Evidence evidence, OffsetDateTime cutoff) {
    if ("PAID_HOSTING".equals(evidence.fields().get("sourceKind")) != (cutoff != null)
        || (cutoff != null && cutoff.isBefore(at(evidence.expiresAt())))
        || (evidence.hasSeparatePaidDeadline()
            && !Objects.equals(
                at(evidence.originalPaidReceiptDeadline()).toInstant(), toInstant(cutoff))))
      throw unavailable();
  }

  private static Instant toInstant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }

  private Record retainedEvaluation(Evidence evidence) {
    transaction();
    Record row =
        dsl.fetchOne(
            "SELECT * FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ? FOR SHARE",
            evidence.evaluationIdentity());
    if (row == null
        || !evidence.tenantId().equals(row.get("tenant_uuid", UUID.class))
        || !evidence.snapshotIdentity().equals(row.get("snapshot_identity", String.class))
        || !evidence.callerWorkload().equals(row.get("caller_workload", String.class))
        || !evidence.owner().service().equals(row.get("owner_service", String.class))
        || !Arrays.equals(evidence.canonicalBytes(), row.get("canonical_evidence", byte[].class))
        || !evidence
            .evaluatedAt()
            .truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            .equals(time(row, "evaluated_at"))
        || !evidence
            .expiresAt()
            .truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            .equals(time(row, "expires_at"))) throw unavailable();
    return row;
  }

  /**
   * PostgreSQL time alone decides the retained evaluation lifetime, from one clock sample. An
   * evaluation that has not started on that clock is stale.
   */
  public boolean retainedEvaluationExpired(Evidence evidence) {
    return lifetime(evidence, null).evaluationExpired();
  }

  /**
   * One PostgreSQL clock sample for the evaluation lifetime and, when given, the qualified
   * connect-scope expiry, so both are judged on the same clock.
   */
  public Lifetime lifetime(Evidence evidence, Instant scopeExpiresAt) {
    transaction();
    Record observation =
        dsl.fetchOne(
            "SELECT observed < ?::timestamptz AS early, observed >= ?::timestamptz AS expired, observed >= COALESCE(?::timestamptz, 'infinity'::timestamptz) AS scope_elapsed FROM (SELECT clock_timestamp() AS observed) sample",
            at(evidence.evaluatedAt()),
            at(evidence.expiresAt()),
            scopeExpiresAt == null ? null : at(scopeExpiresAt));
    if (observation == null) throw unavailable();
    Boolean early = observation.get("early", Boolean.class);
    Boolean expired = observation.get("expired", Boolean.class);
    Boolean scopeElapsed = observation.get("scope_elapsed", Boolean.class);
    if (early == null || expired == null || scopeElapsed == null) throw unavailable();
    if (early) throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
    return new Lifetime(expired, scopeElapsed);
  }

  public record Lifetime(boolean evaluationExpired, boolean scopeElapsed) {}

  public Record find(Identity id) {
    return find(id, FIND_RESERVATION + " FOR UPDATE");
  }

  /** Exact replay reads the transaction snapshot without taking a mutation lock. */
  public Record findForReplay(Identity id) {
    return find(id, FIND_RESERVATION);
  }

  /** Exact outcome read uses the same replay selector inside a genuine read-only transaction. */
  public Record findForReplayReadOnly(Identity id) {
    return find(id, FIND_RESERVATION, true);
  }

  private Record find(Identity id, String query) {
    return find(id, query, false);
  }

  private Record find(Identity id, String query, boolean readOnly) {
    if (readOnly) readOnlyTransaction();
    else transaction();
    return dsl.fetchOne(query, id.tenantId(), id.requestId(), id.admissionId());
  }

  /** Reconciles the exact original binding without taking a mutation lock. */
  public Result readExactReservation(Request request) {
    Record row = findForReplayReadOnly(request.identity());
    return row == null ? null : exactReadOnly(request, row);
  }

  public Record usage(Request request) {
    transaction();
    Record usage =
        dsl.fetchOne(
            "SELECT * FROM account_tenant_capacity_usage WHERE tenant_uuid = ? AND owner_service = ? FOR UPDATE",
            request.identity().tenantId(),
            request.context().owner().service());
    if (usage == null) throw unavailable();
    return usage;
  }

  public Result exact(Request request, Record row) {
    requireExact(request, row, false);
    return result(row);
  }

  /** Read-only counterpart to exact replay; digest and identity checks are shared with mutation. */
  public Result exactReadOnly(Request request, Record row) {
    readOnlyTransaction();
    requireExact(request, row, true);
    return resultReadOnly(row);
  }

  private static void requireExact(Request request, Record row, boolean unavailableOnMismatch) {
    if (row == null
        || !request.mutationDigest().equals(row.get("mutation_digest", String.class))
        || !request.admissionAttemptId().equals(row.get("admission_attempt_id", UUID.class))
        || request.capacityRearmFence() != number(row, "capacity_rearm_fence")
        || !Arrays.equals(
            CapacityAdmissionDigest.preimage(request), row.get("canonical_payload", byte[].class))
        || !request.evidence().callerWorkload().equals(row.get("caller_workload", String.class))) {
      throw unavailableOnMismatch ? unavailable() : conflict();
    }
  }

  public void requirePriorHistory(Request prior, Request next) {
    transaction();
    if (!prior.identity().equals(next.identity())
        || prior.admissionAttemptId().equals(next.admissionAttemptId())
        || next.capacityRearmFence() != Math.incrementExact(prior.capacityRearmFence()))
      throw conflict();
    Record history =
        dsl.fetchOne(
            "SELECT * FROM account_tenant_capacity_attempt_history WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ? AND admission_attempt_id = ? FOR SHARE",
            prior.identity().tenantId(),
            prior.identity().requestId(),
            prior.identity().admissionId(),
            prior.admissionAttemptId());
    if (history == null
        || number(history, "capacity_rearm_fence") != prior.capacityRearmFence()
        || !prior.mutationDigest().equals(history.get("mutation_digest", String.class))
        || !Arrays.equals(
            CapacityAdmissionDigest.preimage(prior), history.get("canonical_payload", byte[].class))
        || history.get("owner_readback", byte[].class) == null) throw conflict();
  }

  /** Fresh database time, not the transaction-start timestamp or an injected application clock. */
  public void requireFresh(Evidence evidence) {
    if (retainedEvaluationExpired(evidence))
      throw new CapacityException(Failure.CAPACITY_ADMISSION_STALE);
  }

  /**
   * Reads PostgreSQL wall time for evidence creation/freshness checks across application clocks.
   */
  public static Instant databaseNow(DSLContext exactDsl) {
    return time(
        Objects.requireNonNull(exactDsl).fetchSingle("SELECT clock_timestamp() AS observed_at"),
        "observed_at");
  }

  /** Retains acceptance only after the locked quota check, in the same reservation transaction. */
  public Optional<Result> createWithLockedUsageIfQuotaAvailable(
      Request request, Record usage, Instant expiresAt) {
    long delta = Objects.requireNonNull(request.capacityDelta());
    long occupied = Math.addExact(number(usage, "held_units"), number(usage, "used_units"));
    if (delta > request.evidence().quota() - occupied) return Optional.empty();
    if (retainedEvaluationExpired(request.evidence())) throw new PreAcceptanceExpiredException();
    new AccountCapacityOriginDecisionRepository(dsl).accept(request);
    requireFresh(request.evidence());
    long held = Math.addExact(number(usage, "held_units"), delta);
    updateUsage(request, usage, held, number(usage, "used_units"));
    int created =
        dsl.execute(
            "INSERT INTO account_tenant_capacity_reservations "
                + "(tenant_uuid, request_id, admission_id, reservation_id, owner_service, caller_workload, admission_attempt_id, capacity_rearm_fence, reservation_fence, mutation_digest, canonical_payload, evaluation_identity, capacity_delta, expires_at, reconcile_deadline, state, execution_status) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz, 'RESERVED', 'OWNER_EXECUTION_PENDING')",
            request.identity().tenantId(),
            request.identity().requestId(),
            request.identity().admissionId(),
            UUID.randomUUID(),
            request.context().owner().service(),
            request.evidence().callerWorkload(),
            request.admissionAttemptId(),
            request.capacityRearmFence(),
            request.mutationDigest(),
            CapacityAdmissionDigest.preimage(request),
            request.evidence().evaluationIdentity(),
            delta,
            at(expiresAt),
            at(AccountCapacityOriginContinuation.reconcileDeadline(expiresAt)));
    if (created != 1) throw unavailable();
    Result reservation = exact(request, Objects.requireNonNull(find(request.identity())));
    // Check the completed inventory before the still-deferred attempt freshness guard samples
    // PostgreSQL time at commit. The insert witness is queued after the reservation row event.
    dsl.execute(
        "SET CONSTRAINTS account_tenant_capacity_usage_complete, "
            + "account_tenant_capacity_reservation_complete_insert IMMEDIATE");
    return Optional.of(reservation);
  }

  public void updateUsage(Request request, Record before, long held, long used) {
    transaction();
    if (held < 0 || used < 0 || Math.addExact(held, used) < 0) throw unavailable();
    long revision = number(before, "usage_revision");
    int updated =
        dsl.execute(
            "UPDATE account_tenant_capacity_usage SET held_units = ?, used_units = ?, usage_revision = ? WHERE tenant_uuid = ? AND owner_service = ? AND usage_revision = ?",
            held,
            used,
            Math.incrementExact(revision),
            request.identity().tenantId(),
            request.context().owner().service(),
            revision);
    if (updated != 1) throw unavailable();
  }

  /** True only for this exact retained receipt; any other coverage of its identities conflicts. */
  public boolean isRetired(FinalizedCapacityTerminalReceipt receipt) {
    transaction();
    var retained =
        dsl.fetch(
            "SELECT canonical_receipt FROM account_finalized_capacity_retirements WHERE receipt_id = ? OR reservation_id = ? OR transition_id = ? OR lease_id = ?",
            receipt.receiptId(),
            receipt.execution().reservation().reservationId(),
            receipt.execution().transitionId(),
            receipt.leaseId());
    if (retained.isEmpty()) return false;
    if (retained.size() != 1
        || !Arrays.equals(
            receipt.canonicalBytes(), retained.getFirst().get("canonical_receipt", byte[].class)))
      throw conflict();
    return true;
  }

  /** The receipt insert triggers reconcile used units as finalized minus retired coverage. */
  public void retire(FinalizedCapacityTerminalReceipt receipt) {
    transaction();
    var request = receipt.execution().request();
    Record lineage =
        dsl.fetchOne(
            "SELECT account_uuid, lease_fence, evidence_sha256, binding_decision_id, status FROM account_gameplay_admission_lease_operations WHERE lease_id = ? FOR SHARE",
            receipt.leaseId());
    if (lineage == null
        || !(request.context() instanceof TenantCapacityAdmission.PlayerContext player)
        || !player.accountId().equals(lineage.get("account_uuid", UUID.class))
        || !"COMMITTED".equals(lineage.get("status", String.class))
        || !receipt
            .execution()
            .transitionId()
            .equals(lineage.get("binding_decision_id", UUID.class))
        || receipt.leaseFence().bitLength() > 63
        || receipt.leaseFence().longValueExact() != number(lineage, "lease_fence")
        || !receipt.leaseEvidenceSha256().equals(lineage.get("evidence_sha256", String.class)))
      throw conflict();
    Record usage = usage(request);
    updateUsage(
        request,
        usage,
        number(usage, "held_units"),
        Math.subtractExact(number(usage, "used_units"), receipt.retiredUnits()));
    int retained =
        dsl.execute(
            "INSERT INTO account_finalized_capacity_retirements (receipt_id, reservation_id, transition_id, lease_id, tenant_uuid, owner_service, retired_units, receipt_digest, canonical_receipt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            receipt.receiptId(),
            receipt.execution().reservation().reservationId(),
            receipt.execution().transitionId(),
            receipt.leaseId(),
            request.identity().tenantId(),
            request.context().owner().service(),
            receipt.retiredUnits(),
            receipt.digest(),
            receipt.canonicalBytes());
    if (retained != 1) throw unavailable();
  }

  public Result result(Record row) {
    transaction();
    return resultFromSnapshot(row);
  }

  /** Builds the exact retained positive result under the read-only transaction guard. */
  public Result resultReadOnly(Record row) {
    readOnlyTransaction();
    return resultFromSnapshot(row);
  }

  private Result resultFromSnapshot(Record row) {
    Record evaluation =
        dsl.fetchOne(
            "SELECT snapshot_identity FROM account_tenant_capacity_evaluations WHERE evaluation_identity = ?",
            row.get("evaluation_identity", String.class));
    if (evaluation == null) throw unavailable();
    return new Result(
        new Identity(
            row.get("tenant_uuid", UUID.class),
            row.get("request_id", UUID.class),
            row.get("admission_id", UUID.class)),
        row.get("admission_attempt_id", UUID.class),
        number(row, "capacity_rearm_fence"),
        row.get("mutation_digest", String.class),
        row.get("reservation_id", UUID.class),
        number(row, "reservation_fence"),
        time(row, "expires_at"),
        State.valueOf(row.get("state", String.class)),
        evaluation.get("snapshot_identity", String.class),
        row.get("evaluation_identity", String.class));
  }

  public static long number(Record row, String name) {
    Long value = row.get(name, Long.class);
    if (value == null || value < 0) throw unavailable();
    return value;
  }

  public static Instant time(Record row, String name) {
    OffsetDateTime value = row.get(name, OffsetDateTime.class);
    if (value == null) throw unavailable();
    return value.toInstant();
  }

  public static OffsetDateTime at(Instant instant) {
    return instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
  }

  public static void transaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw unavailable();
  }

  public static void readOnlyTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw unavailable();
  }

  public static CapacityException conflict() {
    return new CapacityException(Failure.IDEMPOTENCY_CONFLICT);
  }

  public static CapacityException unavailable() {
    return new CapacityException(Failure.ENTITLEMENT_UNAVAILABLE);
  }

  /** An exact evaluation elapsed while no acceptance had yet been written. */
  public static final class PreAcceptanceExpiredException extends IllegalStateException {
    private PreAcceptanceExpiredException() {
      super("Capacity evaluation expired before acceptance");
    }
  }

  public static final class CapacityException extends IllegalStateException {
    private final Failure code;
    private final UUID durableDenialId;

    public CapacityException(Failure code) {
      super(code.name());
      if (code.supportsDurableDenial())
        throw new IllegalArgumentException("This refusal requires a durable denial");
      this.code = code;
      this.durableDenialId = null;
    }

    public CapacityException(Failure code, UUID durableDenialId) {
      super(code.name());
      if (!code.supportsDurableDenial())
        throw new IllegalArgumentException("This refusal cannot carry a durable denial");
      this.code = code;
      this.durableDenialId = TenantCapacityAdmission.uuid(durableDenialId);
    }

    public Failure code() {
      return code;
    }

    public UUID durableDenialId() {
      return durableDenialId;
    }
  }
}
