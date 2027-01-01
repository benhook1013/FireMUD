package net.firedevops.firemud.gamesession.repository;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.gamesession.binding.CanonicalGameplayBindingIdentity;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;
import org.jspecify.annotations.Nullable;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Durable decision and progress of ending one expired attempt that never reached FINAL. */
final class ExpiredGameplayAdmissionSettlementRepository {
  private static final String SETTLEMENT = "game_session_expired_admission_settlement";
  private static final String TRANSITION = "game_session_canonical_binding_transition";
  private static final String INVENTORY = "game_session_canonical_gameplay_binding_inventory";
  private static final String RESERVATION = "game_session_canonical_issuer_partition_reservation";
  private static final String CHARGE = "game_session_capacity_evidence_charge";
  private static final List<String> OBLIGATIONS =
      List.of(
          "game_session_canonical_binding_account_index_obligation",
          "game_session_canonical_binding_issuer_index_obligation",
          "game_session_canonical_binding_region_bridge_obligation");

  // An ordinary attempt whose time is over, or a settlement that still has work left. The SQL
  // guard repeats every condition under the row lock; this only selects candidates.
  private static final String DUE =
      " FROM "
          + TRANSITION
          + " attempt JOIN "
          + INVENTORY
          + " binding ON binding.binding_ref = attempt.candidate_binding_ref"
          + " JOIN game_session_canonical_instance_launch launch"
          + " ON launch.game_instance_uuid = binding.game_instance_id"
          + " LEFT JOIN "
          + SETTLEMENT
          + " settlement ON settlement.transition_id = attempt.transition_id"
          + " WHERE launch.fixture_policy_request_bytes IS NULL"
          + " AND ((settlement.transition_id IS NOT NULL AND binding.lifecycle <> 'TERMINAL')"
          + " OR (settlement.transition_id IS NULL AND attempt.expected_prior_binding_ref IS NULL"
          + " AND attempt.original_new_abandonment_id IS NULL"
          + " AND ((attempt.status = 'PREPARED'"
          + " AND attempt.created_at <= clock_timestamp() - INTERVAL '30 seconds')"
          + " OR (attempt.status = 'PROVISIONAL' AND attempt.admission_lease_kind = 'NEW_BINDING'"
          + " AND attempt.admission_target_namespace = 'playable-dev'"
          + " AND attempt.admission_lease_expires_at"
          + " <= extract(epoch FROM clock_timestamp()) * 1000))))";

  private final DSLContext dsl;

  ExpiredGameplayAdmissionSettlementRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  /** Everything a different process needs to resume, read from retained rows only. */
  record Work(
      UUID transitionId,
      UUID settlementId,
      boolean accountSettled,
      boolean complete,
      CanonicalGameplayBindingIdentity identity,
      BigInteger bindingGeneration,
      @Nullable CanonicalGameplayOriginalNewCandidate candidate,
      @Nullable Long runtimeEntityId,
      @Nullable String accountMember) {}

  List<UUID> dueFor(UUID tenantId, UUID namespaceId, UUID characterId, int limit) {
    noAmbientTransaction();
    return dsl.fetch(
            "SELECT attempt.transition_id"
                + DUE
                + " AND attempt.tenant_id = ? AND attempt.playable_state_namespace_id = ?"
                + " AND attempt.character_id = ? ORDER BY attempt.transition_id LIMIT ?",
            tenantId,
            namespaceId,
            characterId,
            limit)
        .getValues("transition_id", UUID.class);
  }

  List<UUID> due(UUID after, int limit) {
    noAmbientTransaction();
    return dsl.fetch(
            "SELECT attempt.transition_id"
                + DUE
                + " AND attempt.transition_id > ? ORDER BY attempt.transition_id LIMIT ?",
            after,
            limit)
        .getValues("transition_id", UUID.class);
  }

  /**
   * True once the attempt is settled, and also while it has no transition. Every issuer, lease,
   * candidate and region effect of an attempt follows its transition, and transitions are kept.
   */
  boolean excludesAdmission(UUID transitionId) {
    noAmbientTransaction();
    return dsl.fetchSingle(
            "SELECT gs_settled_admission_id(?) IS NOT NULL OR NOT EXISTS (SELECT 1 FROM "
                + TRANSITION
                + " WHERE transition_id = ?)",
            transitionId,
            transitionId)
        .get(0, Boolean.class);
  }

  /** Returns null while this attempt has no settlement. */
  @Nullable Work read(UUID transitionId) {
    noAmbientTransaction();
    return dsl.transactionResult(configuration -> read(DSL.using(configuration), transitionId));
  }

  /**
   * Excludes this expired attempt from FINAL for good. The settlement and the ABORTED transition
   * commit together under the row lock that every apply path takes, and the character stays fenced
   * until {@link #complete}. Repeating it returns the first settlement.
   */
  Work decide(UUID transitionId) {
    noAmbientTransaction();
    return dsl.transactionResult(configuration -> {
      var tx = DSL.using(configuration);
      CanonicalGameplayAdmittedTeardownRepository.boundLockWait(tx);
      BigInteger clock = CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
      Record row =
          tx.fetchOne(
              "SELECT * FROM " + TRANSITION + " WHERE transition_id = ? FOR UPDATE", transitionId);
      if (row == null) throw conflict();
      var retained = read(tx, transitionId);
      if (retained != null) return retained;
      byte[] candidateBytes = row.get("original_new_candidate_bytes", byte[].class);
      if (candidateBytes != null) requireLeaseExpired(tx, candidate(row, transitionId));
      UUID settlementId = UUID.randomUUID();
      tx.execute(
          "INSERT INTO "
              + SETTLEMENT
              + " (transition_id, settlement_id, decided_at, account_settled_at)"
              + " VALUES (?, ?, clock_timestamp(),"
              + " CASE WHEN ? THEN clock_timestamp() END)",
          transitionId,
          settlementId,
          candidateBytes == null);
      BigDecimal next = new BigDecimal(clock.add(BigInteger.ONE));
      requireOne(
          tx.execute(
              "UPDATE "
                  + TRANSITION
                  + " SET status = 'ABORTED', admission_orphan_cleanup_id = ?,"
                  + " inventory_revision = ? WHERE transition_id = ?"
                  + " AND status IN ('PREPARED', 'PROVISIONAL')",
              settlementId,
              next,
              transitionId));
      advance(
          tx,
          INVENTORY,
          "lifecycle = 'TERMINAL_UNRESOLVED', ",
          next,
          transitionId,
          "lifecycle IN ('CANDIDATE_PREPARED', 'PROVISIONAL')");
      advance(
          tx,
          RESERVATION,
          "lifecycle = 'RELEASE_PENDING', ",
          next,
          transitionId,
          "lifecycle = 'RESERVED'");
      for (String obligation : OBLIGATIONS) advance(tx, obligation, "", next, transitionId, "TRUE");
      bumpClock(tx, clock, next);
      return Objects.requireNonNull(read(tx, transitionId));
    });
  }

  /** Only after Account confirmed that this exact settlement excludes the lease. */
  void recordAccountSettled(Work work) {
    noAmbientTransaction();
    dsl.execute(
        "UPDATE "
            + SETTLEMENT
            + " SET account_settled_at = clock_timestamp()"
            + " WHERE transition_id = ? AND settlement_id = ? AND account_settled_at IS NULL",
        work.transitionId(),
        work.settlementId());
  }

  /** Closes the capacity charges and frees the character in one transaction. */
  void complete(Work work) {
    noAmbientTransaction();
    dsl.transaction(configuration -> {
      var tx = DSL.using(configuration);
      CanonicalGameplayAdmittedTeardownRepository.boundLockWait(tx);
      BigInteger clock = CanonicalGameplayBindingInventoryRepository.lockInventoryRevision(tx);
      tx.execute(
          "SELECT 1 FROM " + TRANSITION + " WHERE transition_id = ? FOR UPDATE",
          work.transitionId());
      var current = read(tx, work.transitionId());
      if (current == null || !current.settlementId().equals(work.settlementId())) throw conflict();
      if (current.complete()) return;
      settleCharges(tx, work.transitionId());
      CanonicalGameplayBindingInventoryRepository.requireSettledCapacityCharges(
          tx, work.transitionId());
      BigDecimal next = new BigDecimal(clock.add(BigInteger.ONE));
      // Completed obligations keep their own evidence and revisions.
      advance(tx, TRANSITION, "", next, work.transitionId(), "status = 'ABORTED'");
      advance(
          tx,
          INVENTORY,
          "lifecycle = 'TERMINAL', ",
          next,
          work.transitionId(),
          "lifecycle = 'TERMINAL_UNRESOLVED'");
      advance(tx, RESERVATION, "", next, work.transitionId(), "lifecycle = 'RELEASED'");
      bumpClock(tx, clock, next);
    });
  }

  private static void settleCharges(DSLContext tx, UUID transitionId) {
    String unexecuted =
        " WHERE admission_id = ? AND account_denial_id IS NULL AND NOT EXISTS ("
            + "SELECT 1 FROM game_session_original_new_capacity_execution execution"
            + " WHERE execution.admission_attempt_id = "
            + CHARGE
            + ".admission_attempt_id)";
    tx.execute(
        "UPDATE "
            + CHARGE
            + " SET account_denial_id = admission_attempt_id, account_denial_kind = ?"
            + unexecuted
            + " AND account_send_state = 'MAY_HAVE_SENT'",
        CanonicalGameplayCapacityEvidenceBudget.SETTLED,
        transitionId);
    tx.execute(
        "UPDATE "
            + CHARGE
            + " SET account_send_state = 'RELEASED_UNSENT'"
            + unexecuted
            + " AND account_send_state = 'UNCLAIMED'",
        transitionId);
  }

  private static @Nullable Work read(DSLContext tx, UUID transitionId) {
    Record row =
        tx.fetchOne(
            "SELECT settlement.settlement_id, settlement.account_settled_at IS NOT NULL AS account_settled,"
                + " attempt.original_new_candidate_bytes, attempt.original_new_candidate_digest,"
                + " region.runtime_entity_id, member.member FROM "
                + SETTLEMENT
                + " settlement JOIN "
                + TRANSITION
                + " attempt ON attempt.transition_id = settlement.transition_id"
                + " JOIN "
                + OBLIGATIONS.getLast()
                + " region ON region.transition_id = attempt.transition_id"
                + " LEFT JOIN game_session_canonical_account_member_repair_operation member"
                + " ON member.transition_id = attempt.transition_id AND member.obligation_ordinal = 0"
                + " WHERE settlement.transition_id = ?",
            transitionId);
    if (row == null) return null;
    var source =
        CanonicalGameplayBindingInventoryRepository.readIssuerCleanupSourceInTransaction(
            tx, transitionId, false);
    UUID settlementId = row.get("settlement_id", UUID.class);
    if (!source.isSettledExpiry() || !settlementId.equals(source.orphanCleanupId())) {
      throw conflict();
    }
    return new Work(
        transitionId,
        settlementId,
        row.get("account_settled", Boolean.class),
        source.cleanupComplete(),
        source.candidate().identity(),
        source.transition().bindingGeneration(),
        row.get("original_new_candidate_bytes") == null ? null : candidate(row, transitionId),
        row.get("runtime_entity_id", Long.class),
        row.get("member", String.class));
  }

  private static CanonicalGameplayOriginalNewCandidate candidate(Record row, UUID transitionId) {
    byte[] bytes = row.get("original_new_candidate_bytes", byte[].class);
    var candidate = CanonicalGameplayOriginalNewCandidate.parseCanonical(bytes);
    if (!CanonicalGameplayOriginalNewCandidateClosureRedisOwner.candidateDigest(candidate)
            .equals(row.get("original_new_candidate_digest", String.class))
        || !candidate.bindingDecisionId().equals(transitionId)) throw conflict();
    return candidate;
  }

  /** A PREPARED attempt keeps its lease only inside the candidate. */
  private static void requireLeaseExpired(
      DSLContext tx, CanonicalGameplayOriginalNewCandidate candidate) {
    long expiresAt = Long.parseLong((String) candidate.leaseEvidence().carrier().get("expiresAt"));
    if (!Boolean.TRUE.equals(
        tx.fetchValue(
            "SELECT ? <= floor(extract(epoch FROM clock_timestamp()) * 1000)", expiresAt))) {
      throw new CanonicalGameplayBindingInventoryConflictException(
          "An unexpired original NEW attempt cannot be settled");
    }
  }

  private static void advance(
      DSLContext tx,
      String table,
      String change,
      BigDecimal next,
      UUID transitionId,
      String expected) {
    requireOne(
        tx.execute(
            "UPDATE "
                + table
                + " SET "
                + change
                + "inventory_revision = ? WHERE transition_id = ? AND "
                + expected,
            next,
            transitionId));
  }

  private static void bumpClock(DSLContext tx, BigInteger current, BigDecimal next) {
    requireOne(
        tx.execute(
            "UPDATE game_session_canonical_binding_inventory_clock SET inventory_revision = ?"
                + " WHERE singleton_id = 1 AND inventory_revision = ?",
            next,
            new BigDecimal(current)));
  }

  private static void requireOne(int changed) {
    if (changed != 1) throw conflict();
  }

  private static void noAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw conflict();
  }

  private static CanonicalGameplayBindingInventoryConflictException conflict() {
    return new CanonicalGameplayBindingInventoryConflictException(
        "Expired attempt does not match its retained settlement");
  }
}
