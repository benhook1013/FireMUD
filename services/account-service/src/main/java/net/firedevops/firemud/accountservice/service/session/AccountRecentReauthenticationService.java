package net.firedevops.firemud.accountservice.service.session;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.account.AuthenticationErrorCodes;
import net.firedevops.firemud.accountservice.entity.Account;
import net.firedevops.firemud.accountservice.entity.AccountIdentityProvenance;
import net.firedevops.firemud.accountservice.entity.AccountLifecycleState;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.AuthorityScope;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.IssuanceFence;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.ScopeState;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.BillingTimeExpired;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.FreshReauthenticationInvoiceBusy;
import net.firedevops.firemud.accountservice.repository.AccountHostingFirstInvoicePaymentRepository.SignedSuccessAlreadyRetained;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseRefusal;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAdmissionCoordinator;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl.BillingPrimaryVerification;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl.ControlUiPrimaryIdentity;
import net.firedevops.firemud.common.EmailCanonicalization;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Manually composed, unregistered Account source for recent ordinary reauthentication. It uses
 * Account's existing real primary-authentication producer and creates no token, route or session.
 */
public final class AccountRecentReauthenticationService {
  private final AccountServiceImpl primaryAuthentication;
  private final AccountRepository accounts;
  private final AccountAuthorityGenerationRepository generations;
  private final AccountRecentReauthenticationRepository evidenceRepository;
  private final AccountRecentReauthenticationPolicyRepository policyRepository;
  private final TransactionTemplate transaction;
  private final TransactionTemplate guardedTransaction;
  private final Clock clock;
  private final AccountControlUiResponseCryptography cryptography;
  private final AccountCredentialAbuseService credentialAbuse;
  private final AccountCredentialAdmissionCoordinator subjectCustody;

  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Injected owner transaction collaborators are retained privately and never exposed.")
  public AccountRecentReauthenticationService(
      AccountServiceImpl primaryAuthentication,
      AccountRepository accounts,
      AccountAuthorityGenerationRepository generations,
      AccountRecentReauthenticationRepository evidenceRepository,
      AccountRecentReauthenticationPolicyRepository policyRepository,
      PlatformTransactionManager transactions,
      Clock clock,
      AccountControlUiResponseCryptography cryptography) {
    this(
        primaryAuthentication,
        accounts,
        generations,
        evidenceRepository,
        policyRepository,
        transactions,
        clock,
        cryptography,
        null,
        null);
  }

  /** The two shared-budget owners are needed only for the private operator's reauthentication. */
  @SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Injected owner transaction collaborators are retained privately and never exposed.")
  AccountRecentReauthenticationService(
      AccountServiceImpl primaryAuthentication,
      AccountRepository accounts,
      AccountAuthorityGenerationRepository generations,
      AccountRecentReauthenticationRepository evidenceRepository,
      AccountRecentReauthenticationPolicyRepository policyRepository,
      PlatformTransactionManager transactions,
      Clock clock,
      AccountControlUiResponseCryptography cryptography,
      AccountCredentialAbuseService credentialAbuse,
      AccountCredentialAdmissionCoordinator subjectCustody) {
    this.credentialAbuse = credentialAbuse;
    this.subjectCustody = subjectCustody;
    this.primaryAuthentication = Objects.requireNonNull(primaryAuthentication);
    this.accounts = Objects.requireNonNull(accounts);
    this.generations = Objects.requireNonNull(generations);
    this.evidenceRepository = Objects.requireNonNull(evidenceRepository);
    this.policyRepository = Objects.requireNonNull(policyRepository);
    this.clock = Objects.requireNonNull(clock);
    this.cryptography = Objects.requireNonNull(cryptography);
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    guardedTransaction = new TransactionTemplate(transactions);
    guardedTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    guardedTransaction.setTimeout(5);
  }

  /**
   * Performs actual enabled-password or stored verified-email-OTP reauthentication and retains its
   * exact Account/action/creation-operation evidence in the same writable owner transaction.
   */
  public AccountRecentReauthenticationEvidence reauthenticate(Request request) {
    requireRequest(request);
    if (!AccountRecentReauthenticationPolicy.PURPOSE.equals(request.purpose)) throw conflict();
    return reauthenticate(
        request,
        action -> transaction.execute(ignored -> action.get()),
        policy -> {},
        () -> {},
        account ->
            primaryAuthentication.authenticateControlUiPrimaryIdentity(
                EmailCanonicalization.normalize(request.email), request.secret));
  }

  /**
   * The private operator's reauthentication. A new credential spends the same shared attempt budget
   * as sign-in; an exact retained request replays without another admission or one-time code.
   */
  AccountRecentReauthenticationEvidence reauthenticateDevOperator(Request request) {
    requireRequest(request);
    if (!AccountRecentReauthenticationPolicy.PURPOSE.equals(request.purpose)) throw conflict();
    var source = AccountDevOperatorInvocation.requireCurrent();
    if (credentialAbuse == null || subjectCustody == null) {
      throw AccountCredentialAbuseRefusal.unavailable();
    }
    if (Boolean.TRUE.equals(
        transaction.execute(
            ignored -> evidenceRepository.findByRequest(request.requestId).isPresent()))) {
      // Evidence is never removed, so this always takes the replay path.
      return reauthenticate(
          request,
          action -> transaction.execute(ignored -> action.get()),
          policy -> {},
          () -> {},
          account -> {
            throw conflict();
          });
    }
    String email = EmailCanonicalization.normalize(request.email);
    var admission =
        subjectCustody.admit(
            new AccountCredentialAbuseService.CredentialSourceContext(
                source.canonicalClientAddress(), AccountCredentialAbuseService.Transport.HTTP),
            email);
    var attempt = new OperatorAttempt();
    return reauthenticate(
        request,
        action -> retainUnderSharedBudget(admission, attempt, action),
        policy -> {},
        () -> {
          // After the local denial committed and outside SQL.
          if (attempt.credentialFailed) subjectCustody.recordFailure(admission);
        },
        account -> {
          var identity =
              primaryAuthentication.authenticateControlUiPrimaryIdentity(
                  email,
                  request.secret,
                  () -> {
                    if (!credentialAbuse.isUsable(admission.permit())) {
                      throw AccountCredentialAbuseRefusal.unavailable();
                    }
                    attempt.verificationStarted = true;
                  });
          attempt.verified = true;
          return identity;
        });
  }

  private static final class OperatorAttempt {
    private boolean verificationStarted;
    private boolean verified;
    private boolean credentialFailed;
  }

  private Attempt retainUnderSharedBudget(
      AccountCredentialAdmissionCoordinator.Admission admission,
      OperatorAttempt attempt,
      Supplier<Attempt> action) {
    try {
      return guardedTransaction.execute(ignored -> {
        subjectCustody.lockVerification(admission);
        Attempt result = action.get();
        attempt.credentialFailed =
            result.denial != null
                && attempt.verificationStarted
                && AuthenticationErrorCodes.INVALID_CREDENTIALS.equals(result.denial.code);
        if (!attempt.credentialFailed) {
          subjectCustody.completeVerificationWithoutFailure(admission);
        }
        return result;
      });
    } catch (RuntimeException failure) {
      // Release only when no credential was checked or it was correct. Anything else stays
      // reserved, because its result is unknown.
      if (!attempt.verificationStarted || attempt.verified) {
        try {
          transaction.executeWithoutResult(
              ignored -> subjectCustody.completeVerificationWithoutFailure(admission));
        } catch (RuntimeException releaseFailure) {
          failure.addSuppressed(releaseFailure);
        }
      }
      if (failure
          instanceof AccountCredentialAdmissionCoordinator.VerificationReservationNotCurrent) {
        throw AccountCredentialAbuseRefusal.unavailable();
      }
      throw failure;
    }
  }

  AccountRecentReauthenticationEvidence reauthenticateAndBindBilling(
      Request request,
      AccountControlUiActorService actors,
      String bearer,
      Consumer<AccountRecentReauthenticationPolicy.Effective> validatePolicy,
      Consumer<AccountRecentReauthenticationEvidence> bind) {
    requireRequest(request);
    if (!AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(request.purpose)
        || request.billingContext == null) throw conflict();
    // Exact retained retries authenticate against the existing request MAC. Fresh requests
    // perform the expensive verifier before taking the shared producer locks.
    boolean retained =
        Boolean.TRUE.equals(
            transaction.execute(
                ignored -> evidenceRepository.findByRequest(request.requestId).isPresent()));
    BillingPrimaryVerification verification =
        retained
            ? null
            : primaryAuthentication.preverifyBillingPrimaryCredential(
                request.accountId, EmailCanonicalization.normalize(request.email), request.secret);
    var authorizedActor =
        new AtomicReference<AccountControlUiActorService.AccountAuthenticatedActor>();
    var retainedEvidence =
        reauthenticate(
            request,
            action ->
                actors.withCurrentAccount(
                    bearer,
                    actor -> {
                      if (!request.accountId.equals(actor.accountId())) throw conflict();
                      authorizedActor.set(actor);
                      try {
                        Attempt attempt = action.get();
                        if (attempt.denial == null) {
                          var evidence =
                              requireCurrentBillingEvidenceLocked(
                                  attempt.evidence.evidenceId(),
                                  actor.accountId(),
                                  request.creationOperationId);
                          bind.accept(evidence);
                          Instant validatedAt = requireCurrentEvidence(evidence);
                          if (!validatedAt.isBefore(evidence.billingContext().invoiceExpiresAt())) {
                            throw new BillingTimeExpired();
                          }
                          actors.requireCurrentOriginalToken(actor);
                        } else {
                          try {
                            actors.requireCurrentOriginalToken(actor);
                          } catch (
                              AccountControlUiActorService.OriginalAccountBearerTimeRefused
                                  expired) {
                            // Keep the denial as a normal transaction result so failed-attempt
                            // accounting commits before returning the session refusal.
                            return new Attempt(null, attempt.denial, expired);
                          }
                        }
                        return attempt;
                      } catch (SignedSuccessAlreadyRetained
                          | BillingTimeExpired
                          | BillingProofExpired
                          | FreshReauthenticationInvoiceBusy refused) {
                        // Eligibility and binding may wait past bearer and billing deadlines.
                        actors.requireCurrentOriginalToken(actor);
                        throw refused;
                      }
                    }),
            validatePolicy,
            () -> actors.requireCurrentOriginalToken(Objects.requireNonNull(authorizedActor.get())),
            account ->
                primaryAuthentication.applyBillingPrimaryVerification(account, verification));
    actors.requireCurrentOriginalToken(Objects.requireNonNull(authorizedActor.get()));
    return retainedEvidence;
  }

  private static void requireRequest(Request request) {
    Objects.requireNonNull(request, "Account reauthentication request is required");
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Recent reauthentication must own its Account transaction");
    }
    requireNonNilUuid(request.requestId, "stable reauthentication request ID");
    requireNonNilUuid(request.accountId, "expected Account identity");
    requireNonNilUuid(request.creationOperationId, "stable creation operation ID");
    if (request.requestId.equals(request.creationOperationId)) {
      throw new IllegalArgumentException(
          "Distinct reauthentication request and operation IDs are required");
    }
    if (request.email == null
        || request.email.isBlank()
        || request.email.length() > 254
        || request.secret == null
        || request.secret.isEmpty()
        || request.secret.length() > 1024) {
      throw new IllegalArgumentException("Bounded Account reauthentication request is required");
    }
  }

  private AccountRecentReauthenticationEvidence reauthenticate(
      Request request,
      Function<Supplier<Attempt>, Attempt> retainInOwnerTransaction,
      Consumer<AccountRecentReauthenticationPolicy.Effective> validatePolicy,
      Runnable afterCommittedDenial,
      Function<Account, ControlUiPrimaryIdentity> authenticate) {
    byte[] credentialRequest = credentialRequest(request);
    Attempt attempt;
    try {
      attempt =
          retainInOwnerTransaction.apply(() -> {
            // Match billing's Account-before-request lock order. Validate the locked row only
            // for new evidence so exact historical game-creation replay keeps its semantics.
            Optional<Account> lockedAccount =
                accounts.findByAccountUuidForUpdate(request.accountId);
            evidenceRepository.lockRequest(request.requestId);
            Optional<AccountRecentReauthenticationEvidence> existingRequest =
                evidenceRepository.findByRequest(request.requestId);
            if (existingRequest.isPresent()) {
              AccountRecentReauthenticationEvidence existing = existingRequest.orElseThrow();
              requireExactRequest(existing, request);
              return replayAttempt(existing, credentialRequest);
            }
            if (!AccountRecentReauthenticationPolicy.supportedPurpose(request.purpose)) {
              throw conflict();
            }
            if (AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(request.purpose)
                && request.billingContext == null) {
              throw conflict();
            }

            evidenceRepository.lockCreationOperation(request.creationOperationId);
            if (evidenceRepository
                .findByCreationOperation(request.creationOperationId)
                .isPresent()) {
              throw conflict();
            }

            Account account = requireCurrentAccount(request.accountId, lockedAccount);
            // Resolve and lock the current policy before primary authentication. Missing policy
            // therefore cannot consume an OTP or commit a new authentication grant.
            AccountRecentReauthenticationPolicy.Effective policy =
                policyRepository.resolveCurrentForPurpose(request.purpose);
            validatePolicy.accept(policy);
            String email = EmailCanonicalization.normalize(request.email);
            if (!email.equals(EmailCanonicalization.normalize(account.getEmail()))) {
              throw conflict();
            }

            ControlUiPrimaryIdentity authenticated;
            try {
              authenticated = authenticate.apply(account);
            } catch (AuthenticationException denied) {
              // Return the denial from the transaction callback so normal failed-attempt
              // accounting commits. A successful OTP remains rollback-capable with retention.
              return Attempt.denied(denied.getCode(), denied.getMessage());
            }
            if (!request.accountId.equals(authenticated.accountId())
                || !request.accountId.equals(account.getAccountUuid())) {
              throw conflict();
            }

            ScopeState authority = generations.read(AuthorityScope.account(request.accountId));
            requireAccountAuthority(request.accountId, authority);
            IssuanceFence fence = Objects.requireNonNull(authority.issuanceFence());
            var issuedAt = proofClock(request.purpose).truncatedTo(ChronoUnit.MICROS);
            byte[] requestPayload =
                AccountRecentReauthenticationRepository.requestPayload(
                    request.requestId,
                    request.accountId,
                    request.purpose,
                    request.creationOperationId,
                    request.billingContext);
            var evidence =
                new AccountRecentReauthenticationEvidence(
                    UUID.randomUUID(),
                    request.requestId,
                    request.accountId,
                    request.purpose,
                    request.creationOperationId,
                    AccountRecentReauthenticationRepository.digest(requestPayload),
                    account.getAccountUuidProvenance(),
                    account.getAccountUuidSourceNumericId(),
                    account.getLifecycleState(),
                    authority.generation(),
                    authority.sourceVersion(),
                    fence.value(),
                    fence.sourceVersion(),
                    policy.platformVersion(),
                    policy.deploymentVersion(),
                    policy.effectivePolicyVersion(),
                    policy.recentAgeSeconds(),
                    policy.maxClockSkewSeconds(),
                    issuedAt,
                    request.billingContext);
            String keyId = cryptography.currentKeyId();
            var replayProof =
                new AccountRecentReauthenticationRepository.ReplayProof(
                    keyId, cryptography.recentReauthenticationRequestMac(keyId, credentialRequest));
            evidenceRepository.insert(evidence, requestPayload, replayProof);
            return Attempt.success(
                evidenceRepository.findByRequest(request.requestId).orElseThrow());
          });
      if (attempt == null) {
        throw unavailable();
      }
      if (attempt.bearerTimeRefusal != null) throw attempt.bearerTimeRefusal;
      if (attempt.denial != null) {
        afterCommittedDenial.run();
        throw new AuthenticationException(attempt.denial.code, attempt.denial.message);
      }
      var expected = Objects.requireNonNull(attempt.evidence);
      var readback =
          transaction.execute(ignored -> {
            evidenceRepository.lockRequest(expected.requestId());
            var retained = evidenceRepository.readExactOriginal(expected);
            if (!replayCredentialsMatch(retained, credentialRequest)) {
              throw unavailable();
            }
            return retained;
          });
      if (readback == null) throw unavailable();
      return readback;
    } finally {
      Arrays.fill(credentialRequest, (byte) 0);
    }
  }

  // Public replay holds the original request lock. Credential denials leave the callback as
  // values so the failed-attempt history commits before any exception reaches the caller.
  private Attempt replayAttempt(AccountRecentReauthenticationEvidence evidence, byte[] request) {
    if (evidenceRepository.countReplayFailures(evidence) >= 5) {
      return Attempt.denied("INVALID_CREDENTIALS", "Invalid credentials");
    }
    if (!replayCredentialsMatch(evidence, request)) {
      evidenceRepository.recordReplayFailure(evidence);
      return Attempt.denied("INVALID_CREDENTIALS", "Invalid credentials");
    }
    return Attempt.success(evidence);
  }

  private boolean replayCredentialsMatch(
      AccountRecentReauthenticationEvidence evidence, byte[] request) {
    var proof =
        evidenceRepository
            .findReplayProof(evidence)
            .orElseThrow(AccountRecentReauthenticationService::unavailable);
    byte[] expected = HexFormat.of().parseHex(proof.mac());
    byte[] supplied = new byte[0];
    try {
      supplied =
          HexFormat.of()
              .parseHex(cryptography.recentReauthenticationRequestMac(proof.keyId(), request));
      return MessageDigest.isEqual(expected, supplied);
    } finally {
      Arrays.fill(expected, (byte) 0);
      Arrays.fill(supplied, (byte) 0);
    }
  }

  private static byte[] credentialRequest(Request request) {
    byte[] identity =
        AccountRecentReauthenticationRepository.requestPayload(
            request.requestId,
            request.accountId,
            request.purpose,
            request.creationOperationId,
            request.billingContext);
    byte[] email = new byte[0];
    byte[] secret = new byte[0];
    try {
      email = strictUtf8(EmailCanonicalization.normalize(request.email));
      secret = strictUtf8(request.secret);
      return ByteBuffer.allocate(12 + identity.length + email.length + secret.length)
          .putInt(identity.length)
          .put(identity)
          .putInt(email.length)
          .put(email)
          .putInt(secret.length)
          .put(secret)
          .array();
    } finally {
      Arrays.fill(identity, (byte) 0);
      Arrays.fill(email, (byte) 0);
      Arrays.fill(secret, (byte) 0);
    }
  }

  private static byte[] strictUtf8(String value) {
    try {
      ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(value));
      byte[] bytes = new byte[encoded.remaining()];
      encoded.get(bytes);
      if (encoded.hasArray()) Arrays.fill(encoded.array(), (byte) 0);
      return bytes;
    } catch (CharacterCodingException invalid) {
      throw new IllegalArgumentException("Credential request must contain valid Unicode");
    }
  }

  /**
   * Locked consume point for a later Account game-creation commit transaction. A CONSUMED result is
   * new validated evidence; EXACT_REPLAY is only a replay marker and the caller must return the
   * original durable creation result, never execute another creation side effect.
   */
  public Validation validateAndConsumeLocked(
      AccountRecentReauthenticationEvidence presented,
      UUID expectedAccountId,
      String expectedPurpose,
      UUID expectedCreationOperationId) {
    AccountRecentReauthenticationEvidence evidence =
        lockExactBinding(
            presented, expectedAccountId, expectedPurpose, expectedCreationOperationId);
    Optional<AccountRecentReauthenticationRepository.Consumption> previous =
        evidenceRepository.findConsumption(evidence.evidenceId());
    if (previous.isPresent()) {
      if (!previous.orElseThrow().matches(evidence)) {
        throw conflict();
      }
      return new Validation(Disposition.EXACT_REPLAY, evidence);
    }

    Instant validatedAt = requireCurrentEvidence(evidence);
    evidenceRepository.insertConsumption(evidence, validatedAt);
    return new Validation(Disposition.CONSUMED, evidence);
  }

  /**
   * Checks exact unconsumed evidence for pending creation without consuming it. Every call checks
   * current Account identity, authority, policy and age in the caller's writable owner transaction.
   * The returned evidence is only a same-transaction current observation, not a durable grant;
   * producers must still order applicable source changes and revalidate at their commit boundary.
   * Already consumed evidence is refused even when final-result recovery may replay its
   * consumption.
   */
  public AccountRecentReauthenticationEvidence validatePendingCreationLocked(
      AccountRecentReauthenticationEvidence presented,
      UUID expectedAccountId,
      String expectedPurpose,
      UUID expectedCreationOperationId) {
    AccountRecentReauthenticationEvidence evidence =
        lockExactBinding(
            presented, expectedAccountId, expectedPurpose, expectedCreationOperationId);
    if (evidenceRepository.findConsumption(evidence.evidenceId()).isPresent()) {
      throw unavailable();
    }
    requireCurrentEvidence(evidence);
    return evidence;
  }

  private AccountRecentReauthenticationEvidence lockExactBinding(
      AccountRecentReauthenticationEvidence presented,
      UUID expectedAccountId,
      String expectedPurpose,
      UUID expectedCreationOperationId) {
    requireWritableTransaction();
    Objects.requireNonNull(presented, "Typed Account reauthentication evidence is required");
    requireNonNilUuid(expectedAccountId, "expected Account identity");
    requireNonNilUuid(expectedCreationOperationId, "expected creation operation ID");
    if (!AccountRecentReauthenticationPolicy.supportedPurpose(expectedPurpose)) {
      throw conflict();
    }

    AccountRecentReauthenticationEvidence evidence = evidenceRepository.lockExact(presented);
    if (!expectedAccountId.equals(evidence.accountId())
        || !expectedPurpose.equals(evidence.purpose())
        || !expectedCreationOperationId.equals(evidence.creationOperationId())) {
      throw conflict();
    }
    return evidence;
  }

  /**
   * Current billing proof, including a previous exact one-time consumption, never game creation.
   */
  public AccountRecentReauthenticationEvidence requireCurrentBillingEvidenceLocked(
      UUID evidenceId, UUID accountId, UUID operationId) {
    var retained =
        evidenceRepository
            .findByEvidenceId(evidenceId)
            .orElseThrow(AccountRecentReauthenticationService::unavailable);
    var exact =
        lockExactBinding(
            retained, accountId, AccountRecentReauthenticationPolicy.BILLING_PURPOSE, operationId);
    requireCurrentEvidence(exact);
    return exact;
  }

  private Instant proofClock(String purpose) {
    return AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(purpose)
        ? evidenceRepository.billingWallClock()
        : clock.instant();
  }

  private Instant requireCurrentEvidence(AccountRecentReauthenticationEvidence evidence) {
    Account account = requireCurrentAccount(evidence.accountId());
    if (account.getAccountUuidProvenance() != evidence.identityProvenance()
        || !Objects.equals(
            account.getAccountUuidSourceNumericId(), evidence.identitySourceNumericId())
        || account.getLifecycleState() != AccountLifecycleState.ACTIVE
        || evidence.lifecycleState() != AccountLifecycleState.ACTIVE) {
      throw unavailable();
    }
    ScopeState authority = generations.read(AuthorityScope.account(evidence.accountId()));
    requireAccountAuthority(evidence.accountId(), authority);
    IssuanceFence fence = Objects.requireNonNull(authority.issuanceFence());
    if (authority.generation() != evidence.accountAuthorityGeneration()
        || authority.sourceVersion() != evidence.accountAuthoritySourceVersion()
        || fence.value() != evidence.issuanceFence()
        || fence.sourceVersion() != evidence.issuanceFenceSourceVersion()) {
      throw unavailable();
    }

    AccountRecentReauthenticationPolicy.Effective policy =
        policyRepository.resolveCurrentForPurpose(evidence.purpose());
    if (policy.platformVersion() != evidence.platformPolicyVersion()
        || policy.deploymentVersion() != evidence.deploymentPolicyVersion()
        || !policy.effectivePolicyVersion().equals(evidence.effectivePolicyVersion())
        || policy.recentAgeSeconds() != evidence.recentAgeSeconds()
        || policy.maxClockSkewSeconds() != evidence.maxClockSkewSeconds()) {
      throw unavailable();
    }
    Instant validatedAt = proofClock(evidence.purpose());
    if (!policy.isRecent(evidence.issuedAt(), validatedAt)) {
      if (AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(evidence.purpose())
          && billingProofElapsed(evidence, validatedAt)) {
        throw new BillingProofExpired();
      }
      throw unavailable();
    }
    return validatedAt;
  }

  private static boolean billingProofElapsed(
      AccountRecentReauthenticationEvidence evidence, Instant validatedAt) {
    try {
      return !validatedAt.isBefore(
          evidence
              .issuedAt()
              .plusSeconds(evidence.recentAgeSeconds())
              .minusSeconds(evidence.maxClockSkewSeconds()));
    } catch (ArithmeticException | java.time.DateTimeException invalidTimestamp) {
      return false;
    }
  }

  /** The otherwise-current exact billing proof elapsed at the authoritative wall clock. */
  public static final class BillingProofExpired extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    private BillingProofExpired() {
      super("Account recent-reauthentication authority is unavailable");
    }
  }

  private Account requireCurrentAccount(UUID accountId) {
    return requireCurrentAccount(accountId, accounts.findByAccountUuidForUpdate(accountId));
  }

  private static Account requireCurrentAccount(UUID accountId, Optional<Account> lockedAccount) {
    Account account = lockedAccount.orElseThrow(AccountRecentReauthenticationService::unavailable);
    if (account.getId() == null
        || account.getId() <= 0L
        || !accountId.equals(account.getAccountUuid())
        || account.getAccountUuidSourceNumericId() == null
        || !account.getId().equals(account.getAccountUuidSourceNumericId())
        || !AccountIdentityProvenance.isAccepted(account.getAccountUuidProvenance())
        || account.getLifecycleState() != AccountLifecycleState.ACTIVE) {
      throw unavailable();
    }
    return account;
  }

  private static void requireAccountAuthority(UUID accountId, ScopeState authority) {
    if (authority == null
        || !AuthorityScope.account(accountId).equals(authority.scope())
        || authority.generation() <= 0L
        || authority.sourceVersion() <= 0L
        || authority.issuanceFence() == null
        || !accountId.equals(authority.issuanceFence().accountId())
        || authority.issuanceFence().value() <= 0L
        || authority.issuanceFence().sourceVersion() <= 0L) {
      throw unavailable();
    }
  }

  private static void requireExactRequest(
      AccountRecentReauthenticationEvidence evidence, Request request) {
    byte[] payload =
        AccountRecentReauthenticationRepository.requestPayload(
            request.requestId,
            request.accountId,
            request.purpose,
            request.creationOperationId,
            request.billingContext);
    if (!evidence.requestId().equals(request.requestId)
        || !evidence.accountId().equals(request.accountId)
        || !evidence.purpose().equals(request.purpose)
        || !evidence.creationOperationId().equals(request.creationOperationId)
        || !evidence
            .requestDigest()
            .equals(AccountRecentReauthenticationRepository.digest(payload))) {
      throw conflict();
    }
    if (!Objects.equals(evidence.billingContext(), request.billingContext)) throw conflict();
  }

  private static void requireNonNilUuid(UUID value, String field) {
    if (value == null || value.equals(new UUID(0L, 0L))) {
      throw new IllegalArgumentException("Non-nil UUID " + field + " is required");
    }
  }

  private static void requireWritableTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
      throw new IllegalStateException(
          "Recent reauthentication consume requires the writable creation transaction");
    }
  }

  private static IllegalStateException conflict() {
    return new IdempotencyConflictException();
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Account recent-reauthentication authority is unavailable");
  }

  /** Secret-bearing input is transient and deliberately has a redacted string representation. */
  public static final class Request {
    private final UUID requestId;
    private final UUID accountId;
    private final String purpose;
    private final UUID creationOperationId;
    private final AccountRecentReauthenticationEvidence.BillingContext billingContext;
    private final String email;
    private final String secret;

    public Request(
        UUID requestId,
        UUID accountId,
        String purpose,
        UUID creationOperationId,
        String email,
        String secret) {
      this(requestId, accountId, purpose, creationOperationId, null, email, secret);
    }

    public Request(
        UUID requestId,
        UUID accountId,
        String purpose,
        UUID creationOperationId,
        AccountRecentReauthenticationEvidence.BillingContext billingContext,
        String email,
        String secret) {
      this.requestId = requestId;
      this.accountId = accountId;
      this.purpose = purpose;
      this.creationOperationId = creationOperationId;
      this.billingContext = billingContext;
      this.email = email;
      this.secret = secret;
      if (billingContext != null
          && (!AccountRecentReauthenticationPolicy.BILLING_PURPOSE.equals(purpose)
              || !Objects.equals(accountId, billingContext.accountId())
              || !Objects.equals(creationOperationId, billingContext.authorizationRequestId()))) {
        throw new IllegalArgumentException("Typed billing context differs from Account request");
      }
    }

    @Override
    public String toString() {
      return "AccountRecentReauthenticationService.Request[redacted]";
    }
  }

  public enum Disposition {
    CONSUMED,
    EXACT_REPLAY
  }

  public static final class Validation {
    private final Disposition disposition;
    private final AccountRecentReauthenticationEvidence evidence;

    private Validation(Disposition disposition, AccountRecentReauthenticationEvidence evidence) {
      this.disposition = Objects.requireNonNull(disposition);
      this.evidence = Objects.requireNonNull(evidence);
    }

    public Disposition disposition() {
      return disposition;
    }

    public AccountRecentReauthenticationEvidence evidence() {
      return evidence;
    }

    @Override
    public String toString() {
      return "AccountRecentReauthenticationService.Validation[redacted]";
    }
  }

  public static final class IdempotencyConflictException extends IllegalStateException {
    private IdempotencyConflictException() {
      super("Recent reauthentication request identity conflicts with retained evidence");
    }
  }

  private static final class Attempt {
    private final AccountRecentReauthenticationEvidence evidence;
    private final PrimaryDenial denial;
    private final AccountControlUiActorService.OriginalAccountBearerTimeRefused bearerTimeRefusal;

    private Attempt(AccountRecentReauthenticationEvidence evidence, PrimaryDenial denial) {
      this(evidence, denial, null);
    }

    private Attempt(
        AccountRecentReauthenticationEvidence evidence,
        PrimaryDenial denial,
        AccountControlUiActorService.OriginalAccountBearerTimeRefused bearerTimeRefusal) {
      if ((evidence == null) == (denial == null)) {
        throw new IllegalArgumentException("Exactly one reauthentication result is required");
      }
      this.evidence = evidence;
      this.denial = denial;
      this.bearerTimeRefusal = bearerTimeRefusal;
    }

    static Attempt success(AccountRecentReauthenticationEvidence evidence) {
      return new Attempt(Objects.requireNonNull(evidence), null);
    }

    static Attempt denied(String code, String message) {
      return new Attempt(null, new PrimaryDenial(code, message));
    }
  }

  private record PrimaryDenial(String code, String message) {
    private PrimaryDenial {
      Objects.requireNonNull(code);
      Objects.requireNonNull(message);
    }
  }
}
