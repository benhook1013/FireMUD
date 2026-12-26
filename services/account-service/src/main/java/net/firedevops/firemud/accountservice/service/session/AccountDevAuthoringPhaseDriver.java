package net.firedevops.firemud.accountservice.service.session;

import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.accountservice.client.GameDesignOriginalTenantCreationOutcomeClient;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationIntentRepository.Request;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.authoring.WorldContent;
import net.firedevops.firemud.common.tenant.FreshTenantCreationEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Binding;
import net.firedevops.firemud.common.tenant.GameTenantCreationOriginalOutcomeEvidence.Outcome;
import org.jooq.DSLContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manual Account-local developer authoring phases. No transport, CLI, token persistence or
 * automatic invocation is supplied. Caller obtains the genuine Account-scoped credential and
 * reauthentication first, then a distinct genuine selected-tenant creator credential after birth.
 * Every phase resumes only the exact original owner identity; absent proof stays unresolved.
 */
final class AccountDevAuthoringPhaseDriver {
  private final AccountControlUiActorService actors;
  private final AccountHostedTermsService terms;
  private final AccountTenantCreationCoordinator tenants;
  private final AccountDevNonpaidCompletionPolicy policy;
  private final AccountTenantCreationDispatchRepository dispatches;
  private final GameDesignOriginalTenantCreationOutcomeClient outcomes;
  private final AccountDevOperatorAuthority operator;
  private final AccountDevInitialDraftClient drafts;
  private final AccountDevInitialDraftSourceDeliveryClient delivery;
  private final AccountDevReviewedDraftPhase reviewedDraft;
  private final DSLContext dsl;
  private final TransactionTemplate tx;

  AccountDevAuthoringPhaseDriver(
      boolean enabled,
      String namespace,
      AccountControlUiActorService actors,
      AccountHostedTermsService terms,
      AccountTenantCreationCoordinator tenants,
      AccountDevNonpaidCompletionPolicy policy,
      AccountTenantCreationDispatchRepository dispatches,
      GameDesignOriginalTenantCreationOutcomeClient outcomes,
      AccountDevOperatorAuthority operator,
      AccountDevInitialDraftClient drafts,
      AccountDevInitialDraftSourceDeliveryClient delivery,
      AccountDevReviewedDraftPhase reviewedDraft,
      DSLContext dsl,
      PlatformTransactionManager transactions) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) throw unavailable();
    this.actors = Objects.requireNonNull(actors);
    this.terms = Objects.requireNonNull(terms);
    this.tenants = Objects.requireNonNull(tenants);
    this.policy = Objects.requireNonNull(policy);
    this.dispatches = Objects.requireNonNull(dispatches);
    this.outcomes = Objects.requireNonNull(outcomes);
    this.operator = Objects.requireNonNull(operator);
    this.drafts = Objects.requireNonNull(drafts);
    this.delivery = Objects.requireNonNull(delivery);
    this.reviewedDraft = Objects.requireNonNull(reviewedDraft);
    this.dsl = Objects.requireNonNull(dsl);
    tx = new TransactionTemplate(Objects.requireNonNull(transactions));
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    tx.setTimeout(5);
  }

  /** Only a real committed Account completion and exact GDS original produce a tenant birth. */
  TenantPhase createTenant(
      String accountJwt,
      Request original,
      AccountRecentReauthenticationEvidence recent,
      UUID policyOperationId) {
    outsideSql();
    Objects.requireNonNull(original);
    Objects.requireNonNull(recent);
    if (!DevOperatorAction.NAMESPACE.equals(original.targetNamespace())
        || !actors
            .authenticateAccount(accountJwt)
            .accountId()
            .equals(original.initiatingAccountId())) {
      throw unavailable();
    }
    // Authenticate even on coordinator recovery: its existing-claim branch cannot dispatch again.
    var result =
        tenants.startDevNonpaid(
            accountJwt,
            original,
            recent,
            terms.captureCurrentEnvironmentBoundary(),
            policy.operation(policyOperationId, original.creationOperationId()));
    if (result.state() != AccountTenantCreationCoordinator.State.COMPLETED) {
      return new TenantPhase(result.state(), null);
    }
    var retained = dispatches.readOriginal(original.creationOperationId());
    var terminal = outcomes.readOriginal(retained.binding());
    if (!retained.binding().equals(terminal.binding())
        || terminal.evidence().outcome() != Outcome.CREATED) throw unavailable();
    FreshTenantCreationEvidence receipt = terminal.evidence().receipt().orElseThrow();
    if (!original.gameDesignCreationRequestId().equals(receipt.creationRequestId())
        || !original.sourceGameTenantKey().equals(receipt.sourceGameTenantKey())
        || !DevOperatorAction.NAMESPACE.equals(receipt.targetNamespace())
        || !"NEW_GAME_ROW".equals(receipt.provenanceKind())) throw unavailable();
    // No remote request runs in this read transaction. Read exact immutable Account result.
    var birth =
        tx.execute(status -> {
          var row =
              dsl.fetchOne(
                  """
                  SELECT intent_request_id, tenant_uuid, policy_operation_id, terminal_payload,
                         terminal_digest, result_payload, result_digest
                  FROM account_dev_nonpaid_tenant_creation_completions
                  WHERE creation_operation_id = ?
                  """,
                  original.creationOperationId());
          if (row == null
              || !original.requestId().equals(row.get("intent_request_id", UUID.class))
              || !receipt.canonicalTenantId().equals(row.get("tenant_uuid", UUID.class))
              || !policyOperationId.equals(row.get("policy_operation_id", UUID.class))
              || !Arrays.equals(
                  terminal.evidence().canonicalBytes(), row.get("terminal_payload", byte[].class))
              || !terminal
                  .evidence()
                  .evidenceDigest()
                  .equals(row.get("terminal_digest", String.class))
              || !Arrays.equals(result.payload(), row.get("result_payload", byte[].class))
              || !result.digest().equals(row.get("result_digest", String.class))
              || !result.digest().equals(DevOperatorAction.sha256(result.payload())))
            throw unavailable();
          return new TenantBirth(retained.binding(), receipt, result.digest());
        });
    return new TenantPhase(result.state(), Objects.requireNonNull(birth));
  }

  /** A new original initial-Draft identity only after genuine nonpaid birth and current creator. */
  DevInitialDraftCreationReceipt createInitialDraft(
      String selectedTenantJwt,
      TenantBirth birth,
      UUID operatorOperationId,
      UUID targetOperationId,
      String notes,
      UUID registrationRequestId,
      String tenantSlug,
      String worldSlug,
      String worldDisplayName) {
    Objects.requireNonNull(birth);
    var request =
        new DevInitialDraftCreationRequest(
            operatorOperationId,
            targetOperationId,
            birth.original(),
            birth.receipt(),
            birth.accountCompletionDigest(),
            notes,
            registrationRequestId,
            tenantSlug,
            worldSlug,
            worldDisplayName);
    return resumeInitialDraft(selectedTenantJwt, request);
  }

  /** The original request will never create a Draft. A new request needs new operation ids. */
  static final class InitialDraftNotApplied extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /**
   * Exact retry is read-only if previously settled; target alone decides whether a write is
   * current.
   */
  DevInitialDraftCreationReceipt resumeInitialDraft(
      String selectedTenantJwt, DevInitialDraftCreationRequest original) {
    outsideSql();
    var action = original.action();
    var wire = original.canonicalBytes();
    var custody =
        operator
            .readLocalCustody(
                selectedTenantJwt, terms.captureCurrentEnvironmentBoundary(), action, wire, wire)
            .orElseGet(() -> {
              requireRetainedBirth(original);
              return operator.claim(
                  selectedTenantJwt, terms.captureCurrentEnvironmentBoundary(), action, wire, wire);
            });
    if (custody.outcome() == DevOperatorCustody.Outcome.NOT_APPLIED) {
      throw new InitialDraftNotApplied();
    }
    final DevInitialDraftCreationReceipt receipt;
    if (custody.outcome() == DevOperatorCustody.Outcome.COMMITTED) {
      receipt = drafts.read(original);
    } else if (System.currentTimeMillis() < custody.grant().validBeforeEpochMillis()) {
      receipt = drafts.create(original);
    } else {
      // The grant ran out while its result was unknown. Game Design decides, never this clock.
      receipt =
          switch (drafts.resolveExpired(original)) {
            case DevInitialDraftOutcome.Created created -> created.receipt();
            case DevInitialDraftOutcome.Refused refused -> throw new InitialDraftNotApplied();
          };
    }
    // GDS create only returns after independently read Account settlement. Re-read Account too.
    requireSettledInitial(selectedTenantJwt, original, receipt);
    return receipt;
  }

  /** Separate owner phase after target-specific World mount. No new initial source custody. */
  WorldAuthoredVersionIdentityEvidence.Result deliverInitialDraftSource(
      String selectedJwt, DevInitialDraftCreationReceipt supplied) {
    var actual = requireExactSettled(selectedJwt, supplied);
    // readSettledInitial independently rechecks the current selected actor and exact committed
    // Account custody after the GDS receipt read. The GDS delivery endpoint receives no bearer.
    return delivery.deliver(actual);
  }

  /** Review step: returns the complete proposal and reserves nothing. */
  DraftCommitBinding prepareReviewedDraft(
      String selectedJwt,
      DevInitialDraftCreationReceipt supplied,
      UUID commitOperationId,
      WorldContent content) {
    return reviewedDraft.prepare(
        requireExactSettled(selectedJwt, supplied), commitOperationId, content);
  }

  /** Commits only the proposal the person reviewed. Never publishes. */
  AccountDevReviewedDraftPhase.Result commitReviewedDraft(
      String selectedJwt,
      DevInitialDraftCreationReceipt supplied,
      UUID commitOperationId,
      WorldContent content,
      String reviewedDigest) {
    return reviewedDraft.commit(
        selectedJwt,
        requireExactSettled(selectedJwt, supplied),
        commitOperationId,
        content,
        reviewedDigest);
  }

  /** A separate decision after commit, with its own operation. */
  AccountDevReviewedDraftPhase.PublishResult publishCommittedDraft(
      String selectedJwt,
      DevInitialDraftCreationReceipt supplied,
      UUID commitOperationId,
      UUID publishOperationId) {
    return reviewedDraft.publish(
        selectedJwt,
        requireExactSettled(selectedJwt, supplied),
        commitOperationId,
        publishOperationId);
  }

  /**
   * Holds the creator's permission for one exact launch of the world this receipt created. The
   * launch owner reads every other selector back; an existing hold is returned, never extended.
   */
  DevOperatorCustody claimFirstWalkLaunch(
      String selectedJwt,
      DevInitialDraftCreationReceipt supplied,
      OrdinaryFirstWalkLaunchRequest launch) {
    var actual = requireExactSettled(selectedJwt, supplied);
    var birth = actual.request().action();
    if (!launch.canonicalTenantId().equals(actual.target().canonicalTenantId())
        || !launch.canonicalVersionId().equals(actual.target().canonicalVersionId())
        || !launch.creatorAccountId().equals(birth.actorAccountId())) throw unavailable();
    var action =
        launch.operatorAction(
            birth.tenantCreationOperationId(), birth.tenantCreationReceiptDigest());
    byte[] wire = launch.canonicalBytes();
    var custody =
        operator
            .readLocalCustody(
                selectedJwt, terms.captureCurrentEnvironmentBoundary(), action, wire, wire)
            .orElseGet(() ->
                operator.claim(
                    selectedJwt, terms.captureCurrentEnvironmentBoundary(), action, wire, wire));
    if (custody.outcome() == DevOperatorCustody.Outcome.NOT_APPLIED) throw unavailable();
    return custody;
  }

  private DevInitialDraftCreationReceipt requireExactSettled(
      String selectedJwt, DevInitialDraftCreationReceipt supplied) {
    outsideSql();
    Objects.requireNonNull(supplied);
    var actual = readSettledInitial(selectedJwt, supplied.request());
    if (!Arrays.equals(supplied.canonicalBytes(), actual.canonicalBytes())) throw unavailable();
    return actual;
  }

  private DevInitialDraftCreationReceipt readSettledInitial(
      String selectedJwt, DevInitialDraftCreationRequest initial) {
    var wire = initial.canonicalBytes();
    var custody =
        operator
            .readLocalCustody(
                selectedJwt,
                terms.captureCurrentEnvironmentBoundary(),
                initial.action(),
                wire,
                wire)
            .orElseThrow(AccountDevAuthoringPhaseDriver::unavailable);
    if (custody.outcome() != DevOperatorCustody.Outcome.COMMITTED) {
      throw unavailable();
    }
    var receipt = drafts.read(initial);
    requireSettledInitial(selectedJwt, initial, receipt);
    return receipt;
  }

  /** Verify actual retained tenant birth before claiming any new initial-Draft source hold. */
  private void requireRetainedBirth(DevInitialDraftCreationRequest original) {
    var action = original.action();
    var retained = dispatches.readOriginal(action.tenantCreationOperationId());
    if (!retained.binding().equals(original.tenantOriginal())) throw unavailable();
    var terminal = outcomes.readOriginal(retained.binding());
    if (terminal.evidence().outcome() != Outcome.CREATED
        || !terminal.binding().equals(original.tenantOriginal())
        || !terminal.evidence().receipt().filter(original.tenantReceipt()::equals).isPresent()) {
      throw unavailable();
    }
    tx.executeWithoutResult(status -> {
      var row =
          dsl.fetchOne(
              """
              SELECT tenant_uuid, terminal_payload, terminal_digest, result_payload, result_digest
              FROM account_dev_nonpaid_tenant_creation_completions
              WHERE creation_operation_id = ?
              """,
              action.tenantCreationOperationId());
      if (row == null
          || !action.tenantId().equals(row.get("tenant_uuid", UUID.class))
          || !Arrays.equals(
              terminal.evidence().canonicalBytes(), row.get("terminal_payload", byte[].class))
          || !terminal.evidence().evidenceDigest().equals(row.get("terminal_digest", String.class))
          || !action.tenantCreationReceiptDigest().equals(row.get("result_digest", String.class))
          || !action
              .tenantCreationReceiptDigest()
              .equals(DevOperatorAction.sha256(row.get("result_payload", byte[].class))))
        throw unavailable();
    });
  }

  private void requireSettledInitial(
      String currentJwt,
      DevInitialDraftCreationRequest original,
      DevInitialDraftCreationReceipt receipt) {
    var wire = original.canonicalBytes();
    var settled =
        operator
            .readLocalCustody(
                currentJwt,
                terms.captureCurrentEnvironmentBoundary(),
                original.action(),
                wire,
                wire)
            .orElseThrow(AccountDevAuthoringPhaseDriver::unavailable);
    if (settled.outcome() != DevOperatorCustody.Outcome.COMMITTED
        || !original.equals(receipt.request())
        || !receipt.originalGrantDigest().equals(settled.grant().digest())
        || !receipt.digest().equals(settled.receiptDigest())) throw unavailable();
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact current developer authoring phase unavailable");
  }

  record TenantPhase(AccountTenantCreationCoordinator.State state, TenantBirth birth) {}

  /** Historical data only, not authority; no token or creator credential stored. */
  static final class TenantBirth {
    private final Binding original;
    private final FreshTenantCreationEvidence receipt;
    private final String accountCompletionDigest;

    private TenantBirth(Binding original, FreshTenantCreationEvidence receipt, String digest) {
      this.original = original;
      this.receipt = receipt;
      this.accountCompletionDigest = digest;
    }

    Binding original() {
      return original;
    }

    FreshTenantCreationEvidence receipt() {
      return receipt;
    }

    String accountCompletionDigest() {
      return accountCompletionDigest;
    }
  }
}
