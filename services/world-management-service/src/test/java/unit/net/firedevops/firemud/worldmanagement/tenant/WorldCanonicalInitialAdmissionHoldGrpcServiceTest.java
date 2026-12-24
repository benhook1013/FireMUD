package net.firedevops.firemud.worldmanagement.tenant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.firedevops.firemud.common.gamesession.CanonicalGameInstanceLaunchAssociationReadEvidence.FixtureResult;
import net.firedevops.firemud.common.grpc.GrpcPeerCertificateEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.Capability;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.FixturePolicySeal;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.LaunchReadEvidence;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec.SourceReceipt;
import net.firedevops.firemud.common.tenant.AuthoredWorldSourceEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.HoldIdentity;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHold.Request;
import net.firedevops.firemud.common.world.WorldCanonicalInitialAdmissionHoldState;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.gamedesign.v1.PublishedReleaseBundle;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidence;
import net.firedevops.firemud.worldmanagement.data.RunOwnedCanonicalWorldLaunchEvidenceProvider;
import net.firedevops.firemud.worldmanagement.v1.AcquireCanonicalInitialAdmissionHoldRequest;
import net.firedevops.firemud.worldmanagement.v1.AcquireCanonicalInitialAdmissionHoldResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldIdentityRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldIdentityResponse;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldStateRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadCanonicalInitialAdmissionHoldStateResponse;
import net.firedevops.firemud.worldmanagement.v1.SettleCanonicalInitialAdmissionHoldRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleCanonicalInitialAdmissionHoldResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class WorldCanonicalInitialAdmissionHoldGrpcServiceTest {
  private static final UUID TENANT = uuid("11111111-1111-4111-8111-111111111111");
  private static final UUID REALM = uuid("22222222-2222-4222-8222-222222222222");
  private static final UUID PLAYABLE_NAMESPACE = uuid("33333333-3333-4333-8333-333333333333");
  private static final UUID GAME_INSTANCE = uuid("44444444-4444-4444-8444-444444444444");
  private static final UUID VERSION = uuid("55555555-5555-4555-8555-555555555555");
  private static final UUID HOLD_ID = uuid("66666666-6666-4666-8666-666666666666");
  private static final UUID HOLD_FENCE = uuid("77777777-7777-4777-8777-777777777777");
  private static final String NAMESPACE = "test";
  private static final UUID FIXTURE_OPERATION = uuid("12345678-1234-4789-9876-123456789abc");
  private static final UUID READ_ID = uuid("88888888-8888-4888-8888-888888888888");

  @AfterEach
  void clearSessionContext() {
    SessionContext.clear();
  }

  @Test
  void acceptsOnlyAuthenticatedSameNamespaceGameSessionWithoutEndUserContext() {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE);
    var malformed = AcquireCanonicalInitialAdmissionHoldRequest.getDefaultInstance();

    Collector<AcquireCanonicalInitialAdmissionHoldResponse> unauthenticated =
        callAcquire(service, malformed, null);
    Collector<AcquireCanonicalInitialAdmissionHoldResponse> wrongService =
        callAcquire(service, malformed, peer("account-service", NAMESPACE));
    Collector<AcquireCanonicalInitialAdmissionHoldResponse> wrongNamespace =
        callAcquire(service, malformed, peer("game-session-service", "other"));
    Request otherNamespaceRequest = holdRequest("other");
    var otherNamespaceLifecycle =
        lifecycleRequest(otherNamespaceRequest, uuid("88888888-8888-4888-8888-888888888888"));
    Collector<AcquireCanonicalInitialAdmissionHoldResponse> wrongRequestNamespace =
        callAcquire(
            service,
            AcquireCanonicalInitialAdmissionHoldRequest.newBuilder()
                .setCanonicalHoldRequestBytes(
                    ByteString.copyFrom(otherNamespaceRequest.canonicalRequestBytes()))
                .setCanonicalLifecycleReadRequestBytes(
                    ByteString.copyFrom(otherNamespaceLifecycle.canonicalBytes()))
                .build(),
            peer("game-session-service", NAMESPACE));
    SessionContext.setContext("11111111-1111-4111-8111-111111111111", List.of(), Map.of());
    Collector<AcquireCanonicalInitialAdmissionHoldResponse> endUserContext =
        callAcquire(service, malformed, peer("game-session-service", NAMESPACE));

    assertThat(unauthenticated.error).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(wrongService.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(wrongNamespace.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(wrongRequestNamespace.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(endUserContext.error).isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(owner);
  }

  @Test
  void authenticatedAcquireReturnsTheExactWorldIssuedIdentity() {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE);
    Request holdRequest = holdRequest(NAMESPACE);
    var lifecycleRequest =
        lifecycleRequest(holdRequest, uuid("88888888-8888-4888-8888-888888888888"));
    HoldIdentity identity = new HoldIdentity(holdRequest, HOLD_ID, HOLD_FENCE);
    when(owner.acquire(holdRequest, lifecycleRequest)).thenReturn(identity);
    var request =
        AcquireCanonicalInitialAdmissionHoldRequest.newBuilder()
            .setCanonicalHoldRequestBytes(ByteString.copyFrom(holdRequest.canonicalRequestBytes()))
            .setCanonicalLifecycleReadRequestBytes(
                ByteString.copyFrom(lifecycleRequest.canonicalBytes()))
            .build();

    Collector<AcquireCanonicalInitialAdmissionHoldResponse> result =
        callAcquire(service, request, peer("game-session-service", NAMESPACE));

    assertThat(result.error).isNull();
    assertThat(result.completed).isTrue();
    assertThat(result.value.getHoldIdentityBytes().toByteArray())
        .isEqualTo(identity.canonicalBytes());
    verify(owner).acquire(holdRequest, lifecycleRequest);
  }

  @Test
  void authenticatedFixtureAcquireAndReadsUseTheRetainedFixtureAssociation() {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var associations = mock(WorldCanonicalInstanceAssociationRepository.class);
    var fixture = mock(WorldCanonicalInstanceAssociation.class);
    when(associations.readOwnerAssociation(GAME_INSTANCE)).thenReturn(Optional.of(fixture));
    when(fixture.isRunOwnedFixture()).thenReturn(true);
    var service =
        WorldCanonicalInitialAdmissionHoldGrpcService.forRunOwnedFixture(
            owner, associations, NAMESPACE);
    Request hold = holdRequest(NAMESPACE);
    var lifecycle = lifecycleRequest(hold, uuid("88888888-8888-4888-8888-888888888888"));
    var identity = new HoldIdentity(hold, HOLD_ID, HOLD_FENCE);
    when(owner.acquire(hold, lifecycle)).thenReturn(identity);
    var request =
        AcquireCanonicalInitialAdmissionHoldRequest.newBuilder()
            .setCanonicalHoldRequestBytes(ByteString.copyFrom(hold.canonicalRequestBytes()))
            .setCanonicalLifecycleReadRequestBytes(ByteString.copyFrom(lifecycle.canonicalBytes()))
            .build();

    var result = callAcquire(service, request, peer("game-session-service", NAMESPACE));

    assertThat(result.error).isNull();
    assertThat(result.completed).isTrue();
    assertThat(result.value.getHoldIdentityBytes().toByteArray())
        .isEqualTo(identity.canonicalBytes());
    var identityRead =
        ReadCanonicalInitialAdmissionHoldIdentityRequest.newBuilder()
            .setReadRequestId(lifecycle.readRequestId().toString())
            .setCanonicalHoldRequestBytes(ByteString.copyFrom(hold.canonicalRequestBytes()))
            .build();
    when(owner.readIdentity(hold)).thenReturn(Optional.of(identity));
    var identityResult =
        callIdentity(service, identityRead, peer("game-session-service", NAMESPACE));
    assertThat(identityResult.error).isNull();
    assertThat(identityResult.completed).isTrue();
    assertThat(identityResult.value.getReadRequestId())
        .isEqualTo(lifecycle.readRequestId().toString());
    assertThat(identityResult.value.getHoldIdentityBytes().toByteArray())
        .isEqualTo(identity.canonicalBytes());

    var stateRead =
        ReadCanonicalInitialAdmissionHoldStateRequest.newBuilder()
            .setReadRequestId(lifecycle.readRequestId().toString())
            .setHoldIdentityBytes(ByteString.copyFrom(identity.canonicalBytes()))
            .setCanonicalLifecycleReadRequestBytes(ByteString.copyFrom(lifecycle.canonicalBytes()))
            .build();
    var state = mock(WorldCanonicalInitialAdmissionHoldState.class);
    byte[] retainedState = {1, 2, 3};
    when(state.canonicalBytes()).thenReturn(retainedState);
    when(owner.readState(identity, lifecycle)).thenReturn(Optional.of(state));
    var stateResult = callState(service, stateRead, peer("game-session-service", NAMESPACE));
    assertThat(stateResult.error).isNull();
    assertThat(stateResult.completed).isTrue();
    assertThat(stateResult.value.getReadRequestId())
        .isEqualTo(lifecycle.readRequestId().toString());
    assertThat(stateResult.value.getHoldStateBytes().toByteArray()).isEqualTo(retainedState);

    verify(associations, times(3)).readOwnerAssociation(GAME_INSTANCE);
    verify(owner).acquire(hold, lifecycle);
    verify(owner).readIdentity(hold);
    verify(owner).readState(identity, lifecycle);
  }

  @Test
  void authenticatedFixtureAcquireRefusesMissingAssociation() {
    assertFixtureAcquireRefused(Optional.empty());
  }

  @Test
  void authenticatedFixtureAcquireRefusesOrdinaryAssociation() {
    var ordinary = mock(WorldCanonicalInstanceAssociation.class);
    when(ordinary.isRunOwnedFixture()).thenReturn(false);
    assertFixtureAcquireRefused(Optional.of(ordinary));
  }

  @Test
  void authoredAcquireRefusesFixtureAndMissingAssociation() {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var associations = mock(WorldCanonicalInstanceAssociationRepository.class);
    var fixture = mock(WorldCanonicalInstanceAssociation.class);
    when(fixture.isRunOwnedFixture()).thenReturn(true);
    when(associations.readOwnerAssociation(GAME_INSTANCE))
        .thenReturn(Optional.of(fixture), Optional.empty());
    var service =
        WorldCanonicalInitialAdmissionHoldGrpcService.forAuthored(owner, associations, NAMESPACE);
    var hold = holdRequest(NAMESPACE);
    var lifecycle = lifecycleRequest(hold, uuid("88888888-8888-4888-8888-888888888888"));
    var request =
        AcquireCanonicalInitialAdmissionHoldRequest.newBuilder()
            .setCanonicalHoldRequestBytes(ByteString.copyFrom(hold.canonicalRequestBytes()))
            .setCanonicalLifecycleReadRequestBytes(ByteString.copyFrom(lifecycle.canonicalBytes()))
            .build();
    for (int attempt = 0; attempt < 2; attempt++) {
      var result = callAcquire(service, request, peer("game-session-service", NAMESPACE));
      assertThat(result.error).isEqualTo(Status.Code.FAILED_PRECONDITION);
      assertThat(result.completed).isFalse();
    }
    verify(associations, times(2)).readOwnerAssociation(GAME_INSTANCE);
    verifyNoInteractions(owner);
  }

  @Test
  void onlyTheOrdinaryPlayableDevBoundarySettlesAnAuthoredHoldFromTheOwnersOwnTerminalRead() {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var associations = mock(WorldCanonicalInstanceAssociationRepository.class);
    var authored = mock(WorldCanonicalInstanceAssociation.class);
    var fixture = mock(WorldCanonicalInstanceAssociation.class);
    when(fixture.isRunOwnedFixture()).thenReturn(true);
    var hold = holdRequest("playable-dev");
    var identity = new HoldIdentity(hold, HOLD_ID, HOLD_FENCE);
    var request =
        SettleCanonicalInitialAdmissionHoldRequest.newBuilder()
            .setSettlementRequestId(READ_ID.toString())
            .setHoldIdentityBytes(ByteString.copyFrom(identity.canonicalBytes()))
            .build();
    var gameSession = peer("game-session-service", "playable-dev");
    var ordinary =
        WorldCanonicalInitialAdmissionHoldGrpcService.forAuthored(
            owner, associations, "playable-dev");

    assertThat(callSettle(ordinary, request, peer("account-service", "playable-dev")).error)
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    when(associations.readOwnerAssociation(GAME_INSTANCE))
        .thenReturn(Optional.of(fixture), Optional.empty(), Optional.of(authored));
    assertThat(callSettle(ordinary, request, gameSession).error)
        .isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(callSettle(ordinary, request, gameSession).error)
        .isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(
            callSettle(
                    new WorldCanonicalInitialAdmissionHoldGrpcService(owner, "playable-dev"),
                    request,
                    gameSession)
                .error)
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(owner);

    // The hold must be retained, and a missing Game Session terminal leaves it as it was.
    assertThat(callSettle(ordinary, request, gameSession).error).isEqualTo(Status.Code.NOT_FOUND);
    when(owner.readIdentity(hold)).thenReturn(Optional.of(identity));
    when(owner.settleFromAuthenticatedOwnerRead(identity))
        .thenThrow(Status.UNAVAILABLE.asRuntimeException());
    var unavailable = callSettle(ordinary, request, gameSession);
    assertThat(unavailable.error).isEqualTo(Status.Code.UNAVAILABLE);
    assertThat(unavailable.value).isNull();
    verify(owner).settleFromAuthenticatedOwnerRead(identity);
  }

  private static void assertFixtureAcquireRefused(
      Optional<WorldCanonicalInstanceAssociation> association) {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var associations = mock(WorldCanonicalInstanceAssociationRepository.class);
    when(associations.readOwnerAssociation(GAME_INSTANCE)).thenReturn(association);
    var service =
        WorldCanonicalInitialAdmissionHoldGrpcService.forRunOwnedFixture(
            owner, associations, NAMESPACE);
    var hold = holdRequest(NAMESPACE);
    var lifecycle = lifecycleRequest(hold, uuid("88888888-8888-4888-8888-888888888888"));
    var request =
        AcquireCanonicalInitialAdmissionHoldRequest.newBuilder()
            .setCanonicalHoldRequestBytes(ByteString.copyFrom(hold.canonicalRequestBytes()))
            .setCanonicalLifecycleReadRequestBytes(ByteString.copyFrom(lifecycle.canonicalBytes()))
            .build();

    var result = callAcquire(service, request, peer("game-session-service", NAMESPACE));

    assertThat(result.error).isEqualTo(Status.Code.FAILED_PRECONDITION);
    assertThat(result.completed).isFalse();
    assertThat(result.value).isNull();
    verify(associations).readOwnerAssociation(GAME_INSTANCE);
    verifyNoInteractions(owner);
  }

  @Test
  void identityAbsenceAndStateReadsRemainObservationalNotSettlement() {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE);
    Request holdRequest = holdRequest(NAMESPACE);
    var identityRead =
        ReadCanonicalInitialAdmissionHoldIdentityRequest.newBuilder()
            .setReadRequestId("99999999-9999-4999-8999-999999999999")
            .setCanonicalHoldRequestBytes(ByteString.copyFrom(holdRequest.canonicalRequestBytes()))
            .build();
    when(owner.readIdentity(holdRequest)).thenReturn(Optional.empty());
    Collector<ReadCanonicalInitialAdmissionHoldIdentityResponse> identityResult =
        callIdentity(service, identityRead, peer("game-session-service", NAMESPACE));
    assertThat(identityResult.error).isEqualTo(Status.Code.NOT_FOUND);

    UUID readId = uuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    var lifecycleRequest = lifecycleRequest(holdRequest, readId);
    HoldIdentity identity = new HoldIdentity(holdRequest, HOLD_ID, HOLD_FENCE);
    var stateRead =
        ReadCanonicalInitialAdmissionHoldStateRequest.newBuilder()
            .setReadRequestId(readId.toString())
            .setHoldIdentityBytes(ByteString.copyFrom(identity.canonicalBytes()))
            .setCanonicalLifecycleReadRequestBytes(
                ByteString.copyFrom(lifecycleRequest.canonicalBytes()))
            .build();
    when(owner.readState(identity, lifecycleRequest)).thenReturn(Optional.empty());
    Collector<ReadCanonicalInitialAdmissionHoldStateResponse> stateResult =
        callState(service, stateRead, peer("game-session-service", NAMESPACE));
    assertThat(stateResult.error).isEqualTo(Status.Code.NOT_FOUND);
    verify(owner).readIdentity(holdRequest);
    verify(owner).readState(identity, lifecycleRequest);
  }

  @Test
  void rejectsMismatchedLifecycleTargetAndStateCorrelationBeforeOwnerAccess() {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE);
    Request holdRequest = holdRequest(NAMESPACE);
    var lifecycleRequest =
        lifecycleRequest(holdRequest, uuid("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"));
    var mismatchedLifecycle =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            lifecycleRequest.schemaVersion(),
            lifecycleRequest.readRequestId(),
            lifecycleRequest.targetNamespace(),
            lifecycleRequest.canonicalTenantId(),
            lifecycleRequest.worldSlug(),
            uuid("cccccccc-cccc-4ccc-8ccc-cccccccccccc"),
            lifecycleRequest.playableStateNamespaceId(),
            lifecycleRequest.playableStateScope(),
            true,
            lifecycleRequest.controlPlaneRequestId(),
            lifecycleRequest.canonicalVersionId(),
            lifecycleRequest.expectedDescriptorRequestDigest(),
            lifecycleRequest.expectedDescriptorResultDigest(),
            lifecycleRequest.expectedReleaseAttestationDigest());
    var acquire =
        AcquireCanonicalInitialAdmissionHoldRequest.newBuilder()
            .setCanonicalHoldRequestBytes(ByteString.copyFrom(holdRequest.canonicalRequestBytes()))
            .setCanonicalLifecycleReadRequestBytes(
                ByteString.copyFrom(mismatchedLifecycle.canonicalBytes()))
            .build();
    var mismatchedTarget = callAcquire(service, acquire, peer("game-session-service", NAMESPACE));
    assertThat(mismatchedTarget.error).isEqualTo(Status.Code.INVALID_ARGUMENT);

    HoldIdentity identity = new HoldIdentity(holdRequest, HOLD_ID, HOLD_FENCE);
    var mismatchedCorrelation =
        ReadCanonicalInitialAdmissionHoldStateRequest.newBuilder()
            .setReadRequestId("dddddddd-dddd-4ddd-8ddd-dddddddddddd")
            .setHoldIdentityBytes(ByteString.copyFrom(identity.canonicalBytes()))
            .setCanonicalLifecycleReadRequestBytes(
                ByteString.copyFrom(lifecycleRequest.canonicalBytes()))
            .build();
    var stateResult =
        callState(service, mismatchedCorrelation, peer("game-session-service", NAMESPACE));
    assertThat(stateResult.error).isEqualTo(Status.Code.INVALID_ARGUMENT);
    verifyNoInteractions(owner);
  }

  @Test
  void fixtureRegistrationChecksLeafAndReceiptBeforeAnyHoldOwnerRead() throws Exception {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var sources = mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE, sources);
    var sessionPeer = peer("game-session-service", NAMESPACE);
    var exactLeaf = certificateEvidence((byte) 1);
    var receipt = fixtureReceipt(exactLeaf, sessionPeer);
    when(sources.requireConfiguredFixtureReceipt()).thenReturn(receipt);

    var malformed = AcquireCanonicalInitialAdmissionHoldRequest.getDefaultInstance();
    assertThat(callAcquire(service, malformed, sessionPeer).error)
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    Context.current()
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, certificateEvidence((byte) 2))
        .run(() -> {
          assertThat(callAcquire(service, malformed, sessionPeer).error)
              .isEqualTo(Status.Code.PERMISSION_DENIED);
          assertThat(
                  callIdentity(
                          service,
                          ReadCanonicalInitialAdmissionHoldIdentityRequest.getDefaultInstance(),
                          sessionPeer)
                      .error)
              .isEqualTo(Status.Code.PERMISSION_DENIED);
          assertThat(
                  callState(
                          service,
                          ReadCanonicalInitialAdmissionHoldStateRequest.getDefaultInstance(),
                          sessionPeer)
                      .error)
              .isEqualTo(Status.Code.PERMISSION_DENIED);
        });

    Request otherOperation = holdRequest(NAMESPACE);
    Request exactOperation = fixtureHoldRequest();
    Context.current()
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, exactLeaf)
        .run(() -> {
          assertThat(callAcquire(service, acquire(otherOperation), sessionPeer).error)
              .isEqualTo(Status.Code.PERMISSION_DENIED);
          assertThat(
                  callIdentity(service, identityRead(otherOperation, READ_ID), sessionPeer).error)
              .isEqualTo(Status.Code.PERMISSION_DENIED);
          assertThat(
                  callIdentity(
                          service, identityRead(exactOperation, FIXTURE_OPERATION), sessionPeer)
                      .error)
              .isEqualTo(Status.Code.INVALID_ARGUMENT);
          assertThat(
                  callIdentity(service, identityRead(exactOperation, READ_ID), sessionPeer).error)
              .isEqualTo(Status.Code.NOT_FOUND);
        });
    verify(owner).readIdentity(exactOperation);
    verify(owner, never()).readIdentity(otherOperation);
    verify(sources, never()).requireAuthenticatedEvidence();
  }

  @Test
  void fixtureAcquireRequiresFreshExactGameSessionAllocationBeforeEnteringWorld() throws Exception {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var sources = mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE, sources);
    var sessionPeer = peer("game-session-service", NAMESPACE);
    var leaf = certificateEvidence((byte) 1);
    var receipt = fixtureReceipt(leaf, sessionPeer);
    var evidence = mock(RunOwnedCanonicalWorldLaunchEvidence.class);
    var capability = mock(Capability.class);
    var allocation = mock(FixtureResult.class);
    when(sources.requireConfiguredFixtureReceipt()).thenReturn(receipt);
    when(sources.requireAuthenticatedEvidence()).thenReturn(evidence);
    when(evidence.sourceReceipt()).thenReturn(receipt);
    when(evidence.gameSessionAssociation()).thenReturn(allocation);
    when(evidence.capability()).thenReturn(capability);
    when(capability.stateScope()).thenReturn("SHARED");
    when(allocation.gameInstanceUuid()).thenReturn(GAME_INSTANCE);
    when(allocation.canonicalRealmId()).thenReturn(REALM);
    when(allocation.playableStateNamespaceId()).thenReturn(PLAYABLE_NAMESPACE);
    when(allocation.catalogRevision()).thenReturn(2L, 3L);
    Request request = fixtureHoldRequest();
    var lifecycle = lifecycleRequest(request, READ_ID);
    var identity = new HoldIdentity(request, HOLD_ID, HOLD_FENCE);
    when(owner.acquire(request, lifecycle)).thenReturn(identity);

    Context.current()
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, leaf)
        .run(() -> {
          assertThat(callAcquire(service, acquire(request), sessionPeer).error)
              .isEqualTo(Status.Code.FAILED_PRECONDITION);
          verify(owner).readIdentity(request);
          verify(owner, never()).acquire(any(), any());
          verify(owner, never()).replayAcquire(any(), any());
          var valid = callAcquire(service, acquire(request), sessionPeer);
          assertThat(valid.error).isNull();
          assertThat(valid.value.getHoldIdentityBytes().toByteArray())
              .isEqualTo(identity.canonicalBytes());
        });
    verify(owner).acquire(request, lifecycle);
  }

  @ParameterizedTest
  @EnumSource(
      value = Status.Code.class,
      names = {"UNAVAILABLE", "DEADLINE_EXCEEDED"})
  void fixtureAcquireReportsARetryableOwnerReadFailure(Status.Code code) throws Exception {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var sources = mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE, sources);
    var sessionPeer = peer("game-session-service", NAMESPACE);
    var leaf = certificateEvidence((byte) 1);
    var receipt = fixtureReceipt(leaf, sessionPeer);
    when(sources.requireConfiguredFixtureReceipt()).thenReturn(receipt);
    when(sources.requireAuthenticatedEvidence())
        .thenThrow(
            RunOwnedCanonicalWorldLaunchEvidenceProvider.sanitizeRetryableOwnerRead(
                Status.fromCode(code).asRuntimeException()));

    Context.current()
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, leaf)
        .run(() ->
            assertThat(callAcquire(service, acquire(fixtureHoldRequest()), sessionPeer).error)
                .isEqualTo(code));
    verify(owner).readIdentity(fixtureHoldRequest());
    verify(owner, never()).acquire(any(), any());
    verify(owner, never()).replayAcquire(any(), any());
  }

  @Test
  void exactFixtureAcquireReplayDoesNotRequireFreshStartingAllocation() throws Exception {
    var owner = mock(WorldCanonicalInitialAdmissionHoldOwner.class);
    var sources = mock(RunOwnedCanonicalWorldLaunchEvidenceProvider.class);
    var service = new WorldCanonicalInitialAdmissionHoldGrpcService(owner, NAMESPACE, sources);
    var sessionPeer = peer("game-session-service", NAMESPACE);
    var leaf = certificateEvidence((byte) 1);
    var receipt = fixtureReceipt(leaf, sessionPeer);
    Request request = fixtureHoldRequest();
    var lifecycle = lifecycleRequest(request, READ_ID);
    var identity = new HoldIdentity(request, HOLD_ID, HOLD_FENCE);
    when(sources.requireConfiguredFixtureReceipt()).thenReturn(receipt);
    when(owner.readIdentity(request)).thenReturn(Optional.of(identity));
    when(owner.replayAcquire(request, lifecycle)).thenReturn(identity);

    Context.current()
        .withValue(GrpcPeerCertificateEvidence.CONTEXT_KEY, leaf)
        .run(() -> {
          var result = callAcquire(service, acquire(request), sessionPeer);
          assertThat(result.error).isNull();
          assertThat(result.value.getHoldIdentityBytes().toByteArray())
              .isEqualTo(identity.canonicalBytes());
          // Losing the retained owner after lookup cannot fall through to fresh acquisition.
          when(owner.replayAcquire(request, lifecycle))
              .thenThrow(
                  new WorldCanonicalInitialAdmissionHoldRepository.InvalidHoldEvidenceException(
                      "Exact retained World hold is unavailable for replay"));
          assertThat(callAcquire(service, acquire(request), sessionPeer).error)
              .isEqualTo(Status.Code.FAILED_PRECONDITION);
        });
    verify(owner, times(2)).replayAcquire(request, lifecycle);
    verify(owner, never()).acquire(any(), any());
    verify(sources, never()).requireAuthenticatedEvidence();
  }

  private static SourceReceipt fixtureReceipt(
      GrpcPeerCertificateEvidence leaf, GrpcPeerIdentity principal) {
    var receipt = mock(SourceReceipt.class);
    var source = mock(AuthoredWorldSourceEvidence.class);
    var launch = mock(LaunchReadEvidence.class);
    when(receipt.sourceEvidence()).thenReturn(source);
    when(receipt.launchReadEvidence()).thenReturn(launch);
    when(receipt.fixtureOperationId()).thenReturn(FIXTURE_OPERATION.toString());
    when(receipt.gameSessionUriSan()).thenReturn(principal.uri());
    when(receipt.gameSessionLeafSha256()).thenReturn(leaf.leafSha256());
    when(receipt.fixturePolicySeal())
        .thenReturn(
            new FixturePolicySeal(
                "fixture",
                "game-session-service",
                FIXTURE_OPERATION,
                "sha256:" + "4".repeat(64),
                "sha256:" + "3".repeat(64)));
    when(source.targetNamespace()).thenReturn(NAMESPACE);
    when(source.canonicalTenantId()).thenReturn(TENANT);
    when(source.worldSlug()).thenReturn("starter-world");
    when(launch.publishedReleaseBundle())
        .thenReturn(
            PublishedReleaseBundle.newBuilder().setCanonicalVersionId(VERSION.toString()).build());
    return receipt;
  }

  private static GrpcPeerCertificateEvidence certificateEvidence(byte certificateByte)
      throws Exception {
    var leaf = mock(X509Certificate.class);
    when(leaf.getEncoded()).thenReturn(new byte[] {certificateByte});
    return GrpcPeerCertificateEvidence.fromCertificate(leaf).orElseThrow();
  }

  private static Request fixtureHoldRequest() {
    return holdRequest(NAMESPACE, "run-owned-fixture-" + FIXTURE_OPERATION);
  }

  private static AcquireCanonicalInitialAdmissionHoldRequest acquire(Request hold) {
    return AcquireCanonicalInitialAdmissionHoldRequest.newBuilder()
        .setCanonicalHoldRequestBytes(ByteString.copyFrom(hold.canonicalRequestBytes()))
        .setCanonicalLifecycleReadRequestBytes(
            ByteString.copyFrom(lifecycleRequest(hold, READ_ID).canonicalBytes()))
        .build();
  }

  private static ReadCanonicalInitialAdmissionHoldIdentityRequest identityRead(
      Request hold, UUID id) {
    return ReadCanonicalInitialAdmissionHoldIdentityRequest.newBuilder()
        .setReadRequestId(id.toString())
        .setCanonicalHoldRequestBytes(ByteString.copyFrom(hold.canonicalRequestBytes()))
        .build();
  }

  private static Collector<AcquireCanonicalInitialAdmissionHoldResponse> callAcquire(
      WorldCanonicalInitialAdmissionHoldGrpcService service,
      AcquireCanonicalInitialAdmissionHoldRequest request,
      GrpcPeerIdentity peer) {
    Collector<AcquireCanonicalInitialAdmissionHoldResponse> response = new Collector<>();
    attach(peer, () -> service.acquireCanonicalInitialAdmissionHold(request, response));
    return response;
  }

  private static Collector<SettleCanonicalInitialAdmissionHoldResponse> callSettle(
      WorldCanonicalInitialAdmissionHoldGrpcService service,
      SettleCanonicalInitialAdmissionHoldRequest request,
      GrpcPeerIdentity peer) {
    Collector<SettleCanonicalInitialAdmissionHoldResponse> response = new Collector<>();
    attach(peer, () -> service.settleCanonicalInitialAdmissionHold(request, response));
    return response;
  }

  private static Collector<ReadCanonicalInitialAdmissionHoldIdentityResponse> callIdentity(
      WorldCanonicalInitialAdmissionHoldGrpcService service,
      ReadCanonicalInitialAdmissionHoldIdentityRequest request,
      GrpcPeerIdentity peer) {
    Collector<ReadCanonicalInitialAdmissionHoldIdentityResponse> response = new Collector<>();
    attach(peer, () -> service.readCanonicalInitialAdmissionHoldIdentity(request, response));
    return response;
  }

  private static Collector<ReadCanonicalInitialAdmissionHoldStateResponse> callState(
      WorldCanonicalInitialAdmissionHoldGrpcService service,
      ReadCanonicalInitialAdmissionHoldStateRequest request,
      GrpcPeerIdentity peer) {
    Collector<ReadCanonicalInitialAdmissionHoldStateResponse> response = new Collector<>();
    attach(peer, () -> service.readCanonicalInitialAdmissionHoldState(request, response));
    return response;
  }

  private static void attach(GrpcPeerIdentity peer, Runnable action) {
    Context context =
        peer == null
            ? Context.ROOT
            : Context.current().withValue(GrpcPeerIdentity.CONTEXT_KEY, peer);
    Context previous = context.attach();
    try {
      action.run();
    } finally {
      context.detach(previous);
    }
  }

  private static Request holdRequest(String namespace) {
    return holdRequest(namespace, "initial-admission-request");
  }

  private static Request holdRequest(String namespace, String operation) {
    return new Request(
        namespace,
        TENANT,
        "starter-world",
        REALM,
        PLAYABLE_NAMESPACE,
        "SHARED",
        GAME_INSTANCE,
        VERSION,
        7L,
        operation,
        "a".repeat(64),
        WorldCanonicalInitialAdmissionHold.InitialAdmissionOrigin.NO_PRIOR_POINTER,
        3L,
        null);
  }

  private static WorldCanonicalInstanceLifecycleEvidence.Request lifecycleRequest(
      Request holdRequest, UUID readRequestId) {
    return new WorldCanonicalInstanceLifecycleEvidence.Request(
        1,
        readRequestId,
        holdRequest.targetNamespace(),
        holdRequest.canonicalTenantId(),
        holdRequest.worldSlug(),
        holdRequest.canonicalGameInstanceId(),
        holdRequest.playableStateNamespaceId(),
        holdRequest.playableStateScope(),
        true,
        "control-request",
        holdRequest.canonicalVersionId(),
        "sha256:" + "1".repeat(64),
        "sha256:" + "2".repeat(64),
        "sha256:" + "3".repeat(64));
  }

  private static GrpcPeerIdentity peer(String service, String namespace) {
    return new GrpcPeerIdentity(
        "spiffe://firemud/ns/" + namespace + "/sa/" + service, namespace, service);
  }

  private static UUID uuid(String value) {
    return UUID.fromString(value);
  }

  private static final class Collector<T> implements StreamObserver<T> {
    private T value;
    private Status.Code error;
    private boolean completed;

    @Override
    public void onNext(T response) {
      value = response;
    }

    @Override
    public void onError(Throwable failure) {
      error = Status.fromThrowable(failure).getCode();
    }

    @Override
    public void onCompleted() {
      completed = true;
    }
  }
}
