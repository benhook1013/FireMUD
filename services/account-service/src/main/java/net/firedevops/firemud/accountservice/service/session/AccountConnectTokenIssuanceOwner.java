package net.firedevops.firemud.accountservice.service.session;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.accountservice.authordraft.AccountControlUiAuthority;
import net.firedevops.firemud.accountservice.dto.CanonicalJoinScopeV2;
import net.firedevops.firemud.accountservice.dto.ConnectTokenResult;
import net.firedevops.firemud.accountservice.repository.AccountAuthorityGenerationRepository.IssuanceFence;
import net.firedevops.firemud.accountservice.repository.AccountAuthoritySourceEvidenceRepository;
import net.firedevops.firemud.accountservice.repository.AccountCanonicalRuntimeMembershipSnapshotRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectIssuanceFenceCaptureRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectIssuanceFenceEvidence;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository.Envelope;
import net.firedevops.firemud.accountservice.repository.AccountConnectTokenIssuanceRepository.Operation;
import net.firedevops.firemud.accountservice.repository.AccountRepository;
import net.firedevops.firemud.accountservice.repository.ConnectTokenReceiptClassifier.Lookup;
import net.firedevops.firemud.accountservice.repository.ConnectTokenRequestFingerprint;
import net.firedevops.firemud.accountservice.service.exception.AuthenticationException;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography.Binding;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography.EncryptedResponseEnvelope;
import net.firedevops.firemud.common.account.authority.RuntimeMembershipAuthorityEvidenceValidator.Snapshot;
import net.firedevops.firemud.common.security.GameplayConnectToken;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AccountSecurityCutoff;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.AuthorityTuple;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.GameplayConnectSource;
import net.firedevops.firemud.common.security.GatewayFirstPartyConnectContextEnvelope.TenantBillingCutoff;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Issues one browser connect token for one player, realm and request (ADR 0029). The caller has
 * already checked the player's sign-in, membership, entitlement and the published realm.
 *
 * <p>The request is stored first, the token is signed outside SQL, and it is returned only after
 * its evidence and encrypted copy have committed under unchanged Account authority. Repeating the
 * exact request returns the same token.
 */
public final class AccountConnectTokenIssuanceOwner {
  private static final String ISSUER = "firemud-account-service";
  private static final String EVIDENCE_SCHEMA = "connect-token-issuance-evidence/v1";
  private static final String BINDING_SCHEMA = "connect-token-response-binding/v1";
  private static final String JOIN_REQUIRED = "JOIN_REQUIRED";
  private static final String JOIN_REQUIRED_MESSAGE =
      "Join the selected world before discovering characters";
  private static final String FAILURE_SCHEMA = "connect-token-join-required/v1";

  private final AccountPlayerBootstrapCallerVerifier callers;
  private final AccountRepository accounts;
  private final AccountConnectTokenIssuanceRepository operations;
  private final AccountConnectIssuanceFenceCaptureRepository fences;
  private final AccountAuthoritySourceEvidenceRepository sources;
  private final AccountCanonicalRuntimeMembershipSnapshotRepository memberships;
  private final AccountControlUiSignerOwner signers;
  private final AccountResponseEnvelopeCryptography cryptography;
  private final AccountConnectTokenReplayReadiness readiness;
  private final TransactionTemplate transaction;
  private final long lifetimeSeconds;
  private final Clock clock;

  AccountConnectTokenIssuanceOwner(
      AccountPlayerBootstrapCallerVerifier callers,
      AccountRepository accounts,
      AccountConnectTokenIssuanceRepository operations,
      AccountConnectIssuanceFenceCaptureRepository fences,
      AccountAuthoritySourceEvidenceRepository sources,
      AccountCanonicalRuntimeMembershipSnapshotRepository memberships,
      AccountControlUiSignerOwner signers,
      AccountResponseEnvelopeCryptography cryptography,
      AccountConnectTokenReplayReadiness readiness,
      PlatformTransactionManager transactions,
      long lifetimeMs,
      Clock clock) {
    if (lifetimeMs < 1_000L || lifetimeMs > GameplayConnectToken.MAX_LIFETIME_SECONDS * 1_000L) {
      throw new IllegalArgumentException(
          "firemud.account.tokens.connect-token-expiration-ms must be from 1000 to 30000");
    }
    this.lifetimeSeconds = lifetimeMs / 1_000L;
    this.callers = Objects.requireNonNull(callers);
    this.accounts = Objects.requireNonNull(accounts);
    this.operations = Objects.requireNonNull(operations);
    this.fences = Objects.requireNonNull(fences);
    this.sources = Objects.requireNonNull(sources);
    this.memberships = Objects.requireNonNull(memberships);
    this.signers = Objects.requireNonNull(signers);
    this.cryptography = Objects.requireNonNull(cryptography);
    this.readiness = Objects.requireNonNull(readiness);
    this.transaction = new TransactionTemplate(Objects.requireNonNull(transactions));
    this.clock = Objects.requireNonNull(clock);
  }

  public ConnectTokenResult issue(
      CanonicalJoinScopeV2 scope, String requestId, String bootstrapToken) {
    return issue(scope, requestId, bootstrapToken, () -> {});
  }

  /** Final owner checks run outside SQL, before the last current Gateway opening is observed. */
  public ConnectTokenResult issue(
      CanonicalJoinScopeV2 scope,
      String requestId,
      String bootstrapToken,
      Runnable beforeExposure) {
    Objects.requireNonNull(beforeExposure);
    requireNoAmbientTransaction();
    Lookup request = lookup(scope, requestId);
    long replayFence = readiness.requireOpenFence();
    try {
      Claimed claimed =
          Objects.requireNonNull(
              transaction.execute(status -> claim(request, replayFence, bootstrapToken)));
      final ConnectTokenResult result;
      if (claimed.stored() != null) {
        result = answer(scope, requestId, claimed.stored(), true);
      } else {
        Candidate candidate = sign(scope, requestId, replayFence, claimed);
        result =
            Objects.requireNonNull(
                transaction.execute(status ->
                    commit(scope, request, replayFence, claimed, candidate, bootstrapToken)));
      }
      return finishExposure(result, replayFence, beforeExposure, readiness);
    } catch (AuthenticationException outcome) {
      throw outcome;
    } catch (RuntimeException unavailable) {
      throw new AuthenticationException(
          "AUTH_UNAVAILABLE", "Connect-token issuance is unavailable; retry", unavailable);
    }
  }

  static ConnectTokenResult finishExposure(
      ConnectTokenResult result,
      long replayFence,
      Runnable beforeExposure,
      AccountConnectTokenReplayReadiness readiness) {
    // The SQL result is retained. Source/target checks can take time, and Gateway may close or
    // advance while they run. Observe its opening only after those checks, for either result.
    beforeExposure.run();
    if (readiness.requireOpenFence() != replayFence) {
      throw new AuthenticationException(
          "CONNECT_REPLAY_PROTECTION_UNAVAILABLE",
          "Browser connections are not open yet; retry later");
    }
    return result;
  }

  /** Authenticate an exact retained refusal before re-evaluating mutable membership. */
  public void replayJoinRequired(
      CanonicalJoinScopeV2 scope, String requestId, String bootstrapToken) {
    requireNoAmbientTransaction();
    Lookup request = lookup(scope, requestId);
    try {
      transaction.executeWithoutResult(status -> {
        lockCaller(request, bootstrapToken);
        String bootstrapHash = SessionServiceImpl.tokenHash(bootstrapToken);
        operations
            .findLocked(request, bootstrapHash)
            .ifPresent(operation -> requireNotFailed(operation, request, bootstrapHash));
      });
    } catch (AuthenticationException outcome) {
      throw outcome;
    } catch (RuntimeException unavailable) {
      throw unavailable(unavailable);
    }
  }

  /** Called only after the authenticated caller's JOIN_REQUIRED authority check rolled back. */
  public AuthenticationException recordJoinRequired(
      CanonicalJoinScopeV2 scope, String requestId, String bootstrapToken) {
    requireNoAmbientTransaction();
    Lookup request = lookup(scope, requestId);
    try {
      return Objects.requireNonNull(
          transaction.execute(status -> {
            lockCaller(request, bootstrapToken);
            String bootstrapHash = SessionServiceImpl.tokenHash(bootstrapToken);
            Operation operation = operations.claim(request, bootstrapHash);
            requireNotFailed(operation, request, bootstrapHash);
            if (!"PENDING".equals(operation.status())) {
              // An overlapping completed issuance cannot be replaced by this earlier observation.
              throw new IllegalStateException("Connect request already ended");
            }
            if (!clock.instant().isBefore(operation.recoveryExpiresAt())) throw expired();
            IssuanceFence current =
                sources
                    .readCurrentIssuerAccountSources(ISSUER, request.accountId())
                    .issuanceFence();
            var captured = fences.capture(operation.operationId(), request, current);
            byte[] evidence = failureEvidence(operation, request, captured, bootstrapHash);
            byte[] response = failureResponse();
            try {
              var sealed =
                  cryptography.encrypt(
                      failureBinding(operation, request, captured, evidence),
                      response,
                      operation.recoveryExpiresAt());
              operations.failJoinRequired(
                  operation,
                  new Envelope("account-response-envelope-keyring", sealed.bytes(), evidence),
                  evidence);
            } finally {
              Arrays.fill(response, (byte) 0);
            }
            // The transaction commits before the caller throws this canonical outcome.
            return joinRequired();
          }));
    } catch (AuthenticationException outcome) {
      throw outcome;
    } catch (RuntimeException unavailable) {
      throw unavailable(unavailable);
    }
  }

  private void requireNotFailed(Operation operation, Lookup request, String bootstrapHash) {
    if (!"FAILED".equals(operation.status())) return;
    if (!clock.instant().isBefore(operation.recoveryExpiresAt())) throw expired();
    if (!JOIN_REQUIRED.equals(operation.failureCode())) {
      throw new IllegalStateException("Unknown retained connect failure");
    }
    var captured = fences.read(operation.operationId(), request).orElseThrow();
    byte[] evidence = failureEvidence(operation, request, captured, bootstrapHash);
    var envelope = operations.envelope(operation);
    if (!Arrays.equals(envelope.binding(), evidence)) {
      throw new IllegalStateException("Retained connect refusal binding differs");
    }
    byte[] response;
    try {
      response =
          cryptography.decrypt(
              new EncryptedResponseEnvelope(envelope.ciphertext()),
              failureBinding(operation, request, captured, evidence),
              operation.recoveryExpiresAt());
    } catch (AccountResponseEnvelopeCryptography.ResponseRecoveryExpiredException expired) {
      throw expired();
    }
    try {
      if (!Arrays.equals(response, failureResponse())) {
        throw new IllegalStateException("Retained connect refusal differs");
      }
    } finally {
      Arrays.fill(response, (byte) 0);
    }
    throw joinRequired();
  }

  private static Binding failureBinding(
      Operation operation,
      Lookup request,
      AccountConnectIssuanceFenceEvidence captured,
      byte[] evidence) {
    // No membership or gameplay token exists. This domain is solely a negative receipt.
    return new Binding(
        "connect-token-failure",
        operation.operationId().toString(),
        HexFormat.of().parseHex(request.requestDigest().substring("sha256:".length())),
        ISSUER,
        operation.operationId().toString(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        captured.fence().value(),
        AccountControlUiAuthority.canonical(Map.of("issuanceFenceCapture", captured.digest())),
        AccountControlUiAuthority.canonical(Map.of()),
        evidence);
  }

  private static byte[] failureEvidence(
      Operation operation,
      Lookup request,
      AccountConnectIssuanceFenceEvidence captured,
      String bootstrapHash) {
    return AccountControlUiAuthority.canonical(
        Map.of(
            "schema",
            FAILURE_SCHEMA,
            "operationId",
            operation.operationId().toString(),
            "requestDigest",
            request.requestDigest(),
            "bootstrapTokenHash",
            bootstrapHash,
            "issuanceFenceCapture",
            captured.digest(),
            "failureCode",
            JOIN_REQUIRED));
  }

  private static byte[] failureResponse() {
    return AccountControlUiAuthority.canonical(
        Map.of("code", JOIN_REQUIRED, "message", JOIN_REQUIRED_MESSAGE));
  }

  private static AuthenticationException joinRequired() {
    return new AuthenticationException(JOIN_REQUIRED, JOIN_REQUIRED_MESSAGE);
  }

  private static AuthenticationException unavailable(RuntimeException failure) {
    return new AuthenticationException(
        "AUTH_UNAVAILABLE", "Connect-token issuance is unavailable; retry", failure);
  }

  private static Lookup lookup(CanonicalJoinScopeV2 scope, String requestId) {
    try {
      return ConnectTokenRequestFingerprint.lookup(
          scope.accountId(), scope.tenantId(), scope.connectScopeId(), requestId);
    } catch (IllegalArgumentException malformed) {
      throw new AuthenticationException(
          "INVALID_ARGUMENT", "One bounded connect request ID is required", malformed);
    }
  }

  private static void requireNoAmbientTransaction() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new AuthenticationException(
          "AUTH_UNAVAILABLE", "Connect-token issuance requires no ambient SQL transaction");
    }
  }

  private void lockCaller(Lookup request, String bootstrapToken) {
    accounts
        .findByAccountUuidForUpdate(request.accountId())
        .orElseThrow(() -> new IllegalStateException("Account is unavailable"));
    // The Account row serializes logout and LOGIN; only the same live sign-in can replay or write.
    if (!request.accountId().equals(callers.requireCaller(bootstrapToken).accountUuid())) {
      throw new AuthenticationException("CONNECT_CONTEXT_INVALID", "Invalid bootstrap token");
    }
  }

  private Claimed claim(Lookup request, long replayFence, String bootstrapToken) {
    lockCaller(request, bootstrapToken);
    String bootstrapHash = SessionServiceImpl.tokenHash(bootstrapToken);
    Operation operation = operations.claim(request, bootstrapHash);
    requireNotFailed(operation, request, bootstrapHash);
    Snapshot snapshot = currentAuthority(request);
    if (operation.committed()) {
      return new Claimed(
          operation, snapshot, null, stored(operation, request, replayFence, bootstrapHash));
    }
    if (!"PENDING".equals(operation.status())) {
      throw new IllegalStateException("Connect operation already ended without a token");
    }
    if (clock.millis() >= operation.recoveryExpiresAt().toEpochMilli()) throw expired();
    IssuanceFence fence =
        sources.readCurrentIssuerAccountSources(ISSUER, request.accountId()).issuanceFence();
    fences.capture(operation.operationId(), request, fence);
    return new Claimed(operation, snapshot, signers.captureCurrent(), null);
  }

  private Candidate sign(
      CanonicalJoinScopeV2 scope, String requestId, long replayFence, Claimed claimed) {
    long issuedAt = Math.floorDiv(clock.millis(), 1_000L);
    // A late retry must not hand out a token that outlives the time its LOGIN is accepted.
    long expiresAt =
        Math.min(
            issuedAt + lifetimeSeconds, claimed.operation().recoveryExpiresAt().getEpochSecond());
    if (expiresAt <= issuedAt) throw expired();
    UUID jti = UUID.randomUUID();
    var source =
        new GameplayConnectSource(
            scope.accountId(),
            scope.tenantId(),
            scope.realmId(),
            scope.worldSlug(),
            scope.realmSlug(),
            scope.playableStateNamespaceId(),
            scope.playableStateScope(),
            scope.gameInstanceId(),
            Long.toString(scope.pointerVersion()),
            Long.toString(scope.catalogRevision()),
            scope.connectScopeId(),
            requestId,
            tuple(claimed.authority()),
            claimed.authority().membershipVersion(),
            jti.toString(),
            Long.toString(replayFence),
            null,
            null,
            expiresAt);
    String token =
        signers.signConnectToken(claimed.signer(), GameplayConnectToken.claims(source, issuedAt));
    return new Candidate(jti, token, issuedAt, expiresAt);
  }

  private ConnectTokenResult commit(
      CanonicalJoinScopeV2 scope,
      Lookup request,
      long replayFence,
      Claimed claimed,
      Candidate candidate,
      String bootstrapToken) {
    lockCaller(request, bootstrapToken);
    String bootstrapHash = SessionServiceImpl.tokenHash(bootstrapToken);
    Operation operation = operations.lock(request, bootstrapHash);
    requireNotFailed(operation, request, bootstrapHash);
    Snapshot current = currentAuthority(request);
    if (operation.committed()) {
      // Another identical request won; its token is the only one that ever leaves Account.
      return answer(
          scope, request.requestId(), stored(operation, request, replayFence, bootstrapHash), true);
    }
    if (!claimed.authority().equals(current)
        || !operation.operationId().equals(claimed.operation().operationId())
        || !Arrays.equals(signers.captureCurrent().receipt(), claimed.signer().receipt())
        || clock.millis() >= candidate.expiresAt() * 1_000L) {
      throw new IllegalStateException("Account authority changed during connect-token issuance");
    }
    String tokenHash = sha256(candidate.token().getBytes(StandardCharsets.US_ASCII));
    byte[] evidence =
        evidence(scope, request, replayFence, claimed, candidate, tokenHash, bootstrapHash);
    byte[] response =
        AccountControlUiAuthority.canonical(
            Map.of(
                "token",
                candidate.token(),
                "issuedAt",
                Long.toString(candidate.issuedAt()),
                "expiresAt",
                Long.toString(candidate.expiresAt())));
    try {
      EncryptedResponseEnvelope sealed =
          cryptography.encrypt(
              binding(operation.operationId(), request, candidate.jti(), current, evidence),
              response,
              operation.recoveryExpiresAt());
      operations.commit(
          operation,
          candidate.jti(),
          tokenHash,
          Instant.ofEpochSecond(candidate.expiresAt())
              .plusMillis(GameplayConnectToken.MAX_CLOCK_SKEW_MILLIS),
          replayFence,
          evidence,
          new Envelope(
              "account-response-envelope-keyring",
              sealed.bytes(),
              AccountControlUiAuthority.canonical(
                  Map.of("schema", BINDING_SCHEMA, "evidenceDigest", sha256(evidence)))));
    } finally {
      Arrays.fill(response, (byte) 0);
    }
    return answer(
        scope,
        request.requestId(),
        new Stored(candidate.token(), candidate.issuedAt(), candidate.expiresAt()),
        false);
  }

  /** The stored token, only while it is still usable under the same authority and replay fence. */
  private Stored stored(
      Operation committed, Lookup request, long replayFence, String bootstrapHash) {
    Snapshot current = memberships.readCurrent(request.accountId(), request.tenantId());
    Map<String, Object> evidence = AccountControlUiIssuanceRepository.object(committed.evidence());
    if (clock.millis() >= committed.recoveryExpiresAt().toEpochMilli()
        || committed.replayAdmissionFence() != replayFence
        || !Objects.equals(evidence.get("bootstrapTokenHash"), bootstrapHash)
        || !Objects.equals(evidence.get("authorityTuple"), tupleMap(current))
        || !Objects.equals(evidence.get("membershipVersion"), current.membershipVersion())
        || !Objects.equals(evidence.get("issuanceFence"), current.issuanceFence())) {
      throw expired();
    }
    byte[] response =
        cryptography.decrypt(
            new EncryptedResponseEnvelope(operations.envelope(committed).ciphertext()),
            binding(
                committed.operationId(),
                request,
                committed.tokenJti(),
                current,
                committed.evidence()),
            committed.recoveryExpiresAt());
    try {
      Map<String, Object> values = AccountControlUiIssuanceRepository.object(response);
      var stored =
          new Stored(
              (String) values.get("token"),
              Long.parseLong((String) values.get("issuedAt")),
              Long.parseLong((String) values.get("expiresAt")));
      if (!committed
          .tokenHash()
          .equals(sha256(stored.token().getBytes(StandardCharsets.US_ASCII)))) {
        throw new IllegalStateException("Stored connect token differs from its receipt");
      }
      if (clock.millis() >= stored.expiresAt() * 1_000L) throw expired();
      return stored;
    } finally {
      Arrays.fill(response, (byte) 0);
    }
  }

  private Snapshot currentAuthority(Lookup request) {
    Snapshot snapshot = memberships.readCurrent(request.accountId(), request.tenantId());
    if (!"ACTIVE".equals(snapshot.membershipLifecycleState())
        || !snapshot.gameplayAdmissionAllowed()) {
      throw new AuthenticationException(
          "PUBLIC_PRODUCTION_ADMISSION_DENIED", "Membership does not allow gameplay");
    }
    return snapshot;
  }

  private static ConnectTokenResult answer(
      CanonicalJoinScopeV2 scope, String requestId, Stored token, boolean replayed) {
    return new ConnectTokenResult(
        scope.accountId(),
        scope.tenantId(),
        scope.gameInstanceId(),
        scope.realmSlug(),
        scope.connectScopeId(),
        token.token(),
        requestId,
        Instant.ofEpochSecond(token.issuedAt()).toString(),
        Instant.ofEpochSecond(token.expiresAt()).toString(),
        replayed);
  }

  private static byte[] evidence(
      CanonicalJoinScopeV2 scope,
      Lookup request,
      long replayFence,
      Claimed claimed,
      Candidate candidate,
      String tokenHash,
      String bootstrapHash) {
    Snapshot authority = claimed.authority();
    var evidence = new LinkedHashMap<String, Object>();
    evidence.put("schemaVersion", EVIDENCE_SCHEMA);
    evidence.put("accountId", scope.accountId().toString());
    evidence.put("connectScopeId", scope.connectScopeId());
    evidence.put("requestId", request.requestId());
    evidence.put("requestDigest", request.requestDigest());
    evidence.put("bootstrapTokenHash", bootstrapHash);
    evidence.put(
        "selectedRouteMembershipEvidence",
        Map.of(
            "tenantId",
            scope.tenantId().toString(),
            "realmId",
            scope.realmId().toString(),
            "worldSlug",
            scope.worldSlug(),
            "realmSlug",
            scope.realmSlug(),
            "membershipLifecycleState",
            authority.membershipLifecycleState(),
            "membershipAuthorityGeneration",
            authority.membershipAuthorityGeneration()));
    evidence.put("authorityTuple", tupleMap(authority));
    evidence.put("membershipVersion", authority.membershipVersion());
    evidence.put("issuanceFence", authority.issuanceFence());
    evidence.put("jti", candidate.jti().toString());
    evidence.put("tokenHash", tokenHash);
    evidence.put("replayAdmissionFence", Long.toString(replayFence));
    // The tenant stream carries every entitlement change, so its position names the exact source.
    evidence.put(
        "runtimeEntitlementAuthorityReference",
        authority.checkpoints().stream()
            .map(checkpoint ->
                Map.of(
                    "outboxStreamKey",
                    checkpoint.outboxStreamKey(),
                    "outboxSequence",
                    checkpoint.outboxSequence()))
            .toList());
    evidence.put(
        "admissionPointerAuthorityReference",
        Map.of(
            "gameInstanceId",
            scope.gameInstanceId().toString(),
            "pointerVersion",
            Long.toString(scope.pointerVersion()),
            "catalogRevision",
            Long.toString(scope.catalogRevision()),
            "playableStateNamespaceId",
            scope.playableStateNamespaceId().toString()));
    evidence.put("signerReceiptDigest", sha256(claimed.signer().receipt()));
    return AccountControlUiAuthority.canonical(evidence);
  }

  private static Binding binding(
      UUID operationId, Lookup request, UUID jti, Snapshot authority, byte[] evidence) {
    return new Binding(
        "connect-token",
        operationId.toString(),
        HexFormat.of().parseHex(request.requestDigest().substring("sha256:".length())),
        ISSUER,
        jti.toString(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Long.parseLong(authority.issuanceFence()),
        AccountControlUiAuthority.canonical(tupleMap(authority)),
        AccountControlUiAuthority.canonical(authority.membershipVersion()),
        evidence);
  }

  private static AuthorityTuple tuple(Snapshot authority) {
    var current = authority.authorityTuple();
    var billing = new LinkedHashMap<String, TenantBillingCutoff>();
    current
        .tenantBillingCutoff()
        .orElse(Map.of())
        .forEach((tenant, cutoff) ->
            billing.put(
                tenant,
                new TenantBillingCutoff(
                    cutoff.tenantAuthorityGeneration(),
                    cutoff.tenantBillingSequence(),
                    cutoff.outboxStreamKey(),
                    cutoff.outboxSequence())));
    return new AuthorityTuple(
        current.issuerAuthGeneration(),
        current.accountAuthorityGeneration(),
        current.tenantAuthorityGeneration(),
        current.membershipAuthorityGeneration(),
        List.of(),
        current
            .accountSecurityCutoff()
            .map(cutoff ->
                new AccountSecurityCutoff(
                    cutoff.accountAuthorityGeneration(),
                    cutoff.outboxStreamKey(),
                    cutoff.outboxSequence()))
            .orElse(null),
        billing);
  }

  private static Map<String, Object> tupleMap(Snapshot authority) {
    return tuple(authority).toMap();
  }

  private static AuthenticationException expired() {
    return new AuthenticationException(
        "RESPONSE_RECOVERY_EXPIRED", "This connect request has ended; send a new request ID");
  }

  private static String sha256(byte[] bytes) {
    return "sha256:" + HexFormat.of().formatHex(digest(bytes));
  }

  private static byte[] digest(byte[] bytes) {
    try {
      return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private record Claimed(
      Operation operation,
      Snapshot authority,
      AccountControlUiSignerOwner.Capture signer,
      Stored stored) {}

  private record Candidate(UUID jti, String token, long issuedAt, long expiresAt) {
    @Override
    public String toString() {
      return "ConnectTokenCandidate[redacted]";
    }
  }

  private record Stored(String token, long issuedAt, long expiresAt) {
    @Override
    public String toString() {
      return "StoredConnectToken[redacted]";
    }
  }
}
