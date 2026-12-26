package net.firedevops.firemud.accountservice.repository;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.dto.AccountGameplayAdmissionLeaseOperation.State;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionExpirySettlementGrpcCodec.Settlement;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * Account's side of ending an expired attempt that never was admitted: the lease can no longer
 * commit, any capacity it still reserved is released, and one immutable row fences every later
 * step. Capacity that was already quarantined stays held for its own remediation. All of it happens
 * under the original Account row lock in the caller's SERIALIZABLE transaction.
 */
final class AccountGameplayAdmissionExpirySettlementRepository {
  private static final String OWNER_SERVICE = "game-session-service";

  private final DSLContext dsl;
  private final AccountGameplayAdmissionLeaseRepository leases;

  AccountGameplayAdmissionExpirySettlementRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
    this.leases = new AccountGameplayAdmissionLeaseRepository(dsl);
  }

  void recordOrReplay(Settlement settlement) {
    var lease = settlement.lease();
    // Locks the Account row that finalization, credential issuance and capacity also take.
    var original =
        leases.readExact(lease).orElseThrow(AccountGameplayAdmissionExpirySettlementRepository::no);
    UUID requestId = UUID.fromString((String) lease.carrier().get("requestId"));
    UUID leaseId = UUID.fromString((String) lease.carrier().get("leaseId"));
    Record retained =
        dsl.fetchOne(
            "SELECT * FROM account_gameplay_admission_expiry_settlements WHERE request_id = ?",
            requestId);
    if (retained != null) {
      if (!settlement.settlementId().equals(retained.get("settlement_id", UUID.class))
          || !settlement.transitionId().equals(retained.get("transition_id", UUID.class))
          || !leaseId.equals(retained.get("lease_id", UUID.class))
          || !lease.sha256().equals(retained.get("lease_sha256", String.class))) throw no();
      return;
    }
    requireExpired(original.evidence());
    if (original.state() == State.PENDING) {
      original = leases.recordAborted(lease, settlement.transitionId(), settlement.settlementId());
    }
    if (!settlement.transitionId().equals(original.bindingDecisionId())) throw no();

    var scope = (Map<?, ?>) lease.carrier().get("bindingScope");
    UUID tenantId = UUID.fromString((String) scope.get("tenantId"));
    if (dsl.fetchOne(
            "SELECT 1 FROM account_run_owned_fixture_capacity_birth WHERE tenant_uuid = ?",
            tenantId)
        != null) throw no();
    long released = releaseHeldCapacity(settlement, tenantId, requestId);
    int recorded =
        dsl.execute(
            "INSERT INTO account_gameplay_admission_expiry_settlements (request_id, settlement_id,"
                + " transition_id, account_uuid, lease_id, lease_fence, lease_sha256,"
                + " released_units) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            requestId,
            settlement.settlementId(),
            settlement.transitionId(),
            UUID.fromString((String) scope.get("accountId")),
            leaseId,
            lease.leaseFence().longValueExact(),
            lease.sha256(),
            released);
    if (recorded != 1) throw no();
  }

  /**
   * Returns the held units exactly once. A quarantined hold stays with its own remediation, and a
   * finalized one proves admission, which the settlement guard refuses.
   */
  private long releaseHeldCapacity(Settlement settlement, UUID tenantId, UUID requestId) {
    Record held =
        dsl.fetchOne(
            "SELECT capacity_delta FROM account_tenant_capacity_reservations WHERE tenant_uuid = ?"
                + " AND request_id = ? AND admission_id = ? AND owner_service = ?"
                + " AND state = 'RESERVED' FOR UPDATE",
            tenantId,
            requestId,
            settlement.transitionId(),
            OWNER_SERVICE);
    if (held == null) return 0;
    long units = held.get("capacity_delta", Long.class);
    byte[] proof =
        ("account-gameplay-admission-expiry-settlement/v1:"
                + settlement.settlementId()
                + ":"
                + settlement.transitionId()
                + ":"
                + settlement.lease().sha256())
            .getBytes(StandardCharsets.US_ASCII);
    int usage =
        dsl.execute(
            "UPDATE account_tenant_capacity_usage SET held_units = held_units - ?,"
                + " usage_revision = usage_revision + 1"
                + " WHERE tenant_uuid = ? AND owner_service = ? AND held_units >= ?",
            units,
            tenantId,
            OWNER_SERVICE,
            units);
    // Retained no-commit evidence stays; otherwise this settlement is that evidence.
    int released =
        dsl.execute(
            "UPDATE account_tenant_capacity_reservations SET state = 'RELEASED',"
                + " execution_status = 'NOT_EXECUTED_AFTER_AUTHORIZATION',"
                + " owner_readback = COALESCE(owner_readback, ?),"
                + " owner_readback_digest = COALESCE(owner_readback_digest,"
                + " encode(sha256(?), 'hex')), reservation_fence = reservation_fence + 1,"
                + " recovery_owner = ?, recovery_claim_fence = recovery_claim_fence + 1,"
                + " recovery_claim_expires_at = clock_timestamp() + INTERVAL '15 seconds',"
                + " next_reconcile_at = NULL"
                + " WHERE tenant_uuid = ? AND request_id = ? AND admission_id = ?"
                + " AND owner_service = ? AND state = 'RESERVED'",
            proof,
            proof,
            settlement.settlementId(),
            tenantId,
            requestId,
            settlement.transitionId(),
            OWNER_SERVICE);
    if (usage != 1 || released != 1) throw no();
    return units;
  }

  private void requireExpired(
      net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence lease) {
    Boolean expired =
        dsl.fetchSingle(
                "SELECT ? <= floor(extract(epoch FROM clock_timestamp()) * 1000) AS expired",
                Long.parseLong((String) lease.carrier().get("expiresAt")))
            .get("expired", Boolean.class);
    if (!Boolean.TRUE.equals(expired)) throw no();
  }

  private static IllegalStateException no() {
    return new IllegalStateException("Expired admission settlement is unavailable");
  }
}
