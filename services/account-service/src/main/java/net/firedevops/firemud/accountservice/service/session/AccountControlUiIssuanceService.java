package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountAuthorityUnavailable;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority.AccountRestrictionRefused;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.accountservice.repository.AccountPlatformRestrictionOperationRepository.RestrictionProjectionUnavailableException;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseRefusal;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAbuseService;
import net.firedevops.firemud.accountservice.service.auth.AccountCredentialAdmissionCoordinator;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.impl.AccountServiceImpl;
import net.firedevops.firemud.accountservice.service.session.AccountControlUiRegistryReader.RegistryAbsentException;
import net.firedevops.firemud.common.EmailCanonicalization;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.SourceContext;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import org.jooq.exception.DataAccessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Genuine Account and creator issuance/recovery. Only Account issuance is selected by the isolated
 * checkout receiving composition; creator receiving and default production activation remain
 * closed. Primary credentials, existing owner sources and actual Coordination are all required. An
 * independently protected exact peer binding supplies transport identity, never creator authority.
 */
public final class AccountControlUiIssuanceService {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(AccountControlUiIssuanceService.class);
  private final AccountServiceImpl primaryAuthentication;
  private final AccountCredentialAbuseService credentialAbuse;
  private final AccountCredentialAdmissionCoordinator subjectCustody;
  private final AccountControlUiIssuanceRepository operations;
  private final AccountControlUiAccountAuthority authority;
  private final DraftAuthorizationFenceRepository fences;
  private final AccountControlUiSignerOwner signers;
  private final AccountControlUiResponseCryptography cryptography;
  private final AccountControlUiCoordination registry;
  private final AccountControlUiActorService actors;
  private final TransactionTemplate transaction;
  private final TransactionTemplate guardedVerificationTransaction;
  private final Clock clock;
  private final long sessionSafetyMarginMillis;
  private final String protectedCallerUri;
  // Rotating keyset for this node's one-item maintenance pass.
  private UUID revocationCursor;

  public AccountControlUiIssuanceService(
      AccountServiceImpl primaryAuthentication,
      AccountCredentialAbuseService credentialAbuse,
      AccountControlUiIssuanceRepository operations,
      AccountControlUiAccountAuthority authority,
      DraftAuthorizationFenceRepository fences,
      AccountControlUiSignerOwner signers,
      AccountControlUiResponseCryptography cryptography,
      AccountControlUiCoordination registry,
      AccountControlUiActorService actors,
      PlatformTransactionManager transactions,
      Clock clock,
      @Value("${firemud.auth.session-safety-margin-ms:300000}") long sessionSafetyMarginMillis,
      String independentlyProtectedCallerUri) {
    this(
        primaryAuthentication,
        credentialAbuse,
        operations,
        authority,
        fences,
        signers,
        cryptography,
        registry,
        actors,
        transactions,
        clock,
        sessionSafetyMarginMillis,
        independentlyProtectedCallerUri,
        null);
  }

  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification = "Injected Account owner services and repositories are shared collaborators.")
  public AccountControlUiIssuanceService(
      AccountServiceImpl primaryAuthentication,
      AccountCredentialAbuseService credentialAbuse,
      AccountControlUiIssuanceRepository operations,
      AccountControlUiAccountAuthority authority,
      DraftAuthorizationFenceRepository fences,
      AccountControlUiSignerOwner signers,
      AccountControlUiResponseCryptography cryptography,
      AccountControlUiCoordination registry,
      AccountControlUiActorService actors,
      PlatformTransactionManager transactions,
      Clock clock,
      long sessionSafetyMarginMillis,
      String independentlyProtectedCallerUri,
      AccountCredentialAdmissionCoordinator subjectCustody) {
    this.primaryAuthentication = Objects.requireNonNull(primaryAuthentication);
    this.credentialAbuse = credentialAbuse;
    this.subjectCustody = subjectCustody;
    this.operations = Objects.requireNonNull(operations);
    this.authority = Objects.requireNonNull(authority);
    this.fences = Objects.requireNonNull(fences);
    this.signers = Objects.requireNonNull(signers);
    this.cryptography = Objects.requireNonNull(cryptography);
    this.registry = Objects.requireNonNull(registry);
    this.actors = Objects.requireNonNull(actors);
    this.clock = Objects.requireNonNull(clock);
    if (sessionSafetyMarginMillis < 0L) {
      throw new IllegalArgumentException("Nonnegative Account session cleanup margin required");
    }
    this.sessionSafetyMarginMillis = sessionSafetyMarginMillis;
    protectedCallerUri =
        GrpcPeerIdentity.parseUri(independentlyProtectedCallerUri)
            .orElseThrow(
                () -> new IllegalArgumentException("One protected exact issuer peer URI required"))
            .uri();
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    guardedVerificationTransaction = new TransactionTemplate(transactions);
    guardedVerificationTransaction.setIsolationLevel(
        TransactionDefinition.ISOLATION_READ_COMMITTED);
    guardedVerificationTransaction.setTimeout(5);
  }

  public IssuedCredential issue(Request request, CapturedEnvironmentBoundary environment) {
    Objects.requireNonNull(request);
    tenantAuthority();
    return issueInternal(
        new Invocation(
            request.requestId,
            request.email,
            request.secret,
            request.callerContextId,
            AccountControlUiAuthority.ScopeKind.TENANT,
            java.util.Optional.of(request.tenantId),
            java.util.Optional.of(Objects.requireNonNull(environment)),
            java.util.Optional.empty()));
  }

  /** Account-global sign-in: no tenant, membership, creator or terms selector is accepted. */
  public IssuedCredential issueAccount(AccountSignInRequest request) {
    Objects.requireNonNull(request);
    return issueInternal(
        new Invocation(
            request.requestId,
            request.email,
            request.secret,
            request.callerContextId,
            AccountControlUiAuthority.ScopeKind.ACCOUNT,
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.of(request.sourceContext)));
  }

  /** Explicit non-workload operator route only. Ordinary Gateway issuance remains unchanged. */
  IssuedCredential issueDevOperatorAccount(AccountSignInRequest request) {
    Objects.requireNonNull(request);
    var source = AccountDevOperatorInvocation.requireCurrent();
    requireDevOperatorComposition();
    if (!source.equals(request.sourceContext())) throw denied();
    return issueInternal(
        new Invocation(
            request.requestId,
            request.email,
            request.secret,
            request.callerContextId,
            AccountControlUiAuthority.ScopeKind.ACCOUNT,
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.of(source)),
        true);
  }

  IssuedCredential issueDevOperatorTenant(
      Request request, CapturedEnvironmentBoundary environment) {
    Objects.requireNonNull(request);
    var source = AccountDevOperatorInvocation.requireCurrent();
    requireDevOperatorComposition();
    return issueInternal(
        new Invocation(
            request.requestId,
            request.email,
            request.secret,
            request.callerContextId,
            AccountControlUiAuthority.ScopeKind.TENANT,
            java.util.Optional.of(request.tenantId),
            java.util.Optional.of(Objects.requireNonNull(environment)),
            java.util.Optional.of(source)),
        true);
  }

  void requireDevOperatorComposition() {
    if (!"spiffe://firemud/ns/playable-dev/sa/spring-cloud-gateway".equals(protectedCallerUri)
        || !(authority instanceof AccountControlUiAuthority)
        || credentialAbuse == null
        || subjectCustody == null) throw denied();
  }

  private void completeVerificationWithoutFailure(GuardedAdmission admission) {
    if (admission != null && admission.custody() != null) {
      subjectCustody.completeVerificationWithoutFailure(admission.custody());
    }
  }

  private InitialPreparation executeVerification(
      GuardedAdmission admission, TransactionCallback<InitialPreparation> action) {
    var verification =
        admission != null && admission.custody() != null
            ? guardedVerificationTransaction
            : transaction;
    try {
      return verification.execute(action);
    } catch (BeforeCredentialVerificationExpired
        | AccountCredentialAdmissionCoordinator.VerificationReservationNotCurrent expired) {
      // Only the pre-credential guards can produce this marker. A failed rollback
      // propagates its transaction exception instead and cannot reach this cleanup.
      if (admission != null && admission.custody() != null) {
        transaction.executeWithoutResult(unused -> completeVerificationWithoutFailure(admission));
      }
      throw AccountCredentialAbuseRefusal.unavailable();
    } catch (VerifiedPrimaryNonFailureRefusal unavailable) {
      // The transaction returned only after successful rollback. Release the exact reservation
      // without charging a credential failure or committing primary authentication side effects.
      if (admission != null && admission.custody() != null) {
        try {
          transaction.executeWithoutResult(unused -> completeVerificationWithoutFailure(admission));
        } catch (RuntimeException releaseFailure) {
          unavailable.failure.addSuppressed(releaseFailure);
        }
      }
      throw unavailable.failure;
    }
  }

  private static final class VerifiedPrimaryNonFailureRefusal extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final RuntimeException failure;

    private VerifiedPrimaryNonFailureRefusal(RuntimeException failure) {
      super(failure);
      this.failure = failure;
    }
  }

  private static final class BeforeCredentialVerificationExpired extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private IssuedCredential issueInternal(Invocation request) {
    return issueInternal(request, false);
  }

  private IssuedCredential issueInternal(Invocation request, boolean dedicatedOperator) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("Control-ui workflow cannot inherit owner SQL locks");
    }
    Objects.requireNonNull(request);
    var environment = request.environment;
    // Account sign-in and the private operator's tenant sign-in carry a verified source and spend
    // the shared credential attempt budget. The ordinary Gateway tenant path carries none.
    final boolean sharedBudget = request.sourceContext.isPresent();
    if (sharedBudget
        && request.scopeKind == AccountControlUiAuthority.ScopeKind.TENANT
        && !dedicatedOperator) throw denied();
    final String actualCaller;
    if (dedicatedOperator) {
      requireDevOperatorComposition();
      AccountDevOperatorInvocation.requireCurrent();
      actualCaller = AccountDevOperatorInvocation.URI;
    } else {
      var peer = GrpcPeerIdentity.current();
      if (peer == null || !protectedCallerUri.equals(peer.uri())) throw denied();
      actualCaller = peer.uri();
    }
    String email = EmailCanonicalization.normalize(request.email);
    Map<String, Object> requestFields = new java.util.LinkedHashMap<>();
    // Source is transient new-attempt input. Preserve the immutable v1 credential replay MAC;
    // a source change neither creates a new operation nor resets its retained failure budget.
    requestFields.put("schema", "account-control-ui-request/v1");
    requestFields.put("requestId", request.requestId.toString());
    requestFields.put("email", email);
    requestFields.put("secret", request.secret);
    if (request.scopeKind == AccountControlUiAuthority.ScopeKind.TENANT) {
      requestFields.put("canonicalTenantId", request.tenantId.orElseThrow().toString());
    } else {
      requestFields.put("authorizationScope", AccountControlUiAuthority.ScopeKind.ACCOUNT.name());
    }
    requestFields.put("callerWorkload", actualCaller);
    requestFields.put("callerContextId", request.callerContextId.toString());
    byte[] exactRequest = AccountControlUiAuthority.canonical(requestFields);
    try {
      // Retained exact replay is selected before consulting the availability of shared abuse state.
      // Release all SQL locks before the remote shared admission. A concurrent winner is selected
      // again under the same request lock before local password/OTP verification.
      InitialPreparation initial =
          sharedBudget
              ? transaction.execute(ignored -> selectReplay(request, actualCaller, exactRequest))
              : null;
      GuardedAdmission admission = null;
      AccountCredentialAbuseRefusal admissionRefusal = null;
      if (initial == null && sharedBudget) {
        try {
          admission = admitNewAccountAttempt(request);
        } catch (AccountCredentialAbuseRefusal refusal) {
          admissionRefusal = refusal;
        }
      }
      final GuardedAdmission selectedAdmission = admission;
      final AccountCredentialAbuseService.Permit selectedPermit =
          selectedAdmission == null ? null : selectedAdmission.permit();
      final AccountCredentialAbuseRefusal selectedRefusal = admissionRefusal;
      if (initial == null) {
        initial =
            executeVerification(
                selectedAdmission,
                ignored -> {
                  if (selectedAdmission != null && selectedAdmission.custody() != null) {
                    subjectCustody.lockVerification(selectedAdmission.custody());
                  }
                  var replay = selectReplay(request, actualCaller, exactRequest);
                  if (replay != null) {
                    completeVerificationWithoutFailure(selectedAdmission);
                    return replay;
                  }
                  if (selectedRefusal != null) throw selectedRefusal;
                  if (sharedBudget && !credentialAbuse.isUsable(selectedPermit))
                    throw new BeforeCredentialVerificationExpired();
                  // Preserve canonical tenant -> Account owner order before OTP/advisory
                  // authentication.
                  java.util.Optional<AccountControlUiAuthority.Snapshot> tenantSource;
                  try {
                    tenantSource =
                        request.scopeKind == AccountControlUiAuthority.ScopeKind.TENANT
                            ? java.util.Optional.of(
                                tenantAuthority()
                                    .captureInitial(
                                        request.tenantId.orElseThrow(), environment.orElseThrow()))
                            : java.util.Optional.empty();
                    tenantSource.ifPresent(
                        value -> fences.lockProducerSourcesNowait(value.sources()));
                  } catch (RuntimeException beforePrimary) {
                    if (selectedAdmission == null || selectedAdmission.custody() == null) {
                      throw beforePrimary;
                    }
                    // No credential was checked, so this attempt costs nothing.
                    throw new VerifiedPrimaryNonFailureRefusal(beforePrimary);
                  }
                  AccountServiceImpl.ControlUiPrimaryIdentity authenticated;
                  try {
                    authenticated =
                        sharedBudget
                            ? primaryAuthentication.authenticateControlUiPrimaryIdentity(
                                email,
                                request.secret,
                                () -> {
                                  if (!credentialAbuse.isUsable(selectedPermit)) {
                                    throw new BeforeCredentialVerificationExpired();
                                  }
                                })
                            : primaryAuthentication.authenticateControlUiPrimaryIdentity(
                                email, request.secret);
                  } catch (AuthenticationException denial) {
                    // Only primary denial commits attempt accounting. No signer/issuance work
                    // follows.
                    if (!"AUTH_INVALID_CREDENTIALS".equals(denial.getCode())) {
                      completeVerificationWithoutFailure(selectedAdmission);
                    }
                    return new InitialPreparation(null, denial);
                  }
                  AccountControlUiAuthority.Snapshot source;
                  try {
                    source =
                        tenantSource.orElseGet(
                            () -> authority.captureAccount(authenticated.accountId()));
                  } catch (AccountRestrictionRefused
                      | AccountAuthorityUnavailable
                      | RestrictionProjectionUnavailableException restriction) {
                    if (selectedAdmission == null || selectedAdmission.custody() == null) {
                      throw restriction;
                    }
                    throw new VerifiedPrimaryNonFailureRefusal(restriction);
                  }
                  if (!source.actor().equals(authenticated.accountId())
                      || source.scopeKind() != request.scopeKind) {
                    if (selectedAdmission == null || selectedAdmission.custody() == null) {
                      throw denied();
                    }
                    throw new VerifiedPrimaryNonFailureRefusal(denied());
                  }
                  if (source.scopeKind() == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
                    try {
                      fences.lockProducerSourcesNowait(source.sources());
                    } catch (DataAccessException lockFailure) {
                      if (!"55P03".equals(lockFailure.sqlState())
                          || selectedAdmission == null
                          || selectedAdmission.custody() == null) {
                        throw lockFailure;
                      }
                      throw new VerifiedPrimaryNonFailureRefusal(lockFailure);
                    }
                  }
                  AccountControlUiSignerOwner.Capture signer;
                  try {
                    signer = signers.captureCurrent();
                  } catch (
                      AccountControlUiSignerOwner.SignerSourceUnavailableException unavailable) {
                    if (selectedAdmission == null || selectedAdmission.custody() == null) {
                      throw unavailable;
                    }
                    throw new VerifiedPrimaryNonFailureRefusal(unavailable);
                  }
                  String macKey = cryptography.currentKeyId();
                  String requestDigest;
                  try {
                    requestDigest = cryptography.requestDigest(macKey, exactRequest);
                  } catch (AccountControlUiResponseCryptography.RequestMacUnavailable unavailable) {
                    if (selectedAdmission == null || selectedAdmission.custody() == null) {
                      throw unavailable;
                    }
                    // Primary succeeded but no issuance was prepared.
                    throw new VerifiedPrimaryNonFailureRefusal(unavailable);
                  }
                  var stored =
                      operations.prepare(
                          request.requestId,
                          actualCaller,
                          request.callerContextId,
                          macKey,
                          requestDigest,
                          authenticated,
                          source,
                          signer,
                          Instant.ofEpochSecond(clock.instant().getEpochSecond()),
                          sessionSafetyMarginMillis);
                  completeVerificationWithoutFailure(selectedAdmission);
                  return new InitialPreparation(new Prepared(stored, source, signer), null);
                });
      }
      if (initial == null) {
        throw denied();
      }
      if (selectedAdmission != null
          && selectedAdmission.custody() != null
          && initial.denial instanceof AuthenticationException failure
          && "AUTH_INVALID_CREDENTIALS".equals(failure.getCode())) {
        subjectCustody.recordFailure(selectedAdmission.custody());
      }
      if (initial.denial != null) {
        // This runs after SQL completion. Shared-accounting failure must not become a credential
        // denial or roll back the original OTP failure history.
        if (selectedAdmission != null
            && selectedAdmission.custody() == null
            && initial.denial instanceof AuthenticationException failure
            && "AUTH_INVALID_CREDENTIALS".equals(failure.getCode())) {
          if (TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
          var recorded = credentialAbuse.recordFailure(selectedPermit);
          if (recorded == null
              || recorded.outcome() != AccountCredentialAbuseService.Outcome.FAILURE_RECORDED)
            throw AccountCredentialAbuseRefusal.from(recorded);
        }
        throw initial.denial;
      }
      Prepared preparation = Objects.requireNonNull(initial.prepared);
      var original = preparation.stored;
      if ("PREPARED".equals(original.status)) {
        var spec =
            new AccountControlUiSigningSpec(
                original.operationId,
                original.requestId,
                original.jti,
                preparation.source,
                original.issuedAt,
                original.expiresAt);
        if (!Arrays.equals(original.claims, AccountControlUiAuthority.canonical(spec.claims()))) {
          throw denied();
        }
        var bindingDenied = new AtomicReference<RuntimeException>();
        signers.sign(
            preparation.signer,
            spec,
            (tokenHash, credential) -> {
              String compact = new String(credential, StandardCharsets.US_ASCII);
              var signed = actors.verifySigned(compact);
              actors.requireSignerIdentity(original, signed);
              if (!Arrays.equals(
                  original.claims, AccountControlUiAuthority.canonical(signed.claims.claims()))) {
                throw denied();
              }
              byte[] binding = envelopeBinding(original, tokenHash);
              try {
                byte[] encrypted = cryptography.seal(credential, binding, original.recoveryExpiry);
                transaction.execute(ignored -> {
                  var stillCurrent = current(original, environment);
                  operations.bindCandidate(
                      stillCurrent.stored, tokenHash, encrypted, binding, stillCurrent.signer);
                  return null;
                });
              } catch (AccountResponseEnvelopeCryptography.ResponseSealExpiredException expired) {
                bindingDenied.set(new RecoveryLost(original));
              } catch (PermanentRecoveryDenialException
                  | RecoveryLost
                  | AccountRestrictionRefused denial) {
                // The transaction has rolled back. Carry only the typed result out of the
                // signer callback; the signer's own failures must still propagate unchanged.
                bindingDenied.set(denial);
              }
            });
        var denial = bindingDenied.get();
        if (denial != null) throw denial;
      }
      var candidate = transaction.execute(ignored -> current(original, environment).stored);
      if (candidate == null) {
        throw denied();
      }
      AccountControlUiIssuanceRepository.Committed committed;
      if ("CANDIDATE".equals(candidate.status)) {
        committed = registerOrRecoverCommitted(candidate, environment);
      } else if ("COMMITTED".equals(candidate.status)) {
        committed =
            transaction.execute(ignored -> {
              current(candidate, environment);
              return operations.requireCommitted(candidate);
            });
      } else {
        throw denied();
      }
      if (committed == null) {
        throw denied();
      }
      try {
        registry.activate(committed);
      } catch (IllegalStateException activationFailure) {
        boolean durablyRevoked;
        try {
          durablyRevoked =
              Boolean.TRUE.equals(
                  transaction.execute(ignored -> operations.isDurablyRevoked(committed.stored)));
        } catch (RuntimeException unavailable) {
          // An unproved read is not authoritative denial; preserve the original activation result.
          throw activationFailure;
        }
        if (durablyRevoked) throw new PermanentRecoveryDenialException();
        throw activationFailure;
      }
      var envelope =
          transaction.execute(ignored -> {
            current(committed.stored, environment);
            return operations.envelope(committed.stored);
          });
      if (envelope == null
          || !Arrays.equals(
              envelope.binding(), envelopeBinding(committed.stored, committed.tokenHash()))) {
        throw new RecoveryLost(committed.stored);
      }
      byte[] credential;
      try {
        credential =
            cryptography.open(
                envelope.encrypted(), envelope.binding(), committed.stored.recoveryExpiry);
      } catch (AccountResponseEnvelopeCryptography.IntegrityException
          | AccountResponseEnvelopeCryptography.ResponseRecoveryExpiredException permanent) {
        throw new RecoveryLost(committed.stored);
      }
      try {
        if (!committed.tokenHash().equals(AccountControlUiIssuanceRepository.hash(credential))) {
          throw new RecoveryLost(committed.stored);
        }
        String compact = new String(credential, StandardCharsets.US_ASCII);
        if (request.scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
          var actor = actors.authenticateAccount(compact);
          if (!actor.accountId().equals(committed.stored.accountId)
              || !actor.issuanceOperationId().equals(committed.stored.operationId)) {
            throw denied();
          }
        } else {
          var actor =
              actors.authenticate(
                  compact, request.tenantId.orElseThrow(), environment.orElseThrow());
          if (!actor.accountId().equals(committed.stored.accountId)
              || !actor.issuanceOperationId().equals(committed.stored.operationId)) {
            throw denied();
          }
        }
        if (!clock.instant().isBefore(committed.stored.recoveryExpiry)) {
          throw new RecoveryLost(committed.stored);
        }
        return new IssuedCredential(
            credential,
            committed.stored.accountId,
            committed.stored.expiresAt,
            committed.stored.recoveryExpiry);
      } catch (RegistryAbsentException missing) {
        if (Boolean.TRUE.equals(
            transaction.execute(ignored -> operations.isDurablyRevoked(committed.stored)))) {
          throw new PermanentRecoveryDenialException();
        }
        throw new IllegalStateException("Final Account registry evidence unavailable", missing);
      } finally {
        Arrays.fill(credential, (byte) 0);
      }
    } catch (RecoveryLost permanent) {
      // Caller conflicts and unavailable SQL/custody/Coordination never enter this path.
      // Persist denial first; ambiguous/missing Redis evidence leaves REVOKING, never success.
      var failed =
          transaction.execute(ignored -> operations.beginRecoveryFailure(permanent.original));
      if (failed == null
          || !java.util.List.of("FAILED", "REVOKING", "REVOKED").contains(failed.status)) {
        throw denied();
      }
      // The committed row already denies recovery and bearer use. Only maintenance waits for
      // Coordination and records an exact cleanup receipt.
      throw new PermanentRecoveryDenialException();
    } finally {
      Arrays.fill(exactRequest, (byte) 0);
    }
  }

  /** Runs only in the isolated receiving composition that creates this owner. */
  @Scheduled(
      fixedDelayString = "${firemud.account.checkout-receiving.revocation-retry-interval-ms:5000}")
  public synchronized void retryDurableRevocation() {
    UUID after = revocationCursor;
    try {
      var pending =
          transaction.execute(ignored -> {
            operations.boundRevocationMaintenanceQueries();
            return operations.nextDurableRevocation(after, clock.millis());
          });
      if (pending == null) {
        revocationCursor = null;
        return;
      }
      // Advance before Coordination: one refused row must not starve other work.
      revocationCursor = pending.operationId;
      finishRevocation(pending);
    } catch (RuntimeException failure) {
      // Preserve the durable denial. Do not log owner identifiers or provider detail.
      LOGGER.debug(
          "Account control-ui revocation remains pending ({})", failure.getClass().getSimpleName());
    }
  }

  private AccountControlUiIssuanceRepository.Committed registerOrRecoverCommitted(
      AccountControlUiIssuanceRepository.Stored candidate,
      java.util.Optional<CapturedEnvironmentBoundary> environment) {
    AccountControlUiCoordination.Receipt pending;
    try {
      pending =
          registry.registerPending(
              candidate.tokenHash, candidate.pendingRegistry, candidate.expiryMillis());
    } catch (IllegalStateException registrationFailure) {
      try {
        var recovered =
            transaction.execute(ignored -> {
              var observed = current(candidate, environment);
              return "COMMITTED".equals(observed.stored.status)
                  ? operations.requireCommitted(observed.stored)
                  : null;
            });
        if (recovered != null) return recovered;
      } catch (PermanentRecoveryDenialException | RecoveryLost | AccountRestrictionRefused denial) {
        throw denial;
      } catch (RuntimeException unavailable) {
        // An unproved read cannot authorize recovery or overwrite the original refusal.
        throw registrationFailure;
      }
      throw registrationFailure;
    }
    return transaction.execute(ignored -> {
      var observed = current(candidate, environment);
      return operations.commit(observed.stored, pending);
    });
  }

  private void finishRevocation(AccountControlUiIssuanceRepository.Stored pending) {
    var receipt = registry.revoke(pending);
    transaction.execute(ignored -> {
      operations.boundRevocationMaintenanceQueries();
      operations.finishRecoveryFailure(pending, receipt);
      return null;
    });
  }

  private void requireRequestBinding(
      AccountControlUiIssuanceRepository.Stored stored, Invocation request, String caller) {
    if (!stored.requestId.equals(request.requestId)
        || stored.scopeKind() != request.scopeKind
        || !stored.optionalTenantId().equals(request.tenantId)
        || !stored.caller.equals(caller)
        || !stored.callerContextId.equals(request.callerContextId)) {
      throw new IdempotencyConflictException();
    }
  }

  private boolean matchesOriginalRequest(
      AccountControlUiIssuanceRepository.Stored stored, byte[] exactRequest) {
    byte[] expected = stored.requestDigest.getBytes(StandardCharsets.US_ASCII);
    byte[] supplied =
        cryptography
            .requestDigest(stored.requestMacKeyId, exactRequest)
            .getBytes(StandardCharsets.US_ASCII);
    try {
      return MessageDigest.isEqual(expected, supplied);
    } finally {
      Arrays.fill(expected, (byte) 0);
      Arrays.fill(supplied, (byte) 0);
    }
  }

  public static final class IdempotencyConflictException extends IllegalArgumentException {
    public IdempotencyConflictException() {
      super("Control-ui issuance idempotency conflict");
    }
  }

  /** Signals a retained original credential that can no longer be recovered. */
  public static final class PermanentRecoveryDenialException extends IllegalStateException {
    public PermanentRecoveryDenialException() {
      super("Control-ui original credential recovery is permanently denied");
    }
  }

  private Prepared current(
      AccountControlUiIssuanceRepository.Stored original,
      java.util.Optional<CapturedEnvironmentBoundary> environment) {
    // Missing cleanup evidence identifies a retained pre-margin row; never reinterpret or reissue
    // it.
    original.expiryMillis();
    if (!clock.instant().isBefore(original.recoveryExpiry)
        || java.util.List.of("FAILED", "REVOKING", "REVOKED").contains(original.status)) {
      throw new RecoveryLost(original);
    }
    var source =
        original.scopeKind() == AccountControlUiAuthority.ScopeKind.ACCOUNT
            ? authority.captureAccount(original.accountId)
            : tenantAuthority()
                .capture(original.accountId, original.tenantId(), environment.orElseThrow());
    fences.lockProducerSourcesNowait(source.sources());
    if (!Arrays.equals(source.evidence(), original.sources)) {
      throw new PermanentRecoveryDenialException();
    }
    var signer = signers.requireOriginal(original.signerReceipt);
    var stored = operations.findRequest(original.requestId);
    if (stored == null
        || !stored.operationId.equals(original.operationId)
        || !Arrays.equals(stored.sources, original.sources)
        || !Arrays.equals(stored.claims, original.claims)
        || !Arrays.equals(stored.signerReceipt, original.signerReceipt)) {
      throw new PermanentRecoveryDenialException();
    }
    if (java.util.List.of("FAILED", "REVOKING", "REVOKED").contains(stored.status)) {
      throw new RecoveryLost(stored);
    }
    return new Prepared(stored, source, signer);
  }

  private static byte[] envelopeBinding(
      AccountControlUiIssuanceRepository.Stored original, String tokenHash) {
    Map<String, Object> binding = new java.util.LinkedHashMap<>();
    binding.put("purpose", "account-control-ui-original-credential/v1");
    binding.put("operationId", original.operationId.toString());
    binding.put("requestId", original.requestId.toString());
    binding.put("accountId", original.accountId.toString());
    if (original.scopeKind() == AccountControlUiAuthority.ScopeKind.TENANT) {
      binding.put("tenantId", original.tenantId().toString());
    } else {
      binding.put("authorizationScope", AccountControlUiAuthority.ScopeKind.ACCOUNT.name());
    }
    binding.put("callerWorkload", original.caller);
    binding.put("callerContextId", original.callerContextId.toString());
    binding.put("requestMacKeyId", original.requestMacKeyId);
    binding.put("requestDigest", original.requestDigest);
    binding.put("tokenHash", tokenHash);
    binding.put("claimsDigest", AccountControlUiIssuanceRepository.hash(original.claims));
    binding.put("bundleDigest", AccountControlUiIssuanceRepository.hash(original.bundle));
    binding.put(
        "signerReceiptDigest", AccountControlUiIssuanceRepository.hash(original.signerReceipt));
    binding.put("recoveryExpiresAt", original.recoveryExpiry.toString());
    return AccountControlUiAuthority.canonical(binding);
  }

  private InitialPreparation selectReplay(Invocation request, String peer, byte[] exactRequest) {
    var existing = operations.findRequest(request.requestId);
    if (existing != null) requireRequestBinding(existing, request, peer);
    // Refuse a known foreign context without waiting on its request lock, then reread while locked.
    operations.lockReplayRequest(request.requestId);
    existing = operations.findRequest(request.requestId);
    if (existing == null) return null;
    requireRequestBinding(existing, request, peer);
    if (operations.countReplayFailures(existing) >= 5) {
      return new InitialPreparation(null, new IdempotencyConflictException());
    }
    if (!matchesOriginalRequest(existing, exactRequest)) {
      operations.recordReplayFailure(existing);
      return new InitialPreparation(null, new IdempotencyConflictException());
    }
    return new InitialPreparation(current(existing, request.environment), null);
  }

  private GuardedAdmission admitNewAccountAttempt(Invocation request) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) throw denied();
    if (credentialAbuse == null) throw AccountCredentialAbuseRefusal.unavailable();
    var source = request.sourceContext.orElseThrow(AccountCredentialAbuseRefusal::unavailable);
    var credentialSource =
        new AccountCredentialAbuseService.CredentialSourceContext(
            source.canonicalClientAddress(), AccountCredentialAbuseService.Transport.HTTP);
    // The key builder bounds the presented value before canonicalizing it.
    if (subjectCustody != null) {
      var claim = subjectCustody.admit(credentialSource, request.email);
      return new GuardedAdmission(claim.permit(), claim);
    }
    var decision = credentialAbuse.admit(credentialSource, request.email);
    if (decision == null || decision.outcome() != AccountCredentialAbuseService.Outcome.ADMITTED) {
      throw AccountCredentialAbuseRefusal.from(decision);
    }
    return new GuardedAdmission(decision.permit(), null);
  }

  private record GuardedAdmission(
      AccountCredentialAbuseService.Permit permit,
      AccountCredentialAdmissionCoordinator.Admission custody) {}

  private record Invocation(
      UUID requestId,
      String email,
      String secret,
      UUID callerContextId,
      AccountControlUiAuthority.ScopeKind scopeKind,
      java.util.Optional<UUID> tenantId,
      java.util.Optional<CapturedEnvironmentBoundary> environment,
      java.util.Optional<SourceContext> sourceContext) {
    private Invocation {
      Objects.requireNonNull(scopeKind);
      Objects.requireNonNull(tenantId);
      Objects.requireNonNull(environment);
      Objects.requireNonNull(sourceContext);
      boolean tenant = scopeKind == AccountControlUiAuthority.ScopeKind.TENANT;
      if (tenant != tenantId.isPresent()
          || tenant != environment.isPresent()
          || (!tenant && sourceContext.isEmpty())) {
        throw new IllegalArgumentException(
            "Explicit control-ui scope and source selection required");
      }
    }

    @Override
    public String toString() {
      return "AccountControlUiIssuanceService.Invocation[redacted]";
    }
  }

  public record AccountSignInRequest(
      UUID requestId,
      String email,
      String secret,
      UUID callerContextId,
      SourceContext sourceContext) {
    public AccountSignInRequest {
      if (requestId == null
          || requestId.equals(new UUID(0L, 0L))
          || callerContextId == null
          || callerContextId.equals(new UUID(0L, 0L))
          || email == null
          || email.isBlank()
          || email.length() > 254
          || secret == null
          || secret.isEmpty()
          || secret.length() > 1024
          || sourceContext == null) {
        throw new IllegalArgumentException("Exact bounded account-global sign-in request required");
      }
    }

    @Override
    public String toString() {
      return "AccountControlUiIssuanceService.AccountSignInRequest[redacted]";
    }
  }

  private record InitialPreparation(Prepared prepared, RuntimeException denial) {
    private InitialPreparation {
      if ((prepared == null) == (denial == null)) {
        throw new IllegalArgumentException(
            "Exactly one initial creator preparation outcome required");
      }
    }
  }

  private record Prepared(
      AccountControlUiIssuanceRepository.Stored stored,
      AccountControlUiAuthority.Snapshot source,
      AccountControlUiSignerOwner.Capture signer) {}

  /**
   * Only permanent loss established against the original owner record, never dependency failure.
   */
  private static final class RecoveryLost extends RuntimeException {
    private final AccountControlUiIssuanceRepository.Stored original;

    private RecoveryLost(AccountControlUiIssuanceRepository.Stored original) {
      super("Original protected control-ui recovery permanently unavailable");
      this.original = original;
    }
  }

  public record Request(
      UUID requestId, String email, String secret, UUID tenantId, UUID callerContextId) {
    public Request {
      if (requestId == null
          || email == null
          || email.isBlank()
          || email.length() > 254
          || secret == null
          || secret.isEmpty()
          || secret.length() > 1024
          || tenantId == null
          || callerContextId == null) {
        throw new IllegalArgumentException("Exact bounded issuer request required");
      }
    }

    @Override
    public String toString() {
      return "AccountControlUiIssuanceService.Request[redacted]";
    }
  }

  public static final class IssuedCredential implements AutoCloseable {
    private final byte[] bytes;
    private final UUID accountId;
    private final Instant expiresAt, recoveryExpiresAt;

    private IssuedCredential(
        byte[] bytes, UUID accountId, Instant expiresAt, Instant recoveryExpiresAt) {
      this.bytes = bytes.clone();
      this.accountId = Objects.requireNonNull(accountId);
      this.expiresAt = expiresAt;
      this.recoveryExpiresAt = recoveryExpiresAt;
    }

    public UUID accountId() {
      return accountId;
    }

    public byte[] compactBytes() {
      return bytes.clone();
    }

    public Instant expiresAt() {
      return expiresAt;
    }

    public Instant recoveryExpiresAt() {
      return recoveryExpiresAt;
    }

    @Override
    public void close() {
      Arrays.fill(bytes, (byte) 0);
    }

    @Override
    public String toString() {
      return "AccountControlUiIssuanceService.IssuedCredential[redacted]";
    }
  }

  private AccountControlUiAuthority tenantAuthority() {
    if (authority instanceof AccountControlUiAuthority tenantAuthority) return tenantAuthority;
    throw denied();
  }

  private static IllegalStateException denied() {
    return new IllegalStateException("Control-ui original issuance/current recovery unavailable");
  }
}
