package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient.VerifiedTerminal;
import net.firedevops.firemud.accountservice.creatorparty.IndividualCreatorPartyRepository;
import net.firedevops.firemud.accountservice.dto.AccountTenantCreationBootstrapResult;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.accountservice.repository.AccountAuditOutboxRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountInitialTenantBillingOwnerRepository;
import net.firedevops.firemud.accountservice.repository.FreshTenantIdentityAssociationRepository;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapAuthorizationSource;
import net.firedevops.firemud.accountservice.service.AccountTenantCreationBootstrapService;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiActorService.AcceptedSignerKey;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationAdmissionRepository.Admitted;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationIntentRepository.OriginalIntent;
import net.firedevops.firemud.common.tenant.FreshTenantCreatorDigest;
import net.firedevops.firemud.common.tenant.FreshTenantCreatorEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Unregistered final Account owner. Only a privately verified exact CREATED terminal can enter. */
public final class AccountTenantCreationCompletionOwner {
  private static final String EVENT = "ACCOUNT_TENANT_CREATION_COMPLETED";
  private static final String TABLE = "account_tenant_creation_completions";
  private static final String DEV_TABLE = "account_dev_nonpaid_tenant_creation_completions";
  private static final String DEV_EVENT = "ACCOUNT_DEV_NONPAID_TENANT_CREATION_COMPLETED";
  private final DSLContext dsl;
  private final AccountTenantCreationIntentRepository intents;
  private final AccountTenantCreationAdmissionRepository admissions;
  private final AccountTenantCreationSourceOrderRepository orders;
  private final AccountControlUiIssuanceRepository issuances;
  private final AccountControlUiActorService actors;
  private final AccountTenantCreationOwnerSourceCapture capture;
  private final FreshTenantIdentityAssociationRepository identities;
  private final AccountAuthorityGenerationRepository generations;
  private final AccountTenantCreationBootstrapService bootstraps;
  private final IndividualCreatorPartyRepository parties;
  private final AccountInitialTenantBillingOwnerRepository owners;
  private final AccountRecentReauthenticationService reauthentication;
  private final AccountRecentReauthenticationRepository recentEvidence;
  private final AccountAuditOutboxRepository audits;
  private final TransactionTemplate transactions;

  AccountTenantCreationCompletionOwner(
      DSLContext dsl,
      AccountTenantCreationIntentRepository intents,
      AccountTenantCreationAdmissionRepository admissions,
      AccountTenantCreationSourceOrderRepository orders,
      AccountControlUiIssuanceRepository issuances,
      AccountControlUiActorService actors,
      AccountTenantCreationOwnerSourceCapture capture,
      FreshTenantIdentityAssociationRepository identities,
      AccountAuthorityGenerationRepository generations,
      AccountTenantCreationBootstrapService bootstraps,
      IndividualCreatorPartyRepository parties,
      AccountInitialTenantBillingOwnerRepository owners,
      AccountRecentReauthenticationService reauthentication,
      AccountRecentReauthenticationRepository recentEvidence,
      AccountAuditOutboxRepository audits,
      PlatformTransactionManager transactionManager) {
    this.dsl = Objects.requireNonNull(dsl);
    this.intents = Objects.requireNonNull(intents);
    this.admissions = Objects.requireNonNull(admissions);
    this.orders = Objects.requireNonNull(orders);
    this.issuances = Objects.requireNonNull(issuances);
    this.actors = Objects.requireNonNull(actors);
    this.capture = Objects.requireNonNull(capture);
    this.identities = Objects.requireNonNull(identities);
    this.generations = Objects.requireNonNull(generations);
    this.bootstraps = Objects.requireNonNull(bootstraps);
    this.parties = Objects.requireNonNull(parties);
    this.owners = Objects.requireNonNull(owners);
    this.reauthentication = Objects.requireNonNull(reauthentication);
    this.recentEvidence = Objects.requireNonNull(recentEvidence);
    this.audits = Objects.requireNonNull(audits);
    transactions = new TransactionTemplate(Objects.requireNonNull(transactionManager));
    transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transactions.setTimeout(15);
  }

  Result complete(
      UUID operationId,
      VerifiedTerminal terminal,
      CapturedEnvironmentBoundary environment,
      AccountRecentReauthenticationEvidence recent) {
    return completeInternal(operationId, terminal, environment, recent, null);
  }

  /** Explicit dev-only branch; genuine original creation authorization is still required. */
  Result completeDevNonpaid(
      UUID operationId,
      VerifiedTerminal terminal,
      CapturedEnvironmentBoundary environment,
      AccountRecentReauthenticationEvidence recent,
      AccountDevNonpaidCompletionPolicy.Operation policy) {
    return completeInternal(
        operationId, terminal, environment, recent, Objects.requireNonNull(policy));
  }

  private Result completeInternal(
      UUID operationId,
      VerifiedTerminal terminal,
      CapturedEnvironmentBoundary environment,
      AccountRecentReauthenticationEvidence recent,
      AccountDevNonpaidCompletionPolicy.Operation devPolicy) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
    Objects.requireNonNull(operationId);
    Objects.requireNonNull(terminal);
    Objects.requireNonNull(environment);
    Objects.requireNonNull(recent);
    Initial first =
        Objects.requireNonNull(
            transactions.execute(status -> {
              Original original = readOriginal(operationId, terminal);
              Result result = readRetainedOrExpiredResult(original, terminal, devPolicy);
              return new Initial(original, result);
            }));
    if (first.result != null) {
      if (first.result.state == State.COMPLETED) return first.result;
      // Expose terminal-only recovery only after independent committed original/settlement reads.
      return Objects.requireNonNull(
          transactions.execute(status -> {
            Original original = readOriginal(operationId, terminal);
            requireSame(first.original, original);
            Result success = readResult(original, terminal, devPolicy);
            if (success != null) return success;
            Result historical = readHistoricalResult(original, terminal);
            if (historical == null) throw denied();
            return historical;
          }));
    }

    String kid =
        AccountTenantCreationOwnerChecks.originalKid(
            first.original.issuance.signerReceipt, AccountTenantCreationCompletionOwner::denied);
    AcceptedSignerKey accepted = actors.readAcceptedSignerKey(kid);
    AccountControlUiActorService.requireAcceptedSignerKey(first.original.issuance, accepted);
    Result committed =
        Objects.requireNonNull(
            transactions.execute(status -> {
              Original original = readOriginal(operationId, terminal);
              requireSame(first.original, original);
              Result replay = readRetainedOrExpiredResult(original, terminal, devPolicy);
              if (replay != null) return replay;
              // Account-first capture serializes concurrent completion before any Account
              // creator writes.
              current(original, environment, recent, accepted);
              if (dsl.fetchOne(
                      "SELECT request_id FROM account_tenant_creation_bootstrap_operations WHERE request_id = ? OR tenant_uuid = ? FOR UPDATE",
                      operationId,
                      terminal.evidence().receipt().orElseThrow().canonicalTenantId())
                  != null) {
                throw denied();
              }
              var receipt =
                  terminal
                      .evidence()
                      .receipt()
                      .orElseThrow(AccountTenantCreationCompletionOwner::denied);
              var creator = creator(original, receipt);
              if (!identities.importVerified(receipt).equals(receipt)
                  || !identities
                      .read(receipt.canonicalTenantId())
                      .filter(receipt::equals)
                      .isPresent()) throw denied();
              var tenant = generations.initializeTenantIfAbsent(receipt.canonicalTenantId());
              if (tenant.generation() != 1L || tenant.sourceVersion() != 1L) throw denied();
              var source =
                  new CurrentSource(
                      this, original, environment, recent, accepted, creator, transactionId());
              var bootstrap = bootstraps.bootstrapForCompletion(creator, source);
              var party =
                  parties.readIndividualSource(
                      original.intent.creatorPartyId(), original.intent.initiatingAccountId());
              var associated = parties.associateFresh(operationId, creator, party);
              if (!associated.equals(parties.readInitialAssociation(operationId, creator, party)))
                throw denied();
              if (devPolicy != null) {
                devPolicy.requireOriginal(operationId, original.intent.targetNamespace());
                if (!"playable-dev".equals(receipt.targetNamespace())) throw denied();
                var entitlement = devPolicy.provision(dsl, original.intent, receipt);
                // Same current authorization and exact fresh reauthentication consumption as
                // ordinary creation, without creating a paid billing owner or a Stripe object.
                Current current = current(original, environment, recent, accepted);
                var consumed =
                    reauthentication.validateAndConsumeLocked(
                        recent,
                        original.intent.initiatingAccountId(),
                        AccountRecentReauthenticationPolicy.PURPOSE,
                        operationId);
                if (consumed.disposition()
                    != AccountRecentReauthenticationService.Disposition.CONSUMED) throw denied();
                UUID auditId =
                    UUID.nameUUIDFromBytes(
                        ("account-dev-nonpaid-tenant-completion/v1:" + operationId)
                            .getBytes(StandardCharsets.UTF_8));
                byte[] payload =
                    net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority
                        .canonical(
                            Map.ofEntries(
                                Map.entry("schema", "account-dev-nonpaid-tenant-completion/v1"),
                                Map.entry("operationId", operationId.toString()),
                                Map.entry("intentDigest", original.intent.requestDigest()),
                                Map.entry(
                                    "authorizationDigest", original.holder.authorizationDigest()),
                                Map.entry("terminalDigest", terminal.evidence().evidenceDigest()),
                                Map.entry("tenantId", receipt.canonicalTenantId().toString()),
                                Map.entry(
                                    "accountId", original.intent.initiatingAccountId().toString()),
                                Map.entry(
                                    "creatorPartyId", original.intent.creatorPartyId().toString()),
                                Map.entry("creatorEvidenceDigest", creator.evidenceDigest()),
                                Map.entry("bootstrapResultDigest", bootstrap.resultDigest()),
                                Map.entry("policyOperationId", devPolicy.requestId().toString()),
                                Map.entry(
                                    "policyVersion", AccountDevNonpaidCompletionPolicy.VERSION),
                                Map.entry("targetNamespace", "playable-dev"),
                                Map.entry(
                                    "maxActiveSessions",
                                    Long.toString(devPolicy.quotas().maxActiveSessions())),
                                Map.entry(
                                    "maxConcurrentGameInstances",
                                    Long.toString(devPolicy.quotas().maxConcurrentGameInstances())),
                                Map.entry(
                                    "maxStorageBytes",
                                    Long.toString(devPolicy.quotas().maxStorageBytes())),
                                Map.entry(
                                    "maximumRefusals",
                                    Integer.toString(devPolicy.maximumRefusals())),
                                Map.entry("entitlementEventId", entitlement.eventId().toString()),
                                Map.entry("entitlementEventDigest", entitlement.eventDigest()),
                                Map.entry(
                                    "entitlementSnapshotIdentity", entitlement.snapshotIdentity()),
                                Map.entry(
                                    "entitlementVersion",
                                    Long.toString(entitlement.entitlementVersion())),
                                Map.entry(
                                    "reauthenticationEvidenceId", recent.evidenceId().toString()),
                                Map.entry("auditEventId", auditId.toString())));
                String digest = digest(payload);
                var audit =
                    audits.appendCanonicalTenant(
                        auditId,
                        receipt.canonicalTenantId().toString(),
                        DEV_EVENT,
                        new String(payload, StandardCharsets.UTF_8));
                if (!digest.equals(audit.payloadDigest())) throw denied();
                orders.settleLocked(original.holder, terminal);
                Instant validBefore =
                    AccountTenantCreationOwnerChecks.currentValidBefore(
                        original.admitted.binding(), current.capture);
                dsl.execute(
                    """
                    INSERT INTO account_dev_nonpaid_tenant_creation_completions
                        (creation_operation_id, intent_request_id, tenant_uuid, policy_operation_id,
                         policy_version, max_active_sessions, max_concurrent_game_instances,
                         max_storage_bytes, maximum_refusals, terminal_payload, terminal_digest,
                         result_payload, result_digest, audit_event_id, valid_before)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz)
                    """,
                    operationId,
                    original.intent.requestId(),
                    receipt.canonicalTenantId(),
                    devPolicy.requestId(),
                    AccountDevNonpaidCompletionPolicy.VERSION,
                    devPolicy.quotas().maxActiveSessions(),
                    devPolicy.quotas().maxConcurrentGameInstances(),
                    devPolicy.quotas().maxStorageBytes(),
                    devPolicy.maximumRefusals(),
                    terminal.evidence().canonicalBytes(),
                    terminal.evidence().evidenceDigest(),
                    payload,
                    digest,
                    auditId,
                    OffsetDateTime.ofInstant(validBefore, ZoneOffset.UTC));
                return Objects.requireNonNull(readResult(original, terminal, devPolicy));
              }
              var owner =
                  owners.establishInitial(
                      new AccountInitialTenantBillingOwnerRepository.InitialRequest(
                          original.intent.requestId(),
                          creator,
                          original.intent.consentOperationId(),
                          original.intent.consentStatementVersion(),
                          original.intent.affirmativeConsent()));
              // Fresh capture immediately before consumption; all captured source locks remain
              // held to commit.
              Current current = current(original, environment, recent, accepted);
              var consumed =
                  reauthentication.validateAndConsumeLocked(
                      recent,
                      original.intent.initiatingAccountId(),
                      AccountRecentReauthenticationPolicy.PURPOSE,
                      operationId);
              if (consumed.disposition()
                  != AccountRecentReauthenticationService.Disposition.CONSUMED) throw denied();
              UUID auditId =
                  UUID.nameUUIDFromBytes(
                      ("account-tenant-creation-completion/v1:" + operationId)
                          .getBytes(StandardCharsets.UTF_8));
              byte[] payload =
                  net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority
                      .canonical(
                          Map.ofEntries(
                              Map.entry("schema", "account-tenant-creation-completion/v1"),
                              Map.entry("operationId", operationId.toString()),
                              Map.entry("intentDigest", original.intent.requestDigest()),
                              Map.entry(
                                  "authorizationDigest", original.holder.authorizationDigest()),
                              Map.entry("terminalDigest", terminal.evidence().evidenceDigest()),
                              Map.entry("tenantId", receipt.canonicalTenantId().toString()),
                              Map.entry(
                                  "accountId", original.intent.initiatingAccountId().toString()),
                              Map.entry(
                                  "creatorPartyId", original.intent.creatorPartyId().toString()),
                              Map.entry("creatorEvidenceDigest", creator.evidenceDigest()),
                              Map.entry("bootstrapResultDigest", bootstrap.resultDigest()),
                              Map.entry("initialOwnerResultDigest", owner.resultDigest()),
                              Map.entry("ownerGeneration", owner.ownerGeneration().toString()),
                              Map.entry("ownerVersion", owner.ownerVersion()),
                              Map.entry(
                                  "consentOperationId",
                                  original.intent.consentOperationId().toString()),
                              Map.entry(
                                  "consentStatementVersion",
                                  original.intent.consentStatementVersion()),
                              Map.entry(
                                  "reauthenticationEvidenceId", recent.evidenceId().toString()),
                              Map.entry("auditEventId", auditId.toString())));
              String digest = digest(payload);
              var audit =
                  audits.appendCanonicalTenant(
                      auditId,
                      receipt.canonicalTenantId().toString(),
                      EVENT,
                      new String(payload, StandardCharsets.UTF_8));
              if (!digest.equals(audit.payloadDigest())) throw denied();
              orders.settleLocked(original.holder, terminal);
              Instant validBefore =
                  AccountTenantCreationOwnerChecks.currentValidBefore(
                      original.admitted.binding(), current.capture);
              dsl.execute(
                  "INSERT INTO "
                      + TABLE
                      + " (creation_operation_id, intent_request_id, tenant_uuid, terminal_payload, terminal_digest,"
                      + " result_payload, result_digest, audit_event_id, valid_before) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz)",
                  operationId,
                  original.intent.requestId(),
                  receipt.canonicalTenantId(),
                  terminal.evidence().canonicalBytes(),
                  terminal.evidence().evidenceDigest(),
                  payload,
                  digest,
                  auditId,
                  OffsetDateTime.ofInstant(validBefore, ZoneOffset.UTC));
              return Objects.requireNonNull(readResult(original, terminal, devPolicy));
            }));
    return Objects.requireNonNull(
        transactions.execute(status -> {
          Original original = readOriginal(operationId, terminal);
          requireSame(first.original, original);
          Result readback = readResult(original, terminal, devPolicy);
          if (committed.state == State.CREATED_WITHOUT_ACCOUNT_COMPLETION) {
            // A completed original keeps precedence even if it became visible after settling.
            if (readback != null) return readback;
            readback = readHistoricalResult(original, terminal);
          }
          if (readback == null
              || committed.state != readback.state
              || !Arrays.equals(committed.payload, readback.payload)
              || !committed.digest.equals(readback.digest)) throw denied();
          return readback;
        }));
  }

  private Result readRetainedOrExpiredResult(
      Original original,
      VerifiedTerminal terminal,
      AccountDevNonpaidCompletionPolicy.Operation devPolicy) {
    Result result = readResult(original, terminal, devPolicy);
    if (result == null) result = readHistoricalResult(original, terminal);
    if (result == null && originalCompletionExpired(original)) {
      // Existing source locks serialize historical settlement against a successful completion.
      // Recheck committed success after taking them; no current authority or creator writes occur.
      orders.settleLocked(original.holder, terminal);
      result = readResult(original, terminal, devPolicy);
      if (result == null) result = historicalResult(terminal);
    }
    return result;
  }

  private boolean originalCompletionExpired(Original original) {
    var admitted = original.admitted.binding();
    var retained =
        recentEvidence
            .findByCreationOperation(original.intent.creationOperationId())
            .orElseThrow(AccountTenantCreationCompletionOwner::denied);
    if (!admitted.intentRequestId().equals(original.intent.requestId())
        || !admitted.actorAccountId().equals(original.intent.initiatingAccountId())
        || !admitted
            .reauthenticationEvidenceId()
            .equals(original.intent.recentReauthenticationEvidenceId())
        || !retained.evidenceId().equals(admitted.reauthenticationEvidenceId())
        || !retained.creationOperationId().equals(original.intent.creationOperationId())
        || !retained.accountId().equals(original.intent.initiatingAccountId())
        || !AccountRecentReauthenticationPolicy.PURPOSE.equals(retained.purpose())) throw denied();
    Instant cutoff = Instant.ofEpochMilli(admitted.operationDeadlineEpochMillis());
    Instant recentCutoff =
        retained
            .issuedAt()
            .plusSeconds(retained.recentAgeSeconds() - retained.maxClockSkewSeconds());
    if (recentCutoff.isBefore(cutoff)) cutoff = recentCutoff;
    Record clock = dsl.fetchOne("SELECT clock_timestamp() AS observed_at");
    OffsetDateTime observed = clock == null ? null : clock.get("observed_at", OffsetDateTime.class);
    if (observed == null) throw denied();
    Instant now = observed.toInstant();
    if (now.isBefore(Instant.ofEpochMilli(admitted.preparedAtEpochMillis()))
        || now.isBefore(retained.issuedAt())) throw denied();
    return !now.isBefore(cutoff);
  }

  private static Result historicalResult(VerifiedTerminal terminal) {
    return new Result(
        State.CREATED_WITHOUT_ACCOUNT_COMPLETION,
        terminal.evidence().canonicalBytes(),
        terminal.evidence().evidenceDigest());
  }

  private Result readHistoricalResult(Original original, VerifiedTerminal terminal) {
    var settled = orders.readSettlement(original.intent.creationOperationId());
    if (settled.isEmpty()) return null;
    if (!Arrays.equals(settled.orElseThrow().canonicalBytes(), terminal.evidence().canonicalBytes())
        || !settled.orElseThrow().evidenceDigest().equals(terminal.evidence().evidenceDigest()))
      throw denied();
    // A committed settlement excludes every later fresh completion through the existing holder
    // gate. A successful atomic completion was checked first; replay needs no fresh clock proof.
    return historicalResult(terminal);
  }

  private Current current(
      Original original,
      CapturedEnvironmentBoundary environment,
      AccountRecentReauthenticationEvidence recent,
      AcceptedSignerKey accepted) {
    var checked =
        AccountTenantCreationOwnerChecks.captureCurrent(
            capture,
            orders,
            original.intent,
            original.admitted,
            original.issuance,
            original.holder,
            environment,
            recent,
            accepted,
            AccountTenantCreationCompletionOwner::denied);
    return new Current(checked.captured());
  }

  private Original readOriginal(UUID operationId, VerifiedTerminal terminal) {
    requireOwnerTransaction();
    var intent =
        intents.readOriginal(operationId).orElseThrow(AccountTenantCreationCompletionOwner::denied);
    var admitted =
        admissions
            .readAdmitted(operationId)
            .orElseThrow(AccountTenantCreationCompletionOwner::denied);
    var holder =
        orders.readOriginal(operationId).orElseThrow(AccountTenantCreationCompletionOwner::denied);
    if (!operationId.equals(intent.creationOperationId())
        || !operationId.equals(admitted.binding().creationOperationId())
        || !Arrays.equals(intent.requestPayload(), holder.intentPayload())
        || !intent.requestDigest().equals(holder.intentDigest())
        || !Arrays.equals(admitted.receiptPayload(), holder.admissionPayload())
        || !admitted.receiptDigest().equals(holder.admissionDigest())
        || !holder.outcomeBinding().equals(terminal.binding())
        || terminal.evidence().outcome()
            != GameTenantCreationOriginalOutcomeEvidence.Outcome.CREATED) throw denied();
    var receipt =
        terminal.evidence().receipt().orElseThrow(AccountTenantCreationCompletionOwner::denied);
    if (!intent.sourceGameTenantKey().equals(receipt.sourceGameTenantKey())
        || !"NEW_GAME_ROW".equals(receipt.provenanceKind())) throw denied();
    var issuance =
        AccountTenantCreationOwnerChecks.readOriginalIssuance(
            dsl,
            issuances,
            admitted.binding(),
            intent.initiatingAccountId(),
            AccountTenantCreationCompletionOwner::denied);
    return new Original(intent, admitted, holder, issuance);
  }

  private Result readResult(
      Original original,
      VerifiedTerminal terminal,
      AccountDevNonpaidCompletionPolicy.Operation devPolicy) {
    UUID operationId = original.intent.creationOperationId();
    AccountDevNonpaidCompletionPolicy.requireMode(dsl, original.intent, devPolicy);
    // An opposite-mode receipt is a conflict, not a successful replay or a historical-only result.
    if (dsl.fetchOne(
            "SELECT * FROM "
                + (devPolicy == null ? DEV_TABLE : TABLE)
                + " WHERE creation_operation_id = ?",
            operationId)
        != null) throw denied();
    Record row =
        dsl.fetchOne(
            "SELECT * FROM "
                + (devPolicy == null ? TABLE : DEV_TABLE)
                + " WHERE creation_operation_id = ?",
            operationId);
    if (row != null
        && devPolicy != null
        && (!devPolicy.requestId().equals(row.get("policy_operation_id", UUID.class))
            || !AccountDevNonpaidCompletionPolicy.VERSION.equals(
                row.get("policy_version", String.class))
            || devPolicy.quotas().maxActiveSessions() != row.get("max_active_sessions", Long.class)
            || devPolicy.quotas().maxConcurrentGameInstances()
                != row.get("max_concurrent_game_instances", Long.class)
            || devPolicy.quotas().maxStorageBytes() != row.get("max_storage_bytes", Long.class)
            || devPolicy.maximumRefusals() != row.get("maximum_refusals", Integer.class)))
      throw denied();
    if (row == null) return null;
    byte[] payload = Objects.requireNonNull(row.get("result_payload", byte[].class));
    String resultDigest = row.get("result_digest", String.class);
    if (!original.intent.requestId().equals(row.get("intent_request_id", UUID.class))
        || !terminal
            .evidence()
            .receipt()
            .orElseThrow()
            .canonicalTenantId()
            .equals(row.get("tenant_uuid", UUID.class))
        || !Arrays.equals(
            terminal.evidence().canonicalBytes(), row.get("terminal_payload", byte[].class))
        || !terminal.evidence().evidenceDigest().equals(row.get("terminal_digest", String.class))
        || !digest(payload).equals(resultDigest)) throw denied();
    var settlement =
        orders
            .readSettlement(original.intent.creationOperationId())
            .orElseThrow(AccountTenantCreationCompletionOwner::denied);
    if (!Arrays.equals(settlement.canonicalBytes(), terminal.evidence().canonicalBytes()))
      throw denied();
    return new Result(State.COMPLETED, payload, resultDigest);
  }

  private static FreshTenantCreatorEvidence creator(
      Original original, net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence receipt) {
    return new FreshTenantCreatorEvidence(
        1,
        receipt,
        original.intent.initiatingAccountId(),
        original.holder.creationOperationId(),
        original.holder.authorizationDigest(),
        FreshTenantCreatorDigest.evidenceDigest(
            1,
            receipt,
            original.intent.initiatingAccountId(),
            original.holder.creationOperationId(),
            original.holder.authorizationDigest()));
  }

  private String transactionId() {
    return Objects.requireNonNull(dsl.fetchOne("SELECT txid_current()::text AS owner_transaction"))
        .get("owner_transaction", String.class);
  }

  private void requireOwnerTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) throw denied();
    dsl.connection(connection -> {
      if (connection.getAutoCommit()
          || connection.isReadOnly()
          || connection.getTransactionIsolation() != Connection.TRANSACTION_READ_COMMITTED)
        throw denied();
    });
  }

  private static void requireSame(Original expected, Original actual) {
    if (!Arrays.equals(expected.holder.canonicalBytes(), actual.holder.canonicalBytes())
        || !Arrays.equals(expected.issuance.claims, actual.issuance.claims)
        || !Arrays.equals(expected.issuance.signerReceipt, actual.issuance.signerReceipt))
      throw denied();
  }

  private static String digest(byte[] bytes) {
    return "sha256:" + AccountControlUiIssuanceRepository.hash(bytes);
  }

  private static IllegalStateException denied() {
    return new IllegalStateException(
        "Exact current Account tenant-creation completion is unavailable");
  }

  private record Original(
      OriginalIntent intent,
      Admitted admitted,
      AccountTenantCreationSourceOrderBinding holder,
      AccountControlUiIssuanceRepository.Stored issuance) {}

  private record Initial(Original original, Result result) {}

  private record Current(AccountTenantCreationOwnerSourceCapture.Captured capture) {}

  /** Concrete scoped participant; every invocation revalidates actual persisted owner authority. */
  public static final class CurrentSource
      implements AccountTenantCreationBootstrapAuthorizationSource {
    private final AccountTenantCreationCompletionOwner owner;
    private final Original original;
    private final CapturedEnvironmentBoundary environment;
    private final AccountRecentReauthenticationEvidence recent;
    private final AcceptedSignerKey accepted;
    private final FreshTenantCreatorEvidence creator;
    private final String transaction;

    private CurrentSource(
        AccountTenantCreationCompletionOwner owner,
        Original original,
        CapturedEnvironmentBoundary environment,
        AccountRecentReauthenticationEvidence recent,
        AcceptedSignerKey accepted,
        FreshTenantCreatorEvidence creator,
        String transaction) {
      this.owner = owner;
      this.original = original;
      this.environment = environment;
      this.recent = recent;
      this.accepted = accepted;
      this.creator = creator;
      this.transaction = Objects.requireNonNull(transaction);
    }

    @Override
    public AccountTenantCreationBootstrapResult withCurrentAuthorizationAndSourceParticipation(
        FreshTenantCreatorEvidence evidence,
        Supplier<AccountTenantCreationBootstrapResult> mutationWhileCurrent) {
      owner.requireOwnerTransaction();
      if (!creator.equals(evidence) || !transaction.equals(owner.transactionId())) throw denied();
      owner.current(original, environment, recent, accepted);
      var result = Objects.requireNonNull(mutationWhileCurrent.get());
      owner.current(original, environment, recent, accepted);
      return result;
    }
  }

  enum State {
    COMPLETED,
    CREATED_WITHOUT_ACCOUNT_COMPLETION
  }

  /** Historical data only; terminal-only payloads are GD facts, never Account completion grants. */
  static final class Result {
    private final State state;
    private final byte[] payload;
    private final String digest;

    private Result(State state, byte[] payload, String digest) {
      this.state = state;
      this.payload = payload.clone();
      this.digest = digest;
    }

    State state() {
      return state;
    }

    byte[] payload() {
      return payload.clone();
    }

    String digest() {
      return digest;
    }
  }
}
