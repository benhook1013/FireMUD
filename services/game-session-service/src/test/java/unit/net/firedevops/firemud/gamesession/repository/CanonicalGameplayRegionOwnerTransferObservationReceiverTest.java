package net.firedevops.firemud.gamesession.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import net.firedevops.firemud.common.json.Rfc8785CanonicalJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** Real RSA verification with controlled local signing custody, not deployed attestor proof. */
class CanonicalGameplayRegionOwnerTransferObservationReceiverTest {
  private static final String SCHEMA = "firemud.gs.protected-region-owner-transfer-read/v2";
  private static final String ACCOUNT_SCHEMA = "firemud.gs.protected-incarnation-read/v1";
  private static final String INITIAL_SCHEMA =
      "firemud.gs.protected-initial-account-barrier-read/v1";
  private static final String KEY_ID = "controlled-transfer-key";
  private static final String DIGEST = "sha256:" + "a".repeat(64);
  private static final String OTHER_DIGEST = "sha256:" + "e".repeat(64);
  private static final String ACL_DIGEST = "sha256:" + "b".repeat(64);
  private static final String REDIS_CONFIGURATION_DIGEST = "sha256:" + "c".repeat(64);
  private static final String TRANSFER_INTENT_DIGEST = "sha256:" + "1".repeat(64);
  private static final String FROZEN_SOURCE_DIGEST = "sha256:" + "2".repeat(64);
  private static final String EXECUTION_DIGEST = "sha256:" + "3".repeat(64);
  private static final String CANDIDATE_DIGEST = "sha256:" + "4".repeat(64);
  private static final long NOW = 1_794_355_200_000L;
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final KeyPair KEYS = controlledKeys();

  @Test
  void verifiesExactPositiveInt64TransferIdentityBeyondJsonSafeIntegers() {
    long fence = Long.MAX_VALUE;
    long epoch = 9_007_199_254_740_993L;
    var fixture = new Fixture("game-session-original", "FROZEN", null, fence, epoch);

    var context = fixture.observe(NOW + 500L).regionOwnerTransferContext();

    assertThat(context.oldRegionOwnerFence()).isEqualTo(fence);
    assertThat(context.regionEpoch()).isEqualTo(epoch);
  }

  @Test
  void verifiesExactFrozenItemTwiceWithRealSignatureAndCapsAtOperationDeadline() {
    var fixture = new Fixture();
    fixture.controlledTickerMillis = new AtomicLong();
    var proof = fixture.observe(NOW + 500L);

    assertThat(proof.ownerKind())
        .isEqualTo(CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.REGION_OWNER_TRANSFER);
    assertThat(proof.regionOwnerTransferContext()).isSameAs(fixture.original);
    assertThat(fixture.original.transferIntentDigest()).isEqualTo(TRANSFER_INTENT_DIGEST);
    assertThat(fixture.original.frozenSourceDigest()).isEqualTo(FROZEN_SOURCE_DIGEST);
    assertThat(fixture.original.executionDigest()).isEqualTo(EXECUTION_DIGEST);
    assertThat(fixture.original.candidateDigest()).isEqualTo(CANDIDATE_DIGEST);
    assertThat(proof.operationId()).isEqualTo(fixture.original.transferId());
    assertThat(proof.requestId()).isEqualTo(fixture.original.requestId());
    assertThat(proof.accountId()).isEqualTo(fixture.original.accountId());
    assertThat(proof.targetOrdinal()).isEqualTo(fixture.original.targetOrdinal());
    assertThat(proof.tenantId()).isEqualTo(fixture.original.tenantId());
    assertThat(proof.playableStateNamespaceId())
        .isEqualTo(fixture.original.playableStateNamespaceId());
    assertThat(proof.tenantGameplayTag()).isEqualTo(fixture.original.tenantGameplayTag());
    assertThat(proof.issuedAtEpochMillis()).isEqualTo(NOW);
    assertThat(proof.observedAtEpochMillis()).isEqualTo(NOW);
    assertThat(proof.expiresAtEpochMillis()).isEqualTo(NOW + 500L);
    assertThat(proof.observationNonce()).matches("[A-Za-z0-9_-]{43}");
    assertThat(proof.payloadDigest()).matches("sha256:[0-9a-f]{64}");
    assertThat(proof.incarnationDigest()).matches("sha256:[0-9a-f]{64}");
    fixture.bootGeneration = "boot-2";
    var differentIncarnation = fixture.observe(NOW + 500L);
    assertThat(differentIncarnation.incarnationDigest()).isNotEqualTo(proof.incarnationDigest());
    assertThat(fixture.sourceReads).hasValue(4);
    assertThat(fixture.channelCalls).hasValue(2);
    assertThat(proof.operationFence()).isNull();
    assertThat(proof.plannedAccountAdmissionFence()).isNull();
    assertThat(proof.originalCallerContextId()).isNull();
  }

  @Test
  void configuredObservationTtlShorterThanTheOperationBudgetWinsAndUsesFreshNonce() {
    var fixture = new Fixture();
    fixture.ttl = Duration.ofSeconds(2);
    fixture.controlledTickerMillis = new AtomicLong();
    var receiver = fixture.receiver();
    var transfer = fixture.original;
    var first =
        receiver.observeForRegionOwnerTransfer(
            transfer.transferId(), transfer.targetOrdinal(), NOW + 60_000L);
    var second =
        receiver.observeForRegionOwnerTransfer(
            transfer.transferId(), transfer.targetOrdinal(), NOW + 60_000L);
    assertThat(first.expiresAtEpochMillis()).isEqualTo(NOW + 2_000L);
    assertThat(second.expiresAtEpochMillis()).isEqualTo(NOW + 2_000L);
    assertThat(second.observationNonce()).isNotEqualTo(first.observationNonce());
    assertThat(second.incarnationDigest()).isEqualTo(first.incarnationDigest());
  }

  @Test
  void observationExpiryCannotExceedTheLocalOperationCap() {
    var fixture = new Fixture();
    fixture.controlledTickerMillis = new AtomicLong();
    // A fixed ticker makes the native cap and a tighter wall cutoff independently observable.
    assertThat(fixture.observe(NOW + 60_000L).expiresAtEpochMillis()).isEqualTo(NOW + 5_000L);
    assertThat(fixture.observe(NOW + 2_300L).expiresAtEpochMillis()).isEqualTo(NOW + 2_300L);
  }

  @Test
  void subMillisecondObservationWindowFailsBeforeRequestingAttestation() {
    var fixture = new Fixture();
    fixture.onSourceRead = fixture::leaveHalfMillisecondToObservation;
    assertThatThrownBy(() -> fixture.observe(NOW + 5_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationWindowExhausted.class)
        .hasMessage("Protected observation time window is invalid");
    assertThat(fixture.sourceReads).hasValue(1);
    assertThat(fixture.channelCalls).hasValue(0);
  }

  @Test
  void retainedFenceReadWithoutFollowupWindowHoldsWithoutRetainingVerification() {
    var fixture = new Fixture();
    var before = fixture.observe(NOW + 5_000L);
    fixture.onSourceRead = fixture::leaveHalfMillisecondToObservation;
    var exhausted =
        catchThrowableOfType(
            () -> fixture.observe(NOW + 5_000L),
            CanonicalGameplayProtectedIncarnationReceiver.ObservationWindowExhausted.class);
    assertThat(exhausted).isNotNull();
    var observations = mock(CanonicalGameplayProtectedIncarnationReceiver.class);
    var repository = mock(CanonicalGameplayRegionOwnerTransferRepository.class);
    var owner = mock(CanonicalGameplayOriginalNewCapacityExecutionOwner.class);
    var budget = mock(CanonicalGameplayOriginalNewCapacityExecutionBudget.class);
    var deadline =
        net.firedevops.firemud.gamesession.OperationDeadline.start(fixture.clock, NOW + 5_000L);
    when(budget.deadline()).thenReturn(deadline);
    var item = mock(CanonicalGameplayRegionOwnerTransferRepository.Item.class);
    UUID transfer = fixture.original.transferId();
    long ordinal = fixture.original.targetOrdinal();
    when(item.transferId()).thenReturn(transfer);
    when(item.ordinal()).thenReturn(ordinal);
    when(repository.readCurrent(transfer, ordinal)).thenReturn(fixture.original);
    when(observations.observeForRegionOwnerTransfer(transfer, ordinal, budget))
        .thenReturn(before)
        .thenThrow(exhausted);
    var coordinator =
        new CanonicalGameplayRegionOwnerTransferCoordinator(
            mock(org.jooq.DSLContext.class), fixture.clock, repository, owner, observations);
    assertThatThrownBy(() -> coordinator.verifyRetainedFenceItem(item, budget, owner))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Normal region handoff requires complete current transfer evidence");
    verify(owner).readTransferFence(item, deadline);
    verify(repository, never()).retainVerification(any(), any(), any(), any());

    var unavailable =
        new CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException(
            "Ordinary observation source unavailable");
    org.mockito.Mockito.doReturn(before)
        .doThrow(unavailable)
        .when(observations)
        .observeForRegionOwnerTransfer(transfer, ordinal, budget);
    assertThatThrownBy(() -> coordinator.verifyRetainedFenceItem(item, budget, owner))
        .isSameAs(unavailable);
    verify(repository, never()).retainVerification(any(), any(), any(), any());
  }

  @ParameterizedTest
  @ValueSource(strings = {ACCOUNT_SCHEMA, INITIAL_SCHEMA})
  void accountAndInitialSignedSchemasCannotBeReplayedAsTransfer(String schema) {
    var fixture = new Fixture();
    fixture.mutation = root -> root.put("schema", schema);
    assertRejected(fixture);
    assertThat(fixture.sourceReads).hasValue(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ACCOUNT_FENCE", "INITIAL_ACCOUNT_BARRIER"})
  void accountAndInitialOwnerProofsCannotBeReplayedAsTransfer(String kind) {
    var fixture = new Fixture();
    fixture.mutation = root -> object(root, "owner").put("ownerKind", kind);
    assertRejected(fixture);
  }

  @Test
  void transferSignedPurposeCannotBeReplayedThroughAccountReceiver() {
    var fixture = new Fixture();
    var repository = mock(CanonicalGameplayAccountAdmissionBarrierRepository.class);
    var intent = mock(CanonicalGameplayAccountAdmissionFenceIntent.class);
    var context = fixture.original;
    when(repository.readCurrentFenceIntent(context.transferId())).thenReturn(intent);
    when(intent.operationId()).thenReturn(context.transferId());
    when(intent.requestId()).thenReturn(context.requestId());
    when(intent.accountId()).thenReturn(context.accountId());
    when(intent.operationFence()).thenReturn(BigInteger.ONE);
    when(intent.plannedAccountAdmissionFence()).thenReturn(UUID.randomUUID());
    when(intent.inventorySnapshotRevision()).thenReturn(BigInteger.ONE);
    when(intent.cohortDigest()).thenReturn(DIGEST);
    when(intent.barrierTargetDigest()).thenReturn(DIGEST);
    when(intent.state())
        .thenReturn(CanonicalGameplayAccountAdmissionFenceIntent.State.ACQUISITION_INTENT);
    when(intent.barrierTargets())
        .thenReturn(
            List.of(
                CanonicalGameplayAccountAdmissionFenceIntent.barrierTarget(
                    context.targetOrdinal(),
                    context.tenantId(),
                    context.playableStateNamespaceId())));
    when(fixture.assignment.isBindingTransition()).thenReturn(false);
    when(fixture.assignment.admissionFenceIntentOperationId()).thenReturn(context.transferId());
    when(fixture.assignment.barrierTargetOrdinal()).thenReturn(context.targetOrdinal());
    when(fixture.tags.assignmentForBarrierTarget(context.transferId(), context.targetOrdinal()))
        .thenReturn(fixture.assignment);
    var receiver =
        new CanonicalGameplayProtectedIncarnationReceiver(
            repository, fixture.tags, fixture::signed, fixture.trust(), fixture.clock);
    assertThat(
            receiver
                .observeForFenceTarget(context.transferId(), context.targetOrdinal())
                .ownerKind())
        .isEqualTo(CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.ACCOUNT_FENCE);
    fixture.mutation = root -> root.put("schema", SCHEMA);
    assertThatThrownBy(
            () -> receiver.observeForFenceTarget(context.transferId(), context.targetOrdinal()))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class);
    assertThat(fixture.channelCalls).hasValue(2);
  }

  @Test
  void transferSignedPurposeCannotBeReplayedThroughInitialReceiver() {
    var fixture = new Fixture();
    var repository = mock(CanonicalGameplayAccountInitialBarrierInitializerRepository.class);
    var context = fixture.original;
    var initial =
        new CanonicalGameplayAccountInitialBarrierInitializerRepository.InitialObservationContext(
            UUID.randomUUID(),
            context.requestId(),
            UUID.randomUUID(),
            1L,
            context.accountId(),
            context.tenantId(),
            context.playableStateNamespaceId(),
            "NO_ACTIVE_ACCOUNT_WIDE_FLOW",
            BigInteger.ZERO,
            BigInteger.ONE,
            DIGEST,
            DIGEST,
            DIGEST);
    when(repository.readCurrentObservationContext(context.requestId())).thenReturn(initial);
    when(fixture.assignment.isBindingTransition()).thenReturn(false);
    when(fixture.assignment.isInitialBarrierTarget()).thenReturn(true);
    when(fixture.assignment.initialBarrierInitializerId()).thenReturn(initial.initializerId());
    when(fixture.assignment.initialBarrierOriginalRequestId()).thenReturn(context.requestId());
    when(fixture.tags.existingAssignmentForInitialBarrierTarget(context.requestId()))
        .thenReturn(fixture.assignment);
    var receiver =
        new CanonicalGameplayProtectedIncarnationReceiver(
            repository, fixture.tags, fixture::signed, fixture.trust(), fixture.clock);
    assertThat(receiver.observeForInitialAccountBarrier(context.requestId()).ownerKind())
        .isEqualTo(CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.INITIAL_ACCOUNT_BARRIER);
    fixture.mutation = root -> root.put("schema", SCHEMA);
    assertThatThrownBy(() -> receiver.observeForInitialAccountBarrier(context.requestId()))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class);
    assertThat(fixture.channelCalls).hasValue(2);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "transferId",
        "transferIntentDigest",
        "frozenSourceDigest",
        "oldRegionOwnerId",
        "oldRegionOwnerFence",
        "gameInstanceId",
        "regionId",
        "regionEpoch",
        "transitionId",
        "requestId",
        "accountId",
        "executionDigest",
        "candidateDigest",
        "controlState",
        "completionDigest"
      })
  void everySignedTransferOwnerTupleMutationRefuses(String field) {
    var fixture = new Fixture();
    fixture.mutation = root -> mutate(object(root, "owner"), field);
    assertRejected(fixture);
  }

  @Test
  void signedMalformedTransferIdRefuses() {
    var fixture = new Fixture();
    fixture.mutation = root -> object(root, "owner").put("transferId", "invalid-transfer-id");
    assertRejected(fixture);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "targetOrdinal",
        "tenantId",
        "playableStateNamespaceId",
        "tenantGameplayTag",
        "workloadNamespace",
        "allocationVersion"
      })
  void everySignedTargetTupleMutationRefuses(String field) {
    var fixture = new Fixture();
    fixture.mutation = root -> mutate(object(root, "target"), field);
    assertRejected(fixture);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "deploymentIdentity", "deploymentGeneration", "canonicalNodeSet", "redisBuildIdentity",
        "luaScriptRegistryVersion", "luaScriptRegistryDigest", "startupState", "bootGeneration",
        "startupGeneration", "storageGeneration", "aofGeneration"
      })
  void everySignedDeploymentIncarnationMutationRefuses(String field) {
    var fixture = new Fixture();
    fixture.mutation = root -> mutate(object(root, "targetDeploymentEvidence"), field);
    assertRejected(fixture);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "attestorBinding",
        "attestorKeyId",
        "acceptedAttestationDigest",
        "observationNonce",
        "coordOpsRoAclDigest",
        "coordRedisConfigObservedDigest"
      })
  void signedTrustAndCorrelationMutationRefuses(String field) {
    var fixture = new Fixture();
    fixture.mutation = root -> mutate(root, field);
    assertRejected(fixture);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "isBindingTransition",
        "transitionId",
        "accountId",
        "tenantId",
        "gameInstanceId",
        "playableStateNamespaceId",
        "tenantGameplayTag",
        "workloadNamespace",
        "allocationVersion"
      })
  void independentlyResolvedAssignmentMustMatchBeforeRemoteCall(String field) {
    var fixture = new Fixture();
    fixture.breakAssignment(field);
    assertRejected(fixture);
    assertThat(fixture.channelCalls).hasValue(0);
  }

  @Test
  void assignmentMustStillMatchAfterSignatureVerification() {
    var fixture = new Fixture();
    fixture.afterSign = () -> fixture.breakAssignment("allocationVersion");
    assertRejected(fixture);
    assertThat(fixture.sourceReads).hasValue(2);
    assertThat(fixture.channelCalls).hasValue(1);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "transferIntentDigest",
        "frozenSourceDigest",
        "oldRegionOwnerId",
        "oldRegionOwnerFence",
        "regionEpoch",
        "executionDigest",
        "candidateDigest"
      })
  void frozenSourceMutationDuringSignedReadRefuses(String field) {
    var fixture = new Fixture();
    fixture.afterSign = () -> fixture.current.set(changed(fixture.original, field));
    assertRejected(fixture);
    assertThat(fixture.sourceReads).hasValue(2);
  }

  @Test
  void missingOrNoLongerFrozenSourceAfterSignatureCannotProduceProof() {
    var fixture = new Fixture();
    fixture.afterSign = () -> fixture.current.set(null);
    assertRejected(fixture);
    assertThat(fixture.sourceReads).hasValue(2);
  }

  @Test
  void unavailableCurrentSourceAfterSignatureCannotProduceProof() {
    var fixture = new Fixture();
    fixture.afterSign = () -> fixture.sourceUnavailable = true;
    assertThatThrownBy(() -> fixture.observe(NOW + 1_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException.class);
    assertThat(fixture.sourceReads).hasValue(2);
  }

  @Test
  void sealedCompletedContextProducesOnlyItsExactReadOnlyCurrentnessObservation() {
    var fixture = new Fixture("game-session-original", "COMPLETED", DIGEST);
    var proof = fixture.observe(NOW + 1_000L);
    assertThat(proof.regionOwnerTransferContext()).isSameAs(fixture.original);
    assertThat(proof.regionOwnerTransferContext().controlState()).isEqualTo("COMPLETED");
    assertThat(proof.regionOwnerTransferContext().completionDigest()).isEqualTo(DIGEST);
    assertThat(fixture.sourceReads).hasValue(2);
  }

  @Test
  void completionRacingSignatureVerificationCannotReuseFrozenContextProof() {
    var fixture = new Fixture();
    fixture.afterSign = () -> fixture.current.set(withPhase(fixture.original, "COMPLETED", DIGEST));
    assertRejected(fixture);
    assertThat(fixture.sourceReads).hasValue(2);
  }

  @Test
  void changedSealedCompletionDuringObservationRefuses() {
    var fixture = new Fixture("game-session-original", "COMPLETED", DIGEST);
    fixture.afterSign =
        () -> fixture.current.set(withPhase(fixture.original, "COMPLETED", OTHER_DIGEST));
    assertRejected(fixture);
    assertThat(fixture.sourceReads).hasValue(2);
  }

  @ParameterizedTest
  @ValueSource(strings = {"FROZEN", "COMPLETED"})
  void signedProofCannotSubstituteTheOtherControlPhase(String currentPhase) {
    var fixture =
        new Fixture(
            "game-session-original",
            currentPhase,
            "COMPLETED".equals(currentPhase) ? DIGEST : null);
    fixture.mutation =
        root -> {
          var owner = object(root, "owner");
          boolean wasFrozen = "FROZEN".equals(currentPhase);
          owner.put("controlState", wasFrozen ? "COMPLETED" : "FROZEN");
          owner.put("completionDigest", wasFrozen ? DIGEST : null);
        };
    assertRejected(fixture);
  }

  @Test
  void completedSignedDigestMustMatchExactSealedCompletion() {
    var fixture = new Fixture("game-session-original", "COMPLETED", DIGEST);
    fixture.mutation = root -> object(root, "owner").put("completionDigest", OTHER_DIGEST);
    assertRejected(fixture);
  }

  @Test
  void phaseAndCompletionFieldsMustBothBePresentEvenForFrozenNullCompletion() {
    for (String field : List.of("controlState", "completionDigest")) {
      var fixture = new Fixture();
      fixture.mutation = root -> object(root, "owner").remove(field);
      assertRejected(fixture);
    }
  }

  @Test
  void sourceContextRejectsUnsupportedOrMismatchedControlPhaseAndCompletion() {
    var context = new Fixture().original;
    assertThatThrownBy(() -> withPhase(context, "UNKNOWN", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> withPhase(context, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> withPhase(context, "FROZEN", DIGEST))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> withPhase(context, "COMPLETED", null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> withPhase(context, "COMPLETED", "not-a-digest"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void retainedTrimmedOwnerIdentityNeedsNoAdditionalCharacterGrammar() {
    var fixture = new Fixture("game-session.worker-a", "FROZEN", null);
    var proof = fixture.observe(NOW + 1_000L);
    assertThat(proof.regionOwnerTransferContext().oldRegionOwnerId())
        .isEqualTo("game-session.worker-a");
    assertThat(fixture.sourceReads).hasValue(2);
  }

  @Test
  void retainedOwnerLengthUsesThePostgresCharacterBound() {
    String ownerId = "\uD83C\uDFAE".repeat(120);
    var fixture = new Fixture(ownerId, "FROZEN", null);
    assertThat(fixture.observe(NOW + 1_000L).regionOwnerTransferContext().oldRegionOwnerId())
        .isEqualTo(ownerId);
    assertThatThrownBy(() -> new Fixture(ownerId + "x", "FROZEN", null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"issued", "observed-before", "observed-after-expiry", "expires", "clock-back"})
  void timeWindowMismatchOrDeadlineExpiryRefuses(String mode) {
    var fixture = new Fixture();
    switch (mode) {
      case "issued" ->
          fixture.mutation = root -> root.put("observationIssuedAtEpochMillis", NOW - 1L);
      case "observed-before" ->
          fixture.mutation = root -> root.put("observationObservedAtEpochMillis", NOW - 1L);
      case "observed-after-expiry" ->
          fixture.mutation = root -> root.put("observationObservedAtEpochMillis", NOW + 1_001L);
      case "expires" ->
          fixture.mutation =
              root ->
                  root.compute(
                      "observationExpiresAtEpochMillis", (key, expiry) -> ((Long) expiry) - 1L);
      case "clock-back" -> fixture.afterSign = () -> fixture.now.set(NOW - 1L);
      default -> throw new IllegalArgumentException(mode);
    }
    assertRejected(fixture);
  }

  @Test
  void expiredObservationSkipsTheSecondSourceRead() {
    var fixture = new Fixture();
    // The controlled wall clock expires the signed receipt, independent of the RPC timeout test.
    fixture.ttl = Duration.ofSeconds(3);
    fixture.afterSign = () -> fixture.now.set(NOW + fixture.ttl.toMillis());
    assertThatThrownBy(() -> fixture.observe(NOW + 5_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class)
        .hasMessage("Protected observation is expired or out of window");
    assertThat(fixture.channelCalls).hasValue(1);
    assertThat(fixture.sourceReads).hasValue(1);
  }

  @Test
  void observationExpiringDuringTheSecondSourceReadIsRejected() {
    var fixture = new Fixture();
    fixture.ttl = Duration.ofSeconds(3);
    fixture.onSourceRead =
        () -> {
          if (fixture.sourceReads.get() == 2) {
            fixture.now.set(NOW + fixture.ttl.toMillis());
          }
        };
    assertThatThrownBy(() -> fixture.observe(NOW + 5_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class)
        .hasMessage("Protected observation is expired or out of window");
    assertThat(fixture.sourceReads).hasValue(2);
    assertThat(fixture.channelCalls).hasValue(1);
  }

  @Test
  void futureObservationAtReceiptSkipsReloadEvenIfClockCouldCatchUp() {
    var fixture = new Fixture();
    fixture.mutation = root -> root.put("observationObservedAtEpochMillis", NOW + 1L);
    fixture.onSourceRead =
        () -> {
          if (fixture.sourceReads.get() == 2) fixture.now.set(NOW + 2L);
        };
    assertThatThrownBy(() -> fixture.observe(NOW + 1_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class)
        .hasMessage("Protected observation is expired or out of window");
    assertThat(fixture.sourceReads).hasValue(1);
    assertThat(fixture.channelCalls).hasValue(1);
  }

  @Test
  void expiredOperationNeverReadsSourceOrCallsChannel() {
    var fixture = new Fixture();
    assertThatThrownBy(() -> fixture.observe(NOW))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException.class);
    assertThat(fixture.sourceReads).hasValue(0);
    assertThat(fixture.channelCalls).hasValue(0);
  }

  @Test
  void sourceReadCannotRenewAnOperationThatExpiredBeforeChannelDispatch() throws Exception {
    var fixture = new Fixture();
    var sourceEntered = new CountDownLatch(1);
    var cutoffAdvanced = new CountDownLatch(1);
    var tickerMillis = new AtomicLong();
    fixture.controlledTickerMillis = tickerMillis;
    fixture.onSourceRead =
        () -> {
          sourceEntered.countDown();
          tickerMillis.set(1_001L);
          cutoffAdvanced.countDown();
        };
    var watchdog = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    try {
      var observation = watchdog.submit(() -> fixture.observe(NOW + 1_000L));
      assertThat(sourceEntered.await(2, TimeUnit.SECONDS)).isTrue();
      assertThat(cutoffAdvanced.await(2, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> observation.get(2, TimeUnit.SECONDS))
          .hasCauseInstanceOf(
              CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException.class);
      assertThat(fixture.readDeadline.get().isExpired()).isTrue();
      assertThat(tickerMillis).hasValue(1_001L);
      assertThat(fixture.now).hasValue(NOW);
      assertThat(fixture.sourceReads).hasValue(1);
      assertThat(fixture.channelCalls).hasValue(0);
    } finally {
      watchdog.shutdownNow();
      assertThat(watchdog.awaitTermination(2, TimeUnit.SECONDS))
          .as("observation watchdog exits after controlled expiry")
          .isTrue();
    }
    var permits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    assertThat(permits.tryAcquire(slots, 2, TimeUnit.SECONDS))
        .as("the retained resource worker has returned its background permit")
        .isTrue();
    permits.release(slots);
    assertThat(fixture.channelCalls).hasValue(0);
  }

  @Test
  void wallDeadlineReachedBeforeDispatchLeavesChannelUnused() {
    var fixture = new Fixture();
    var deadlineReached = new java.util.concurrent.atomic.AtomicBoolean();
    when(fixture.clock.millis()).thenAnswer(ignored -> deadlineReached.get() ? NOW + 1_000L : NOW);
    fixture.onSourceRead = () -> deadlineReached.set(true);

    assertThatThrownBy(() -> fixture.observe(NOW + 1_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException.class)
        .hasMessage("Protected observation deadline expired");
    assertThat(fixture.sourceReads).hasValue(1);
    assertThat(fixture.channelCalls).hasValue(0);
    assertThat(fixture.signedBytes).hasValue(0);
  }

  @Test
  void stalledChannelReturnsByDeadlineAndRetainsBackgroundAdmission() throws Exception {
    var fixture = new Fixture();
    fixture.controlledTickerMillis = null;
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var peerEntered = new CountDownLatch(1);
    var peerRelease = new CountDownLatch(1);
    var backgroundPermits =
        (Semaphore)
            java.util.Objects.requireNonNull(
                ReflectionTestUtils.getField(
                    CanonicalGameplayOriginalNewCapacityExecutionBudget.class,
                    "BACKGROUND_OPERATIONS"));
    fixture.afterSign =
        () -> {
          entered.countDown();
          awaitRelease(release);
        };
    var peerOutcome = new java.util.concurrent.CompletableFuture<Void>();
    var peer =
        Thread.ofVirtual()
            .start(() -> {
              try {
                CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackground(
                    Clock.systemUTC(),
                    Long.MAX_VALUE,
                    budget -> {
                      peerEntered.countDown();
                      awaitRelease(peerRelease);
                      return null;
                    });
                peerOutcome.complete(null);
              } catch (
                  CanonicalGameplayOriginalNewCapacityExecutionBudget.BudgetUnavailable expired) {
                // The peer caller can expire while its physical worker still holds a permit.
                peerOutcome.complete(null);
              } catch (Throwable failure) {
                peerOutcome.completeExceptionally(failure);
              }
            });
    var observationCaller = new AtomicReference<Thread>();
    int slots = CanonicalGameplayOriginalNewCapacityExecutionBudget.MAX_BACKGROUND_OPERATIONS;
    // Resources close in reverse order, and cleanup failures stay secondary to a test failure.
    try (AutoCloseable drainPermits =
            () -> {
              assertThat(backgroundPermits.tryAcquire(slots, 2, TimeUnit.SECONDS))
                  .as("both background workers returned their permits")
                  .isTrue();
              backgroundPermits.release(slots);
            };
        AutoCloseable joinPeer =
            () -> {
              assertThat(peer.join(Duration.ofSeconds(2))).as("peer caller joined").isTrue();
              peerOutcome.get(2, TimeUnit.SECONDS);
            };
        AutoCloseable joinObservation =
            () -> {
              var caller = observationCaller.get();
              if (caller != null) {
                assertThat(caller.join(Duration.ofSeconds(2)))
                    .as("observation caller joined")
                    .isTrue();
              }
            };
        AutoCloseable openWorkerGates =
            () -> {
              release.countDown();
              peerRelease.countDown();
            }) {
      assertThat(peerEntered.await(2, TimeUnit.SECONDS)).isTrue();
      // The controlled observation budget starts before the resource worker runs. Keep enough
      // time for a delayed test worker to enter the channel stall before exercising the cutoff.
      long requestedMillis = 3_000L;
      long deadline = NOW + requestedMillis;
      var callerStartedNanos = new AtomicLong();
      var projectionToleranceMillis = new AtomicLong();
      fixture.onSourceRead =
          () ->
              projectionToleranceMillis.set(
                  TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - callerStartedNanos.get()) + 1L);
      var admittedDeadline = new AtomicReference<io.grpc.Deadline>();
      fixture.beforeObservation = budget -> admittedDeadline.set(budget.operationDeadline());
      var stopped = new java.util.concurrent.CompletableFuture<io.grpc.Deadline>();
      var caller =
          Thread.ofVirtual()
              .unstarted(() -> {
                try {
                  callerStartedNanos.set(System.nanoTime());
                  fixture.observe(deadline);
                  stopped.completeExceptionally(
                      new AssertionError("Stalled observation returned a result"));
                } catch (
                    CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException
                        expired) {
                  stopped.complete(io.grpc.Deadline.after(0, TimeUnit.NANOSECONDS));
                } catch (Throwable failure) {
                  stopped.completeExceptionally(failure);
                }
              });
      caller.start();
      observationCaller.set(caller);
      assertThat(entered.await(2, TimeUnit.SECONDS))
          .as("the resource worker reaches the controlled channel stall within the setup window")
          .isTrue();
      // The projection can lose the measured setup time and a whole-millisecond rounding.
      assertThat(fixture.admittedCutoffMillis.get())
          .as("the source inherits the requested observation cutoff")
          .isBetween(deadline - projectionToleranceMillis.get(), deadline);
      var cutoff = admittedDeadline.get();
      var readCutoff = fixture.readDeadline.get();
      assertThat(readCutoff)
          .as("the source reads with the original admitted cutoff")
          .isEqualTo(cutoff);
      var returnedAt = stopped.get(4, TimeUnit.SECONDS);
      assertThat(returnedAt.isBefore(cutoff.offset(-50, TimeUnit.MILLISECONDS))).isFalse();
      // The bounded future wait above detects a real hang; elapsed caller scheduling
      // after timeout does not disprove the retained operation deadline.
      // Both stalled workers still hold their permits; none was released early.
      assertThat(backgroundPermits.availablePermits()).isZero();
      var denied = new Fixture();
      denied.controlledTickerMillis = null;
      assertThatThrownBy(() -> denied.observe(NOW + 500L))
          .isInstanceOf(
              CanonicalGameplayProtectedIncarnationReceiver.ObservationUnavailableException.class);
      assertThat(denied.sourceReads).hasValue(0);
      assertThat(fixture.sourceReads).hasValue(1);
    }
    // Once the stalled worker has exited, it still made exactly one source read.
    assertThat(fixture.sourceReads).hasValue(1);
  }

  private static void awaitRelease(CountDownLatch release) {
    try {
      // Both workers must stay stalled through setup and the caller's completion watchdog.
      if (!release.await(15, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Controlled observation was not released");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Controlled observation was interrupted", interrupted);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"root", "owner", "target", "targetDeploymentEvidence"})
  void signedUnknownFieldsAreRejectedInEveryClosedObject(String object) {
    var fixture = new Fixture();
    fixture.mutation =
        root -> ("root".equals(object) ? root : object(root, object)).put("unknown", "value");
    assertRejected(fixture);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "operationId",
        "operationFence",
        "initializerId",
        "originalAttemptFence",
        "progressCursor",
        "completedCount"
      })
  void accountInitialAndMutableProgressFieldsAreNotTransferOwnerFields(String field) {
    var fixture = new Fixture();
    fixture.mutation = root -> object(root, "owner").put(field, "unexpected");
    assertRejected(fixture);
  }

  @ParameterizedTest
  @CsvSource({
    "signature, Protected observation signature is invalid",
    "unpinned, Protected observation key is not pinned",
    "noncanonical, Protected observation JSON is not canonical",
    "duplicate, Protected observation JSON is invalid",
    "utf8, Protected observation is not valid UTF-8"
  })
  void cryptographicAndParsingFailuresRefuseAtTheirOwnCheck(String mode, String message) {
    var fixture = new Fixture();
    fixture.encodingFailure = mode;
    assertThatThrownBy(() -> fixture.observe(NOW + 1_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class)
        .hasMessage(message);
  }

  @Test
  void signatureBindsTheObservationTimestampWithinItsValidWindow() {
    var changedAfterSigning = new Fixture();
    changedAfterSigning.encodingFailure = "observed-time-after-signing";
    changedAfterSigning.afterSign = () -> changedAfterSigning.now.set(NOW + 2L);
    assertThatThrownBy(() -> changedAfterSigning.observe(NOW + 1_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class)
        .hasMessage("Protected observation signature is invalid");

    var signedAtChangedTime = new Fixture();
    signedAtChangedTime.mutation = root -> root.put("observationObservedAtEpochMillis", NOW + 1L);
    signedAtChangedTime.afterSign = () -> signedAtChangedTime.now.set(NOW + 2L);
    assertThat(signedAtChangedTime.observe(NOW + 1_000L).regionOwnerTransferContext())
        .isSameAs(signedAtChangedTime.original);
  }

  @Test
  void signedByteLimitIncludesBothValidPayloadAndSignature() {
    var fixture = new Fixture();
    fixture.observe(NOW + 1_000L);
    int signedBytes = fixture.signedBytes.get();

    fixture.maxSignedBytes = signedBytes;
    assertThat(fixture.observe(NOW + 1_000L).regionOwnerTransferContext())
        .isSameAs(fixture.original);
    assertThat(fixture.signedBytes).hasValue(signedBytes);

    fixture.maxSignedBytes = signedBytes - 1;
    assertThatThrownBy(() -> fixture.observe(NOW + 1_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class)
        .hasMessage("Protected observation exceeds configured bounds");
    assertThat(fixture.signedBytes).hasValue(signedBytes);
  }

  @Test
  void ambientTransactionRefusesBeforeReadingSqlOrCallingChannel() {
    var fixture = new Fixture();
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      assertThatThrownBy(() -> fixture.observe(NOW + 1_000L))
          .isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.clear();
    }
    assertThat(fixture.sourceReads).hasValue(0);
    assertThat(fixture.channelCalls).hasValue(0);
  }

  @Test
  void sourceContextRejectsInvalidUuidFenceEpochDigestAndBoundedIdentifiers() {
    var context = new Fixture().original;
    for (String field :
        List.of(
            "nil-transfer",
            "negative-ordinal",
            "zero-fence",
            "zero-epoch",
            "digest",
            "owner",
            "owner-null",
            "owner-blank",
            "owner-untrimmed",
            "workload",
            "allocation")) {
      assertThatThrownBy(() -> invalid(context, field))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  private static void assertRejected(Fixture fixture) {
    assertThatThrownBy(() -> fixture.observe(NOW + 1_000L))
        .isInstanceOf(
            CanonicalGameplayProtectedIncarnationReceiver.ObservationRejectedException.class);
  }

  private static CanonicalGameplayRegionOwnerTransferObservationSource.Context changed(
      CanonicalGameplayRegionOwnerTransferObservationSource.Context c, String field) {
    return new CanonicalGameplayRegionOwnerTransferObservationSource.Context(
        c.transferId(),
        c.targetOrdinal(),
        "transferIntentDigest".equals(field) ? OTHER_DIGEST : c.transferIntentDigest(),
        "frozenSourceDigest".equals(field) ? OTHER_DIGEST : c.frozenSourceDigest(),
        "oldRegionOwnerId".equals(field) ? "different-owner" : c.oldRegionOwnerId(),
        "oldRegionOwnerFence".equals(field)
            ? c.oldRegionOwnerFence() + 1L
            : c.oldRegionOwnerFence(),
        c.tenantId(),
        c.gameInstanceId(),
        c.regionId(),
        "regionEpoch".equals(field) ? c.regionEpoch() + 1L : c.regionEpoch(),
        c.transitionId(),
        c.requestId(),
        c.accountId(),
        c.playableStateNamespaceId(),
        "executionDigest".equals(field) ? OTHER_DIGEST : c.executionDigest(),
        "candidateDigest".equals(field) ? OTHER_DIGEST : c.candidateDigest(),
        c.tenantGameplayTag(),
        c.workloadNamespace(),
        c.allocationVersion(),
        c.controlState(),
        c.completionDigest());
  }

  private static CanonicalGameplayRegionOwnerTransferObservationSource.Context withPhase(
      CanonicalGameplayRegionOwnerTransferObservationSource.Context c,
      String phase,
      String completionDigest) {
    return new CanonicalGameplayRegionOwnerTransferObservationSource.Context(
        c.transferId(),
        c.targetOrdinal(),
        c.transferIntentDigest(),
        c.frozenSourceDigest(),
        c.oldRegionOwnerId(),
        c.oldRegionOwnerFence(),
        c.tenantId(),
        c.gameInstanceId(),
        c.regionId(),
        c.regionEpoch(),
        c.transitionId(),
        c.requestId(),
        c.accountId(),
        c.playableStateNamespaceId(),
        c.executionDigest(),
        c.candidateDigest(),
        c.tenantGameplayTag(),
        c.workloadNamespace(),
        c.allocationVersion(),
        phase,
        completionDigest);
  }

  private static CanonicalGameplayRegionOwnerTransferObservationSource.Context invalid(
      CanonicalGameplayRegionOwnerTransferObservationSource.Context c, String field) {
    String owner =
        switch (field) {
          case "owner" -> "x".repeat(121);
          case "owner-null" -> null;
          case "owner-blank" -> " ";
          case "owner-untrimmed" -> " owner ";
          default -> c.oldRegionOwnerId();
        };
    return new CanonicalGameplayRegionOwnerTransferObservationSource.Context(
        "nil-transfer".equals(field) ? new UUID(0L, 0L) : c.transferId(),
        "negative-ordinal".equals(field) ? -1L : c.targetOrdinal(),
        "digest".equals(field) ? "sha256:" + "A".repeat(64) : c.transferIntentDigest(),
        c.frozenSourceDigest(),
        owner,
        "zero-fence".equals(field) ? 0L : c.oldRegionOwnerFence(),
        c.tenantId(),
        c.gameInstanceId(),
        c.regionId(),
        "zero-epoch".equals(field) ? 0L : c.regionEpoch(),
        c.transitionId(),
        c.requestId(),
        c.accountId(),
        c.playableStateNamespaceId(),
        c.executionDigest(),
        c.candidateDigest(),
        c.tenantGameplayTag(),
        "workload".equals(field) ? "INVALID_NAMESPACE" : c.workloadNamespace(),
        "allocation".equals(field) ? 0 : c.allocationVersion(),
        c.controlState(),
        c.completionDigest());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> object(Map<String, Object> root, String field) {
    return (Map<String, Object>) root.get(field);
  }

  private static void mutate(Map<String, Object> object, String field) {
    Object old = object.get(field);
    Object replacement;
    if (old instanceof Number number) {
      replacement = number.longValue() + 1L;
    } else if (old instanceof List<?>) {
      replacement = List.of("different-node");
    } else if (old instanceof String text && text.startsWith("sha256:")) {
      replacement = OTHER_DIGEST;
    } else {
      replacement =
          switch (field) {
            case "transferId",
                "gameInstanceId",
                "regionId",
                "transitionId",
                "requestId",
                "accountId",
                "tenantId",
                "playableStateNamespaceId" ->
                UUID.randomUUID().toString();
            default -> "different-" + old;
          };
    }
    object.put(field, replacement);
  }

  private static KeyPair controlledKeys() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      return generator.generateKeyPair();
    } catch (java.security.GeneralSecurityException failure) {
      throw new IllegalStateException("Controlled test key generation failed", failure);
    }
  }

  private static final class Fixture {
    private final AtomicLong now = new AtomicLong(NOW);
    private final Clock clock = mock(Clock.class);
    private final AtomicInteger sourceReads = new AtomicInteger();
    private final AtomicLong admittedCutoffMillis = new AtomicLong();
    private final AtomicReference<io.grpc.Deadline> readDeadline = new AtomicReference<>();
    private AtomicLong controlledTickerMillis = new AtomicLong();
    // The caller waits in real time for whatever this ticker says is left. Only the observing
    // thread sees the used-up budget, so a late caller cannot time out before it reports.
    private final ThreadLocal<Long> observationElapsedNanos = ThreadLocal.withInitial(() -> 0L);
    private Consumer<CanonicalGameplayOriginalNewCapacityExecutionBudget> beforeObservation =
        ignored -> {};
    private final AtomicInteger channelCalls = new AtomicInteger();
    private final AtomicInteger signedBytes = new AtomicInteger();
    private final CanonicalGameplayRegionOwnerTransferObservationSource.Context original;
    private final AtomicReference<CanonicalGameplayRegionOwnerTransferObservationSource.Context>
        current;
    private final CanonicalGameplayTenantGameplayTagRepository tags =
        mock(CanonicalGameplayTenantGameplayTagRepository.class);
    private final CanonicalGameplayTenantGameplayTagRepository.Assignment assignment =
        mock(CanonicalGameplayTenantGameplayTagRepository.Assignment.class);
    private Consumer<Map<String, Object>> mutation = root -> {};
    private Runnable afterSign = () -> {};
    private Runnable onSourceRead = () -> {};
    private Duration ttl = Duration.ofSeconds(30);
    private int maxSignedBytes = 16 * 1024;
    private boolean sourceUnavailable;
    private String encodingFailure = "";
    private String bootGeneration = "boot-1";

    private Fixture() {
      this("game-session-original", "FROZEN", null);
    }

    private Fixture(String ownerId, String controlState, String completionDigest) {
      this(ownerId, controlState, completionDigest, 7L, 11L);
    }

    private Fixture(
        String ownerId, String controlState, String completionDigest, long fence, long epoch) {
      UUID tenant = UUID.randomUUID();
      original =
          new CanonicalGameplayRegionOwnerTransferObservationSource.Context(
              UUID.randomUUID(),
              3L,
              TRANSFER_INTENT_DIGEST,
              FROZEN_SOURCE_DIGEST,
              ownerId,
              fence,
              tenant,
              UUID.randomUUID(),
              UUID.randomUUID(),
              epoch,
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              UUID.randomUUID(),
              EXECUTION_DIGEST,
              CANDIDATE_DIGEST,
              "g1-" + tenant.toString().replace("-", ""),
              "test-workload",
              1,
              controlState,
              completionDigest);
      current = new AtomicReference<>(original);
      when(clock.millis()).thenAnswer(invocation -> now.get());
      when(clock.instant()).thenAnswer(invocation -> Instant.ofEpochMilli(now.get()));
      when(clock.getZone()).thenReturn(ZoneOffset.UTC);
      when(tags.forCapacityExecution(org.mockito.ArgumentMatchers.any())).thenReturn(tags);
      when(tags.readAssignmentForRetainedCapacityExecution(
              original.transitionId(), original.workloadNamespace()))
          .thenReturn(assignment);
      when(assignment.isBindingTransition()).thenReturn(true);
      when(assignment.transitionId()).thenReturn(original.transitionId());
      when(assignment.accountId()).thenReturn(original.accountId());
      when(assignment.tenantId()).thenReturn(original.tenantId());
      when(assignment.gameInstanceId()).thenReturn(original.gameInstanceId());
      when(assignment.playableStateNamespaceId()).thenReturn(original.playableStateNamespaceId());
      when(assignment.tenantGameplayTag()).thenReturn(original.tenantGameplayTag());
      when(assignment.workloadNamespace()).thenReturn(original.workloadNamespace());
      when(assignment.allocationVersion()).thenReturn(original.allocationVersion());
    }

    private void leaveHalfMillisecondToObservation() {
      observationElapsedNanos.set(TimeUnit.MICROSECONDS.toNanos(4_999_500L));
    }

    private CanonicalGameplayProtectedIncarnationReceiver.VerifiedIncarnation observe(
        long deadline) {
      return receiver()
          .observeForRegionOwnerTransfer(original.transferId(), original.targetOrdinal(), deadline);
    }

    private CanonicalGameplayProtectedIncarnationReceiver receiver() {
      return CanonicalGameplayProtectedIncarnationReceiver.forRegionOwnerTransfer(
          new CanonicalGameplayRegionOwnerTransferObservationSource() {
            @Override
            public <T> T withinObservation(
                Clock clock,
                long deadline,
                Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> observation) {
              Function<CanonicalGameplayOriginalNewCapacityExecutionBudget, T> bounded =
                  budget -> {
                    beforeObservation.accept(budget);
                    return observation.apply(budget);
                  };
              if (controlledTickerMillis != null) {
                io.grpc.Deadline.Ticker ticker =
                    new io.grpc.Deadline.Ticker() {
                      @Override
                      public long nanoTime() {
                        return TimeUnit.MILLISECONDS.toNanos(controlledTickerMillis.get())
                            + observationElapsedNanos.get();
                      }
                    };
                var controlledDeadline =
                    java.util.Objects.requireNonNull(
                        ReflectionTestUtils
                            .<net.firedevops.firemud.gamesession.OperationDeadline>invokeMethod(
                                net.firedevops.firemud.gamesession.OperationDeadline.class,
                                "testing",
                                ticker));
                controlledDeadline = controlledDeadline.withWallLimit(clock, deadline);
                return CanonicalGameplayOriginalNewCapacityExecutionBudget.runBackgroundWithin(
                    clock, controlledDeadline, bounded, null);
              }
              return CanonicalGameplayRegionOwnerTransferObservationSource.super.withinObservation(
                  clock, deadline, bounded);
            }

            @Override
            public Context readCurrent(
                UUID transferId,
                long ordinal,
                CanonicalGameplayOriginalNewCapacityExecutionBudget budget) {
              admittedCutoffMillis.set(budget.absoluteDeadlineMillis());
              readDeadline.set(budget.operationDeadline());
              return readCurrent(transferId, ordinal);
            }

            private Context readCurrent(UUID transferId, long ordinal) {
              assertThat(transferId).isEqualTo(original.transferId());
              assertThat(ordinal).isEqualTo(original.targetOrdinal());
              sourceReads.incrementAndGet();
              onSourceRead.run();
              if (sourceUnavailable) {
                throw new CanonicalGameplayProtectedIncarnationReceiver
                    .ObservationUnavailableException(
                    "Controlled current SQL transfer source became unavailable");
              }
              return current.get();
            }
          },
          tags,
          this::signed,
          trust(),
          clock);
    }

    private void breakAssignment(String field) {
      switch (field) {
        case "isBindingTransition" -> when(assignment.isBindingTransition()).thenReturn(false);
        case "transitionId" -> when(assignment.transitionId()).thenReturn(UUID.randomUUID());
        case "accountId" -> when(assignment.accountId()).thenReturn(UUID.randomUUID());
        case "tenantId" -> when(assignment.tenantId()).thenReturn(UUID.randomUUID());
        case "gameInstanceId" -> when(assignment.gameInstanceId()).thenReturn(UUID.randomUUID());
        case "playableStateNamespaceId" ->
            when(assignment.playableStateNamespaceId()).thenReturn(UUID.randomUUID());
        case "tenantGameplayTag" ->
            when(assignment.tenantGameplayTag()).thenReturn("g1-" + "f".repeat(32));
        case "workloadNamespace" ->
            when(assignment.workloadNamespace()).thenReturn("different-workload");
        case "allocationVersion" -> when(assignment.allocationVersion()).thenReturn(2);
        default -> throw new IllegalArgumentException(field);
      }
    }

    private CanonicalGameplayProtectedIncarnationReceiver.TrustedConfiguration trust() {
      var evidence =
          new CanonicalGameplayProtectedIncarnationReceiver.ExpectedTargetDeploymentEvidence(
              "controlled-target",
              "generation-1",
              List.of("redis-a", "redis-b"),
              "redis-build",
              "registry-1",
              DIGEST,
              "READY",
              bootGeneration,
              "startup-1",
              "storage-1",
              "aof-1");
      return new CanonicalGameplayProtectedIncarnationReceiver.TrustedConfiguration(
          "controlled-transfer-binding",
          DIGEST,
          Map.of(KEY_ID, (RSAPublicKey) KEYS.getPublic()),
          evidence,
          ACL_DIGEST,
          REDIS_CONFIGURATION_DIGEST,
          maxSignedBytes,
          2,
          ttl);
    }

    private CanonicalGameplayProtectedIncarnationReceiver.SignedObservation signed(
        CanonicalGameplayProtectedIncarnationReceiver.ObservationRequest request) {
      channelCalls.incrementAndGet();
      if (request.context().ownerKind()
          == CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.REGION_OWNER_TRANSFER) {
        assertThat(request.context().regionOwnerTransferContext()).isEqualTo(original);
      }
      assertThat(request.coordOpsRoAclDigest()).isEqualTo(ACL_DIGEST);
      assertThat(request.coordRedisConfigObservedDigest()).isEqualTo(REDIS_CONFIGURATION_DIGEST);
      Map<String, Object> root = payload(request);
      String keyId = "unpinned".equals(encodingFailure) ? "unknown-key" : KEY_ID;
      root.put("attestorKeyId", keyId);
      mutation.accept(root);
      try {
        byte[] bytes = Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(root));
        switch (encodingFailure) {
          case "duplicate" ->
              bytes =
                  ("{\"schema\":\"duplicate\","
                          + new String(bytes, StandardCharsets.UTF_8).substring(1))
                      .getBytes(StandardCharsets.UTF_8);
          case "utf8" -> bytes = new byte[] {(byte) 0xc3, (byte) 0x28};
          default -> {}
        }
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(KEYS.getPrivate());
        signer.update(bytes);
        byte[] signature = signer.sign();
        if ("noncanonical".equals(encodingFailure)) {
          // The unchanged signature is valid for the normalized JSON.
          bytes =
              (new String(bytes, StandardCharsets.UTF_8) + " ").getBytes(StandardCharsets.UTF_8);
        }
        if ("signature".equals(encodingFailure)) signature[0] ^= 1;
        if ("observed-time-after-signing".equals(encodingFailure)) {
          root.put("observationObservedAtEpochMillis", request.issuedAtEpochMillis() + 1L);
          bytes = Rfc8785CanonicalJson.canonicalizeUtf8(JSON.writeValueAsString(root));
        }
        signedBytes.set(bytes.length + signature.length);
        afterSign.run();
        return new CanonicalGameplayProtectedIncarnationReceiver.SignedObservation(
            keyId, bytes, signature);
      } catch (java.security.GeneralSecurityException | java.io.IOException failure) {
        throw new IllegalStateException("Controlled transfer signing failed", failure);
      }
    }

    private Map<String, Object> transferOwner() {
      var c = original;
      Map<String, Object> owner = new LinkedHashMap<>();
      owner.put("ownerKind", "REGION_OWNER_TRANSFER");
      owner.put("transferId", c.transferId().toString());
      owner.put("transferIntentDigest", c.transferIntentDigest());
      owner.put("frozenSourceDigest", c.frozenSourceDigest());
      owner.put("oldRegionOwnerId", c.oldRegionOwnerId());
      owner.put("oldRegionOwnerFence", Long.toString(c.oldRegionOwnerFence()));
      owner.put("gameInstanceId", c.gameInstanceId().toString());
      owner.put("regionId", c.regionId().toString());
      owner.put("regionEpoch", Long.toString(c.regionEpoch()));
      owner.put("transitionId", c.transitionId().toString());
      owner.put("requestId", c.requestId().toString());
      owner.put("accountId", c.accountId().toString());
      owner.put("executionDigest", c.executionDigest());
      owner.put("candidateDigest", c.candidateDigest());
      owner.put("controlState", c.controlState());
      owner.put("completionDigest", c.completionDigest());
      return owner;
    }

    private Map<String, Object> payload(
        CanonicalGameplayProtectedIncarnationReceiver.ObservationRequest request) {
      var context = request.context();
      Map<String, Object> target = new LinkedHashMap<>();
      target.put(
          "targetOrdinal",
          context.ownerKind()
                  == CanonicalGameplayProtectedIncarnationReceiver.OwnerKind.INITIAL_ACCOUNT_BARRIER
              ? 0L
              : original.targetOrdinal());
      target.put("tenantId", original.tenantId().toString());
      target.put("playableStateNamespaceId", original.playableStateNamespaceId().toString());
      target.put("tenantGameplayTag", original.tenantGameplayTag());
      target.put("workloadNamespace", original.workloadNamespace());
      target.put("allocationVersion", original.allocationVersion());
      var e = request.expectedEvidence();
      Map<String, Object> evidence = new LinkedHashMap<>();
      evidence.put("deploymentIdentity", e.deploymentIdentity());
      evidence.put("deploymentGeneration", e.deploymentGeneration());
      evidence.put("canonicalNodeSet", e.canonicalNodeSet());
      evidence.put("redisBuildIdentity", e.redisBuildIdentity());
      evidence.put("luaScriptRegistryVersion", e.luaScriptRegistryVersion());
      evidence.put("luaScriptRegistryDigest", e.luaScriptRegistryDigest());
      evidence.put("startupState", e.startupState());
      evidence.put("bootGeneration", e.bootGeneration());
      evidence.put("startupGeneration", e.startupGeneration());
      evidence.put("storageGeneration", e.storageGeneration());
      evidence.put("aofGeneration", e.aofGeneration());
      Map<String, Object> root = new LinkedHashMap<>();
      root.put(
          "schema",
          switch (context.ownerKind()) {
            case ACCOUNT_FENCE -> ACCOUNT_SCHEMA;
            case INITIAL_ACCOUNT_BARRIER -> INITIAL_SCHEMA;
            case REGION_OWNER_TRANSFER -> SCHEMA;
            case ORIGIN_OWNER_TRANSFER ->
                throw new AssertionError("Origin owner transfer is not supported by this fixture");
          });
      root.put("attestorBinding", request.attestorBinding());
      root.put("acceptedAttestationDigest", request.acceptedAttestationDigest());
      root.put("observationNonce", request.nonce());
      root.put("observationIssuedAtEpochMillis", request.issuedAtEpochMillis());
      root.put("observationObservedAtEpochMillis", request.issuedAtEpochMillis());
      root.put("observationExpiresAtEpochMillis", request.expiresAtEpochMillis());
      root.put(
          "owner",
          switch (context.ownerKind()) {
            case ACCOUNT_FENCE ->
                Map.of(
                    "operationId", context.operationId().toString(),
                    "requestId", context.requestId().toString(),
                    "accountId", context.accountId().toString(),
                    "operationFence", context.operationFence(),
                    "plannedAccountAdmissionFence",
                        context.plannedAccountAdmissionFence().toString(),
                    "inventorySnapshotRevision", context.inventorySnapshotRevision(),
                    "cohortDigest", context.cohortDigest(),
                    "barrierTargetDigest", context.barrierTargetDigest());
            case INITIAL_ACCOUNT_BARRIER ->
                Map.ofEntries(
                    Map.entry("ownerKind", context.ownerKind().name()),
                    Map.entry("initializerId", context.operationId().toString()),
                    Map.entry("originalRequestId", context.requestId().toString()),
                    Map.entry(
                        "originalCallerContextId", context.originalCallerContextId().toString()),
                    Map.entry("originalAttemptFence", context.originalAttemptFence()),
                    Map.entry("accountId", context.accountId().toString()),
                    Map.entry("sourceControlState", context.sourceControlState()),
                    Map.entry("sourceControlEpoch", context.sourceControlEpoch()),
                    Map.entry("inventorySnapshotRevision", context.inventorySnapshotRevision()),
                    Map.entry("accountLoginEvidenceDigest", context.accountLoginEvidenceDigest()),
                    Map.entry("sourceControlDigest", context.sourceControlDigest()),
                    Map.entry("targetDigest", context.barrierTargetDigest()));
            case REGION_OWNER_TRANSFER -> transferOwner();
            case ORIGIN_OWNER_TRANSFER ->
                throw new AssertionError("Origin owner transfer is not supported by this fixture");
          });
      root.put("target", target);
      root.put("targetDeploymentEvidence", evidence);
      root.put("coordOpsRoAclDigest", request.coordOpsRoAclDigest());
      root.put("coordRedisConfigObservedDigest", request.coordRedisConfigObservedDigest());
      return root;
    }
  }
}
