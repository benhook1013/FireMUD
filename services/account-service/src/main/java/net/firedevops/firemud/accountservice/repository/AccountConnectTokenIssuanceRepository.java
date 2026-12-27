package net.firedevops.firemud.accountservice.repository;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.repository.ConnectTokenReceiptClassifier.Lookup;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Account's durable connect-token operations. Every method joins the caller's transaction. */
public class AccountConnectTokenIssuanceRepository {
  /** Longer than any token, so a lost answer can be fetched again until the token itself dies. */
  private static final String RECOVERY = "interval '60 seconds'";

  private static final String RECEIPT_RETENTION = "interval '30 days'";
  private static final String FIELDS =
      "op.operation_id,op.account_uuid,op.status,op.token_jti,op.token_hash,"
          + "op.replay_admission_fence,op.issuance_evidence,op.failure_code,op.response_recovery_expires_at";
  private final DSLContext dsl;

  @SuppressFBWarnings(
      value = {"CT_CONSTRUCTOR_THROW", "EI_EXPOSE_REP2"},
      justification =
          "Required-collaborator failure is intentional; the injected DSLContext is internal.")
  public AccountConnectTokenIssuanceRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  /** Retains the exact request once and returns its locked operation, new or old. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Operation claim(Lookup request, String bootstrapHash) {
    dsl.execute(
        "INSERT INTO connect_token_issuance_operation (operation_id,account_uuid,tenant_uuid,"
            + "connect_scope_id,request_id,request_digest_version,request_digest,status,bootstrap_token_hash,response_recovery_expires_at,receipt_retain_until)"
            + " VALUES (?,?,?,?,?,?,?,'PENDING',?,date_trunc('milliseconds',CURRENT_TIMESTAMP)+"
            + RECOVERY
            + ",CURRENT_TIMESTAMP+"
            + RECEIPT_RETENTION
            + ") ON CONFLICT (account_uuid,tenant_uuid,connect_scope_id,request_id) DO NOTHING",
        UUID.randomUUID(),
        request.accountId(),
        request.tenantId(),
        request.connectScopeId(),
        request.requestId(),
        request.digestVersion(),
        request.requestDigest(),
        bootstrapHash);
    return lock(request, bootstrapHash);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Operation lock(Lookup request, String bootstrapHash) {
    return findLocked(request, bootstrapHash)
        .orElseThrow(() -> new IllegalStateException("Exact Connect operation is unavailable"));
  }

  /** Reads a retained operation without creating a request. Its exact digest must still match. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Operation> findLocked(Lookup request, String bootstrapHash) {
    Record row =
        dsl.fetchOne(
            "SELECT "
                + FIELDS
                + ",op.request_digest_version,op.request_digest,op.bootstrap_token_hash"
                + " FROM connect_token_issuance_operation op WHERE op.account_uuid=? AND"
                + " op.tenant_uuid=? AND op.connect_scope_id=? AND op.request_id=? FOR UPDATE",
            request.accountId(),
            request.tenantId(),
            request.connectScopeId(),
            request.requestId());
    if (row == null) return Optional.empty();
    if (!Objects.equals(row.get("request_digest_version", Integer.class), request.digestVersion())
        || !request.requestDigest().equals(row.get("request_digest", String.class))
        || !Objects.equals(bootstrapHash, row.get("bootstrap_token_hash", String.class))) {
      throw new net.firedevops.firemud.accountservice.service.exception.AuthenticationException(
          "IDEMPOTENCY_CONFLICT", "Connect request identity conflicts");
    }
    return Optional.of(operation(row));
  }

  /** A deterministic refusal has no token or exchange; retain its authenticated envelope once. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void failJoinRequired(Operation pending, Envelope envelope, byte[] evidence) {
    int stored =
        dsl.execute(
            "INSERT INTO connect_token_response_envelope (operation_id,encryption_key_id,"
                + "encryption_version,encrypted_response,authenticated_binding) VALUES (?,?,1,?,?)",
            pending.operationId(),
            envelope.keyringId(),
            envelope.ciphertext(),
            envelope.binding());
    int failed =
        dsl.execute(
            "UPDATE connect_token_issuance_operation SET"
                + " status='FAILED',failure_code='JOIN_REQUIRED',reconciliation_blocked=FALSE,reconciliation_evidence=?"
                + " WHERE operation_id=? AND status='PENDING'",
            evidence,
            pending.operationId());
    if (stored != 1 || failed != 1) {
      throw new IllegalStateException("Connect refusal was not committed exactly once");
    }
  }

  /** Records the encrypted answer and the committed evidence together. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void commit(
      Operation pending,
      UUID tokenJti,
      String tokenHash,
      Instant acceptUntil,
      long replayAdmissionFence,
      byte[] evidence,
      Envelope envelope) {
    int stored =
        dsl.execute(
            "INSERT INTO connect_token_response_envelope (operation_id,encryption_key_id,"
                + "encryption_version,encrypted_response,authenticated_binding) VALUES (?,?,1,?,?)",
            pending.operationId(),
            envelope.keyringId(),
            envelope.ciphertext(),
            envelope.binding());
    int committed =
        dsl.execute(
            "UPDATE connect_token_issuance_operation SET"
                + " status='COMMITTED',token_jti=?,token_hash=?,browser_accept_until=CAST(? AS"
                + " TIMESTAMPTZ),replay_admission_fence=?,issuance_evidence=? WHERE operation_id=?"
                + " AND status='PENDING'",
            tokenJti,
            tokenHash,
            acceptUntil.atOffset(java.time.ZoneOffset.UTC),
            replayAdmissionFence,
            evidence,
            pending.operationId());
    if (stored != 1 || committed != 1) {
      throw new IllegalStateException("Connect operation was not committed exactly once");
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Envelope envelope(Operation committed) {
    Record row =
        dsl.fetchOne(
            "SELECT encryption_key_id,encrypted_response,authenticated_binding "
                + "FROM connect_token_response_envelope WHERE operation_id=?",
            committed.operationId());
    if (row == null) throw new IllegalStateException("Committed Connect response is unavailable");
    return new Envelope(
        row.get("encryption_key_id", String.class),
        row.get("encrypted_response", byte[].class),
        row.get("authenticated_binding", byte[].class));
  }

  /**
   * Uses one committed token for one LOGIN. Empty when it was already used, is too old, or Account
   * has since ended this player's earlier sign-ins.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<Operation> exchange(UUID accountId, UUID tokenJti, UUID loginRequestId) {
    // The Account row is already locked, in the same order as its authority writers.
    Record row =
        dsl.fetchOne(
            "SELECT "
                + FIELDS
                + " FROM connect_token_issuance_operation op JOIN account_authority_issuance_fences"
                + " f ON f.account_uuid=op.account_uuid WHERE op.token_jti=? AND op.account_uuid=?"
                + " AND op.status='COMMITTED' AND op.bootstrap_token_hash IS NOT NULL AND"
                + " op.browser_accept_until>clock_timestamp() AND NOT EXISTS (SELECT 1 FROM"
                + " browser_bootstrap_logout b WHERE b.token_hash=op.bootstrap_token_hash AND"
                + " b.account_uuid=op.account_uuid) AND"
                + " op.response_recovery_expires_at>clock_timestamp() AND"
                + " op.issuance_fence_capture_value=f.issuance_fence AND"
                + " op.issuance_fence_capture_source_version=f.source_version FOR UPDATE OF op",
            tokenJti,
            accountId);
    if (row == null) return Optional.empty();
    Operation operation = operation(row);
    int used =
        dsl.execute(
            "INSERT INTO connect_token_login_exchange (operation_id,login_request_id) "
                + "VALUES (?,?) ON CONFLICT DO NOTHING",
            operation.operationId(),
            loginRequestId);
    return used == 1 ? Optional.of(operation) : Optional.empty();
  }

  private static Operation operation(Record row) {
    return new Operation(
        row.get("operation_id", UUID.class),
        row.get("account_uuid", UUID.class),
        row.get("status", String.class),
        row.get("token_jti", UUID.class),
        row.get("token_hash", String.class),
        row.get("replay_admission_fence", Long.class),
        row.get("issuance_evidence", byte[].class),
        row.get("failure_code", String.class),
        row.get("response_recovery_expires_at", OffsetDateTime.class).toInstant());
  }

  /** Token fields are null until {@code COMMITTED}. */
  public record Operation(
      UUID operationId,
      UUID accountId,
      String status,
      UUID tokenJti,
      String tokenHash,
      Long replayAdmissionFence,
      byte[] evidence,
      String failureCode,
      Instant recoveryExpiresAt) {
    public Operation {
      evidence = evidence == null ? null : evidence.clone();
    }

    public boolean committed() {
      return "COMMITTED".equals(status);
    }

    @Override
    public byte[] evidence() {
      return evidence == null ? null : evidence.clone();
    }

    @Override
    public String toString() {
      return "ConnectTokenOperation[redacted]";
    }
  }

  public record Envelope(String keyringId, byte[] ciphertext, byte[] binding) {
    public Envelope {
      ciphertext = Arrays.copyOf(ciphertext, ciphertext.length);
      binding = Arrays.copyOf(binding, binding.length);
    }

    @Override
    public byte[] ciphertext() {
      return ciphertext.clone();
    }

    @Override
    public byte[] binding() {
      return binding.clone();
    }

    @Override
    public String toString() {
      return "ConnectTokenEnvelope[redacted]";
    }
  }
}
