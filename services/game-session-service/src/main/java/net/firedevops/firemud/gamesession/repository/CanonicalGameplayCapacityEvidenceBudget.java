package net.firedevops.firemud.gamesession.repository;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import net.firedevops.firemud.common.account.capacity.OriginalNewCapacityExecution;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Request;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Refusal;
import net.firedevops.firemud.gamesession.client.AccountTenantCapacityClient.SendDisposition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.exception.DataAccessException;

final class CanonicalGameplayCapacityEvidenceBudget {
  /** Closes the charge of an attempt that both owners settled after expiry; not a denial. */
  static final String SETTLED = "ADMISSION_SETTLED";

  /**
   * Every finished admission keeps its charge, so this is how many times players can enter the
   * first-walk world in all. A budget can't be changed later. Each admission leaves about 21 KB in
   * Coordination Redis, so a full budget holds about 210 MB of the 512 MiB playable-dev gives it.
   */
  private static final int FIRST_WALK_ADMISSIONS = 10_000;

  private CanonicalGameplayCapacityEvidenceBudget() {}

  /** Gives the first-walk tenant its one budget, once its gameplay tag has been allocated. */
  static void establishFirstWalk(DSLContext sql, UUID tenantId) {
    sql.execute(
        "INSERT INTO game_session_capacity_evidence_budget"
            + " (tenant_id, maximum_records, maximum_binding_bytes, maximum_retained_records)"
            + " VALUES (?, ?, ?, ?) ON CONFLICT (tenant_id) DO NOTHING",
        tenantId,
        FIRST_WALK_ADMISSIONS,
        FIRST_WALK_ADMISSIONS * 1024L * 1024L,
        FIRST_WALK_ADMISSIONS);
  }

  /**
   * Retires only exact-admission charges whose Account send permission is still provably unclaimed
   * and whose PostgreSQL send window has closed. The abort caller holds the exact transition lock
   * and this method takes the tenant budget lock. The expiry-only trigger does not require the
   * region owner lock because it permits only a still-unclaimed charge without execution custody.
   */
  static void releaseExpiredUnclaimedForAbort(DSLContext tx, UUID tenantId, UUID admissionId) {
    Record candidate =
        tx.fetchOne(
            "SELECT 1 FROM game_session_capacity_evidence_charge"
                + " WHERE tenant_id = ? AND admission_id = ?"
                + " AND account_send_state = 'UNCLAIMED' AND account_denial_id IS NULL"
                + " AND account_send_evidence_expires_at <= statement_timestamp() LIMIT 1",
            tenantId,
            admissionId);
    if (candidate == null) return;

    Record mapping =
        tx.fetchOne(
            "SELECT tenant_gameplay_tag FROM game_session_canonical_tenant_gameplay_tag"
                + " WHERE tenant_id = ?",
            tenantId);
    if (mapping == null) throw unavailable();
    String tag = mapping.get("tenant_gameplay_tag", String.class);
    if (tag == null || tag.isBlank()) throw unavailable();
    lockBudget(tx, tenantId, tag);

    // The database trigger records the immutable release time and independently refuses any
    // attempt with execution custody. Leave contended charges held so they still fence abort.
    tx.execute(
        "WITH candidates AS (SELECT admission_attempt_id FROM game_session_capacity_evidence_charge"
            + " WHERE tenant_id = ? AND admission_id = ?"
            + " AND account_send_state = 'UNCLAIMED' AND account_denial_id IS NULL"
            + " AND account_send_evidence_expires_at <= statement_timestamp() FOR UPDATE SKIP LOCKED)"
            + " UPDATE game_session_capacity_evidence_charge c SET account_send_state = 'RELEASED_UNSENT'"
            + " FROM candidates WHERE c.admission_attempt_id = candidates.admission_attempt_id",
        tenantId,
        admissionId);
  }

  static RetainedCharge precharge(
      DSLContext tx,
      Request request,
      String candidateDigest,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selected,
      String tag,
      Clock clock) {
    var identity = request.identity();
    lockBudget(tx, request, tag);
    var prior = exactCharge(tx, request, candidateDigest, selected, tag);
    if (prior != null) return retainedCharge(tx, request, prior);
    // The tenant budget lock serializes precharges. Retained and active charges both bind
    // the original Account origin and rearm fence; a new attempt cannot reserve that slot.
    if (tx.fetchOne(
            "SELECT 1 FROM game_session_capacity_evidence_charge"
                + " WHERE tenant_id=? AND request_id=? AND admission_id=? AND capacity_rearm_fence=?"
                + " LIMIT 1",
            identity.tenantId(),
            identity.requestId(),
            identity.admissionId(),
            request.capacityRearmFence())
        != null) throw unavailable();
    // Match Account's durable timestamp precision. Historical exact charges above don't use
    // current evidence, and a stale uncharged request cannot consume a new slot.
    var evidence = request.evidence();
    // Account's translated cutoff is for its own PostgreSQL clock. For a new-format paid
    // evaluation, capture this database's time before measuring the remaining caller window.
    var databaseNow =
        evidence.hasSeparatePaidDeadline()
            ? tx.fetchSingle("SELECT clock_timestamp()").get(0, OffsetDateTime.class).toInstant()
            : null;
    var now = clock.instant();
    var applicationExpiry = evidence.applicationExpiresAt().truncatedTo(ChronoUnit.MICROS);
    if (now.isBefore(evidence.evaluatedAt().truncatedTo(ChronoUnit.MICROS))
        || !now.isBefore(applicationExpiry)) throw unavailable();
    var chargeExpiry = applicationExpiry;
    if (databaseNow != null && databaseNow.isBefore(now)) {
      chargeExpiry =
          databaseNow.plus(Duration.between(now, applicationExpiry)).truncatedTo(ChronoUnit.MICROS);
    }
    // A fresh charge needs one slot. Retire at most one expired positively unsent
    // charge in the tenant, even if its original region owner has since moved.
    tx.execute(
        "WITH candidate AS (SELECT admission_attempt_id FROM game_session_capacity_evidence_charge"
            + " WHERE tenant_id=? AND account_send_state='UNCLAIMED'"
            + " AND account_send_evidence_expires_at <= statement_timestamp()"
            + " ORDER BY account_send_evidence_expires_at,admission_attempt_id"
            + " LIMIT 1 FOR UPDATE SKIP LOCKED)"
            + " UPDATE game_session_capacity_evidence_charge c SET account_send_state='RELEASED_UNSENT'"
            + " FROM candidate WHERE c.admission_attempt_id=candidate.admission_attempt_id"
            + " AND c.account_send_state='UNCLAIMED'",
        identity.tenantId());
    try {
      int inserted =
          tx.execute(
              "INSERT INTO game_session_capacity_evidence_charge (admission_attempt_id,tenant_id,"
                  + " request_id,admission_id,capacity_rearm_fence,mutation_digest,candidate_digest,"
                  + " selected_owner_id,selected_owner_fence,reserved_binding_bytes,"
                  + " account_send_state,account_send_evidence_expires_at)"
                  + " VALUES (?,?,?,?,?,?,?,?,?,1048576,'UNCLAIMED',CAST(? AS timestamptz))",
              request.admissionAttemptId(),
              identity.tenantId(),
              identity.requestId(),
              identity.admissionId(),
              request.capacityRearmFence(),
              request.mutationDigest(),
              candidateDigest,
              selected.instanceId(),
              selected.fence(),
              OffsetDateTime.ofInstant(chargeExpiry, ZoneOffset.UTC));
      if (inserted != 1) throw unavailable();
      return null;
    } catch (DataAccessException failure) {
      if ("23514".equals(failure.sqlState()) || "23505".equals(failure.sqlState()))
        throw unavailable();
      throw failure;
    }
  }

  record RetainedCharge(Refusal accountDenial, boolean possibleSend) {}

  record SendDecision(SendDisposition disposition, Refusal retainedDenial) {
    SendDecision(SendDisposition disposition) {
      this(disposition, null);
    }
  }

  static SendDecision authorizeAccountSend(
      DSLContext tx,
      Request request,
      String candidateDigest,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selected,
      String tag) {
    lockBudget(tx, request, tag);
    var charge = exactCharge(tx, request, candidateDigest, selected, tag);
    if (charge == null) throw unavailable();
    Refusal denial = retainedDenial(charge);
    if (denial != null) return new SendDecision(SendDisposition.READ_RETAINED, denial);
    String state = charge.get("account_send_state", String.class);
    if (state == null || "MAY_HAVE_SENT".equals(state))
      return new SendDecision(SendDisposition.READ_RETAINED);
    if (!"UNCLAIMED".equals(state) && !"RELEASED_UNSENT".equals(state)) throw unavailable();
    if (charge.get("account_send_skipped_at") != null
        || charge.get("account_send_expiry_confirmed_at") != null)
      return new SendDecision(SendDisposition.EXPIRED_UNSENT);

    if ("RELEASED_UNSENT".equals(state)) {
      var expiry = charge.get("account_send_evidence_expires_at", OffsetDateTime.class);
      var released = charge.get("account_unsent_released_at", OffsetDateTime.class);
      if (expiry == null || released == null) throw unavailable();
      // A release made at or after expiry stays final even if the database clock steps back.
      if (!released.isBefore(expiry)) return new SendDecision(SendDisposition.EXPIRED_UNSENT);
    }

    // Select the transition with the trigger's statement timestamp so that observing expiry
    // and recording its terminal witness cannot be separated by a backward clock step.
    Record claimed =
        tx.fetchOne(
            "UPDATE game_session_capacity_evidence_charge SET account_send_state = CASE"
                + " WHEN account_send_evidence_expires_at <= statement_timestamp()"
                + " THEN 'RELEASED_UNSENT' ELSE 'MAY_HAVE_SENT' END"
                + " WHERE admission_attempt_id=? AND account_send_state=?"
                + " RETURNING account_send_state,account_send_expiry_confirmed_at",
            request.admissionAttemptId(),
            state);
    if (claimed == null) throw unavailable();
    String claimedState = claimed.get("account_send_state", String.class);
    if ("MAY_HAVE_SENT".equals(claimedState))
      return new SendDecision(SendDisposition.AUTHORIZE_NEW);
    if ("RELEASED_UNSENT".equals(claimedState)
        && ("UNCLAIMED".equals(state) || claimed.get("account_send_expiry_confirmed_at") != null)) {
      return new SendDecision(SendDisposition.EXPIRED_UNSENT);
    }
    throw unavailable();
  }

  static RetainedCharge findExistingCharge(
      DSLContext tx,
      Request request,
      String candidateDigest,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selected,
      String tag) {
    var charge = exactCharge(tx, request, candidateDigest, selected, tag);
    return charge == null ? null : retainedCharge(tx, request, charge);
  }

  private static RetainedCharge retainedCharge(DSLContext tx, Request request, Record charge) {
    Refusal denial = retainedDenial(charge);
    String state = charge.get("account_send_state", String.class);
    boolean possibleSend =
        denial == null
            && (state == null || "MAY_HAVE_SENT".equals(state))
            && tx.fetchOne(
                    "SELECT 1 FROM game_session_original_new_capacity_execution WHERE admission_attempt_id=?",
                    request.admissionAttemptId())
                == null;
    return new RetainedCharge(denial, possibleSend);
  }

  static void requireClaimedDenialSource(
      DSLContext tx,
      Request request,
      String candidateDigest,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selected,
      String tag) {
    var charge = exactCharge(tx, request, candidateDigest, selected, tag);
    if (charge == null
        || !"MAY_HAVE_SENT".equals(charge.get("account_send_state", String.class))
        || tx.fetchOne(
                "SELECT 1 FROM game_session_original_new_capacity_execution"
                    + " WHERE admission_attempt_id=?",
                request.admissionAttemptId())
            != null) throw unavailable();
  }

  static void settleDenied(
      DSLContext tx,
      Request request,
      String candidateDigest,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selected,
      String tag,
      Refusal denial) {
    if (denial == null
        || !denial.code().supportsDurableDenial()
        || denial.durableDenialId() == null) throw unavailable();
    lockBudget(tx, request, tag);
    var charge = exactCharge(tx, request, candidateDigest, selected, tag);
    if (charge == null) throw unavailable();
    var retained = retainedDenial(charge);
    if (retained != null) {
      if (!retained.equals(denial)) throw unavailable();
      return;
    }
    int settled =
        tx.execute(
            "UPDATE game_session_capacity_evidence_charge"
                + " SET account_denial_id=?, account_denial_kind=?"
                + " WHERE admission_attempt_id=? AND account_denial_id IS NULL",
            denial.durableDenialId(),
            denial.code().name(),
            request.admissionAttemptId());
    if (settled != 1) throw unavailable();
  }

  static void settleSkippedSend(
      DSLContext tx,
      Request request,
      String candidateDigest,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selected,
      String tag) {
    lockBudget(tx, request, tag);
    var charge = exactCharge(tx, request, candidateDigest, selected, tag);
    if (charge == null || charge.get("account_denial_id") != null) throw unavailable();
    if (charge.get("account_send_skipped_at") != null) return;
    if (tx.execute(
            "UPDATE game_session_capacity_evidence_charge"
                + " SET account_send_state='RELEASED_UNSENT', account_send_skipped_at=clock_timestamp()"
                + " WHERE admission_attempt_id=? AND account_send_state='MAY_HAVE_SENT'"
                + " AND account_denial_id IS NULL AND account_send_skipped_at IS NULL",
            request.admissionAttemptId())
        != 1) throw unavailable();
  }

  /** Replays only a denial already retained by the original selected owner. */
  static RetainedCharge readRetainedDenial(
      DSLContext tx, Request request, String candidateDigest, String tag, long originalFence) {
    lockBudget(tx, request, tag);
    var charge = exactChargeIdentity(tx, request, candidateDigest, tag);
    if (charge == null
        || !Long.valueOf(originalFence).equals(charge.get("selected_owner_fence", Long.class))) {
      throw unavailable();
    }
    var retained = retainedDenial(charge);
    if (retained == null) throw unavailable();
    return new RetainedCharge(retained, false);
  }

  static void requireCharge(DSLContext tx, OriginalNewCapacityExecution execution, String tag) {
    var charge =
        exactCharge(
            tx,
            execution.request(),
            execution.candidateDigest(),
            new CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner(
                execution.selectedOwnerId(), execution.selectedOwnerFence()),
            tag);
    if (charge == null || charge.get("account_denial_id", UUID.class) != null) throw unavailable();
  }

  private static Refusal retainedDenial(Record charge) {
    UUID denialId = charge.get("account_denial_id", UUID.class);
    if (denialId == null) return null;
    String kind = charge.get("account_denial_kind", String.class);
    // A settled attempt closed its charge without any Account capacity decision to report.
    if (kind == null || SETTLED.equals(kind)) throw unavailable();
    return new Refusal(Failure.valueOf(kind), denialId);
  }

  private static void lockBudget(DSLContext tx, Request request, String tag) {
    lockBudget(tx, request.identity().tenantId(), tag);
  }

  private static void lockBudget(DSLContext tx, UUID tenantId, String tag) {
    if (tx.fetchOne(
            "SELECT 1 FROM game_session_capacity_evidence_budget b"
                + " JOIN game_session_canonical_tenant_gameplay_tag t USING (tenant_id)"
                + " WHERE b.tenant_id=? AND t.tenant_gameplay_tag=? FOR UPDATE OF b",
            tenantId,
            tag)
        == null) throw unavailable();
  }

  private static Record exactCharge(
      DSLContext tx,
      Request request,
      String candidateDigest,
      CanonicalGameplayOriginalNewCapacityExecutionOwner.CurrentOwner selected,
      String tag) {
    var prior = exactChargeIdentity(tx, request, candidateDigest, tag);
    if (prior != null
        && (!selected.instanceId().equals(prior.get("selected_owner_id", String.class))
            || !Long.valueOf(selected.fence())
                .equals(prior.get("selected_owner_fence", Long.class)))) {
      throw unavailable();
    }
    return prior;
  }

  private static Record exactChargeIdentity(
      DSLContext tx, Request request, String candidateDigest, String tag) {
    var identity = request.identity();
    var prior =
        tx.fetchOne(
            "SELECT c.tenant_id,c.request_id,c.admission_id,c.capacity_rearm_fence,c.mutation_digest,"
                + " c.candidate_digest,c.selected_owner_id,c.selected_owner_fence,t.tenant_gameplay_tag,"
                + " c.account_denial_id,c.account_denial_kind,c.account_send_state,c.account_send_evidence_expires_at,"
                + " c.account_unsent_released_at,c.account_send_skipped_at,"
                + " c.account_send_expiry_confirmed_at"
                + " FROM game_session_capacity_evidence_charge c"
                + " JOIN game_session_canonical_tenant_gameplay_tag t USING (tenant_id)"
                + " WHERE c.admission_attempt_id=?",
            request.admissionAttemptId());
    if (prior == null) return null;
    if (!identity.tenantId().equals(prior.get(0))
        || !identity.requestId().equals(prior.get(1))
        || !identity.admissionId().equals(prior.get(2))
        || !Long.valueOf(request.capacityRearmFence()).equals(prior.get(3))
        || !request.mutationDigest().equals(prior.get(4))
        || !candidateDigest.equals(prior.get(5))
        || !tag.equals(prior.get(8))) throw unavailable();
    return prior;
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Original NEW capacity evidence budget is unavailable");
  }
}
