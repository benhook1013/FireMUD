package net.firedevops.firemud.accountservice.repository;

import com.zaxxer.hikari.HikariDataSource;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.Status;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import javax.sql.DataSource;
import net.firedevops.firemud.accountservice.client.AccountOriginalNewFinalAdmissionReadClient;
import net.firedevops.firemud.accountservice.client.AccountOriginalNewFinalAdmissionReadClient.AuthenticatedFinalAdmissionReadback;
import net.firedevops.firemud.accountservice.client.AccountOriginalNewFinalAdmissionReadClient.ExpectedOriginalAdmission;
import net.firedevops.firemud.accountservice.dto.AccountGameplayAdmissionLeaseOperation;
import net.firedevops.firemud.accountservice.dto.AccountGameplayAdmissionLeaseOperation.State;
import net.firedevops.firemud.accountservice.dto.AccountGameplayAdmissionOriginalAckReceipt;
import net.firedevops.firemud.accountservice.dto.AccountGameplayTokenIdentityFence.SourceKind;
import net.firedevops.firemud.accountservice.dto.AccountGameplayTokenIdentityFence.TokenIdentity;
import net.firedevops.firemud.accountservice.repository.AccountGameplayAdmissionPaidSource.CommitDeadline;
import net.firedevops.firemud.accountservice.repository.AccountGameplayAdmissionPaidSource.ObservationBudget;
import net.firedevops.firemud.accountservice.repository.AccountOriginalNewBoundGameplayIssuanceRepository.Genesis;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayAdmissionCallerVerifier.VerifiedCaller;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationRedisClient;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationRedisClient.AccountCoordinationRedisException;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationRedisClient.PendingRegistrationReceipt;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationSigner;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationSigner.OriginalNewBoundSignedCandidate;
import net.firedevops.firemud.accountservice.service.session.AccountGameplayDelegationTokenRegistry;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography.Binding;
import net.firedevops.firemud.accountservice.service.session.AccountResponseEnvelopeCryptography.EncryptedResponseEnvelope;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseEvidence;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.CommittedCapacityRequest;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.LineageCheck;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredential;
import net.firedevops.firemud.common.account.admission.AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewLineage;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationProfile;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationRegistryRecord;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationRegistryRecord.AccountAuthoritySnapshot;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationRegistryRecord.EvidenceBundleReference;
import net.firedevops.firemud.common.security.GameSessionAccountDelegationRegistryRecord.IssuanceBinding;
import net.firedevops.firemud.common.security.SessionContext;
import org.jooq.DSLContext;
import org.jooq.ExecuteListener;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manually composed Account owner for the first bound ORIGINAL-NEW gameplay credential.
 *
 * <p>The caller's LOGIN token is only authentication for this operation. The new token and its
 * opaque handle are anchored to one immutable original NEW lease plus its separately durable ACK.
 * This owner does not install a Game Session admission, activate a session, or implement REBIND.
 */
public final class AccountOriginalNewBoundGameplayCredentialOwner {
  private static final long MAX_LINEAGE_READ_MILLIS = 2_000L;
  private static final Semaphore LINEAGE_READ_SLOTS = new Semaphore(4);
  private static final long CHECK_ANSWER_MARGIN_MILLIS = 500L;
  // A timed-out read keeps its slot until connection/transaction cleanup actually finishes.
  private static final Semaphore LINEAGE_FALLBACK_SLOTS = new Semaphore(4);
  private static final String GAME_SESSION_SERVICE = "game-session-service";
  private static final String ENVELOPE_OPERATION = "original-new-bound-gameplay-credential";
  private static final Logger LOGGER =
      LoggerFactory.getLogger(AccountOriginalNewBoundGameplayCredentialOwner.class);
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final DataSource dataSource;
  private final String workloadNamespace;
  private final AccountGameplayAdmissionCallerVerifier callerVerifier;
  private final AccountGameplayAdmissionOriginalAckReceiptCommitExecutor receiptExecutor;
  private final AccountGameplayDelegationSigner signer;
  private final AccountGameplayDelegationTokenRegistry tokenRegistry;
  private final AccountResponseEnvelopeCryptography responseCryptography;
  private final AccountOriginalNewFinalAdmissionReadClient finalAdmissionReadClient;
  private final AccountGameplayAdmissionPaidSource paidSource;
  private final Clock clock;
  private final SecureRandom secureRandom;

  public AccountOriginalNewBoundGameplayCredentialOwner(
      DataSource dataSource,
      String workloadNamespace,
      AccountGameplayAdmissionCallerVerifier callerVerifier,
      AccountGameplayDelegationSigner signer,
      AccountGameplayDelegationTokenRegistry tokenRegistry,
      AccountResponseEnvelopeCryptography responseCryptography,
      Clock clock) {
    this(
        dataSource,
        workloadNamespace,
        callerVerifier,
        signer,
        tokenRegistry,
        responseCryptography,
        clock,
        null,
        null,
        new SecureRandom());
  }

  /** Explicitly protected final-admission reader; absent reader leaves confirmation fail-closed. */
  public AccountOriginalNewBoundGameplayCredentialOwner(
      DataSource dataSource,
      String workloadNamespace,
      AccountGameplayAdmissionCallerVerifier callerVerifier,
      AccountGameplayDelegationSigner signer,
      AccountGameplayDelegationTokenRegistry tokenRegistry,
      AccountResponseEnvelopeCryptography responseCryptography,
      Clock clock,
      AccountOriginalNewFinalAdmissionReadClient finalAdmissionReadClient) {
    this(
        dataSource,
        workloadNamespace,
        callerVerifier,
        signer,
        tokenRegistry,
        responseCryptography,
        clock,
        Objects.requireNonNull(finalAdmissionReadClient),
        null,
        new SecureRandom());
  }

  /** Explicit paid-source observation composition; absent final reader keeps confirmation held. */
  public AccountOriginalNewBoundGameplayCredentialOwner(
      DataSource dataSource,
      String workloadNamespace,
      AccountGameplayAdmissionCallerVerifier callerVerifier,
      AccountGameplayDelegationSigner signer,
      AccountGameplayDelegationTokenRegistry tokenRegistry,
      AccountResponseEnvelopeCryptography responseCryptography,
      Clock clock,
      AccountOriginalNewFinalAdmissionReadClient finalAdmissionReadClient,
      AccountGameplayAdmissionPaidSource paidSource) {
    this(
        dataSource,
        workloadNamespace,
        callerVerifier,
        signer,
        tokenRegistry,
        responseCryptography,
        clock,
        finalAdmissionReadClient,
        Objects.requireNonNull(paidSource),
        new SecureRandom());
  }

  AccountOriginalNewBoundGameplayCredentialOwner(
      DataSource dataSource,
      String workloadNamespace,
      AccountGameplayAdmissionCallerVerifier callerVerifier,
      AccountGameplayDelegationSigner signer,
      AccountGameplayDelegationTokenRegistry tokenRegistry,
      AccountResponseEnvelopeCryptography responseCryptography,
      Clock clock,
      SecureRandom secureRandom) {
    this(
        dataSource,
        workloadNamespace,
        callerVerifier,
        signer,
        tokenRegistry,
        responseCryptography,
        clock,
        null,
        null,
        secureRandom);
  }

  private AccountOriginalNewBoundGameplayCredentialOwner(
      DataSource dataSource,
      String workloadNamespace,
      AccountGameplayAdmissionCallerVerifier callerVerifier,
      AccountGameplayDelegationSigner signer,
      AccountGameplayDelegationTokenRegistry tokenRegistry,
      AccountResponseEnvelopeCryptography responseCryptography,
      Clock clock,
      AccountOriginalNewFinalAdmissionReadClient finalAdmissionReadClient,
      AccountGameplayAdmissionPaidSource paidSource,
      SecureRandom secureRandom) {
    this.dataSource = Objects.requireNonNull(dataSource, "Account DataSource is required");
    if (!GrpcPeerIdentity.isValidNamespace(workloadNamespace)) {
      throw new IllegalArgumentException("Canonical Account workload namespace required");
    }
    this.workloadNamespace = workloadNamespace;
    this.callerVerifier = Objects.requireNonNull(callerVerifier);
    this.receiptExecutor = new AccountGameplayAdmissionOriginalAckReceiptCommitExecutor(dataSource);
    this.signer = Objects.requireNonNull(signer);
    this.tokenRegistry = Objects.requireNonNull(tokenRegistry);
    this.responseCryptography = Objects.requireNonNull(responseCryptography);
    this.finalAdmissionReadClient = finalAdmissionReadClient;
    this.paidSource = paidSource;
    this.clock = Objects.requireNonNull(clock);
    this.secureRandom = Objects.requireNonNull(secureRandom);
  }

  /** Issues once after the durable original COMMITTED lease and ACK are independently read back. */
  public OriginalNewCredential issue(
      String presentedInitialGsACompactJwt, AccountGameplayAdmissionLeaseEvidence requestedLease) {
    return issueChecked(presentedInitialGsACompactJwt, requestedLease).credential();
  }

  private IssuedOriginalNew issueChecked(
      String presentedInitialGsACompactJwt, AccountGameplayAdmissionLeaseEvidence requestedLease) {
    long startedAtNanos = System.nanoTime();
    GrpcPeerIdentity peer = requireGameSessionCaller();
    requireNoAmbientSql();
    Objects.requireNonNull(requestedLease, "Original NEW lease is required");
    VerifiedCaller caller = verifyCaller(presentedInitialGsACompactJwt, peer);
    requireCallerMatchesLease(caller, peer, requestedLease);

    ObservationBudget observationBudget = paidObservationBudget(caller, startedAtNanos);
    SourceRead initial = readCurrentOriginalSource(caller, requestedLease, observationBudget);
    if (initial.operation().state() != State.COMMITTED
        || initial.operation().bindingDecisionId() == null) throw unavailable();
    AccountGameplayAdmissionOriginalAckReceipt receipt =
        receiptExecutor.read(requestedLease, initial.operation().bindingDecisionId());
    requireExactReceipt(receipt, initial.operation(), requestedLease);
    requireCurrentPaidSource(initial);

    long nowSeconds = clock.instant().getEpochSecond();
    if (nowSeconds <= 0L) throw unavailable();
    UUID newLineageId = UUID.randomUUID();
    UUID newTokenJti = UUID.randomUUID();
    while (newTokenJti.equals(newLineageId) || newTokenJti.equals(caller.identity().tokenJti())) {
      newTokenJti = UUID.randomUUID();
    }
    UUID frozenNewTokenJti = newTokenJti;
    long expirySeconds;
    try {
      expirySeconds =
          Math.addExact(nowSeconds, GameSessionAccountDelegationProfile.MAX_TOKEN_LIFETIME_SECONDS);
    } catch (ArithmeticException malformed) {
      throw unavailable();
    }

    Genesis genesis =
        inWritableSerializableTransaction(dsl ->
            new AccountOriginalNewBoundGameplayIssuanceRepository(dsl)
                .beginGenesis(
                    requestedLease,
                    receipt,
                    newLineageId,
                    frozenNewTokenJti,
                    nowSeconds,
                    nowSeconds,
                    expirySeconds));

    if (genesis.tokenHash() == null) {
      genesis =
          signAndPersistCandidate(caller, requestedLease, receipt, genesis, observationBudget);
    }
    if (genesis.tokenHash() == null || genesis.encryptedResultEnvelopeBytes() == null) {
      throw unavailable();
    }

    final String receiptDigest;
    if (genesis.status() == AccountOriginalNewBoundGameplayIssuanceRepository.Status.COMMITTED) {
      receiptDigest = genesis.committedRegistryReceiptSha256();
      if (receiptDigest == null) throw unavailable();
      requireCommittedRegistryProjection(genesis);
    } else {
      PendingRegistrationReceipt redisReceipt = tokenRegistry.registerOriginalNewPending(genesis);
      receiptDigest = pendingRegistryReceiptDigest(redisReceipt);
    }

    // Network registration has completed with no SQL lock held. Re-authenticate the original
    // caller, then atomically commit this exact issuance and create its independent token fence.
    VerifiedCaller currentCaller = verifyCaller(presentedInitialGsACompactJwt, peer);
    if (!AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData
        .hasSameOwnerEvidence(caller.currentCandidate(), currentCaller.currentCandidate())) {
      throw unavailable();
    }
    final Genesis exactGenesisForCommit = genesis;
    AccountGameplayAdmissionCurrentSources.Observed currentObservation =
        prepareCurrentOriginalSource(currentCaller, requestedLease, observationBudget);
    Genesis committed =
        inWritableSerializableTransaction(dsl -> {
          SourceRead current =
              readCurrentOriginalSource(dsl, currentCaller, requestedLease, currentObservation);
          requireSameOriginalOperation(initial.operation(), current.operation());
          AccountOriginalNewBoundGameplayIssuanceRepository issuance =
              new AccountOriginalNewBoundGameplayIssuanceRepository(dsl);
          Genesis stored = issuance.readByLease(leaseId(requestedLease));
          requireSameGenesisIdentity(exactGenesisForCommit, stored);
          requireCurrentCaller(caller);
          requireCurrentPaidSource(current);
          Genesis committedResult = issuance.commit(stored, receiptDigest);
          var fenceRepository = new AccountGameplayTokenIdentityFenceRepository(dsl);
          var tokenIdentity =
              new TokenIdentity(
                  committedResult.accountId(),
                  committedResult.lineageId(),
                  committedResult.requestId(),
                  committedResult.tokenHash(),
                  committedResult.tokenJti(),
                  committedResult.notBeforeEpochSecond(),
                  committedResult.tokenGeneration(),
                  committedResult.issuanceFence(),
                  SourceKind.ORIGINAL_NEW);
          fenceRepository.registerCommittedOriginalNewIssuance(tokenIdentity);
          requireCurrentPaidSource(current);
          return committedResult;
        });

    // The caller receives the result only after Account's issuance row and active identity fence
    // committed together. Opening requires a fresh source and exact active-fence readback.
    return new IssuedOriginalNew(
        openCommittedResult(currentCaller, requestedLease, receipt, committed, observationBudget),
        receipt,
        initial.operation().bindingDecisionId());
  }

  /** Full protected RPC result, with the original lease and ACK carrier left unchanged. */
  public net.firedevops.firemud.account.v1.AccountGameplayAdmissionLeaseResponse issue(
      AccountGameplayAdmissionLeaseGrpcCodec.OriginalNewCredentialRequest request) {
    Objects.requireNonNull(request, "Parsed ORIGINAL-NEW credential request is required");
    AccountGameplayAdmissionLeaseEvidence lease = request.originalLeaseEvidence();
    IssuedOriginalNew issued = issueChecked(request.presentedInitialGsACompactJwt(), lease);
    AccountGameplayAdmissionOriginalAckReceipt receipt = issued.receipt();
    OriginalNewCredential credential = issued.credential();
    try {
      var ack =
          AccountGameplayAdmissionLeaseGrpcCodec.OriginalAckReceiptEvidence.fromFields(
              receipt.schemaVersion(),
              receipt.requestId(),
              receipt.accountId(),
              receipt.leaseId(),
              receipt.leaseFence(),
              receipt.evidenceSha256(),
              receipt.bindingDecisionId(),
              receipt.expiresAtMs(),
              receipt.finalizationXid(),
              receipt.committedBeforeMs(),
              receipt.receiptXid());
      return AccountGameplayAdmissionLeaseGrpcCodec.toIssueOriginalNewCredentialResponse(
          request,
          lease,
          AccountGameplayAdmissionLeaseGrpcCodec.State.COMMITTED,
          issued.bindingDecisionId(),
          ack,
          credential);
    } finally {
      credential.close();
    }
  }

  private record IssuedOriginalNew(
      OriginalNewCredential credential,
      AccountGameplayAdmissionOriginalAckReceipt receipt,
      UUID bindingDecisionId) {}

  private void requireCommittedRegistryProjection(Genesis committed) {
    if (committed.confirmedAdmissionAtMillis() != null) {
      tokenRegistry.requireExactOriginalNewActiveRecord(committed);
      return;
    }
    try {
      // Keep the frozen original SQL receipt and absolute deadline, even on a later retry.
      tokenRegistry.registerOriginalNewPending(committed);
    } catch (AccountCoordinationRedisException pendingUnavailableOrConflicting) {
      // Activation may have succeeded before SQL confirmation failed. Accept only its exact
      // original ACTIVE readback; this path cannot reactivate or downgrade a registry record.
      tokenRegistry.requireExactOriginalNewActiveRecord(committed);
    }
  }

  /**
   * Confirms only an actual Game Session final-admission readback fetched by Account's protected
   * client. The caller supplies neither timestamps nor a proof object. No credential is reminted.
   */
  public OriginalAdmissionConfirmation confirmOriginalFinalAdmission(
      String presentedInitialGsACompactJwt, AccountGameplayAdmissionLeaseEvidence requestedLease) {
    return confirmOriginalFinalAdmission(presentedInitialGsACompactJwt, requestedLease, null);
  }

  public OriginalAdmissionConfirmation confirmOriginalFinalAdmission(
      String presentedInitialGsACompactJwt,
      AccountGameplayAdmissionLeaseEvidence requestedLease,
      CommittedCapacityRequest committedCapacityRequest) {
    long startedAtNanos = System.nanoTime();
    if (finalAdmissionReadClient == null) throw unavailable();
    GrpcPeerIdentity peer = requireGameSessionCaller();
    requireNoAmbientSql();
    VerifiedCaller caller = verifyCaller(presentedInitialGsACompactJwt, peer);
    requireCallerMatchesLease(caller, peer, requestedLease);
    ObservationBudget observationBudget = paidObservationBudget(caller, startedAtNanos);
    SourceRead beforeRead = readCurrentOriginalSource(caller, requestedLease, observationBudget);
    if (beforeRead.operation().state() != State.COMMITTED
        || beforeRead.operation().bindingDecisionId() == null) throw unavailable();
    AccountGameplayAdmissionOriginalAckReceipt receipt =
        receiptExecutor.read(requestedLease, beforeRead.operation().bindingDecisionId());
    requireExactReceipt(receipt, beforeRead.operation(), requestedLease);
    CredentialOpen stored =
        readCredentialForOpen(caller, requestedLease, receipt, null, observationBudget);
    requireSameOriginalOperation(beforeRead.operation(), stored.source().operation());
    Genesis beforeGenesis = stored.genesis();
    if (beforeGenesis.confirmedAdmissionAtMillis() != null) {
      requireCommittedRegistryProjection(beforeGenesis);
    }
    // An unconfirmed credential is opened without requiring or changing its Redis registry state:
    // the later positive result still requires the authenticated Game Session read and the exact
    // Account-owned pending-to-active CAS. Opening verifies the signed credential.
    final String storedCompactJwt;
    try (OriginalNewCredential storedCredential =
        openFrozenCredentialResult(requestedLease, receipt, stored.source(), beforeGenesis)) {
      storedCompactJwt = storedCredential.signedBoundGsACompactJwt();
    }
    ExpectedOriginalAdmission expected = expectedAdmission(requestedLease, beforeGenesis);

    if (beforeGenesis.confirmedAdmissionAtMillis() != null) {
      long nowMillis = clock.millis();
      if (nowMillis <= 0L || nowMillis >= beforeGenesis.confirmedContinuityExpiresAtMillis())
        throw unavailable();
      VerifiedCaller currentCaller = verifyCaller(presentedInitialGsACompactJwt, peer);
      if (!AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData
          .hasSameOwnerEvidence(caller.currentCandidate(), currentCaller.currentCandidate())) {
        throw unavailable();
      }
      AccountGameplayAdmissionCurrentSources.Observed recoveryObservation =
          prepareCurrentOriginalSource(currentCaller, requestedLease, observationBudget);
      ConfirmedSource recovered =
          inWritableSerializableTransaction(dsl -> {
            SourceRead current =
                readCurrentOriginalSource(dsl, currentCaller, requestedLease, recoveryObservation);
            requireSameOriginalOperation(beforeRead.operation(), current.operation());
            AccountGameplayAdmissionOriginalAckReceipt durableReceipt =
                new AccountGameplayAdmissionOriginalAckReceiptRepository(
                        dsl, new AccountGameplayAdmissionLeaseRepository(dsl))
                    .readExact(requestedLease, current.operation().bindingDecisionId());
            // The receipt owner already proved independent durability outside this
            // transaction. Re-read the immutable row here under current source locks.
            requireExactReceipt(durableReceipt, current.operation(), requestedLease);
            if (!receipt.equals(durableReceipt)) throw unavailable();
            var issuance = new AccountOriginalNewBoundGameplayIssuanceRepository(dsl);
            Genesis exact = issuance.readByLease(leaseId(requestedLease));
            requireSameGenesisIdentity(beforeGenesis, exact);
            if (exact.confirmedAdmissionAtMillis() == null
                || !Objects.equals(
                    exact.confirmedAdmissionAtMillis(), beforeGenesis.confirmedAdmissionAtMillis())
                || !Objects.equals(
                    exact.confirmedContinuityExpiresAtMillis(),
                    beforeGenesis.confirmedContinuityExpiresAtMillis())
                || !exact
                    .confirmationReadbackSha256()
                    .equals(beforeGenesis.confirmationReadbackSha256())) throw unavailable();
            new AccountGameplayTokenIdentityFenceRepository(dsl)
                .requireActiveReadback(originalNewIdentity(exact));
            var capacity =
                readCommittedCapacity(
                    dsl, current.operation(), peer, committedCapacityRequest, false);
            requireCurrentPaidSource(current);
            return new ConfirmedSource(exact, capacity, current);
          });
      tokenRegistry.requireExactOriginalNewActiveRecord(recovered.genesis());
      if (clock.millis() >= recovered.genesis().confirmedContinuityExpiresAtMillis()
          || (committedCapacityRequest != null && Context.current().isCancelled())) {
        throw unavailable();
      }
      requireCurrentPaidSource(recovered.source());
      return new OriginalAdmissionConfirmation(recovered);
    }

    final AuthenticatedFinalAdmissionReadback finalReadback;
    try {
      finalReadback =
          Objects.requireNonNull(
              finalAdmissionReadClient.readActualOriginalFinalAdmission(expected));
    } catch (RuntimeException unavailable) {
      throw unavailable();
    }
    if (!expected.equals(finalReadback.anchors())) throw unavailable();
    requireCurrentFinalReadback(finalReadback);

    VerifiedCaller beforeActivationCaller = verifyCaller(presentedInitialGsACompactJwt, peer);
    if (!AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData
        .hasSameOwnerEvidence(
            caller.currentCandidate(), beforeActivationCaller.currentCandidate())) {
      throw unavailable();
    }

    AccountGameplayAdmissionCurrentSources.Observed beforeActivationObservation =
        prepareCurrentOriginalSource(beforeActivationCaller, requestedLease, observationBudget);
    SourceRead beforeActivation =
        inWritableSerializableTransaction(dsl -> {
          SourceRead current =
              readCurrentOriginalSource(
                  dsl, beforeActivationCaller, requestedLease, beforeActivationObservation);
          requireSameOriginalOperation(beforeRead.operation(), current.operation());
          new AccountGameplayTokenIdentityFenceRepository(dsl)
              .requireActiveReadback(originalNewIdentity(beforeGenesis));
          readCommittedCapacity(dsl, current.operation(), peer, committedCapacityRequest, false);
          requireCurrentPaidSource(current);
          return current;
        });
    if (Context.current().isCancelled()) throw unavailable();

    requireCurrentFinalReadback(finalReadback);
    // Activation is Account-owned and happens only after the authenticated GS readback exists.
    // If its reply is lost, the Redis CAS accepts only the same immutable active projection.
    requireCurrentPaidSource(beforeActivation);
    AccountGameplayDelegationRedisClient.OriginalNewActivationReadback activation =
        tokenRegistry.activateOriginalNewCommittedPending(beforeGenesis);
    requireActivationMatches(beforeGenesis, activation);
    requireCurrentPaidSource(beforeActivation);

    VerifiedCaller currentCaller = verifyCaller(presentedInitialGsACompactJwt, peer);
    if (!AccountGameplayDelegationIssuanceRepository.CommittedCandidateVerificationData
        .hasSameOwnerEvidence(caller.currentCandidate(), currentCaller.currentCandidate())) {
      throw unavailable();
    }
    signer.verifyOriginalNewBoundCredential(
        storedCompactJwt,
        beforeGenesis,
        beforeRead.accountAuthority(),
        tenantId(requestedLease).toString(),
        stringObjectMap(beforeGenesis.authorityTupleCanonicalBytes()),
        stringStringMap(beforeGenesis.membershipVersionCanonicalBytes()));
    String confirmationDigest = confirmationDigest(finalReadback, activation);
    AccountGameplayAdmissionCurrentSources.Observed confirmationObservation =
        prepareCurrentOriginalSource(currentCaller, requestedLease, observationBudget);
    ConfirmedSource confirmed =
        inWritableSerializableTransaction(dsl -> {
          SourceRead current =
              readCurrentOriginalSource(
                  dsl, currentCaller, requestedLease, confirmationObservation);
          requireSameOriginalOperation(beforeRead.operation(), current.operation());
          AccountGameplayAdmissionOriginalAckReceipt durableReceipt =
              new AccountGameplayAdmissionOriginalAckReceiptRepository(
                      dsl, new AccountGameplayAdmissionLeaseRepository(dsl))
                  .readExact(requestedLease, current.operation().bindingDecisionId());
          // Keep the independently proved receipt exact; this transaction supplies
          // current source exclusion, not another historical durability attempt.
          requireExactReceipt(durableReceipt, current.operation(), requestedLease);
          if (!receipt.equals(durableReceipt)) throw unavailable();
          var issuance = new AccountOriginalNewBoundGameplayIssuanceRepository(dsl);
          Genesis exact = issuance.readByLease(leaseId(requestedLease));
          requireSameGenesisIdentity(beforeGenesis, exact);
          TokenIdentity tokenIdentity = originalNewIdentity(exact);
          new AccountGameplayTokenIdentityFenceRepository(dsl).requireActiveReadback(tokenIdentity);
          // Serialize qualification with reservation transitions until confirmation commits.
          var capacity =
              readCommittedCapacity(dsl, current.operation(), peer, committedCapacityRequest, true);
          requireCurrentFinalReadback(finalReadback);
          if (Context.current().isCancelled()) throw unavailable();
          requireCurrentCaller(currentCaller);
          requireCurrentPaidSource(current);
          Genesis written =
              issuance.confirmFinalAdmission(
                  exact,
                  finalReadback.admissionAtMillis(),
                  finalReadback.continuityExpiresAtMillis(),
                  confirmationDigest);
          requireCurrentFinalReadback(finalReadback);
          requireCurrentCaller(currentCaller);
          requireCurrentPaidSource(current);
          return new ConfirmedSource(written, capacity, current);
        });
    tokenRegistry.requireExactOriginalNewActiveRecord(confirmed.genesis());
    requireCurrentFinalReadback(finalReadback);
    if (!confirmationDigest.equals(confirmed.genesis().confirmationReadbackSha256())
        || clock.millis() >= finalReadback.continuityExpiresAtMillis()
        || Context.current().isCancelled()) {
      throw unavailable();
    }
    requireCurrentPaidSource(confirmed.source());
    return new OriginalAdmissionConfirmation(confirmed);
  }

  /**
   * Requires one confirmed original lineage to be ACTIVE now. This is a read: it confirms, renews
   * and repairs nothing, and returning grants no admission.
   *
   * <p>The certificate-verified Game Session workload is the caller. The initial LOGIN is not
   * presented because it may expire before the admitted session does.
   *
   * @throws LineageNotActiveException when the lineage is definitely revoked, superseded, expired
   *     or not the exact confirmed one; any other failure is unknown state
   */
  public void requireActiveLineage(OriginalNewLineage lineage) {
    requireActiveLineage(lineage, Deadline.after(MAX_LINEAGE_READ_MILLIS, TimeUnit.MILLISECONDS));
  }

  private void requireActiveLineage(OriginalNewLineage lineage, Deadline deadline) {
    GrpcPeerIdentity peer = requireGameSessionCaller();
    requireNoAmbientSql();
    Objects.requireNonNull(lineage, "Original lineage is required");
    Genesis active =
        inLineageReadTransaction(
            deadline,
            LineageRead.EXACT,
            dsl -> {
              stopWithCaller(dsl, deadline);
              Genesis exact =
                  new AccountOriginalNewBoundGameplayIssuanceRepository(dsl)
                      .readByLease(lineage.originalLeaseId());
              lineageRemainingMillis(deadline);
              requireConfirmedLineage(exact, lineage, peer);
              UUID tenantId =
                  uuid(stringObjectMap(exact.bindingScopeCanonicalBytes()).get("tenantId"));
              stopWithCaller(dsl, deadline);
              boolean authorityMatches =
                  AccountGameplayAdmissionCurrentSources.bind(dsl, workloadNamespace)
                      .currentAuthorityMatches(exact, tenantId);
              lineageRemainingMillis(deadline);
              if (!authorityMatches) throw new LineageNotActiveException();
              stopWithCaller(dsl, deadline);
              try {
                new AccountGameplayTokenIdentityFenceRepository(dsl)
                    .requireActiveReadback(originalNewIdentity(exact));
              } catch (AccountGameplayTokenIdentityFenceRepository.TokenRevokedException revoked) {
                lineageRemainingMillis(deadline);
                throw new LineageNotActiveException();
              }
              lineageRemainingMillis(deadline);
              return exact;
            });
    lineageRemainingMillis(deadline);
    tokenRegistry.requireExactOriginalNewActiveRecord(active, deadline);
    lineageRemainingMillis(deadline);
    requireContinuity(active);
    lineageRemainingMillis(deadline);
  }

  /**
   * Answers many admitted lineages from one lock-free statement, for Game Session's background
   * recheck. It reads Account's own records only: a missing registry record says nothing about
   * authority, and a revocation is recorded here before the registry changes.
   *
   * <p>A lineage whose event positions moved while its generations did not is read exactly, as long
   * as the caller still waits. One that stays undecided is left out of the answer.
   */
  public LineageCheck checkLineages(List<OriginalNewLineage> lineages) {
    GrpcPeerIdentity peer = requireGameSessionCaller();
    requireNoAmbientSql();
    long nowMillis = clock.millis();
    if (nowMillis <= 0L) throw unavailable();
    Deadline deadline = Deadline.after(MAX_LINEAGE_READ_MILLIS, TimeUnit.MILLISECONDS);
    var result =
        inLineageReadTransaction(
            deadline,
            LineageRead.BATCH,
            dsl -> {
              stopWithCaller(dsl, deadline);
              return new AccountOriginalNewLineageCheckRepository(dsl)
                  .check(lineages, peer.uri(), nowMillis);
            });
    return completeLineageCheck(
        result,
        clock,
        (lineage, cutoff) -> {
          long budget =
              Math.min(
                  TimeUnit.MILLISECONDS.toNanos(MAX_LINEAGE_READ_MILLIS),
                  cutoff.timeRemaining(TimeUnit.NANOSECONDS));
          requireActiveLineage(lineage, Deadline.after(budget, TimeUnit.NANOSECONDS));
        });
  }

  /** Only proven answers are returned, even when an exact fallback remains blocked. */
  static LineageCheck completeLineageCheck(
      AccountOriginalNewLineageCheckRepository.Result result,
      Clock clock,
      BiConsumer<OriginalNewLineage, Deadline> fallback) {
    Context caller = Context.current();
    Deadline inbound = caller.getDeadline();
    Deadline cutoff =
        inbound == null
            ? Deadline.after(MAX_LINEAGE_READ_MILLIS, TimeUnit.MILLISECONDS)
            : inbound.offset(-CHECK_ANSWER_MARGIN_MILLIS, TimeUnit.MILLISECONDS);
    Set<OriginalNewLineage> active = new HashSet<>(result.active());
    Set<OriginalNewLineage> ended = new HashSet<>(result.ended());
    for (OriginalNewLineage lineage : result.undecided()) {
      if (caller.isCancelled() || cutoff.isExpired() || Thread.currentThread().isInterrupted())
        break;
      Optional<Boolean> answer;
      try {
        answer = readLineageFallback(caller, cutoff, lineage, fallback);
      } catch (TimeoutException timeout) {
        break; // The answer margin is now reserved for returning the existing results.
      }
      if (answer.isEmpty()) continue;
      if (answer.get()) active.add(lineage);
      else ended.add(lineage);
    }
    // A connection wait or a slow fallback can cross either expiry even for a batch hit.
    long answeredAt = clock.millis();
    if (answeredAt <= 0L) throw unavailable();
    for (var entry : result.expiresAtMillis().entrySet()) {
      if (answeredAt >= entry.getValue() && active.remove(entry.getKey()))
        ended.add(entry.getKey());
    }
    return new LineageCheck(active, ended);
  }

  /**
   * SQL lock waits and synchronous registry commands can outlive a caller's response budget.
   * Waiting is bounded independently; a cancelled worker retains its admission slot until its
   * resources are actually released. This is read-only work and no late answer is adopted.
   */
  private static Optional<Boolean> readLineageFallback(
      Context caller,
      Deadline cutoff,
      OriginalNewLineage lineage,
      BiConsumer<OriginalNewLineage, Deadline> fallback)
      throws TimeoutException {
    try (var work = caller.withCancellation()) {
      var result = new CompletableFuture<Boolean>();
      Context.CancellationListener onCancel =
          ignored -> result.completeExceptionally(unavailable());
      work.addListener(onCancel, Runnable::run);
      try {
        if (!LINEAGE_FALLBACK_SLOTS.tryAcquire()) return Optional.empty();
        try {
          Thread.ofPlatform()
              .daemon(true)
              .inheritInheritableThreadLocals(false)
              .name("account-lineage-fallback")
              .start(() -> {
                try {
                  var previous = work.attach();
                  try {
                    lineageRemainingMillis(cutoff);
                    try {
                      fallback.accept(lineage, cutoff);
                    } catch (LineageNotActiveException notActive) {
                      lineageRemainingMillis(cutoff);
                      result.complete(false);
                      return;
                    }
                    lineageRemainingMillis(cutoff);
                    result.complete(true);
                  } finally {
                    work.detach(previous);
                  }
                } catch (RuntimeException | Error failure) {
                  result.completeExceptionally(failure);
                } finally {
                  LINEAGE_FALLBACK_SLOTS.release();
                }
              });
        } catch (RuntimeException unavailable) {
          LINEAGE_FALLBACK_SLOTS.release();
          LOGGER.debug("Lineage fallback unavailable", unavailable);
          return Optional.empty();
        } catch (Error failure) {
          LINEAGE_FALLBACK_SLOTS.release();
          throw failure;
        }
        Boolean answer =
            result.get(cutoff.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
        return caller.isCancelled() || cutoff.isExpired() ? Optional.empty() : Optional.of(answer);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return Optional.empty();
      } catch (ExecutionException failure) {
        if (failure.getCause() instanceof Error error) throw error;
        LOGGER.debug("Lineage left undecided", failure.getCause());
        return Optional.empty();
      } finally {
        work.removeListener(onCancel);
      }
    }
  }

  private enum LineageRead {
    BATCH,
    EXACT
  }

  // Pool acquisition happens before Spring invokes the transaction callback. Bound the caller's
  // wait independently and keep a slot until even a late loan has been rolled back and returned.
  private <T> T inLineageReadTransaction(
      Deadline deadline, LineageRead mode, Function<DSLContext, T> read) {
    lineageRemainingMillis(deadline);
    try (var work = Context.current().withCancellation()) {
      var task =
          new FutureTask<>(
              work.wrap(() -> {
                lineageRemainingMillis(deadline);
                // One authority check can issue several queries. Stop before each dispatch
                // if cancellation arrived during the preceding query.
                return inBoundedLineageTransaction(
                    deadline,
                    mode,
                    dsl ->
                        read.apply(
                            dsl.configuration()
                                .deriveAppending(
                                    ExecuteListener.onExecuteStart(
                                        ignored -> lineageRemainingMillis(deadline)))
                                .dsl()));
              }));
      Context.CancellationListener cancel = ignored -> task.cancel(true);
      work.addListener(cancel, Runnable::run);
      try {
        startLineageRead(task);
        T result = task.get(lineageRemainingMillis(deadline), TimeUnit.MILLISECONDS);
        lineageRemainingMillis(deadline);
        return result;
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw unavailable();
      } catch (CancellationException | TimeoutException stopped) {
        throw unavailable();
      } catch (ExecutionException failed) {
        if (failed.getCause() instanceof Error error) throw error;
        lineageRemainingMillis(deadline);
        if (failed.getCause() instanceof LineageNotActiveException inactive) throw inactive;
        throw unavailable();
      } finally {
        work.removeListener(cancel);
        // Interrupt a blocked pool borrow, including when only the local two-second cap expired.
        task.cancel(true);
      }
    }
  }

  private <T> T inBoundedLineageTransaction(
      Deadline deadline, LineageRead mode, Function<DSLContext, T> read) throws SQLException {
    // Borrow before Spring configures the transaction, so even the first SQL response and
    // transaction setup are protected. The worker owns this exact loan through cleanup.
    DataSource managed =
        Objects.requireNonNull(new DataSourceTransactionManager(dataSource).getDataSource());
    try (Connection connection = managed.getConnection()) {
      int budgetMillis = Math.toIntExact(lineageRemainingMillis(deadline));
      int priorMillis = connection.getNetworkTimeout();
      boolean shortened = priorMillis == 0 || priorMillis > budgetMillis;
      LineageLoanState initialState = null;
      if (shortened) {
        try {
          connection.setNetworkTimeout(Runnable::run, budgetMillis);
          initialState = LineageLoanState.read(connection);
        } catch (SQLException | RuntimeException failure) {
          discardLineageConnection(managed, connection, failure);
          throw failure;
        }
      }
      try {
        lineageRemainingMillis(deadline);
        var loan = new SingleConnectionDataSource(connection, true);
        return switch (mode) {
          case BATCH -> inReadOnlyTransaction(loan, read);
          case EXACT -> inWritableSerializableTransaction(loan, read);
        };
      } finally {
        // Spring performs cleanup before returning, but can log and swallow a reset failure.
        // Verify the original connection state while the response timeout is still bounded;
        // never hand a dirty/uncertain loan back to the pool with a longer or unlimited timeout.
        if (shortened) {
          try {
            if (!connection.isClosed()) {
              if (!Objects.equals(initialState, LineageLoanState.read(connection))) {
                throw new SQLException("Original-new lineage transaction did not restore its loan");
              }
              connection.setNetworkTimeout(Runnable::run, priorMillis);
            }
          } catch (SQLException | RuntimeException failure) {
            discardLineageConnection(managed, connection, failure);
            throw failure;
          }
        }
      }
    }
  }

  private record LineageLoanState(boolean autoCommit, int isolation, boolean readOnly) {
    private static LineageLoanState read(Connection connection) throws SQLException {
      return new LineageLoanState(
          connection.getAutoCommit(),
          connection.getTransactionIsolation(),
          connection.isReadOnly());
    }
  }

  private static void discardLineageConnection(
      DataSource dataSource, Connection connection, Throwable failure) {
    try {
      connection.abort(Runnable::run);
    } catch (SQLException | RuntimeException abortFailure) {
      failure.addSuppressed(abortFailure);
    } finally {
      // The registered Account DataSource is Hikari. Explicit eviction also prevents a return
      // to that pool if abort fails. Nonpooled JDBC connections are closed by the enclosing loan.
      if (dataSource instanceof HikariDataSource pool) {
        try {
          pool.evictConnection(connection);
        } catch (RuntimeException evictionFailure) {
          failure.addSuppressed(evictionFailure);
        }
      }
    }
  }

  private static void startLineageRead(FutureTask<?> task) {
    if (!LINEAGE_READ_SLOTS.tryAcquire()) throw unavailable();
    try {
      Thread.ofPlatform()
          .daemon(true)
          .inheritInheritableThreadLocals(false)
          .name("account-lineage-read")
          .start(() -> {
            try {
              task.run();
            } finally {
              LINEAGE_READ_SLOTS.release();
            }
          });
    } catch (RuntimeException | Error failed) {
      LINEAGE_READ_SLOTS.release();
      throw failed;
    }
  }

  private void requireConfirmedLineage(
      Genesis exact, OriginalNewLineage lineage, GrpcPeerIdentity peer) {
    if (exact == null
        || exact.status() != AccountOriginalNewBoundGameplayIssuanceRepository.Status.COMMITTED
        || exact.confirmedAdmissionAtMillis() == null
        || exact.confirmedContinuityExpiresAtMillis() == null
        || exact.confirmationReadbackSha256() == null
        || !peer.uri().equals(exact.callerWorkload())
        || !lineage.equals(
            new OriginalNewLineage(
                exact.lineageId(),
                exact.leaseId(),
                exact.leaseFence(),
                exact.originalLeaseEvidenceSha256(),
                exact.tokenHash(),
                exact.tokenGeneration(),
                exact.issuanceFence()))) {
      throw new LineageNotActiveException();
    }
    requireContinuity(exact);
  }

  private void requireContinuity(Genesis exact) {
    long nowMillis = clock.millis();
    if (nowMillis <= 0L) throw unavailable();
    // No refresh replaces the bound token, so its own expiry ends the lineage too. The registry
    // keeps the record past that expiry only for cleanup.
    if (nowMillis >= exact.confirmedContinuityExpiresAtMillis()
        || Math.floorDiv(nowMillis, 1_000L) >= exact.expiresAtEpochSecond())
      throw new LineageNotActiveException();
  }

  // One source stage can run several statements while retaining the Account lock. Preserve
  // stricter limits and rearm a running PostgreSQL transaction timer only to shorten it.
  static final String LINEAGE_TIMEOUT_SQL =
      """
      SELECT CASE
        WHEN setting::bigint = 0 THEN set_config(name, millis::text, true)
        WHEN name = 'statement_timeout' THEN set_config(name, LEAST(setting::bigint, millis)::text, true)
        WHEN setting::bigint - EXTRACT(EPOCH FROM clock_timestamp() - transaction_timestamp()) * 1000 > millis
          THEN CASE WHEN set_config(name, '0', true) = '0'
            THEN set_config(name, millis::text, true)
          END
        ELSE setting
      END
      FROM pg_settings CROSS JOIN (SELECT ?::bigint AS millis) budget
      WHERE name IN ('statement_timeout', 'transaction_timeout')
      """;

  /** A caller that stopped waiting must not leave this read holding a connection on a lock. */
  static void stopWithCaller(DSLContext dsl, Deadline deadline) {
    long remainingMillis = lineageRemainingMillis(deadline);
    dsl.fetch(LINEAGE_TIMEOUT_SQL, remainingMillis);
    // Cancellation can arrive while the timeout statement itself is in progress.
    lineageRemainingMillis(deadline);
  }

  private static long lineageRemainingMillis(Deadline operationDeadline) {
    var caller = Context.current();
    if (caller.isCancelled()) throw unavailable();
    var deadline = caller.getDeadline();
    long remainingMillis = operationDeadline.timeRemaining(TimeUnit.MILLISECONDS);
    if (deadline != null) {
      remainingMillis = Math.min(remainingMillis, deadline.timeRemaining(TimeUnit.MILLISECONDS));
    }
    if (remainingMillis <= 0L) throw unavailable();
    return remainingMillis;
  }

  private void requireCurrentCaller(VerifiedCaller caller) {
    if (clock.instant().getEpochSecond() >= caller.identity().expiresAtEpochSecond()) {
      throw unavailable();
    }
  }

  private void requireCurrentFinalReadback(AuthenticatedFinalAdmissionReadback finalReadback) {
    long nowMillis = clock.millis();
    if (nowMillis <= 0L
        || finalReadback.admissionAtMillis() > nowMillis
        || nowMillis >= finalReadback.continuityExpiresAtMillis()) throw unavailable();
  }

  private static TenantCapacityAdmission.Result readCommittedCapacity(
      DSLContext dsl,
      AccountGameplayAdmissionLeaseOperation operation,
      GrpcPeerIdentity peer,
      CommittedCapacityRequest selector,
      boolean lockReservation) {
    if (selector == null) return null;
    if (Context.current().isCancelled()) throw unavailable();
    var request = selector.attempt();
    var carrier = operation.evidence().carrier();
    var scope = object(carrier.get("bindingScope"));
    UUID requestId = uuid(carrier.get("requestId"));
    var player =
        new TenantCapacityAdmission.PlayerContext(
            UUID.fromString((String) scope.get("accountId")),
            UUID.fromString((String) scope.get("tenantId")),
            UUID.fromString((String) scope.get("playableStateNamespaceId")),
            UUID.fromString((String) scope.get("gameInstanceId")),
            UUID.fromString((String) scope.get("characterId")),
            UUID.fromString((String) scope.get("sessionId")),
            UUID.fromString((String) scope.get("realmId")),
            requestId,
            (String) scope.get("playableStateScope"));
    var evidence = request.evidence().fields();
    if (operation.state() != State.COMMITTED
        || !request
            .identity()
            .equals(
                new TenantCapacityAdmission.Identity(
                    player.tenantId(), requestId, operation.bindingDecisionId()))
        || !player.equals(request.context())
        || !peer.namespace().equals(request.targetNamespace())
        || !peer.uri().equals(request.evidence().callerWorkload())
        || !Objects.equals(carrier.get("authorityTuple"), evidence.get("authorityTuple"))
        || !(evidence.get("target") instanceof Map<?, ?> target)
        || !Objects.equals(scope.get("catalogRevision"), target.get("catalogRevision"))
        || !Objects.equals(scope.get("pointerVersion"), target.get("pointerVersion"))) {
      throw unavailable();
    }
    var repository = new AccountTenantCapacityRepository(dsl);
    var row =
        lockReservation
            ? repository.find(request.identity())
            : repository.findForReplay(request.identity());
    if (row == null) throw unavailable();
    var result = repository.exact(request, row);
    try {
      selector.requireExactResult(result);
    } catch (IllegalArgumentException unqualifiedReservation) {
      throw unavailable();
    }
    if (Context.current().isCancelled()) throw unavailable();
    return result;
  }

  private static ExpectedOriginalAdmission expectedAdmission(
      AccountGameplayAdmissionLeaseEvidence lease, Genesis genesis) {
    Map<?, ?> scope = object(lease.carrier().get("bindingScope"));
    UUID sessionId = uuid(scope.get("sessionId"));
    UUID tenantId = uuid(scope.get("tenantId"));
    return new ExpectedOriginalAdmission(
        genesis.requestId(),
        genesis.accountId(),
        tenantId,
        sessionId,
        genesis.bindingDecisionId(),
        genesis.leaseId(),
        genesis.leaseFence(),
        genesis.originalLeaseEvidenceSha256(),
        genesis.lineageId(),
        genesis.tokenJti(),
        genesis.tokenHash(),
        genesis.tokenGeneration(),
        genesis.issuanceFence(),
        genesis.bindingScopeSha256(),
        sha256(genesis.membershipBaselineCanonicalBytes()),
        sha256(genesis.outboxCheckpointsCanonicalBytes()),
        genesis.rebindHandleSha256());
  }

  private static void requireActivationMatches(
      Genesis genesis,
      AccountGameplayDelegationRedisClient.OriginalNewActivationReadback activation) {
    if (activation == null
        || !genesis.tokenHash().equals(activation.tokenHash())
        || !genesis.accountId().toString().equals(activation.accountId())
        || !genesis.lineageId().toString().equals(activation.lineageId())
        || !genesis.tokenJti().toString().equals(activation.tokenJti())
        || activation.localAofCount() < 1L
        || activation.replicaAofCount() < 1L) throw unavailable();
  }

  private static String confirmationDigest(
      AuthenticatedFinalAdmissionReadback finalReadback,
      AccountGameplayDelegationRedisClient.OriginalNewActivationReadback activation) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("domain", "account-original-new-final-admission-confirmation/v1");
    fields.put("finalReadbackSha256", finalReadback.canonicalReadbackSha256());
    fields.put("admissionAtMs", Long.toString(finalReadback.admissionAtMillis()));
    fields.put("continuityExpiresAtMs", Long.toString(finalReadback.continuityExpiresAtMillis()));
    fields.put("sessionDurationMs", Long.toString(finalReadback.canonicalSessionDurationMillis()));
    fields.put("activeRecordSha256", activation.activeRecordSha256());
    fields.put("redisAbsoluteExpiryMs", Long.toString(activation.absoluteExpiryMillis()));
    return sha256(canonicalJson(fields));
  }

  private Genesis signAndPersistCandidate(
      VerifiedCaller caller,
      AccountGameplayAdmissionLeaseEvidence lease,
      AccountGameplayAdmissionOriginalAckReceipt receipt,
      Genesis genesis,
      ObservationBudget observationBudget) {
    Map<String, Object> tuple = stringObjectMap(genesis.authorityTupleCanonicalBytes());
    Map<String, String> membershipVersion =
        stringStringMap(genesis.membershipVersionCanonicalBytes());
    Object tenantValue = objectMap(genesis.bindingScopeCanonicalBytes()).get("tenantId");
    if (!(tenantValue instanceof String tenantId)) throw unavailable();
    AccountAuthoritySnapshot accountAuthority = caller.currentCandidate().authoritySnapshot();
    EvidenceBundleReference evidenceReference = caller.currentCandidate().evidenceBundleReference();

    byte[] handle = new byte[32];
    byte[] compactBytes = null;
    byte[] envelopeBytes = null;
    byte[] recordBytes = null;
    byte[] payload = null;
    try {
      secureRandom.nextBytes(handle);
      try (OriginalNewBoundSignedCandidate signed =
          signer.signOriginalNewBoundCandidate(
              genesis, accountAuthority, tenantId, tuple, membershipVersion)) {
        compactBytes = signed.compactJwtBytes();
        String compactJwt = new String(compactBytes, StandardCharsets.US_ASCII);
        GameSessionAccountDelegationRegistryRecord record =
            GameSessionAccountDelegationRegistryRecord.fromAccountSignedBoundCompactJwt(
                compactJwt,
                signed.signerGeneration(),
                new IssuanceBinding(
                    genesis.lineageId().toString(),
                    genesis.requestId().toString(),
                    genesis.requestDigest(),
                    genesis.accountId().toString()),
                accountAuthority,
                evidenceReference,
                tenantId,
                tuple,
                membershipVersion,
                genesis.issuedAtEpochSecond(),
                GameSessionAccountDelegationProfile.MAX_REGISTRY_RECORD_BYTES);
        recordBytes =
            record.toCanonicalJsonBytes(
                GameSessionAccountDelegationProfile.MAX_REGISTRY_RECORD_BYTES);
        if (!signed.tokenHash().equals(record.tokenHash())) throw unavailable();
        payload = encodeProtectedResult(compactBytes, handle);
        EncryptedResponseEnvelope envelope =
            responseCryptography.encrypt(
                responseBinding(genesis, lease, receipt),
                payload,
                Instant.ofEpochSecond(genesis.expiresAtEpochSecond()));
        envelopeBytes = envelope.bytes();
        String handleHash = sha256(handle);
        String tokenHash = signed.tokenHash();
        String signerKid = signed.signerKid();
        String signerGeneration = signed.signerGeneration();
        byte[] exactRecord = recordBytes.clone();
        byte[] exactEnvelope = envelopeBytes.clone();
        try {
          AccountGameplayAdmissionCurrentSources.Observed currentObservation =
              prepareCurrentOriginalSource(caller, lease, observationBudget);
          return inWritableSerializableTransaction(dsl -> {
            SourceRead current = readCurrentOriginalSource(dsl, caller, lease, currentObservation);
            if (current.operation().state() != State.COMMITTED
                || !current.operation().bindingDecisionId().equals(receipt.bindingDecisionId())) {
              throw unavailable();
            }
            requireExactReceipt(receipt, current.operation(), lease);
            Genesis currentGenesis =
                new AccountOriginalNewBoundGameplayIssuanceRepository(dsl)
                    .readByLease(leaseId(lease));
            requireSameGenesisIdentity(genesis, currentGenesis);
            requireCurrentPaidSource(current);
            Genesis bound =
                new AccountOriginalNewBoundGameplayIssuanceRepository(dsl)
                    .bindSignedResult(
                        currentGenesis,
                        tokenHash,
                        signerKid,
                        signerGeneration,
                        exactRecord,
                        handleHash,
                        exactEnvelope);
            requireCurrentPaidSource(current);
            return bound;
          });
        } finally {
          wipe(exactRecord);
          wipe(exactEnvelope);
        }
      }
    } finally {
      wipe(handle);
      wipe(compactBytes);
      wipe(envelopeBytes);
      wipe(recordBytes);
      wipe(payload);
    }
  }

  private OriginalNewCredential openCommittedResult(
      VerifiedCaller caller,
      AccountGameplayAdmissionLeaseEvidence lease,
      AccountGameplayAdmissionOriginalAckReceipt receipt,
      Genesis expectedGenesis,
      ObservationBudget observationBudget) {
    CredentialOpen opened =
        readCredentialForOpen(caller, lease, receipt, expectedGenesis, observationBudget);
    requireCommittedRegistryProjection(opened.genesis());
    return openFrozenCredentialResult(lease, receipt, opened.source(), opened.genesis());
  }

  /** Reads the committed issuance; a null expectation means that this is its first read. */
  private CredentialOpen readCredentialForOpen(
      VerifiedCaller caller,
      AccountGameplayAdmissionLeaseEvidence lease,
      AccountGameplayAdmissionOriginalAckReceipt receipt,
      Genesis expectedGenesis,
      ObservationBudget observationBudget) {
    AccountGameplayAdmissionCurrentSources.Observed currentObservation =
        prepareCurrentOriginalSource(caller, lease, observationBudget);
    return inWritableSerializableTransaction(dsl -> {
      SourceRead current = readCurrentOriginalSource(dsl, caller, lease, currentObservation);
      // The owner already proved the immutable ACK's independent durability. Bind that exact
      // proof and the token identity fence to the same fresh source used to verify the credential.
      requireExactReceipt(receipt, current.operation(), lease);
      requireSameOriginalOperation(receipt.operation(), current.operation());
      var issuance = new AccountOriginalNewBoundGameplayIssuanceRepository(dsl);
      Genesis exact = issuance.readByLease(leaseId(lease));
      if (expectedGenesis != null) requireSameGenesisIdentity(expectedGenesis, exact);
      if (exact == null
          || exact.status() != AccountOriginalNewBoundGameplayIssuanceRepository.Status.COMMITTED) {
        throw unavailable();
      }
      new AccountGameplayTokenIdentityFenceRepository(dsl)
          .requireActiveReadback(originalNewIdentity(exact));
      requireCurrentPaidSource(current);
      return new CredentialOpen(current, exact);
    });
  }

  private OriginalNewCredential openFrozenCredentialResult(
      AccountGameplayAdmissionLeaseEvidence lease,
      AccountGameplayAdmissionOriginalAckReceipt receipt,
      SourceRead source,
      Genesis committed) {

    byte[] plaintext = null;
    try {
      plaintext =
          responseCryptography.decrypt(
              new EncryptedResponseEnvelope(committed.encryptedResultEnvelopeBytes()),
              responseBinding(committed, lease, receipt),
              Instant.ofEpochSecond(committed.expiresAtEpochSecond()));
      OpenedProtectedResult stored = decodeProtectedResult(plaintext);
      byte[] jwtBytes = stored.compactJwtBytes();
      byte[] handle = stored.handleBytes();
      try {
        if (handle.length != 32
            || !sha256(handle).equals(committed.rebindHandleSha256())
            || !sha256(jwtBytes).equals(committed.tokenHash())) {
          throw unavailable();
        }
        String compactJwt = new String(jwtBytes, StandardCharsets.US_ASCII);
        signer.verifyOriginalNewBoundCredential(
            compactJwt,
            committed,
            source.accountAuthority(),
            tenantId(lease).toString(),
            stringObjectMap(committed.authorityTupleCanonicalBytes()),
            stringStringMap(committed.membershipVersionCanonicalBytes()));
        requireCurrentPaidSource(source);
        return AccountGameplayAdmissionLeaseGrpcCodec.originalNewCredential(
            compactJwt,
            handle,
            committed.lineageId(),
            committed.tokenJti(),
            committed.tokenHash(),
            committed.issuanceFence(),
            committed.leaseId(),
            committed.leaseFence(),
            receipt.receiptXid(),
            sha256(committed.outboxCheckpointsCanonicalBytes()));
      } finally {
        wipe(handle);
        wipe(jwtBytes);
      }
    } catch (RuntimeException failure) {
      throw unavailable();
    } finally {
      wipe(plaintext);
    }
  }

  private ObservationBudget paidObservationBudget(VerifiedCaller caller, long startedAtNanos) {
    var inbound = Context.current().getDeadline();
    if (paidSource == null) return null;
    // Requalification of an already committed original uses current authority. Its historic
    // lease expiry bounded the original COMMIT, not current credential issuance or recovery.
    long sampledAtNanos = System.nanoTime();
    long callerRemainingNanos =
        Duration.between(
                clock.instant(), Instant.ofEpochSecond(caller.identity().expiresAtEpochSecond()))
            .toNanos();
    return ObservationBudget.fromCutoffs(
        startedAtNanos, sampledAtNanos, inbound, callerRemainingNanos);
  }

  private SourceRead readCurrentOriginalSource(
      VerifiedCaller caller,
      AccountGameplayAdmissionLeaseEvidence lease,
      ObservationBudget observationBudget) {
    AccountGameplayAdmissionCurrentSources.Observed observed =
        prepareCurrentOriginalSource(caller, lease, observationBudget);
    return inWritableSerializableTransaction(
        dsl -> readCurrentOriginalSource(dsl, caller, lease, observed));
  }

  private AccountGameplayAdmissionCurrentSources.Observed prepareCurrentOriginalSource(
      VerifiedCaller caller,
      AccountGameplayAdmissionLeaseEvidence lease,
      ObservationBudget observationBudget) {
    UUID targetTenantId = tenantId(lease);
    if (paidSource == null) {
      requireNoAmbientSql();
      return null;
    }
    // Only a paid source has something to observe outside SQL. Every caller reads the complete
    // current source next: without an observation that read refuses a paid source, and it must
    // still match the original lease.
    Optional<AccountGameplayAdmissionCurrentSources.Prepared> prepared =
        inWritableSerializableTransaction(dsl ->
            paidSource.hasCurrentPaidSourceCandidate(dsl, workloadNamespace, targetTenantId)
                ? Optional.of(
                    AccountGameplayAdmissionCurrentSources.bind(dsl, workloadNamespace)
                        .prepareCurrentPublicProductionNew(
                            targetTenantId,
                            caller.identity().tokenJti(),
                            caller.currentCandidate(),
                            paidSource,
                            () -> observationBudget))
                : Optional.empty());
    requireNoAmbientSql();
    return prepared
        .map(AccountGameplayAdmissionCurrentSources.Prepared::observeOutsideSql)
        .orElse(null);
  }

  private SourceRead readCurrentOriginalSource(
      DSLContext dsl,
      VerifiedCaller caller,
      AccountGameplayAdmissionLeaseEvidence lease,
      AccountGameplayAdmissionCurrentSources.Observed observed) {
    UUID tenantId = tenantId(lease);
    AccountGameplayAdmissionCurrentSources sourceReader =
        AccountGameplayAdmissionCurrentSources.bind(dsl, workloadNamespace);
    var current =
        sourceReader.readCurrentPublicProductionNew(
            tenantId, caller.identity().tokenJti(), caller.currentCandidate(), observed);
    current.requireMatchesOriginalLease(lease);
    AccountGameplayAdmissionLeaseOperation operation =
        new AccountGameplayAdmissionLeaseRepository(dsl)
            .readExact(lease)
            .orElseThrow(AccountOriginalNewBoundGameplayCredentialOwner::unavailable);
    SourceRead source =
        new SourceRead(
            operation,
            current.currentCommittedCandidate().authoritySnapshot(),
            current.paidCommitDeadline());
    requireCurrentPaidSource(source);
    return source;
  }

  private static void requireCurrentPaidSource(SourceRead source) {
    if (source.paidDeadline() == null) return;
    try {
      source.paidDeadline().requireStillCurrent();
    } catch (IllegalStateException elapsed) {
      throw unavailable();
    }
  }

  private Binding responseBinding(
      Genesis genesis,
      AccountGameplayAdmissionLeaseEvidence lease,
      AccountGameplayAdmissionOriginalAckReceipt receipt) {
    Map<String, Object> evidence = new LinkedHashMap<>();
    evidence.put("bindingScopeSha256", genesis.bindingScopeSha256());
    evidence.put("leaseEvidenceSha256", genesis.originalLeaseEvidenceSha256());
    evidence.put("ackEvidenceSha256", genesis.originalAckEvidenceSha256());
    evidence.put("ackReceiptXid", genesis.originalAckReceiptXid());
    evidence.put("outboxCheckpoints", checkpointArray(genesis.outboxCheckpointsCanonicalBytes()));
    evidence.put("receiptCommittedBeforeMs", Long.toString(receipt.committedBeforeMs()));
    byte[] evidenceBytes = canonicalJson(evidence);
    try {
      return new Binding(
          ENVELOPE_OPERATION,
          genesis.requestId().toString(),
          HexFormat.of().parseHex(genesis.requestDigest()),
          genesis.callerWorkload(),
          genesis.leaseId().toString(),
          Optional.of(genesis.lineageId().toString()),
          Optional.empty(),
          Optional.of(genesis.leaseId().toString()),
          genesis.issuanceFence(),
          genesis.authorityTupleCanonicalBytes(),
          genesis.membershipVersionCanonicalBytes(),
          evidenceBytes);
    } finally {
      wipe(evidenceBytes);
    }
  }

  private static byte[] encodeProtectedResult(byte[] compactJwt, byte[] handle) {
    if (compactJwt == null
        || compactJwt.length == 0
        || compactJwt.length > GameSessionAccountDelegationProfile.MAX_COMPACT_JWT_BYTES
        || handle == null
        || handle.length != 32) throw unavailable();
    ByteBuffer framed = ByteBuffer.allocate(8 + compactJwt.length + handle.length);
    framed.put(new byte[] {'F', 'O', 'N', '1'});
    framed.putInt(compactJwt.length);
    framed.put(compactJwt);
    framed.put(handle);
    return framed.array();
  }

  private static OpenedProtectedResult decodeProtectedResult(byte[] exactBytes) {
    if (exactBytes == null
        || exactBytes.length < 8 + 1 + 32
        || exactBytes.length > GameSessionAccountDelegationProfile.MAX_COMPACT_JWT_BYTES + 40) {
      throw unavailable();
    }
    ByteBuffer input = ByteBuffer.wrap(exactBytes);
    if (input.get() != 'F' || input.get() != 'O' || input.get() != 'N' || input.get() != '1') {
      throw unavailable();
    }
    int jwtLength = input.getInt();
    if (jwtLength <= 0
        || jwtLength > GameSessionAccountDelegationProfile.MAX_COMPACT_JWT_BYTES
        || input.remaining() != jwtLength + 32) throw unavailable();
    byte[] jwt = new byte[jwtLength];
    byte[] handle = new byte[32];
    input.get(jwt);
    input.get(handle);
    for (byte value : jwt) {
      if (Byte.toUnsignedInt(value) > 0x7f) {
        wipe(jwt);
        wipe(handle);
        throw unavailable();
      }
    }
    return new OpenedProtectedResult(jwt, handle);
  }

  private static byte[] canonicalJson(Object value) {
    try {
      return Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(value));
    } catch (Exception malformed) {
      throw unavailable();
    }
  }

  private static Map<String, Object> stringObjectMap(byte[] bytes) {
    return parseJsonMap(bytes);
  }

  private static Map<String, String> stringStringMap(byte[] bytes) {
    Map<?, ?> value = parseJsonMap(bytes);
    Map<String, String> copy = new LinkedHashMap<>();
    value.forEach((key, item) -> {
      if (!(key instanceof String textKey) || !(item instanceof String textValue)) {
        throw unavailable();
      }
      copy.put(textKey, textValue);
    });
    return Map.copyOf(copy);
  }

  private static Map<String, Object> objectMap(byte[] bytes) {
    return parseJsonMap(bytes);
  }

  private static Map<String, Object> parseJsonMap(byte[] bytes) {
    try {
      return JSON.readValue(bytes, Map.class);
    } catch (Exception malformed) {
      throw unavailable();
    }
  }

  private static List<?> checkpointArray(byte[] bytes) {
    try {
      return JSON.readValue(bytes, List.class);
    } catch (Exception malformed) {
      throw unavailable();
    }
  }

  private VerifiedCaller verifyCaller(String compactJwt, GrpcPeerIdentity peer) {
    VerifiedCaller caller;
    try {
      caller = callerVerifier.verifyPresentedCompactToken(compactJwt);
    } catch (RuntimeException failure) {
      throw unavailable();
    }
    if (!peer.uri().equals(caller.identity().callerWorkload())) throw unavailable();
    return caller;
  }

  private void requireCallerMatchesLease(
      VerifiedCaller caller, GrpcPeerIdentity peer, AccountGameplayAdmissionLeaseEvidence lease) {
    Map<String, Object> carrier = lease.carrier();
    Map<?, ?> scope = object(carrier.get("bindingScope"));
    Map<?, ?> token = object(carrier.get("tokenIdentityEvidence"));
    if (lease.leaseKind() != AccountGameplayAdmissionLeaseEvidence.LeaseKind.NEW_BINDING
        || !workloadNamespace.equals(carrier.get("targetNamespace"))
        || !peer.uri().equals(carrier.get("callerWorkload"))
        || !peer.uri().equals(caller.identity().callerWorkload())
        || !caller.identity().accountId().toString().equals(scope.get("accountId"))
        || !caller.identity().tokenJti().toString().equals(token.get("tokenJti"))
        || !caller.currentCandidate().tokenSha256().equals(token.get("tokenSHA256"))) {
      throw unavailable();
    }
  }

  private GrpcPeerIdentity requireGameSessionCaller() {
    GrpcPeerIdentity peer = GrpcPeerIdentity.current();
    if (peer == null
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null
        || !GAME_SESSION_SERVICE.equals(peer.service())
        || !workloadNamespace.equals(peer.namespace())
        || !("spiffe://firemud/ns/" + workloadNamespace + "/sa/game-session-service")
            .equals(peer.uri())) {
      throw Status.PERMISSION_DENIED
          .withDescription("Exact same-namespace Game Session workload required")
          .asRuntimeException();
    }
    return peer;
  }

  private void requireNoAmbientSql() {
    Object managed =
        Objects.requireNonNull(new DataSourceTransactionManager(dataSource).getDataSource());
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()
        || TransactionSynchronizationManager.hasResource(dataSource)
        || TransactionSynchronizationManager.hasResource(managed)) {
      throw Status.FAILED_PRECONDITION
          .withDescription("Original-new credential owner requires no ambient Account transaction")
          .asRuntimeException();
    }
  }

  private static <T> T inReadOnlyTransaction(
      DataSource dataSource, Function<DSLContext, T> operation) {
    TransactionTemplate transaction =
        new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setReadOnly(true);
    return Objects.requireNonNull(
        transaction.execute(status ->
            operation.apply(
                DSL.using(DataSourceUtils.getConnection(dataSource), SQLDialect.POSTGRES))));
  }

  private <T> T inWritableSerializableTransaction(
      java.util.function.Function<DSLContext, T> operation) {
    return inWritableSerializableTransaction(dataSource, operation);
  }

  private static <T> T inWritableSerializableTransaction(
      DataSource transactionDataSource, java.util.function.Function<DSLContext, T> operation) {
    DataSourceTransactionManager manager = new DataSourceTransactionManager(transactionDataSource);
    TransactionTemplate transaction = new TransactionTemplate(manager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_SERIALIZABLE);
    transaction.setReadOnly(false);
    T result =
        transaction.execute(status -> {
          if (!status.isNewTransaction()) throw unavailable();
          Object resource =
              TransactionSynchronizationManager.getResource(
                  Objects.requireNonNull(manager.getDataSource()));
          if (!(resource instanceof ConnectionHolder holder)) throw unavailable();
          var connection = holder.getConnection();
          try {
            if (connection.getAutoCommit()
                || connection.isReadOnly()
                || connection.getTransactionIsolation()
                    != java.sql.Connection.TRANSACTION_SERIALIZABLE) throw unavailable();
          } catch (java.sql.SQLException failure) {
            throw unavailable();
          }
          return operation.apply(DSL.using(connection, SQLDialect.POSTGRES));
        });
    return Objects.requireNonNull(result);
  }

  private static byte[] pendingRegistryReceiptBytes(PendingRegistrationReceipt receipt) {
    Map<String, Object> fields = new LinkedHashMap<>();
    fields.put("domain", "account-original-new-pending-registry-receipt/v1");
    fields.put("aclIdentity", receipt.aclIdentity());
    fields.put("operationId", receipt.operationId());
    fields.put("requestId", receipt.requestId());
    fields.put("requestDigest", receipt.requestDigest());
    fields.put("accountId", receipt.accountId());
    fields.put("tokenJti", receipt.tokenJti());
    fields.put("tokenHash", receipt.tokenHash());
    fields.put("recordSha256", receipt.canonicalRecordSha256());
    fields.put("absoluteExpiryMillis", Long.toString(receipt.absoluteExpiryMillis()));
    fields.put("localAofCount", Long.toString(receipt.localAofCount()));
    fields.put("replicaAofCount", Long.toString(receipt.replicaAofCount()));
    fields.put("registryVersion", Long.toString(receipt.registryVersion()));
    return canonicalJson(fields);
  }

  private static String pendingRegistryReceiptDigest(PendingRegistrationReceipt receipt) {
    byte[] proof = pendingRegistryReceiptBytes(Objects.requireNonNull(receipt));
    try {
      return sha256(proof);
    } finally {
      wipe(proof);
    }
  }

  private static void requireExactReceipt(
      AccountGameplayAdmissionOriginalAckReceipt receipt,
      AccountGameplayAdmissionLeaseOperation operation,
      AccountGameplayAdmissionLeaseEvidence lease) {
    if (operation == null
        || receipt == null
        || operation.state() != State.COMMITTED
        || !operation.evidence().hasSameIdentity(lease)
        || !receipt.operation().evidence().hasSameIdentity(lease)
        || !receipt.bindingDecisionId().equals(operation.bindingDecisionId())
        || !receipt.evidenceSha256().equals(lease.sha256())) throw unavailable();
  }

  private static void requireSameOriginalOperation(
      AccountGameplayAdmissionLeaseOperation expected,
      AccountGameplayAdmissionLeaseOperation actual) {
    if (expected == null
        || actual == null
        || expected.state() != State.COMMITTED
        || actual.state() != State.COMMITTED
        || !expected.evidence().hasSameIdentity(actual.evidence())
        || !Objects.equals(expected.bindingDecisionId(), actual.bindingDecisionId()))
      throw unavailable();
  }

  private static void requireSameGenesisIdentity(Genesis expected, Genesis actual) {
    if (expected == null
        || actual == null
        || !expected.lineageId().equals(actual.lineageId())
        || !expected.tokenJti().equals(actual.tokenJti())
        || !expected.requestDigest().equals(actual.requestDigest())
        || !expected.leaseId().equals(actual.leaseId())
        || expected.issuanceFence() != actual.issuanceFence()) throw unavailable();
  }

  private static UUID tenantId(AccountGameplayAdmissionLeaseEvidence lease) {
    Object value = object(lease.carrier().get("bindingScope")).get("tenantId");
    if (!(value instanceof String text)) throw unavailable();
    try {
      UUID parsed = UUID.fromString(text);
      if (!parsed.toString().equals(text) || parsed.version() != 4 || parsed.variant() != 2)
        throw unavailable();
      return parsed;
    } catch (IllegalArgumentException malformed) {
      throw unavailable();
    }
  }

  private static UUID leaseId(AccountGameplayAdmissionLeaseEvidence lease) {
    Object value = lease.carrier().get("leaseId");
    if (!(value instanceof String text)) throw unavailable();
    try {
      UUID parsed = UUID.fromString(text);
      if (!parsed.toString().equals(text) || parsed.version() != 4 || parsed.variant() != 2)
        throw unavailable();
      return parsed;
    } catch (IllegalArgumentException malformed) {
      throw unavailable();
    }
  }

  private static Map<?, ?> object(Object value) {
    if (!(value instanceof Map<?, ?> map)) throw unavailable();
    return map;
  }

  private static UUID uuid(Object value) {
    if (!(value instanceof String text)) throw unavailable();
    try {
      UUID parsed = UUID.fromString(text);
      if (!parsed.toString().equals(text) || parsed.version() != 4 || parsed.variant() != 2) {
        throw unavailable();
      }
      return parsed;
    } catch (IllegalArgumentException malformed) {
      throw unavailable();
    }
  }

  private static TokenIdentity originalNewIdentity(Genesis genesis) {
    return new TokenIdentity(
        genesis.accountId(),
        genesis.lineageId(),
        genesis.requestId(),
        genesis.tokenHash(),
        genesis.tokenJti(),
        genesis.notBeforeEpochSecond(),
        genesis.tokenGeneration(),
        genesis.issuanceFence(),
        SourceKind.ORIGINAL_NEW);
  }

  private static String sha256(byte[] value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    } catch (NoSuchAlgorithmException impossible) {
      throw unavailable();
    }
  }

  private static void wipe(byte[] bytes) {
    if (bytes != null) Arrays.fill(bytes, (byte) 0);
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Original-new bound gameplay credential is unavailable");
  }

  /** The exact lineage is definitely not a currently ACTIVE confirmed one. */
  public static final class LineageNotActiveException extends IllegalStateException {
    LineageNotActiveException() {
      super("Original-new gameplay lineage is not active");
    }
  }

  private record SourceRead(
      AccountGameplayAdmissionLeaseOperation operation,
      AccountAuthoritySnapshot accountAuthority,
      CommitDeadline paidDeadline) {
    SourceRead {
      Objects.requireNonNull(operation);
      Objects.requireNonNull(accountAuthority);
    }
  }

  private record CredentialOpen(SourceRead source, Genesis genesis) {}

  private record OpenedProtectedResult(byte[] compactJwtBytes, byte[] handleBytes) {}

  private record ConfirmedSource(
      Genesis genesis, TenantCapacityAdmission.Result capacityResult, SourceRead source) {}

  /** Actual original-admission anchors returned only by the Account-side confirmation hook. */
  public static final class OriginalAdmissionConfirmation {
    private final UUID lineageId;
    private final UUID originalLeaseId;
    private final long admissionAtMillis;
    private final long continuityExpiresAtMillis;
    private final String authenticatedConfirmationSha256;
    private final TenantCapacityAdmission.Result committedCapacityResult;

    private OriginalAdmissionConfirmation(ConfirmedSource source) {
      Genesis genesis = source.genesis();
      this.lineageId = Objects.requireNonNull(genesis.lineageId());
      this.originalLeaseId = Objects.requireNonNull(genesis.leaseId());
      long admissionAtMillis = genesis.confirmedAdmissionAtMillis();
      long continuityExpiresAtMillis = genesis.confirmedContinuityExpiresAtMillis();
      if (admissionAtMillis <= 0L || continuityExpiresAtMillis <= admissionAtMillis) {
        throw unavailable();
      }
      this.admissionAtMillis = admissionAtMillis;
      this.continuityExpiresAtMillis = continuityExpiresAtMillis;
      this.authenticatedConfirmationSha256 =
          Objects.requireNonNull(genesis.confirmationReadbackSha256());
      if (!authenticatedConfirmationSha256.matches("[0-9a-f]{64}")) throw unavailable();
      this.committedCapacityResult = source.capacityResult();
    }

    public TenantCapacityAdmission.Result committedCapacityResult() {
      return committedCapacityResult;
    }

    public UUID lineageId() {
      return lineageId;
    }

    public UUID originalLeaseId() {
      return originalLeaseId;
    }

    public long admissionAtMillis() {
      return admissionAtMillis;
    }

    public long continuityExpiresAtMillis() {
      return continuityExpiresAtMillis;
    }

    public String authenticatedConfirmationSha256() {
      return authenticatedConfirmationSha256;
    }

    @Override
    public String toString() {
      return "OriginalAdmissionConfirmation[redacted]";
    }
  }
}
