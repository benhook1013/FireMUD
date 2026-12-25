package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAccountAuthority;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.authordraft.DraftAuthorizationFenceRepository;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService.CapturedEnvironmentBoundary;
import net.firedevops.firemud.common.authoring.DevReviewedDraftGrpcCodec;
import net.firedevops.firemud.common.authoring.DraftAuthorizationFenceBinding;
import net.firedevops.firemud.common.authoring.DraftCommitBinding;
import net.firedevops.firemud.common.security.AccountAsymmetricJwtVerifier;
import net.firedevops.firemud.common.security.AccountPublicJwksCache;
import net.firedevops.firemud.common.security.AccountPublicJwksCache.SourceIdentity;
import net.firedevops.firemud.common.security.ControlUiJwtProfileValidator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Genuine Account and creator currentness with same-transaction original Draft ordering. Only the
 * Account actor is selected by isolated checkout receiving; default production activation stays
 * closed.
 */
public final class AccountControlUiActorService {
  private static final String INITIAL_DRAFT_EPOCH = "0";
  private static final AccountAsymmetricJwtVerifier.ExplicitRouteProfilePolicy POLICY =
      new AccountAsymmetricJwtVerifier.ExplicitRouteProfilePolicy(
          "account-internal-creator-draft",
          "control-ui",
          "control-ui",
          "firemud-account-service",
          "control-ui",
          ControlUiJwtProfileValidator.REQUIRED_CLAIMS,
          ControlUiJwtProfileValidator.OPTIONAL_CLAIMS,
          300,
          0,
          16384,
          claims -> ControlUiJwtProfileValidator.validateClaims(claims, 1));
  private final AccountControlUiIssuanceRepository operations;
  private final AccountControlUiAccountAuthority authority;
  private final AccountControlUiSignerOwner signers;
  private final AccountControlUiCoordination registry;
  private final AccountJwtJwksTrustedSource publicSource;
  private volatile PinnedSource pinned;
  private final DraftAuthorizationFenceRepository fences;
  private final TransactionTemplate transaction;
  private final Clock clock;

  public AccountControlUiActorService(
      AccountControlUiIssuanceRepository operations,
      AccountControlUiAccountAuthority authority,
      AccountControlUiSignerOwner signers,
      AccountControlUiCoordination registry,
      AccountJwtJwksTrustedSource publicSource,
      DraftAuthorizationFenceRepository fences,
      PlatformTransactionManager transactions,
      Clock clock) {
    this(operations, authority, signers, registry, publicSource, fences, transactions, clock, true);
  }

  /**
   * For a process that has to start before its first signer is published: the public key source is
   * pinned by the first use instead of here. Until then every use fails; once set, the pin never
   * changes.
   */
  static AccountControlUiActorService beforeSignerPublication(
      AccountControlUiIssuanceRepository operations,
      AccountControlUiAccountAuthority authority,
      AccountControlUiSignerOwner signers,
      AccountControlUiCoordination registry,
      AccountJwtJwksTrustedSource publicSource,
      DraftAuthorizationFenceRepository fences,
      PlatformTransactionManager transactions,
      Clock clock) {
    return new AccountControlUiActorService(
        operations, authority, signers, registry, publicSource, fences, transactions, clock, false);
  }

  private AccountControlUiActorService(
      AccountControlUiIssuanceRepository operations,
      AccountControlUiAccountAuthority authority,
      AccountControlUiSignerOwner signers,
      AccountControlUiCoordination registry,
      AccountJwtJwksTrustedSource publicSource,
      DraftAuthorizationFenceRepository fences,
      PlatformTransactionManager transactions,
      Clock clock,
      boolean requirePublishedSource) {
    this.operations = Objects.requireNonNull(operations);
    this.authority = Objects.requireNonNull(authority);
    this.signers = Objects.requireNonNull(signers);
    this.registry = Objects.requireNonNull(registry);
    this.publicSource = Objects.requireNonNull(publicSource);
    this.fences = Objects.requireNonNull(fences);
    this.clock = Objects.requireNonNull(clock);
    if (requirePublishedSource) pinned();
    transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private record PinnedSource(SourceIdentity identity, AccountPublicJwksCache cache) {}

  private PinnedSource pinned() {
    var current = pinned;
    if (current != null) return current;
    synchronized (this) {
      if (pinned == null) {
        var identity = publicSource.sourceIdentity();
        pinned =
            new PinnedSource(
                identity,
                new AccountPublicJwksCache(publicSource, identity, clock, Duration.ofSeconds(30)));
      }
      return pinned;
    }
  }

  public AuthenticatedActor authenticate(
      String compactJwt, UUID selectedTenant, CapturedEnvironmentBoundary environment) {
    tenantAuthority();
    return withCurrent(
        compactJwt,
        selectedTenant,
        environment,
        current ->
            new AuthenticatedActor(
                current.stored.accountId,
                current.stored.tenantId,
                current.stored.operationId,
                current.stored.tokenHash));
  }

  /** Account identity observation only; mutation callers must use withCurrentAccount. */
  public AccountAuthenticatedActor authenticateAccount(String compactJwt) {
    return withCurrentScope(
        compactJwt,
        AccountControlUiAuthority.ScopeKind.ACCOUNT,
        null,
        null,
        current -> new AccountAuthenticatedActor(current.stored));
  }

  /** Consumes current Account evidence and producer fences in the mutation's owner transaction. */
  public <T> T withCurrentAccount(
      String compactJwt, Function<AccountAuthenticatedActor, T> action) {
    Objects.requireNonNull(action, "current Account action is required");
    return withCurrentAccountSources(
        compactJwt, current -> action.apply(new AccountAuthenticatedActor(current.stored)));
  }

  /**
   * Fresh authenticated Account sources inside the owner transaction and producer-source locks.
   * This is a same-transaction observation, not durable multi-owner protection or a promise of
   * later external registry/JWKS continuity.
   */
  <T> T withCurrentAccountSources(String compactJwt, Function<Current, T> action) {
    Objects.requireNonNull(action, "current Account source action is required");
    return withCurrentScope(
        compactJwt,
        AccountControlUiAuthority.ScopeKind.ACCOUNT,
        null,
        null,
        current -> {
          fences.lockProducerSourcesNowait(current.source.sources());
          requireCurrentOriginalToken(current.stored.issuedAt, current.stored.expiresAt, true);
          return action.apply(current);
        });
  }

  /** Exact retained producer recovery; absence alone permits a fresh authenticated claim. */
  boolean readHeldOriginalDraft(DraftAuthorizationFenceBinding original) {
    outsideSql();
    return Objects.requireNonNull(
        transaction.execute(ignored -> {
          var retained = fences.readOriginalBinding(original.operationId());
          if (retained.isEmpty()) return false;
          if (!Arrays.equals(retained.get().canonicalBytes(), original.canonicalBytes()))
            throw io.grpc.Status.FAILED_PRECONDITION.asRuntimeException();
          var order = fences.read(original);
          // Account may reserve before dispatch. That grants no order, so the current creator must
          // still claim it.
          if (order.ordering() == DraftAuthorizationFenceRepository.Ordering.RESERVED) return false;
          if (order.ordering() != DraftAuthorizationFenceRepository.Ordering.COMMIT_ORDER
              || order.reservedAt() == null
              || order.orderedAt() == null
              || !Arrays.equals(order.binding(), original.canonicalBytes())
              || fences.readSettlement(original)
                  != DraftAuthorizationFenceRepository.Settlement.PENDING)
            throw io.grpc.Status.FAILED_PRECONDITION.asRuntimeException();
          return true;
        }));
  }

  /** The exact original operation already retained under this ID; absence proves no reservation. */
  Optional<DraftAuthorizationFenceBinding> readRetainedOriginalDraft(UUID operationId) {
    outsideSql();
    return Objects.requireNonNull(
        transaction.execute(ignored -> fences.readOriginalBinding(operationId)));
  }

  /**
   * Builds and reserves one original Draft operation from the current creator's own Account sources
   * in the transaction that captured them. The complete dispatch is checked before it can commit,
   * so an operation that could never be sent is never reserved. A concurrent exact retry gets the
   * reservation that won. The operation is only reserved here; its commit order is claimed later by
   * the authenticated Game Design owner.
   */
  DevReviewedDraftGrpcCodec.CommitRequest reserveReviewedDraft(
      String compactJwt,
      DevReviewedDraftGrpcCodec.ProposalRequest proposal,
      DraftCommitBinding reviewed,
      CapturedEnvironmentBoundary environment) {
    Objects.requireNonNull(proposal);
    Objects.requireNonNull(reviewed);
    return withCurrent(
        compactJwt,
        reviewed.target().canonicalTenantId(),
        environment,
        current -> {
          fences.lockProducerSourcesNowait(current.source.sources());
          // Only the fence identity is this call's own choice; everything else must be the same.
          UUID fenceId =
              fences
                  .readOriginalBinding(proposal.commitOperationId())
                  .map(DraftAuthorizationFenceBinding::fenceId)
                  .orElseGet(UUID::randomUUID);
          var original =
              new DraftAuthorizationFenceBinding(
                      proposal.commitOperationId(),
                      reviewed.requestId(),
                      reviewed.commitId(),
                      fenceId,
                      current.stored.accountId,
                      reviewed.target().canonicalTenantId(),
                      reviewed.target().canonicalVersionId(),
                      reviewed.baseCommitId(),
                      INITIAL_DRAFT_EPOCH,
                      reviewed.canonicalBytes(),
                      reviewed.canonicalBytes(),
                      reviewed.digest(),
                      current.source.sources())
                  .withRequiredOwners();
          var dispatch = new DevReviewedDraftGrpcCodec.CommitRequest(proposal.initial(), original);
          fences.requireOnlyOperationForVersion(original);
          fences.reserve(original);
          return dispatch;
        });
  }

  /** No transport or World mutation: original Account reservation/order is the only effect. */
  public DraftAuthorizationFenceRepository.FenceSnapshot claimOriginalDraft(
      String compactJwt,
      DraftAuthorizationFenceBinding original,
      CapturedEnvironmentBoundary environment) {
    Objects.requireNonNull(original);
    return withCurrent(
        compactJwt,
        original.tenantId(),
        environment,
        current -> {
          if (!original.actorAccountId().equals(current.stored.accountId)
              || !exactSources(original.sources(), current.source.sources())) {
            throw denied();
          }
          // Never wait for a source-first writer while retaining captured owner rows.
          fences.lockProducerSourcesNowait(current.source.sources());
          fences.reserve(original);
          var order = fences.claimCommitOrder(original);
          if (fences.readSettlement(original)
              != DraftAuthorizationFenceRepository.Settlement.PENDING) throw denied();
          return order;
        });
  }

  <T> T withCurrent(
      String compactJwt,
      UUID selectedTenant,
      CapturedEnvironmentBoundary environment,
      Function<Current, T> action) {
    Objects.requireNonNull(selectedTenant, "selected tenant is required");
    return withCurrentScope(
        compactJwt,
        AccountControlUiAuthority.ScopeKind.TENANT,
        selectedTenant,
        environment,
        action);
  }

  /** Explicit developer action owner capture; the callback owns the new durable source hold. */
  <T> T withCurrentDevOperator(
      String compactJwt,
      UUID selectedTenant,
      CapturedEnvironmentBoundary environment,
      Function<Current, T> action) {
    return withCurrent(compactJwt, selectedTenant, environment, action);
  }

  private <T> T withCurrentScope(
      String compactJwt,
      AccountControlUiAuthority.ScopeKind scopeKind,
      UUID selectedTenant,
      CapturedEnvironmentBoundary environment,
      Function<Current, T> action) {
    outsideSql();
    if (scopeKind == AccountControlUiAuthority.ScopeKind.TENANT) tenantAuthority();
    var signed = verifySigned(compactJwt);
    var acceptedKey = readAcceptedSignerKey(signed.claims.keyId());
    String tokenHash =
        AccountControlUiIssuanceRepository.hash(compactJwt.getBytes(StandardCharsets.US_ASCII));
    byte[] exactRegistry = registry.readActive(tokenHash);
    return transaction.execute(ignored -> {
      var stored = operations.findToken(tokenHash);
      if (scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
        requireNotRevokedAccountBearer(stored, tokenHash, null);
      }
      if (stored == null
          || stored.scopeKind() != scopeKind
          || (scopeKind == AccountControlUiAuthority.ScopeKind.TENANT
              && !selectedTenant.equals(stored.tenantId()))
          || !"COMMITTED".equals(stored.status)
          || !Arrays.equals(stored.activeRegistry, exactRegistry)
          || !Arrays.equals(
              stored.claims, AccountControlUiAuthority.canonical(signed.claims.claims()))) {
        throw denied();
      }
      requireSignerIdentity(stored, signed);
      requireAcceptedSignerKey(stored, acceptedKey);
      signers.requireOriginal(stored.signerReceipt);
      var current =
          switch (scopeKind) {
            case ACCOUNT -> authority.captureAccount(stored.accountId);
            case TENANT -> tenantAuthority().capture(stored.accountId, selectedTenant, environment);
          };
      if (current.scopeKind() != scopeKind) throw denied();
      if (scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
        requireCurrentAccountClaims(current, signed.claims.claims());
      }
      if (!Arrays.equals(current.evidence(), stored.sources)) {
        if (scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
          throw new AccountBearerCurrentnessRefused();
        }
        throw denied();
      }
      AccountControlUiIssuanceRepository.Committed committed;
      try {
        committed = operations.requireCommitted(stored);
      } catch (IllegalStateException refused) {
        // A concurrent durable revocation can win while the exact row is being locked.
        // Only affirmative evidence from that original Account issuance changes the status.
        if (scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
          requireNotRevokedAccountBearer(
              operations.findToken(tokenHash), tokenHash, stored.operationId);
        }
        throw refused;
      }
      if (!committed.tokenHash().equals(tokenHash)) {
        throw denied();
      }
      if (scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT) {
        var original = operations.findToken(tokenHash);
        requireNotRevokedAccountBearer(original, tokenHash, stored.operationId);
        if (!sameCommittedOperation(stored, original)
            || !Arrays.equals(original.activeRegistry, exactRegistry)) throw denied();
      }
      requireCurrentOriginalToken(
          stored.issuedAt,
          stored.expiresAt,
          scopeKind == AccountControlUiAuthority.ScopeKind.ACCOUNT);
      return action.apply(new Current(stored, current));
    });
  }

  /**
   * Revalidates an already committed control-ui actor without requiring the caller to forward its
   * JWT again. The token jti selects Account's immutable issuance record; active registry readback,
   * original signer provenance, expiry, and current Account sources are still independently
   * required. The supplied action runs in the same owner transaction as source capture.
   */
  <T> T withCurrentCommitted(
      UUID actorAccountId,
      UUID selectedTenant,
      UUID tokenJti,
      CapturedEnvironmentBoundary environment,
      Function<Current, T> action) {
    outsideSql();
    Objects.requireNonNull(actorAccountId, "actor account is required");
    Objects.requireNonNull(selectedTenant, "selected tenant is required");
    Objects.requireNonNull(tokenJti, "control-ui token jti is required");
    Objects.requireNonNull(environment, "captured Account environment is required");
    tenantAuthority();
    Objects.requireNonNull(action, "current actor action is required");
    var original = transaction.execute(ignored -> operations.findTokenJti(tokenJti));
    if (original == null
        || !actorAccountId.equals(original.accountId)
        || original.scopeKind() != AccountControlUiAuthority.ScopeKind.TENANT
        || !selectedTenant.equals(original.tenantId())
        || !tokenJti.equals(original.jti)
        || !"COMMITTED".equals(original.status)
        || original.tokenHash == null
        || original.expiresAt == null
        || !clock.instant().isBefore(original.expiresAt)) {
      throw denied();
    }

    Object receiptKeyId =
        AccountControlUiIssuanceRepository.object(original.signerReceipt).get("kid");
    if (!(receiptKeyId instanceof String keyId)) {
      throw denied();
    }
    var acceptedKey = readAcceptedSignerKey(keyId);
    requireAcceptedSignerKey(original, acceptedKey);
    byte[] exactRegistry = registry.readActive(original.tokenHash);
    return transaction.execute(ignored -> {
      var observed = operations.findTokenJti(tokenJti);
      if (!sameCommittedOperation(original, observed)
          || !Arrays.equals(observed.activeRegistry, exactRegistry)) {
        throw denied();
      }
      requireStoredActorIdentity(observed, actorAccountId, selectedTenant, tokenJti);
      signers.requireOriginal(observed.signerReceipt);
      var current = tenantAuthority().capture(actorAccountId, selectedTenant, environment);
      if (!Arrays.equals(current.evidence(), observed.sources)
          || !clock.instant().isBefore(observed.expiresAt)) {
        throw denied();
      }
      operations.requireCommitted(observed);
      var committed = operations.findTokenJti(tokenJti);
      if (!sameCommittedOperation(observed, committed)
          || !Arrays.equals(committed.activeRegistry, exactRegistry)) {
        throw denied();
      }
      requireCurrentOriginalToken(committed);
      return action.apply(new Current(committed, current));
    });
  }

  /**
   * Revalidates one exact original Account-scoped issuance without JWT forwarding or a tenant.
   * External accepted-key and registry reads precede SQL source capture; the callback observes
   * current sources under local producer locks only. This is not durable multi-owner protection or
   * a promise that external registry/JWKS state cannot change after those reads.
   */
  <T> T withCurrentAccountCommitted(
      UUID actorAccountId, UUID tokenJti, Function<Current, T> action) {
    outsideSql();
    Objects.requireNonNull(actorAccountId, "actor account is required");
    Objects.requireNonNull(tokenJti, "control-ui token jti is required");
    Objects.requireNonNull(action, "current Account source action is required");
    var original = transaction.execute(ignored -> operations.findTokenJti(tokenJti));
    if (original == null
        || !actorAccountId.equals(original.accountId)
        || original.scopeKind() != AccountControlUiAuthority.ScopeKind.ACCOUNT
        || original.optionalTenantId().isPresent()
        || !tokenJti.equals(original.jti)
        || !"COMMITTED".equals(original.status)
        || original.tokenHash == null) {
      throw denied();
    }
    requireCurrentOriginalToken(original);
    Object receiptKeyId =
        AccountControlUiIssuanceRepository.object(original.signerReceipt).get("kid");
    if (!(receiptKeyId instanceof String keyId)) throw denied();
    var acceptedKey = readAcceptedSignerKey(keyId);
    requireAcceptedSignerKey(original, acceptedKey);
    byte[] exactRegistry = registry.readActive(original.tokenHash);
    return transaction.execute(ignored -> {
      var observed = operations.findTokenJti(tokenJti);
      if (!sameCommittedOperation(original, observed)
          || !Arrays.equals(observed.activeRegistry, exactRegistry)) throw denied();
      Map<String, Object> claims = AccountControlUiIssuanceRepository.object(observed.claims);
      ControlUiJwtProfileValidator.validateClaims(claims, 1);
      if (!actorAccountId.toString().equals(claims.get("sub"))
          || !actorAccountId.toString().equals(claims.get("accountId"))
          || !tokenJti.toString().equals(claims.get("jti"))
          || !Long.toString(observed.issuedAt.getEpochSecond())
              .equals(String.valueOf(claims.get("iat")))
          || !Long.toString(observed.issuedAt.getEpochSecond())
              .equals(String.valueOf(claims.get("nbf")))
          || !Long.toString(observed.expiresAt.getEpochSecond())
              .equals(String.valueOf(claims.get("exp")))) throw denied();
      signers.requireOriginal(observed.signerReceipt);
      var current = authority.captureAccount(actorAccountId);
      requireCurrentAccountClaims(current, claims);
      if (!Arrays.equals(current.evidence(), observed.sources)) throw denied();
      var result = operations.requireCommitted(observed);
      if (!observed.tokenHash.equals(result.tokenHash())) throw denied();
      fences.lockProducerSourcesNowait(current.sources());
      var committed = operations.findTokenJti(tokenJti);
      if (!sameCommittedOperation(observed, committed)
          || !Arrays.equals(committed.activeRegistry, exactRegistry)) throw denied();
      requireCurrentOriginalToken(committed);
      return action.apply(new Current(committed, current));
    });
  }

  private static void requireNotRevokedAccountBearer(
      AccountControlUiIssuanceRepository.Stored stored, String tokenHash, UUID operationId) {
    if (stored != null
        && stored.scopeKind() == AccountControlUiAuthority.ScopeKind.ACCOUNT
        && tokenHash.equals(stored.tokenHash)
        && (operationId == null || operationId.equals(stored.operationId))
        && ("REVOKING".equals(stored.status) || "REVOKED".equals(stored.status))) {
      throw new AccountBearerCurrentnessRefused();
    }
  }

  private static void requireCurrentAccountClaims(
      AccountControlUiAuthority.Snapshot current, Map<String, Object> claims) {
    if (!current.actor().toString().equals(claims.get("accountId"))
        || current.scopeKind() != AccountControlUiAuthority.ScopeKind.ACCOUNT
        || current.optionalTenantId().isPresent()
        || !Map.of().equals(current.scopedRoles())
        || !Map.of().equals(current.membershipVersion()))
      throw new AccountBearerCurrentnessRefused();
    if (!Arrays.equals(
            AccountControlUiAuthority.canonical(current.authorityTuple()),
            AccountControlUiAuthority.canonical(claims.get("authorityTuple")))
        || !Arrays.equals(
            AccountControlUiAuthority.canonical(current.membershipVersion()),
            AccountControlUiAuthority.canonical(claims.get("membershipVersion")))
        || !Arrays.equals(
            AccountControlUiAuthority.canonical(current.scopedRoles()),
            AccountControlUiAuthority.canonical(claims.get("scopedRoles")))
        || !Arrays.equals(
            AccountControlUiAuthority.canonical(current.globalRoles()),
            AccountControlUiAuthority.canonical(claims.getOrDefault("globalRoles", List.of())))
        || !Long.toString(current.issuanceFence())
            .equals(String.valueOf(claims.get("issuanceFence"))))
      throw new AccountBearerCurrentnessRefused();
  }

  /**
   * One protected snapshot per fresh call; this does not promise acceptance through later locks.
   */
  AcceptedSignerKey readAcceptedSignerKey(String keyId) {
    outsideSql();
    try {
      // The source refuses to load before it is pinned, and after a restart this can be first.
      var identity = pinned().identity();
      String fingerprint =
          AccountJwtJwksTrustedSource.publicKeyFingerprint(publicSource.load(), identity, keyId)
              .orElseThrow(AccountControlUiActorService::denied);
      return new AcceptedSignerKey(keyId, fingerprint);
    } catch (AccountPublicJwksCache.SourceUnavailableException unavailable) {
      throw new net.firedevops.firemud.accountservice.repository
          .AccountAuthoritySourceEvidenceRepository.SourceEvidenceUnavailableException();
    } catch (IllegalStateException failure) {
      if (AccountJwtJwksTrustedSource.isSourceRejected(failure)) {
        throw new AccountBearerCurrentnessRefused();
      }
      throw failure;
    }
  }

  static void requireAcceptedSignerKey(
      AccountControlUiIssuanceRepository.Stored original, AcceptedSignerKey accepted) {
    var receipt = AccountControlUiIssuanceRepository.object(original.signerReceipt);
    if (!accepted.keyId().equals(receipt.get("kid"))
        || !accepted.fingerprint().equals(receipt.get("publicKeyFingerprint"))) {
      throw denied();
    }
  }

  record AcceptedSignerKey(String keyId, String fingerprint) {}

  private void requireCurrentOriginalToken(AccountControlUiIssuanceRepository.Stored original) {
    requireCurrentOriginalToken(original.issuedAt, original.expiresAt, false);
  }

  /** Checks the original bearer after billing evidence has been bound under Account SQL locks. */
  void requireCurrentOriginalToken(AccountAuthenticatedActor original) {
    requireCurrentOriginalToken(original.issuedAt, original.expiresAt, true);
  }

  private void requireCurrentOriginalToken(
      Instant issuedAt, Instant expiresAt, boolean presentedAccountBearer) {
    var now = clock.instant();
    if (issuedAt == null || expiresAt == null) {
      throw denied();
    }
    if (now.isBefore(issuedAt) || !now.isBefore(expiresAt)) {
      if (presentedAccountBearer) throw new OriginalAccountBearerTimeRefused();
      throw denied();
    }
  }

  /** Production asymmetric/profile verification, also used before any candidate is persisted. */
  SignedObservation verifySigned(String compactJwt) {
    outsideSql();
    return new SignedObservation(
        new AccountAsymmetricJwtVerifier(pinned().cache(), clock).verify(compactJwt, POLICY),
        pinned().identity());
  }

  void requireSignerIdentity(
      AccountControlUiIssuanceRepository.Stored stored, SignedObservation observation) {
    var signed = observation.claims;
    var receipt = AccountControlUiIssuanceRepository.object(stored.signerReceipt);
    var pin = observation.pin;
    if (!signed.keyId().equals(receipt.get("kid"))
        || !pin.environmentId().equals(receipt.get("environmentId"))
        || !pin.clusterId().equals(receipt.get("clusterId"))
        || !pin.clusterIncarnationUid().equals(receipt.get("clusterIncarnationUid"))
        || !pin.namespace().equals(receipt.get("namespace"))
        || !pin.namespaceUid().equals(receipt.get("namespaceUid"))
        || !pin.configMapUid().equals(receipt.get("publicConfigMapUid"))
        || !pin.bindingRevision().equals(receipt.get("apiConfigRevision"))
        || !stored.accountId.toString().equals(signed.claims().get("sub"))
        || !stored.accountId.toString().equals(signed.claims().get("accountId"))
        || !stored.jti.toString().equals(signed.claims().get("jti"))) {
      throw denied();
    }
    switch (stored.scopeKind()) {
      case TENANT -> {
        if (!Map.of(stored.tenantId().toString(), List.of("tenantAdmin"))
                .equals(signed.claims().get("scopedRoles"))
            || signed.claims().containsKey("globalRoles")) throw denied();
      }
      case ACCOUNT -> {
        if (!Map.of().equals(signed.claims().get("scopedRoles"))) throw denied();
      }
    }
  }

  private static boolean exactSources(
      List<DraftAuthorizationFenceBinding.SourceEvidence> first,
      List<DraftAuthorizationFenceBinding.SourceEvidence> second) {
    if (first.size() != second.size()) {
      return false;
    }
    for (int index = 0; index < first.size(); index++) {
      if (!Arrays.equals(first.get(index).canonicalBytes(), second.get(index).canonicalBytes())) {
        return false;
      }
    }
    return true;
  }

  private static boolean sameCommittedOperation(
      AccountControlUiIssuanceRepository.Stored first,
      AccountControlUiIssuanceRepository.Stored second) {
    return second != null
        && "COMMITTED".equals(second.status)
        && first.requestId.equals(second.requestId)
        && first.operationId.equals(second.operationId)
        && first.jti.equals(second.jti)
        && first.accountId.equals(second.accountId)
        && first.scopeKind() == second.scopeKind()
        && first.optionalTenantId().equals(second.optionalTenantId())
        && first.callerContextId.equals(second.callerContextId)
        && first.caller.equals(second.caller)
        && first.requestMacKeyId.equals(second.requestMacKeyId)
        && first.requestDigest.equals(second.requestDigest)
        && Objects.equals(first.tokenHash, second.tokenHash)
        && first.issuedAt.equals(second.issuedAt)
        && first.expiresAt.equals(second.expiresAt)
        && first.recoveryExpiry.equals(second.recoveryExpiry)
        && Arrays.equals(first.claims, second.claims)
        && Arrays.equals(first.sources, second.sources)
        && Arrays.equals(first.bundle, second.bundle)
        && Arrays.equals(first.signerReceipt, second.signerReceipt)
        && Arrays.equals(first.pendingRegistry, second.pendingRegistry)
        && Arrays.equals(first.activeRegistry, second.activeRegistry);
  }

  private static void requireStoredActorIdentity(
      AccountControlUiIssuanceRepository.Stored stored,
      UUID actorAccountId,
      UUID tenantId,
      UUID tokenJti) {
    Map<String, Object> claims = AccountControlUiIssuanceRepository.object(stored.claims);
    if (stored.scopeKind() != AccountControlUiAuthority.ScopeKind.TENANT
        || !actorAccountId.toString().equals(claims.get("sub"))
        || !actorAccountId.toString().equals(claims.get("accountId"))
        || !tenantId.toString().equals(stored.tenantId.toString())
        || !tokenJti.toString().equals(claims.get("jti"))
        || !tokenJti.equals(stored.jti)
        || !"control-ui".equals(claims.get("aud"))) {
      throw denied();
    }
  }

  record Current(
      AccountControlUiIssuanceRepository.Stored stored,
      AccountControlUiAuthority.Snapshot source) {}

  static final class SignedObservation {
    final AccountAsymmetricJwtVerifier.VerifiedClaims claims;
    final AccountPublicJwksCache.SourceIdentity pin;

    private SignedObservation(
        AccountAsymmetricJwtVerifier.VerifiedClaims claims,
        AccountPublicJwksCache.SourceIdentity pin) {
      this.claims = claims;
      this.pin = pin;
    }
  }

  /** No externally callable constructor; workload possession or a claimed UUID cannot create it. */
  public static final class AuthenticatedActor {
    private final UUID accountId, tenantId, issuanceOperationId;
    private final String tokenHash;

    private AuthenticatedActor(UUID accountId, UUID tenantId, UUID operationId, String tokenHash) {
      this.accountId = accountId;
      this.tenantId = tenantId;
      this.issuanceOperationId = operationId;
      this.tokenHash = tokenHash;
    }

    public UUID accountId() {
      return accountId;
    }

    public UUID tenantId() {
      return tenantId;
    }

    public UUID issuanceOperationId() {
      return issuanceOperationId;
    }

    public String tokenHash() {
      return tokenHash;
    }

    @Override
    public String toString() {
      return "AccountControlUiActorService.AuthenticatedActor[redacted]";
    }
  }

  /** Privately constructed Account identity; global roles confer no route authorization here. */
  public static final class AccountAuthenticatedActor {
    private final UUID accountId;
    private final UUID issuanceOperationId;
    private final String tokenHash;
    private final Instant issuedAt;
    private final Instant expiresAt;

    private AccountAuthenticatedActor(AccountControlUiIssuanceRepository.Stored original) {
      this.accountId = original.accountId;
      this.issuanceOperationId = original.operationId;
      this.tokenHash = original.tokenHash;
      this.issuedAt = original.issuedAt;
      this.expiresAt = original.expiresAt;
    }

    public UUID accountId() {
      return accountId;
    }

    public UUID issuanceOperationId() {
      return issuanceOperationId;
    }

    public String tokenHash() {
      return tokenHash;
    }

    Instant expiresAt() {
      return expiresAt;
    }

    @Override
    public String toString() {
      return "AccountControlUiActorService.AccountAuthenticatedActor[redacted]";
    }
  }

  private static void outsideSql() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Signature/registry/JWKS reads must precede owner SQL locks");
    }
  }

  /** Exact presented Account authority no longer matches the retained credential. */
  public static final class AccountBearerCurrentnessRefused extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public AccountBearerCurrentnessRefused() {
      super("Exact current authenticated Account bearer refused");
    }
  }

  public static final class OriginalAccountBearerTimeRefused extends IllegalStateException {
    private OriginalAccountBearerTimeRefused() {
      super("Exact current authenticated initial creator required");
    }
  }

  private AccountControlUiAuthority tenantAuthority() {
    if (authority instanceof AccountControlUiAuthority tenantAuthority) return tenantAuthority;
    throw denied();
  }

  private static IllegalStateException denied() {
    return new IllegalStateException("Exact current authenticated initial creator required");
  }
}
