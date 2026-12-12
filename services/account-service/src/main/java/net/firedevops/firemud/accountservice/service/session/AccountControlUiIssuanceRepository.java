package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl.ControlUiPrimaryIdentity;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Genuine durable control-ui owner state. No caller-provided registry or evidence is accepted. */
public class AccountControlUiIssuanceRepository {
  private static final String TABLE = "account_control_ui_issuance_operations";
  private static final int REPLAY_LOCK_TIMEOUT_MILLIS = 750;
  private static final int REVOCATION_STATEMENT_TIMEOUT_MILLIS = 750;
  static final long MAX_REDIS_SAFE_INTEGER = 9_007_199_254_740_991L;
  private static final JsonMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .build();
  private static final Pattern TRANSACTION_ID = Pattern.compile("[1-9][0-9]{0,19}");
  private final DSLContext dsl;

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = {"EI_EXPOSE_REP2", "CT_CONSTRUCTOR_THROW"},
      justification =
          "Preserve the required internal DSLContext precondition; package-private persistence"
              + " seams support historical test fixtures without a runtime schema fallback.")
  public AccountControlUiIssuanceRepository(DSLContext dsl) {
    this.dsl = Objects.requireNonNull(dsl);
  }

  Stored findRequest(UUID requestId) {
    requireTransaction();
    Record row = dsl.fetchOne("SELECT * FROM " + TABLE + " WHERE request_id = ?", requestId);
    return row == null ? null : decodeStored(row);
  }

  /** Serialize the bounded credential-replay budget without locking an Account source row. */
  void lockReplayRequest(UUID requestId) {
    requireTransaction();
    Objects.requireNonNull(requestId);
    withReplayLockTimeout(() ->
        dsl.fetch(
            "SELECT pg_advisory_xact_lock(hashtextextended(?::text, ?))",
            requestId,
            "control-ui-issuance-replay".hashCode()));
  }

  private <T> T withReplayLockTimeout(Supplier<T> statement) {
    Integer previous =
        dsl.fetchSingle(
                "SELECT setting::integer FROM pg_catalog.pg_settings"
                    + " WHERE name = 'lock_timeout' AND unit = 'ms'")
            .get(0, Integer.class);
    if (previous == null || previous < 0) throw denied();
    boolean override = previous == 0 || previous > REPLAY_LOCK_TIMEOUT_MILLIS;
    if (override) setReplayLockTimeout(REPLAY_LOCK_TIMEOUT_MILLIS);
    T result = statement.get();
    // A failed lock statement aborts this transaction, clearing the local setting on rollback.
    // On success restore the prior budget without releasing transaction-owned locks.
    if (override) setReplayLockTimeout(previous);
    return result;
  }

  private void setReplayLockTimeout(int milliseconds) {
    dsl.fetch("SELECT set_config('lock_timeout', ?, true)", milliseconds + "ms");
  }

  int countReplayFailures(Stored original) {
    requireTransaction();
    Record row =
        dsl.fetchOne(
            "SELECT count(*)::integer AS failures FROM account_control_ui_issuance_replay_failures"
                + " WHERE operation_id = ? AND request_id = ?",
            original.operationId,
            original.requestId);
    Integer failures = row == null ? null : row.get("failures", Integer.class);
    if (failures == null || failures < 0 || failures > 5) throw denied();
    return failures;
  }

  void recordReplayFailure(Stored original) {
    requireTransaction();
    int next = countReplayFailures(original) + 1;
    if (next > 5) throw denied();
    // The foreign-key check can wait for a lock on the exact issuance row.
    int inserted =
        withReplayLockTimeout(() ->
            dsl.execute(
                "INSERT INTO account_control_ui_issuance_replay_failures"
                    + " (operation_id, request_id, failure_number) VALUES (?, ?, ?)",
                original.operationId,
                original.requestId,
                next));
    if (inserted != 1) throw denied();
  }

  Stored findToken(String tokenHash) {
    requireTransaction();
    Record row = dsl.fetchOne("SELECT * FROM " + TABLE + " WHERE token_hash = ?", tokenHash);
    return row == null ? null : decodeStored(row);
  }

  Stored findTokenJti(UUID tokenJti) {
    requireTransaction();
    Objects.requireNonNull(tokenJti, "control-ui token jti is required");
    Record row = dsl.fetchOne("SELECT * FROM " + TABLE + " WHERE token_jti = ?", tokenJti);
    return row == null ? null : decodeStored(row);
  }

  /** Account-owned linearization from the caller's existing current-source transaction. */
  public OwnerLinearization captureOwnerLinearization() {
    requireTransaction();
    Record row =
        dsl.fetchOne(
            "SELECT pg_current_xact_id()::TEXT AS xid, "
                + "nextval('account_control_ui_source_fence') AS fence");
    String transactionId = row == null ? null : row.get("xid", String.class);
    Long sourceFence = row == null ? null : row.get("fence", Long.class);
    if (transactionId == null
        || !TRANSACTION_ID.matcher(transactionId).matches()
        || sourceFence == null
        || sourceFence <= 0L) {
      throw denied();
    }
    return new OwnerLinearization(transactionId, sourceFence);
  }

  Stored prepare(
      UUID requestId,
      String caller,
      UUID callerContextId,
      String macKeyId,
      String digest,
      ControlUiPrimaryIdentity authenticated,
      AccountControlUiAuthority.Snapshot source,
      AccountControlUiSignerOwner.Capture signer,
      Instant issuedAt,
      long sessionSafetyMarginMillis) {
    requireTransaction();
    if (!authenticated.accountId().equals(source.actor())) {
      throw denied();
    }
    UUID operationId = UUID.randomUUID();
    UUID jti = UUID.randomUUID();
    Instant expiry = issuedAt.plusSeconds(300);
    long cleanupDeadlineMillis =
        checkedCleanupDeadlineMillis(expiry.toEpochMilli(), sessionSafetyMarginMillis);
    Instant recovery = issuedAt.plusSeconds(60);
    var spec =
        new AccountControlUiSigningSpec(operationId, requestId, jti, source, issuedAt, expiry);
    var scopeKind = source.scopeKind();
    Optional<UUID> optionalTenantId = source.optionalTenantId();
    if (scopeKind == null
        || optionalTenantId == null
        || ((scopeKind == AccountControlUiAuthority.ScopeKind.TENANT)
            != optionalTenantId.isPresent())) {
      throw denied();
    }
    if (scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT
        && (!Map.of().equals(source.authorityTuple().get("tenantAuthorityGeneration"))
            || !Map.of().equals(source.authorityTuple().get("membershipAuthorityGeneration"))
            || !source.membershipVersion().isEmpty()
            || !source.scopedRoles().isEmpty())) {
      throw denied();
    }
    OwnerLinearization linearization = captureOwnerLinearization();
    String xid = linearization.transactionId();
    long fence = linearization.sourceFence();
    Map<String, Object> ref =
        Map.of(
            "bundleVersion",
            "1",
            "sourceVersion",
            xid,
            "sourceFence",
            Long.toString(fence),
            "linearization",
            xid);
    Map<String, Object> operation =
        Map.of(
            "operationId",
            operationId.toString(),
            "requestId",
            requestId.toString(),
            "requestDigest",
            digest,
            "callerWorkload",
            caller,
            "callerContextId",
            callerContextId.toString(),
            "accountId",
            source.actor().toString());
    var bundle = new LinkedHashMap<String, Object>();
    bundle.put("schema", "account-auth-evidence-bundle/v1");
    bundle.put("bundleRef", ref);
    bundle.put("snapshotIdentity", hash(source.evidence()));
    bundle.put(
        "evaluationIdentity",
        hash(
            AccountControlUiAuthority.canonical(
                Map.of(
                    "operation",
                    operation,
                    "claims",
                    spec.claims(),
                    "bundleRef",
                    ref,
                    "snapshotIdentity",
                    hash(source.evidence())))));
    bundle.put("issuer", "firemud-account-service");
    bundle.put("profile", "control-ui");
    bundle.put("audience", "control-ui");
    bundle.put("scope", scope(source, scopeKind, optionalTenantId));
    bundle.put("operation", operation);
    bundle.put(
        "tokenIdentity",
        Map.of(
            "jti",
            jti.toString(),
            "tokenGeneration",
            1,
            "iat",
            issuedAt.getEpochSecond(),
            "nbf",
            issuedAt.getEpochSecond(),
            "exp",
            expiry.getEpochSecond()));
    bundle.put("authorityTuple", source.authorityTuple());
    bundle.put("membershipVersion", source.membershipVersion());
    bundle.put("issuanceFence", source.issuanceFence());
    Map<String, Object> versions = new LinkedHashMap<>();
    source.sources().forEach(value -> versions.put(value.key(), value.sourceVersion()));
    bundle.put("authoritySourceVersions", Map.copyOf(versions));
    bundle.put("accountIdentitySource", source.accountIdentitySource());
    bundle.put("outboxCheckpoints", source.outboxCheckpoints());
    bundle.put(
        "roleEvidence",
        Map.of(
            "scopedRoles",
            spec.claims().get("scopedRoles"),
            "freshnessSource",
            hash(source.evidence())));
    int inserted =
        insertPrepared(
            new Object[] {
              requestId,
              operationId,
              jti,
              source.actor(),
              optionalTenantId.orElse(null),
              scopeKind.name(),
              caller,
              callerContextId,
              macKeyId,
              digest,
              AccountControlUiAuthority.canonical(spec.claims()),
              source.evidence(),
              AccountControlUiAuthority.canonical(bundle),
              signer.receipt(),
              issuedAt.getEpochSecond(),
              expiry.getEpochSecond(),
              cleanupDeadlineMillis,
              OffsetDateTime.ofInstant(recovery, java.time.ZoneOffset.UTC)
            });
    Stored stored = findRequest(requestId);
    if (inserted != 1 || stored == null || !operationId.equals(stored.operationId)) {
      throw denied();
    }
    // The complete fixed-width digest field permits both final registry sizes to be checked now,
    // before any private signing or Coordination mutation. No placeholder is retained as evidence.
    registry(stored, signer, "0".repeat(64), false);
    registry(stored, signer, "0".repeat(64), true);
    return stored;
  }

  // Package-scoped persistence seams keep historical schema fixtures out of the runtime path.
  int insertPrepared(Object[] values) {
    return dsl.execute(
        "INSERT INTO "
            + TABLE
            + " (request_id, operation_id, token_jti, account_uuid, tenant_uuid,"
            + " authorization_scope, caller_workload, caller_context_id, request_mac_key_id,"
            + " request_digest, claims_payload, source_payload, bundle_payload, signer_receipt,"
            + " issued_at_epoch_second, expires_at_epoch_second,"
            + " registry_cleanup_deadline_epoch_millis, recovery_expires_at, status) VALUES (?, ?,"
            + " ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, 'PREPARED') ON"
            + " CONFLICT (request_id) DO NOTHING",
        values);
  }

  Stored decodeStored(Record row) {
    return new Stored(row);
  }

  private static Map<String, Object> scope(
      AccountControlUiAuthority.Snapshot source,
      AccountControlUiAuthority.ScopeKind scopeKind,
      Optional<UUID> tenantId) {
    if (scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
      if (tenantId.isPresent()) {
        throw denied();
      }
      return Map.of(
          "kind",
          "ACCOUNT",
          "accountId",
          source.actor().toString(),
          "tenantIds",
          java.util.List.of());
    }
    UUID tenant = tenantId.orElseThrow(AccountControlUiIssuanceRepository::denied);
    if (!tenant.equals(source.tenant())) {
      throw denied();
    }
    return Map.of(
        "kind", "TENANT",
        "accountId", source.actor().toString(),
        "tenantIds", java.util.List.of(tenant.toString()));
  }

  Stored bindCandidate(
      Stored original,
      String tokenHash,
      byte[] envelope,
      byte[] binding,
      AccountControlUiSignerOwner.Capture signer) {
    requireTransaction();
    Stored current = lockExact(original);
    requireNotDurablyDenied(current);
    if (!Arrays.equals(current.signerReceipt, signer.receipt())) throw denied();
    if ("CANDIDATE".equals(current.status) || "COMMITTED".equals(current.status)) {
      // Exact retry lost the transition. Only the existing envelope may now be recovered.
      return current;
    }
    if (!"PREPARED".equals(current.status)) throw denied();
    byte[] pending = registry(current, signer, tokenHash, false);
    byte[] active = registry(current, signer, tokenHash, true);
    dsl.execute(
        "INSERT INTO account_control_ui_response_envelopes (operation_id, encrypted_response,"
            + " owner_binding, recovery_expires_at) VALUES (?, ?, ?, ?::timestamptz)",
        current.operationId,
        envelope,
        binding,
        OffsetDateTime.ofInstant(current.recoveryExpiry, java.time.ZoneOffset.UTC));
    if (dsl.execute(
            "UPDATE "
                + TABLE
                + " SET status = 'CANDIDATE', token_hash = ?, pending_registry = ?, active_registry"
                + " = ? WHERE operation_id = ? AND status = 'PREPARED'",
            tokenHash,
            pending,
            active,
            current.operationId)
        != 1) {
      throw denied();
    }
    return findRequest(current.requestId);
  }

  Committed commit(Stored original, AccountControlUiCoordination.Receipt pending) {
    requireTransaction();
    Stored current = lockExact(original);
    requireNotDurablyDenied(current);
    boolean alreadyCommitted = "COMMITTED".equals(current.status);
    if ((!alreadyCommitted && !"CANDIDATE".equals(current.status))
        || !Objects.equals(current.tokenHash, pending.tokenHash)
        || current.pendingRegistry == null
        || !hash(current.pendingRegistry).equals(pending.recordDigest)
        || current.expiryMillis() != pending.expiryMillis) {
      throw denied();
    }
    if (alreadyCommitted) {
      // Another exact retry committed after this caller obtained its pending readback.
      return new Committed(current);
    }
    byte[] receipt =
        AccountControlUiAuthority.canonical(
            Map.of(
                "schema",
                "account-control-ui-pending-readback/v1",
                "tokenHash",
                pending.tokenHash,
                "recordDigest",
                pending.recordDigest,
                "expiryMillis",
                pending.expiryMillis,
                "aclIdentity",
                "account_coord_app",
                "localAofCount",
                pending.localAof,
                "replicaAofCount",
                pending.replicas));
    if (dsl.execute(
            "UPDATE "
                + TABLE
                + " SET status = 'COMMITTED', pending_receipt = ?, committed_at = CURRENT_TIMESTAMP"
                + " WHERE operation_id = ? AND status = 'CANDIDATE'",
            receipt,
            current.operationId)
        != 1) {
      throw denied();
    }
    return requireCommitted(findRequest(current.requestId));
  }

  boolean isDurablyRevoked(Stored original) {
    var current = readExact(original, false);
    return "REVOKING".equals(current.status) || "REVOKED".equals(current.status);
  }

  Committed requireCommitted(Stored original) {
    Stored current = lockExact(original);
    requireNotDurablyDenied(current);
    if (!"COMMITTED".equals(current.status)) {
      throw denied();
    }
    return new Committed(current);
  }

  /** Durable non-authorizing intent precedes any external revocation; no source recapture. */
  Stored beginRecoveryFailure(Stored original) {
    Stored current = lockExact(original);
    if (java.util.List.of("FAILED", "REVOKING", "REVOKED").contains(current.status)) {
      return current;
    }
    String next = current.tokenHash == null ? "FAILED" : "REVOKING";
    if (dsl.execute(
            "UPDATE "
                + TABLE
                + " SET status = ?, recovery_failed_at = CURRENT_TIMESTAMP"
                + " WHERE operation_id = ? AND status = ?",
            next,
            current.operationId,
            current.status)
        != 1) {
      throw denied();
    }
    return findRequest(current.requestId);
  }

  void boundRevocationMaintenanceQueries() {
    requireTransaction();
    Integer previous =
        dsl.fetchSingle(
                "SELECT setting::integer FROM pg_catalog.pg_settings"
                    + " WHERE name = 'statement_timeout' AND unit = 'ms'")
            .get(0, Integer.class);
    if (previous == null || previous < 0) throw denied();
    if (previous == 0 || previous > REVOCATION_STATEMENT_TIMEOUT_MILLIS) {
      dsl.fetch(
          "SELECT set_config('statement_timeout', ?, true)",
          REVOCATION_STATEMENT_TIMEOUT_MILLIS + "ms");
    }
  }

  /** One already-durable, non-authorizing intent. Never holds SQL across Coordination. */
  Stored nextDurableRevocation(UUID after, long nowMillis) {
    requireTransaction();
    String eligible =
        "SELECT * FROM "
            + TABLE
            + " WHERE status = 'REVOKING'"
            + " AND registry_cleanup_deadline_epoch_millis > ?";
    Record row =
        after == null
            ? dsl.fetchOne(eligible + " ORDER BY operation_id LIMIT 1", nowMillis)
            : dsl.fetchOne(
                eligible + " AND operation_id > ? ORDER BY operation_id LIMIT 1", nowMillis, after);
    return row == null ? null : decodeStored(row);
  }

  void finishRecoveryFailure(Stored original, AccountControlUiCoordination.Receipt receipt) {
    Stored current = lockExact(original);
    if (!"REVOKING".equals(current.status)
        || !Objects.equals(current.tokenHash, receipt.tokenHash)
        || !hash(revokedRegistry(current)).equals(receipt.recordDigest)
        || current.expiryMillis() != receipt.expiryMillis) {
      throw denied();
    }
    byte[] evidence =
        AccountControlUiAuthority.canonical(
            Map.of(
                "schema",
                "account-control-ui-revoked-readback/v1",
                "tokenHash",
                receipt.tokenHash,
                "recordDigest",
                receipt.recordDigest,
                "expiryMillis",
                receipt.expiryMillis,
                "aclIdentity",
                "account_coord_app",
                "localAofCount",
                receipt.localAof,
                "replicaAofCount",
                receipt.replicas));
    if (dsl.execute(
            "UPDATE "
                + TABLE
                + " SET status = 'REVOKED', revocation_receipt = ?"
                + " WHERE operation_id = ? AND status = 'REVOKING'",
            evidence,
            current.operationId)
        != 1) {
      throw denied();
    }
  }

  static byte[] revokedRegistry(Stored original) {
    if (!"REVOKING".equals(original.status)) {
      throw denied();
    }
    var record = new LinkedHashMap<String, Object>(object(original.pendingRegistry));
    record.put("state", "revoked");
    record.put("registryVersion", 3);
    return AccountControlUiAuthority.canonical(record);
  }

  Envelope envelope(Stored original) {
    requireTransaction();
    Record value =
        dsl.fetchOne(
            "SELECT encrypted_response, owner_binding, recovery_expires_at"
                + " FROM account_control_ui_response_envelopes WHERE operation_id = ?",
            original.operationId);
    if (value == null) {
      return null;
    }
    if (!value
        .get("recovery_expires_at", OffsetDateTime.class)
        .toInstant()
        .equals(original.recoveryExpiry)) {
      return null;
    }
    return new Envelope(
        value.get("encrypted_response", byte[].class), value.get("owner_binding", byte[].class));
  }

  private static void requireNotDurablyDenied(Stored current) {
    if (java.util.List.of("FAILED", "REVOKING", "REVOKED").contains(current.status)) {
      throw new AccountControlUiIssuanceService.PermanentRecoveryDenialException();
    }
  }

  private Stored lockExact(Stored original) {
    return readExact(original, true);
  }

  private Stored readExact(Stored original, boolean lock) {
    requireTransaction();
    Record row =
        dsl.fetchOne(
            "SELECT * FROM " + TABLE + " WHERE operation_id = ?" + (lock ? " FOR UPDATE" : ""),
            original.operationId);
    if (row == null) {
      throw denied();
    }
    Stored current = decodeStored(row);
    if (!original.requestId.equals(current.requestId)
        || original.scopeKind != current.scopeKind
        || !Objects.equals(original.tenantId, current.tenantId)
        || !Arrays.equals(original.claims, current.claims)
        || !Arrays.equals(original.sources, current.sources)
        || !Arrays.equals(original.bundle, current.bundle)
        || !Arrays.equals(original.signerReceipt, current.signerReceipt)
        || !original.requestDigest.equals(current.requestDigest)) {
      throw denied();
    }
    return current;
  }

  private static byte[] registry(
      Stored value, AccountControlUiSignerOwner.Capture signer, String tokenHash, boolean active) {
    var claims = object(value.claims);
    var bundle = object(value.bundle);
    var result = new LinkedHashMap<String, Object>();
    result.put("schemaVersion", 1);
    result.put("registryVersion", active ? 2 : 1);
    result.put("tokenHash", tokenHash);
    result.put("kid", signer.kid());
    result.put("signerGeneration", signer.generation());
    result.put("issuer", "firemud-account-service");
    result.put("profile", "control-ui");
    result.put("type", "control-ui");
    result.put("audience", "control-ui");
    for (String field :
        java.util.List.of(
            "accountId",
            "jti",
            "iat",
            "nbf",
            "exp",
            "tokenGeneration",
            "authorityTuple",
            "membershipVersion",
            "issuanceFence")) {
      result.put(field, claims.get(field));
    }
    result.put("operationId", value.operationId.toString());
    result.put("requestId", value.requestId.toString());
    result.put("requestDigest", value.requestDigest);
    result.put("state", active ? "active" : "pending");
    result.put("registryCleanupDeadlineEpochMillis", value.expiryMillis());
    result.put("authoritySourceVersions", bundle.get("authoritySourceVersions"));
    var reference = new LinkedHashMap<String, Object>();
    @SuppressWarnings("unchecked")
    var bundleRef = (Map<String, Object>) bundle.get("bundleRef");
    reference.putAll(bundleRef);
    reference.put("canonicalSha256", hash(value.bundle));
    result.put("authEvidenceBundle", Map.copyOf(reference));
    result.put("originalSignerReceiptDigest", hash(value.signerReceipt));
    byte[] bytes = AccountControlUiAuthority.canonical(result);
    if (bytes.length > 32768) {
      throw denied();
    }
    return bytes;
  }

  static Map<String, Object> object(byte[] bytes) {
    try {
      return JSON.readValue(new String(bytes, StandardCharsets.UTF_8), new TypeReference<>() {});
    } catch (RuntimeException failure) {
      throw denied();
    }
  }

  static String hash(byte[] bytes) {
    return AccountControlUiCoordination.digest("SHA-256", bytes);
  }

  static long checkedCleanupDeadlineMillis(long tokenExpiryMillis, long marginMillis) {
    if (tokenExpiryMillis <= 0L || marginMillis < 0L) {
      throw denied();
    }
    try {
      long deadline = Math.addExact(tokenExpiryMillis, marginMillis);
      if (deadline > MAX_REDIS_SAFE_INTEGER) {
        throw denied();
      }
      return deadline;
    } catch (ArithmeticException malformed) {
      throw denied();
    }
  }

  private void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw denied();
    }
    dsl.connection(connection -> {
      if (connection.getAutoCommit()
          || connection.isReadOnly()
          || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED) {
        throw denied();
      }
    });
  }

  static final class Stored {
    final UUID requestId, operationId, jti, accountId, tenantId, callerContextId;
    final AccountControlUiAuthority.ScopeKind scopeKind;
    final String caller, requestMacKeyId, requestDigest, status, tokenHash;
    final byte[] claims, sources, bundle, signerReceipt, pendingRegistry, activeRegistry;
    final Instant issuedAt, expiresAt, recoveryExpiry;
    final Long registryCleanupDeadlineEpochMillis;

    Stored(Record row) {
      requestId = row.get("request_id", UUID.class);
      operationId = row.get("operation_id", UUID.class);
      jti = row.get("token_jti", UUID.class);
      accountId = row.get("account_uuid", UUID.class);
      scopeKind = scopeKind(row);
      tenantId = tenantId(row, scopeKind);
      callerContextId = row.get("caller_context_id", UUID.class);
      caller = row.get("caller_workload", String.class);
      requestMacKeyId = row.get("request_mac_key_id", String.class);
      requestDigest = row.get("request_digest", String.class);
      status = row.get("status", String.class);
      tokenHash = row.get("token_hash", String.class);
      claims = row.get("claims_payload", byte[].class);
      sources = row.get("source_payload", byte[].class);
      bundle = row.get("bundle_payload", byte[].class);
      signerReceipt = row.get("signer_receipt", byte[].class);
      pendingRegistry = row.get("pending_registry", byte[].class);
      activeRegistry = row.get("active_registry", byte[].class);
      issuedAt = Instant.ofEpochSecond(row.get("issued_at_epoch_second", Long.class));
      expiresAt = Instant.ofEpochSecond(row.get("expires_at_epoch_second", Long.class));
      registryCleanupDeadlineEpochMillis =
          row.get("registry_cleanup_deadline_epoch_millis", Long.class);
      recoveryExpiry = row.get("recovery_expires_at", OffsetDateTime.class).toInstant();
    }

    private static AccountControlUiAuthority.ScopeKind scopeKind(Record row) {
      String value = row.get("authorization_scope", String.class);
      try {
        return AccountControlUiAuthority.decodeScope(value);
      } catch (IllegalArgumentException malformed) {
        throw denied();
      }
    }

    private static UUID tenantId(Record row, AccountControlUiAuthority.ScopeKind scopeKind) {
      UUID value = row.get("tenant_uuid", UUID.class);
      try {
        return AccountControlUiAuthority.decodeScopedTenant(scopeKind, value);
      } catch (IllegalArgumentException malformed) {
        throw denied();
      }
    }

    public AccountControlUiAuthority.ScopeKind scopeKind() {
      return scopeKind;
    }

    public Optional<UUID> optionalTenantId() {
      return Optional.ofNullable(tenantId);
    }

    public UUID tenantId() {
      if (scopeKind != AccountControlUiAuthority.ScopeKind.TENANT) {
        throw denied();
      }
      return tenantId;
    }

    long expiryMillis() {
      Long deadline = registryCleanupDeadlineEpochMillis;
      if (deadline == null || deadline > MAX_REDIS_SAFE_INTEGER) {
        throw denied();
      }
      try {
        if (deadline < expiresAt.toEpochMilli()) {
          throw denied();
        }
      } catch (ArithmeticException malformed) {
        throw denied();
      }
      return deadline;
    }

    @Override
    public String toString() {
      return "AccountControlUiIssuanceRepository.Stored[redacted]";
    }
  }

  public record OwnerLinearization(String transactionId, long sourceFence) {
    public OwnerLinearization {
      if (transactionId == null
          || !TRANSACTION_ID.matcher(transactionId).matches()
          || sourceFence <= 0L) {
        throw denied();
      }
    }
  }

  public static final class Committed {
    final Stored stored;

    private Committed(Stored stored) {
      this.stored = stored;
    }

    public String tokenHash() {
      return stored.tokenHash;
    }

    public byte[] pendingRegistry() {
      return stored.pendingRegistry.clone();
    }

    public byte[] activeRegistry() {
      return stored.activeRegistry.clone();
    }

    public long expiryMillis() {
      return stored.expiryMillis();
    }

    @Override
    public String toString() {
      return "AccountControlUiIssuanceRepository.Committed[redacted]";
    }
  }

  record Envelope(byte[] encrypted, byte[] binding) {
    Envelope {
      encrypted = encrypted.clone();
      binding = binding.clone();
    }

    @Override
    public byte[] encrypted() {
      return encrypted.clone();
    }

    @Override
    public byte[] binding() {
      return binding.clone();
    }
  }

  private static IllegalStateException denied() {
    return new IllegalStateException("Exact Account control-ui issuance owner evidence required");
  }
}
