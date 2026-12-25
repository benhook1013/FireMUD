package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.accountservice.hostedterms.IndividualHostedTermsAcceptance;
import net.firedevops.firemud.accountservice.service.session.AccountTenantCreationIntentRepository.Request;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationRequest;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.authoring.OrdinaryFirstWalkLaunchRequest;
import net.firedevops.firemud.common.authoring.PreseededAssignmentOperationCodec;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.tenant.GameTenantCreationDigest;

/**
 * Explicit manual human authoring runner. No new receiver or login policy is introduced. It can run
 * only inside the genuinely authenticated dedicated operator TLS context; a local shell, fabricated
 * peer, fixture, account UUID, or manually provided bearer is not an invocation. Caller obtains
 * genuine human primary inputs and explicit consent; source address is derived only from the
 * protected connection.
 */
final class AccountDevHumanAuthoringPhaseRunner {
  private final AccountControlUiIssuanceService issuer;
  private final AccountRecentReauthenticationService reauthentication;
  private final AccountHostedTermsService terms;
  private final AccountDevCreatorTermsInstallation creatorTerms;
  private final AccountDevAuthoringPhaseDriver phases;
  private final AccountDevFirstWalkAssignmentOwner assignment;
  private final AccountDevHumanRegistrationOwner registrations;

  AccountDevHumanAuthoringPhaseRunner(
      boolean enabled,
      String namespace,
      AccountControlUiIssuanceService issuer,
      AccountRecentReauthenticationService reauthentication,
      AccountDevCreatorTermsInstallation creatorTerms,
      AccountDevAuthoringPhaseDriver phases) {
    this(enabled, namespace, issuer, reauthentication, creatorTerms, phases, null, null);
  }

  /** A null assignment or registration owner keeps its own methods unregistered. */
  AccountDevHumanAuthoringPhaseRunner(
      boolean enabled,
      String namespace,
      AccountControlUiIssuanceService issuer,
      AccountRecentReauthenticationService reauthentication,
      AccountDevCreatorTermsInstallation creatorTerms,
      AccountDevAuthoringPhaseDriver phases,
      AccountDevFirstWalkAssignmentOwner assignment,
      AccountDevHumanRegistrationOwner registrations) {
    if (!DevOperatorAction.enabledInNamespace(enabled, namespace)) throw unavailable();
    this.issuer = Objects.requireNonNull(issuer);
    this.reauthentication = Objects.requireNonNull(reauthentication);
    this.creatorTerms = Objects.requireNonNull(creatorTerms);
    this.terms = Objects.requireNonNull(creatorTerms.hostedTerms());
    this.phases = Objects.requireNonNull(phases);
    this.assignment = assignment;
    this.registrations = registrations;
  }

  boolean registrationAvailable() {
    return registrations != null;
  }

  UUID registerHuman(AccountDevHumanRegistrationOwner.Registration registration) {
    if (registrations == null) throw unavailable();
    return registrations.register(registration);
  }

  /** Caller retains these original nonsecret inputs across an incomplete creation. */
  record TenantInputs(
      UUID requestId,
      UUID creationOperationId,
      UUID gameDesignCreationRequestId,
      UUID policyOperationId,
      UUID reauthenticationRequestId,
      UUID expectedCreatorAccountId,
      String sourceGameTenantKey,
      String name,
      String description,
      UUID creatorPartyId,
      UUID consentOperationId,
      int consentStatementVersion,
      boolean affirmativeConsent) {
    TenantInputs {
      for (UUID id :
          java.util.List.of(
              requestId,
              creationOperationId,
              gameDesignCreationRequestId,
              policyOperationId,
              reauthenticationRequestId,
              expectedCreatorAccountId,
              creatorPartyId,
              consentOperationId)) {
        if (id.equals(new UUID(0L, 0L))) throw unavailable();
      }
      if (reauthenticationRequestId.equals(creationOperationId)) throw unavailable();
      if (consentStatementVersion <= 0 || !affirmativeConsent) throw unavailable();
      GameTenantCreationDigest.validateCandidateInputs(sourceGameTenantKey, name, description);
      DevInitialDraftCreationRequest.requireSourceGameTenantKey(sourceGameTenantKey);
    }
  }

  /** Signs the creator in and returns the exact terms and adult statement to show them. */
  AccountDevCreatorTermsInstallation.Shown showCreatorTerms(
      AccountControlUiIssuanceService.AccountSignInRequest signIn) {
    return signedIn(signIn, creatorTerms::show);
  }

  /** Records only the signed-in creator's own explicit answer to what was shown. */
  IndividualHostedTermsAcceptance acceptCreatorTerms(
      AccountControlUiIssuanceService.AccountSignInRequest signIn,
      AccountDevCreatorTermsInstallation.Answer answer) {
    return signedIn(signIn, account -> creatorTerms.accept(account, signIn.requestId(), answer));
  }

  private <T> T signedIn(
      AccountControlUiIssuanceService.AccountSignInRequest signIn, Function<UUID, T> ownAccount) {
    AccountDevOperatorInvocation.requireCurrent();
    Objects.requireNonNull(signIn);
    try (var credential = issuer.issueDevOperatorAccount(signIn)) {
      return ownAccount.apply(credential.accountId());
    }
  }

  /**
   * Account-scope primary sign-in and separately actual recent reauthentication. The second secret
   * is a new human-authorized input (e.g. separately issued OTP), never assumed reusable. Account
   * and creation identity are verified before source effects. If completion is uncertain, an exact
   * retry requires the same original reauthentication request ID and secret; a fresh secret or
   * request ID cannot recover that creation through this runner. Retry only while the original
   * inputs are available in the protected caller's transient invocation; never persist or log the
   * secret. If it is no longer available, this runner has no fresh-identity recovery path. Only the
   * phase receipt returns; neither primary input nor issued token is stored in this runner.
   */
  AccountDevAuthoringPhaseDriver.TenantPhase createTenant(
      AccountControlUiIssuanceService.AccountSignInRequest signIn,
      TenantInputs original,
      String reauthenticationSecret) {
    AccountDevOperatorInvocation.requireCurrent();
    Objects.requireNonNull(signIn);
    Objects.requireNonNull(original);
    if (reauthenticationSecret == null
        || reauthenticationSecret.isEmpty()
        || reauthenticationSecret.length() > 1024) throw unavailable();
    try (var credential = issuer.issueDevOperatorAccount(signIn)) {
      UUID account = credential.accountId();
      if (!account.equals(original.expectedCreatorAccountId())) throw unavailable();
      var recent =
          reauthentication.reauthenticateDevOperator(
              new AccountRecentReauthenticationService.Request(
                  original.reauthenticationRequestId(),
                  account,
                  AccountRecentReauthenticationPolicy.PURPOSE,
                  original.creationOperationId(),
                  signIn.email(),
                  reauthenticationSecret));
      if (!account.equals(recent.accountId())
          || !original.creationOperationId().equals(recent.creationOperationId())
          || !original.reauthenticationRequestId().equals(recent.requestId())
          || !AccountRecentReauthenticationPolicy.PURPOSE.equals(recent.purpose()))
        throw unavailable();
      var request =
          new Request(
              original.requestId(),
              original.creationOperationId(),
              original.gameDesignCreationRequestId(),
              account,
              DevOperatorAction.NAMESPACE,
              original.sourceGameTenantKey(),
              original.name(),
              original.description(),
              recent.evidenceId(),
              original.creatorPartyId(),
              original.consentOperationId(),
              original.consentStatementVersion(),
              original.affirmativeConsent());
      return useCredential(
          credential,
          token -> phases.createTenant(token, request, recent, original.policyOperationId()));
    }
  }

  /**
   * Fresh tenant-scoped primary issuance from the actual retained tenant, not an Account-scope
   * bearer reused as creator authority. The existing issuer verifies the signed scoped token,
   * original current creator membership and actual Coordination registry.
   */
  DevInitialDraftCreationReceipt createInitialDraft(
      AccountControlUiIssuanceService.Request selectedSignIn,
      AccountDevAuthoringPhaseDriver.TenantBirth birth,
      UUID operatorOperationId,
      UUID targetOperationId,
      String notes,
      UUID registrationRequestId,
      String tenantSlug,
      String worldSlug,
      String worldDisplayName) {
    Objects.requireNonNull(birth);
    return selected(
        selectedSignIn,
        birth.receipt().canonicalTenantId(),
        birth.original().initiatingAccountId(),
        token ->
            phases.createInitialDraft(
                token,
                birth,
                operatorOperationId,
                targetOperationId,
                notes,
                registrationRequestId,
                tenantSlug,
                worldSlug,
                worldDisplayName));
  }

  DevInitialDraftCreationReceipt resumeInitialDraft(
      AccountControlUiIssuanceService.Request selectedSignIn,
      DevInitialDraftCreationRequest original) {
    Objects.requireNonNull(original);
    return selected(
        selectedSignIn,
        original.action().tenantId(),
        original.action().actorAccountId(),
        token -> phases.resumeInitialDraft(token, original));
  }

  WorldAuthoredVersionIdentityEvidence.Result deliverInitialDraftSource(
      AccountControlUiIssuanceService.Request selectedSignIn,
      DevInitialDraftCreationReceipt initial) {
    return selectedInitial(
        selectedSignIn, initial, token -> phases.deliverInitialDraftSource(token, initial));
  }

  DraftCommitBinding prepareReviewedDraft(
      AccountControlUiIssuanceService.Request selectedSignIn,
      DevInitialDraftCreationReceipt initial,
      UUID commitOperationId) {
    return selectedInitial(
        selectedSignIn,
        initial,
        token -> phases.prepareReviewedDraft(token, initial, commitOperationId));
  }

  AccountDevReviewedDraftPhase.Result commitReviewedDraft(
      AccountControlUiIssuanceService.Request selectedSignIn,
      DevInitialDraftCreationReceipt initial,
      UUID commitOperationId,
      String reviewedDigest) {
    return selectedInitial(
        selectedSignIn,
        initial,
        token -> phases.commitReviewedDraft(token, initial, commitOperationId, reviewedDigest));
  }

  AccountDevReviewedDraftPhase.PublishResult publishCommittedDraft(
      AccountControlUiIssuanceService.Request selectedSignIn,
      DevInitialDraftCreationReceipt initial,
      UUID commitOperationId,
      UUID publishOperationId) {
    return selectedInitial(
        selectedSignIn,
        initial,
        token ->
            phases.publishCommittedDraft(token, initial, commitOperationId, publishOperationId));
  }

  DevOperatorCustody claimFirstWalkLaunch(
      AccountControlUiIssuanceService.Request selectedSignIn,
      DevInitialDraftCreationReceipt initial,
      OrdinaryFirstWalkLaunchRequest launch) {
    return selectedInitial(
        selectedSignIn, initial, token -> phases.claimFirstWalkLaunch(token, initial, launch));
  }

  private <T> T selectedInitial(
      AccountControlUiIssuanceService.Request selectedSignIn,
      DevInitialDraftCreationReceipt initial,
      Function<String, T> localPhase) {
    AccountDevOperatorInvocation.requireCurrent();
    Objects.requireNonNull(initial);
    return selected(
        selectedSignIn,
        initial.target().canonicalTenantId(),
        initial.request().action().actorAccountId(),
        localPhase);
  }

  boolean assignmentAvailable() {
    return assignment != null;
  }

  /**
   * The creator signs in and orders the character for {@code player}. A new or held assignment
   * reuses the operation's own sign-in identities, so an expired held order is never renewed:
   * Entity first confirms or permanently refuses it. A settled receipt needs only a fresh sign-in
   * by the same creator.
   */
  PreseededAssignmentOperationCodec.Result assignPreseeded(
      UUID operation, UUID player, String choice, String email, String secret) {
    AccountDevOperatorInvocation.requireCurrent();
    if (assignment == null) throw unavailable();
    var prepared = assignment.settleExpired(assignment.prepare(operation, player, choice));
    var signIn =
        new AccountControlUiIssuanceService.Request(
            prepared.committed() ? UUID.randomUUID() : prepared.primaryRequestId(),
            email,
            secret,
            prepared.action().tenantId(),
            prepared.committed() ? UUID.randomUUID() : prepared.primaryContextId());
    return selected(
        signIn,
        prepared.action().tenantId(),
        prepared.action().actorAccountId(),
        token -> assignment.claimOrRead(token, prepared));
  }

  PreseededAssignmentOperationCodec.Result readPreseededReceipt(UUID operation) {
    AccountDevOperatorInvocation.requireCurrent();
    if (assignment == null) throw unavailable();
    return assignment.readCommitted(operation);
  }

  private <T> T selected(
      AccountControlUiIssuanceService.Request signIn,
      UUID tenant,
      UUID creator,
      Function<String, T> localPhase) {
    AccountDevOperatorInvocation.requireCurrent();
    if (signIn == null || !tenant.equals(signIn.tenantId())) throw unavailable();
    try (var credential =
        issuer.issueDevOperatorTenant(signIn, terms.captureCurrentEnvironmentBoundary())) {
      if (!creator.equals(credential.accountId())) throw unavailable();
      return useCredential(credential, localPhase);
    }
  }

  private static <T> T useCredential(
      AccountControlUiIssuanceService.IssuedCredential credential, Function<String, T> phase) {
    byte[] compact = credential.compactBytes();
    try {
      // Existing owner APIs accept a short-lived String. Neither it nor its copied bytes leave
      // this local call; wiping the mutable copy does not claim erasure of JVM String storage.
      return phase.apply(new String(compact, StandardCharsets.US_ASCII));
    } finally {
      Arrays.fill(compact, (byte) 0);
    }
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException(
        "Exact protected human developer authoring invocation required");
  }
}
