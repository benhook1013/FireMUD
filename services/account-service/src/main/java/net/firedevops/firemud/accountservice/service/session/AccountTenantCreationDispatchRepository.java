package net.firedevops.firemud.accountservice.service.session;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationAdmissionOwner.PreparedResult;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationAdmissionRepository.Admitted;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationIntentRepository.OriginalIntent;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Immutable original dispatch claim. Only its inserting invocation may attempt the first send. */
final class AccountTenantCreationDispatchRepository {
  private static final String TABLE = "account_tenant_creation_dispatch_intents";
  private final DSLContext dsl;
  private final AccountTenantCreationIntentRepository intents;
  private final AccountTenantCreationAdmissionRepository admissions;
  private final AccountTenantCreationSourceOrderRepository orders;
  private final AccountControlUiIssuanceRepository issuances;
  private final AccountControlUiActorService actors;
  private final AccountTenantCreationOwnerSourceCapture capture;
  private final TransactionTemplate transactions;

  AccountTenantCreationDispatchRepository(
      DSLContext dsl,
      AccountTenantCreationIntentRepository intents,
      AccountTenantCreationAdmissionRepository admissions,
      AccountTenantCreationSourceOrderRepository orders,
      AccountControlUiIssuanceRepository issuances,
      AccountControlUiActorService actors,
      AccountTenantCreationOwnerSourceCapture capture,
      PlatformTransactionManager manager) {
    this.dsl = Objects.requireNonNull(dsl);
    this.intents = Objects.requireNonNull(intents);
    this.admissions = Objects.requireNonNull(admissions);
    this.orders = Objects.requireNonNull(orders);
    this.issuances = Objects.requireNonNull(issuances);
    this.actors = Objects.requireNonNull(actors);
    this.capture = Objects.requireNonNull(capture);
    transactions = new TransactionTemplate(Objects.requireNonNull(manager));
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(5);
  }

  boolean hasClaim(UUID operation) {
    outsideSql();
    return Boolean.TRUE.equals(transactions.execute(status -> row(operation) != null));
  }

  Original readOriginal(UUID operation) {
    outsideSql();
    return Objects.requireNonNull(transactions.execute(status -> read(operation).original));
  }

  boolean isDispatchWindowClosed(Original original) {
    outsideSql();
    Objects.requireNonNull(original);
    return Boolean.TRUE.equals(
        transactions.execute(status -> {
          Original retained = read(original.intent.creationOperationId()).original;
          if (!Arrays.equals(original.intent.requestPayload(), retained.intent.requestPayload())
              || !original.intent.requestDigest().equals(retained.intent.requestDigest())
              || !Arrays.equals(
                  original.admitted.receiptPayload(), retained.admitted.receiptPayload())
              || !original.admitted.receiptDigest().equals(retained.admitted.receiptDigest())
              || !Arrays.equals(original.holder.canonicalBytes(), retained.holder.canonicalBytes()))
            throw denied();
          // Without a claim, a concurrent first claimant may still use the original's whole
          // immutable operation window. Absence must never become an immediate close permit.
          long validBefore = retained.admitted.binding().operationDeadlineEpochMillis();
          Record claim = row(retained.intent.creationOperationId());
          if (claim != null) {
            requireRow(retained, claim);
            validBefore = claim.get("valid_before_epoch_millis", Long.class);
          }
          if (validBefore <= 0
              || validBefore > AccountTenantCreationAdmissionBinding.MAX_REDIS_SAFE_INTEGER)
            throw denied();
          Record clock = dsl.fetchOne("SELECT clock_timestamp() AS observed_at");
          OffsetDateTime observed =
              clock == null ? null : clock.get("observed_at", OffsetDateTime.class);
          if (observed == null) throw denied();
          return !observed.toInstant().isBefore(Instant.ofEpochMilli(validBefore));
        }));
  }

  void requireCompletionMode(
      Original original, AccountDevNonpaidCompletionPolicy.Operation devPolicy) {
    outsideSql();
    transactions.executeWithoutResult(status -> {
      Stored current = read(original.intent().creationOperationId());
      if (!Arrays.equals(
          original.holder().canonicalBytes(), current.original().holder().canonicalBytes()))
        throw denied();
      boolean claimed = existing(current.original());
      if (devPolicy != null && !claimed) throw denied();
      // Ordinary historical reconciliation must still observe the original
      // outcome/window when no dispatch claim exists. This branch does not
      // create a claim or send a creation request. An explicit dev mode never
      // infers its authority from an absent claim.
      AccountDevNonpaidCompletionPolicy.requireMode(dsl, current.original().intent(), devPolicy);
    });
  }

  Optional<InitialDispatch> claim(
      PreparedResult prepared,
      CapturedEnvironmentBoundary environment,
      AccountRecentReauthenticationEvidence recent) {
    return claim(prepared, environment, recent, null);
  }

  Optional<InitialDispatch> claim(
      PreparedResult prepared,
      CapturedEnvironmentBoundary environment,
      AccountRecentReauthenticationEvidence recent,
      AccountDevNonpaidCompletionPolicy.Operation devPolicy) {
    outsideSql();
    Objects.requireNonNull(prepared);
    UUID operation = prepared.admission().creationOperationId();
    Stored first = Objects.requireNonNull(transactions.execute(status -> read(operation)));
    requirePrepared(prepared, first.original);
    // Existing claims, including claims whose delivery is unknown, never acquire another send.
    if (Boolean.TRUE.equals(
        transactions.execute(status -> {
          if (!existing(first.original)) return false;
          AccountDevNonpaidCompletionPolicy.requireMode(dsl, first.original.intent(), devPolicy);
          return true;
        }))) return Optional.empty();
    String kid =
        AccountTenantCreationOwnerChecks.originalKid(
            first.issuance.signerReceipt, AccountTenantCreationDispatchRepository::denied);
    var accepted = actors.readAcceptedSignerKey(kid);
    AccountControlUiActorService.requireAcceptedSignerKey(first.issuance, accepted);
    UUID callId = UUID.randomUUID();
    Long deadline =
        transactions.execute(status -> {
          Stored current = read(operation);
          same(first, current);
          var checked =
              AccountTenantCreationOwnerChecks.captureCurrent(
                  capture,
                  orders,
                  current.original.intent,
                  current.original.admitted,
                  current.issuance,
                  current.original.holder,
                  environment,
                  recent,
                  accepted,
                  AccountTenantCreationDispatchRepository::denied);
          if (existing(current.original)) {
            AccountDevNonpaidCompletionPolicy.requireMode(
                dsl, current.original.intent(), devPolicy);
            return null;
          }
          AccountDevNonpaidCompletionPolicy.captureMode(
              dsl, current.original.intent(), devPolicy, callId);
          long validBefore =
              AccountTenantCreationOwnerChecks.currentValidBefore(
                      current.original.admitted.binding(), checked.captured())
                  .toEpochMilli();
          int inserted =
              dsl.execute(
                  "INSERT INTO "
                      + TABLE
                      + " (creation_operation_id, dispatch_call_id, authorization_binding_payload, authorization_digest, valid_before_epoch_millis)"
                      + " VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                  operation,
                  callId,
                  checked.lockedHolder().canonicalBytes(),
                  checked.lockedHolder().authorizationDigest(),
                  validBefore);
          if (inserted == 0) {
            if (devPolicy != null || !existing(current.original)) throw denied();
            return null;
          }
          if (inserted != 1) throw denied();
          return validBefore;
        });
    if (deadline == null) return Optional.empty();
    // The committed claim is independently read before returning the sole initial-send value.
    return Optional.of(
        Objects.requireNonNull(
            transactions.execute(status -> {
              Stored committed = read(operation);
              same(first, committed);
              Record row = row(operation);
              requireRow(committed.original, row);
              AccountDevNonpaidCompletionPolicy.requireMode(
                  dsl, committed.original.intent(), devPolicy);
              if (!callId.equals(row.get("dispatch_call_id", UUID.class))
                  || !deadline.equals(row.get("valid_before_epoch_millis", Long.class))
                  || orders.readSettlement(operation).isPresent()) throw denied();
              Record clock = dsl.fetchOne("SELECT clock_timestamp() AS observed_at");
              if (clock == null
                  || !Objects.requireNonNull(clock.get("observed_at", OffsetDateTime.class))
                      .toInstant()
                      .isBefore(Instant.ofEpochMilli(deadline))) throw denied();
              return new InitialDispatch(committed.original, callId, deadline);
            })));
  }

  private Stored read(UUID operation) {
    var intent =
        intents
            .readOriginal(operation)
            .orElseThrow(AccountTenantCreationDispatchRepository::denied);
    var admitted =
        admissions
            .readAdmitted(operation)
            .orElseThrow(AccountTenantCreationDispatchRepository::denied);
    var holder =
        orders.readOriginal(operation).orElseThrow(AccountTenantCreationDispatchRepository::denied);
    if (!operation.equals(intent.creationOperationId())
        || !operation.equals(admitted.binding().creationOperationId())
        || !Arrays.equals(intent.requestPayload(), holder.intentPayload())
        || !intent.requestDigest().equals(holder.intentDigest())
        || !Arrays.equals(admitted.receiptPayload(), holder.admissionPayload())
        || !admitted.receiptDigest().equals(holder.admissionDigest())) throw denied();
    var issuance =
        AccountTenantCreationOwnerChecks.readOriginalIssuance(
            dsl,
            issuances,
            admitted.binding(),
            intent.initiatingAccountId(),
            AccountTenantCreationDispatchRepository::denied);
    return new Stored(new Original(intent, admitted, holder), issuance);
  }

  private boolean existing(Original original) {
    Record row = row(original.intent.creationOperationId());
    if (row == null) return false;
    requireRow(original, row);
    return true;
  }

  private Record row(UUID operation) {
    return dsl.fetchOne(
        "SELECT * FROM " + TABLE + " WHERE creation_operation_id = ?",
        Objects.requireNonNull(operation));
  }

  private static void requireRow(Original original, Record row) {
    if (row == null
        || !original
            .intent
            .creationOperationId()
            .equals(row.get("creation_operation_id", UUID.class))
        || !Arrays.equals(
            original.holder.canonicalBytes(),
            row.get("authorization_binding_payload", byte[].class))
        || !original
            .holder
            .authorizationDigest()
            .equals(row.get("authorization_digest", String.class))
        || row.get("dispatch_call_id", UUID.class) == null
        || new UUID(0L, 0L).equals(row.get("dispatch_call_id", UUID.class))
        || row.get("valid_before_epoch_millis", Long.class) == null
        || row.get("valid_before_epoch_millis", Long.class) <= 0
        || row.get("valid_before_epoch_millis", Long.class)
            > original.admitted.binding().operationDeadlineEpochMillis()) throw denied();
  }

  private static void requirePrepared(PreparedResult prepared, Original original) {
    if (!Arrays.equals(
            prepared.admission().canonicalReceipt(), original.admitted.binding().canonicalReceipt())
        || !Arrays.equals(prepared.sourceOrderBinding(), original.holder.canonicalBytes())
        || !prepared.authorizationDigest().equals(original.holder.authorizationDigest()))
      throw denied();
  }

  private static void same(Stored first, Stored second) {
    if (!Arrays.equals(
            first.original.holder.canonicalBytes(), second.original.holder.canonicalBytes())
        || !Arrays.equals(first.issuance.claims, second.issuance.claims)
        || !Arrays.equals(first.issuance.signerReceipt, second.issuance.signerReceipt))
      throw denied();
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive())
      throw new IllegalStateException(
          "Tenant-creation dispatch coordination must start outside SQL");
  }

  private static IllegalStateException denied() {
    return new IllegalStateException("Exact original tenant-creation dispatch claim unavailable");
  }

  record Original(
      OriginalIntent intent, Admitted admitted, AccountTenantCreationSourceOrderBinding holder) {
    Binding binding() {
      return holder.outcomeBinding();
    }
  }

  private record Stored(Original original, AccountControlUiIssuanceRepository.Stored issuance) {}

  /**
   * Private construction after insert and committed readback; cannot be recovered as a new permit.
   */
  static final class InitialDispatch {
    private final Original original;
    private final UUID callId;
    private final long validBefore;

    private InitialDispatch(Original original, UUID callId, long validBefore) {
      this.original = original;
      this.callId = callId;
      this.validBefore = validBefore;
    }

    Original original() {
      return original;
    }

    UUID callId() {
      return callId;
    }

    long validBefore() {
      return validBefore;
    }
  }
}
