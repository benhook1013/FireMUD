package net.firedevops.firemud.accountservice.repository;

import java.util.Objects;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Account-owned SQL custody for the explicitly pinned controlled credential admission owner. */
public final class AccountCredentialAdmissionReservationRepository {
  private static final int CLAIM_LOCK_NAMESPACE = 0x41434354;
  private static final int CLAIM_LOCK_FAMILY = 0x43524142;
  private static final String CLAIM_TABLE = "account_credential_admission_reservations";
  private static final String GENERATION_TABLE = "account_credential_admission_generation";
  private static final String WINDOW_FLOOR = "account_credential_admission_window_floor";
  private static final long MAX_EXACT_REDIS_INTEGER = 9_007_199_254_740_991L;
  private static final String LIVE = "lease_until > clock_timestamp()";
  private final DSLContext dsl;

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Use the injected owner DSL context to participate in the same transaction.")
  public AccountCredentialAdmissionReservationRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  /**
   * Pins the one generation of a new installation. False means another scope, key or window is
   * already pinned: its open reservations could not be read with this one.
   */
  public boolean pinGeneration(Generation generation) {
    requireTransaction();
    dsl.execute(
        "INSERT INTO "
            + GENERATION_TABLE
            + " (singleton, policy_scope, digest_key_id, window_millis)"
            + " VALUES (TRUE, ?, ?, ?) ON CONFLICT DO NOTHING",
        generation.scope(),
        generation.keyId(),
        generation.windowMillis());
    return generationMatches(generation);
  }

  /** The owner must call this inside its own short claim transaction. */
  public boolean tryClaim(
      Generation generation, String candidate, UUID token, long leaseMillis, Facts facts) {
    requireTransaction();
    checkCandidate(generation, candidate);
    checkLease(leaseMillis);
    Objects.requireNonNull(token);
    Objects.requireNonNull(facts);
    if (!generationMatches(generation)
        || !Boolean.TRUE.equals(
            dsl.fetchSingle(
                    "SELECT pg_try_advisory_xact_lock(?, ?)",
                    CLAIM_LOCK_NAMESPACE,
                    CLAIM_LOCK_FAMILY)
                .get(0, Boolean.class))) return false;
    dsl.execute(
        "INSERT INTO "
            + WINDOW_FLOOR
            + " (singleton,window_start_ms,generation_scope,generation_key_id,generation_window_millis)"
            + " VALUES (TRUE,0,?,?,?) ON CONFLICT DO NOTHING",
        generation.scope(),
        generation.keyId(),
        generation.windowMillis());
    if (facts.windowStartMillis() < windowFloor()) return false;
    if (dsl.fetchOne(
            "SELECT slot FROM " + CLAIM_TABLE + " WHERE candidate_key=? FOR UPDATE NOWAIT",
            candidate)
        != null) return false;
    return dsl.execute(
            "INSERT INTO "
                + CLAIM_TABLE
                + " (slot, candidate_key, lease_token, state, lease_until, window_start_ms,"
                + " bucket_expiry_ms, settlement_facts, generation_scope, generation_key_id, generation_window_millis)"
                + " SELECT slot, ?, ?, 'HELD', clock_timestamp() + (? * interval '1 millisecond'),"
                + " ?, ?, ?, ?, ?, ?"
                + " FROM generate_series(1, 4096) slots(slot) WHERE NOT EXISTS"
                + " (SELECT 1 FROM "
                + CLAIM_TABLE
                + " WHERE slot=slots.slot)"
                + " ORDER BY slot LIMIT 1 ON CONFLICT DO NOTHING",
            candidate,
            token,
            leaseMillis,
            facts.windowStartMillis(),
            facts.bucketExpiryMillis(),
            facts.settlementJson(),
            generation.scope(),
            generation.keyId(),
            generation.windowMillis())
        == 1;
  }

  /**
   * Call first in the writable authentication transaction, before password/OTP work and producer
   * fences. The lock belongs to that transaction and remains held through commit or rollback.
   */
  public boolean lockForVerification(Generation generation, String candidate, UUID token) {
    requireTransaction();
    checkCandidate(generation, candidate);
    Objects.requireNonNull(token);
    return generationMatches(generation)
        && dsl.fetchOne(
                "SELECT slot FROM "
                    + CLAIM_TABLE
                    + " WHERE candidate_key=? AND lease_token=? AND state='HELD' AND "
                    + LIVE
                    + " AND window_start_ms>=?"
                    + " FOR UPDATE NOWAIT",
                candidate,
                token,
                windowFloor())
            != null;
  }

  /**
   * A known failure may switch its exact HELD reservation to a distinct settler. A later
   * independent claimant may take over an expired row, but never one physically locked by active
   * verification. Only a transition from HELD authorizes sending the failure update. A prior
   * SETTLING row only authorizes read-only expiry qualification. Neither changes retained facts.
   */
  public SettlementClaim claimSettlement(
      Generation generation,
      String candidate,
      UUID heldToken,
      UUID settler,
      long settlementMillis) {
    requireTransaction();
    checkCandidate(generation, candidate);
    checkLease(settlementMillis);
    Objects.requireNonNull(settler);
    if (settler.equals(heldToken) || !generationMatches(generation)) return null;
    var row =
        heldToken == null
            ? dsl.fetchOne(
                "SELECT lease_token,state FROM "
                    + CLAIM_TABLE
                    + " WHERE candidate_key=? AND NOT ("
                    + LIVE
                    + ") FOR UPDATE NOWAIT",
                candidate)
            : dsl.fetchOne(
                "SELECT lease_token,state FROM "
                    + CLAIM_TABLE
                    + " WHERE candidate_key=? AND lease_token=? AND state='HELD' FOR UPDATE NOWAIT",
                candidate,
                heldToken);
    if (row == null) return null;
    String priorState = row.get(1, String.class);
    boolean firstSend = "HELD".equals(priorState);
    if (!firstSend && !"SETTLING".equals(priorState)) return null;
    var result =
        dsl.fetchOne(
            "UPDATE "
                + CLAIM_TABLE
                + " SET lease_token=?, state='SETTLING',"
                + " lease_until=clock_timestamp() + (? * interval '1 millisecond')"
                + " WHERE candidate_key=? AND lease_token=? AND state=?"
                + " RETURNING window_start_ms,bucket_expiry_ms,settlement_facts",
            settler,
            settlementMillis,
            candidate,
            row.get(0, UUID.class),
            priorState);
    return result == null
        ? null
        : new SettlementClaim(
            candidate,
            new Facts(
                result.get(0, Long.class), result.get(1, Long.class), result.get(2, String.class)),
            firstSend);
  }

  /**
   * Bounded opportunistic debt draining for inventory saturation. Skipping a physically locked row
   * claims no reservation, proves no expiry, and grants no admission.
   */
  public SettlementClaim claimOldestExpired(
      Generation generation, UUID settler, long settlementMillis) {
    requireTransaction();
    checkLease(settlementMillis);
    Objects.requireNonNull(settler);
    if (!generationMatches(generation)) return null;
    var oldest =
        dsl.fetchOne(
            "SELECT candidate_key FROM "
                + CLAIM_TABLE
                + " WHERE NOT ("
                + LIVE
                + ") ORDER BY lease_until, slot LIMIT 1 FOR UPDATE SKIP LOCKED");
    if (oldest == null) return null;
    String candidate = oldest.get(0, String.class);
    return claimSettlement(generation, candidate, null, settler, settlementMillis);
  }

  /** Safe only for exact known outcomes that did not create a failure obligation. */
  public boolean releaseKnownNonFailure(Generation generation, String candidate, UUID token) {
    return release(generation, candidate, token, "HELD");
  }

  /** Call only after acknowledgement or a proven disjoint accounting window. */
  public boolean releaseSettled(Generation generation, String candidate, UUID token) {
    return release(generation, candidate, token, "SETTLING");
  }

  private boolean release(Generation generation, String candidate, UUID token, String state) {
    requireTransaction();
    checkCandidate(generation, candidate);
    Objects.requireNonNull(token);
    return generationMatches(generation)
        && dsl.execute(
                "DELETE FROM "
                    + CLAIM_TABLE
                    + " WHERE candidate_key=? AND lease_token=? AND state=?",
                candidate,
                token,
                state)
            == 1;
  }

  /** Atomically publish a proven later window and retire its now-disjoint exact settler debt. */
  public boolean releaseWithVerifiedWindow(
      Generation generation, String candidate, UUID settler, long verifiedWindowStart) {
    requireTransaction();
    checkCandidate(generation, candidate);
    if (verifiedWindowStart < 0
        || verifiedWindowStart > MAX_EXACT_REDIS_INTEGER
        || verifiedWindowStart % generation.windowMillis() != 0
        || !generationMatches(generation)) {
      return false;
    }
    if (dsl.fetchOne("SELECT singleton FROM " + WINDOW_FLOOR + " WHERE singleton FOR UPDATE NOWAIT")
        == null) return false;
    var obligation =
        dsl.fetchOne(
            "SELECT bucket_expiry_ms FROM "
                + CLAIM_TABLE
                + " WHERE candidate_key=? AND lease_token=? AND state='SETTLING' FOR UPDATE NOWAIT",
            candidate,
            settler);
    if (obligation == null || verifiedWindowStart < obligation.get(0, Long.class)) return false;
    dsl.execute(
        "INSERT INTO "
            + WINDOW_FLOOR
            + " (singleton,window_start_ms,generation_scope,generation_key_id,generation_window_millis)"
            + " VALUES (TRUE,?,?,?,?) ON CONFLICT (singleton) DO UPDATE"
            + " SET window_start_ms=GREATEST("
            + WINDOW_FLOOR
            + ".window_start_ms,EXCLUDED.window_start_ms)",
        verifiedWindowStart,
        generation.scope(),
        generation.keyId(),
        generation.windowMillis());
    return releaseSettled(generation, candidate, settler);
  }

  private long windowFloor() {
    // A missing or locked floor is never accepted as an empty prior window.
    var floor =
        dsl.fetchOne(
            "SELECT window_start_ms FROM " + WINDOW_FLOOR + " WHERE singleton FOR SHARE NOWAIT");
    if (floor == null)
      throw new IllegalStateException("Credential admission window floor is unavailable");
    return floor.get(0, Long.class);
  }

  public boolean isPinned(Generation generation) {
    requireTransaction();
    return generationMatches(generation);
  }

  private boolean generationMatches(Generation generation) {
    return dsl.fetchOne(
            "SELECT singleton FROM "
                + GENERATION_TABLE
                + " WHERE singleton AND policy_scope=? AND digest_key_id=? AND window_millis=?"
                + " FOR SHARE NOWAIT",
            generation.scope(),
            generation.keyId(),
            generation.windowMillis())
        != null;
  }

  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException(
          "Credential admission custody requires its Account transaction");
    }
  }

  private static void checkCandidate(Generation generation, String candidate) {
    String prefix = "rsh-v2-" + generation.keyId() + "-";
    if (candidate == null
        || !candidate.startsWith(prefix)
        || !candidate.substring(prefix.length()).matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("Invalid opaque credential subject");
    }
  }

  private static void checkLease(long millis) {
    if (millis < 1 || millis > 120_000) {
      throw new IllegalArgumentException("Invalid credential admission lease duration");
    }
  }

  public record Generation(String scope, String keyId, long windowMillis) {
    public Generation {
      if (scope == null
          || !scope.matches("[a-z0-9][a-z0-9_-]{0,63}")
          || keyId == null
          || !keyId.matches("[a-z0-9][a-z0-9_-]{0,63}")
          || windowMillis < 1
          || windowMillis > MAX_EXACT_REDIS_INTEGER) {
        throw new IllegalArgumentException("Invalid credential admission generation");
      }
    }
  }

  public record SettlementClaim(String opaqueCandidate, Facts facts, boolean firstSend) {
    @Override
    public String toString() {
      return "CredentialAdmissionSettlementClaim[redacted]";
    }
  }

  /** Persisted numeric and opaque bucket facts, never a credential or raw subject. */
  public record Facts(long windowStartMillis, long bucketExpiryMillis, String settlementJson) {
    public Facts {
      if (windowStartMillis < 0
          || bucketExpiryMillis <= windowStartMillis
          || bucketExpiryMillis > MAX_EXACT_REDIS_INTEGER
          || settlementJson == null
          || settlementJson.length() > 4096) {
        throw new IllegalArgumentException("Invalid credential settlement facts");
      }
    }

    @Override
    public String toString() {
      return "CredentialAdmissionSettlementFacts[redacted]";
    }
  }
}
