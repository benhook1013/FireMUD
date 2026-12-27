package unit.net.firedevops.firemud.gamesession.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldRunOwnedFixtureLifecycleEvidence;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal;
import net.firedevops.firemud.gamesession.client.CanonicalInitialPlayerLocationClient;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationLifecycleConsequence;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationOutcome;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRegionResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationResponse;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Controlled-channel proof; owner digests are validated by grammar and remain World evidence. */
class CanonicalInitialPlayerLocationClientTest {
  private static final String NAMESPACE = "game-session-test";
  private static final String EXPECTED_WORLD_PEER =
      "spiffe://firemud/ns/" + NAMESPACE + "/sa/world-management-service";
  private static final String OPERATION_UUID = "11111111-1111-4111-8111-111111111111";
  private static final String ACCOUNT_UUID = "22222222-2222-4222-8222-222222222222";
  private static final String CHARACTER_UUID = "33333333-3333-4333-8333-333333333333";
  private static final String ASSIGNMENT_UUID = "44444444-4444-4444-8444-444444444444";
  private static final String INTENT_DIGEST = "a".repeat(64);
  private static final String REQUEST_DIGEST = "b".repeat(64);
  private static final String TERMINAL_PROOF_DIGEST = "sha256:" + "c".repeat(64);
  private static final String WORLD_REQUEST_DIGEST = "sha256:" + "d".repeat(64);
  private static final String WORLD_RESULT_DIGEST = "sha256:" + "e".repeat(64);

  @TempDir Path directory;
  private final GrpcChannelFactory channels = mock(GrpcChannelFactory.class);
  private final List<CanonicalInitialPlayerLocationClient> clients = new ArrayList<>();
  private CommonGrpcClientProperties tls;

  @BeforeEach
  void configureFileBackedTlsAndControlledChannel() throws Exception {
    tls = new CommonGrpcClientProperties();
    tls.setCertChain(Files.writeString(directory.resolve("client.crt"), "test-cert").toString());
    tls.setPrivateKey(Files.writeString(directory.resolve("client.key"), "test-key").toString());
    tls.setCaCert(Files.writeString(directory.resolve("ca.crt"), "test-ca").toString());
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean()))
        .thenReturn(mock(ManagedChannel.class));
  }

  @AfterEach
  void closeClientsAndClearTransactionContext() throws Exception {
    TransactionSynchronizationManager.clear();
    for (var client : clients) {
      client.close();
    }
  }

  @Test
  void keepsCreatedPlacementPurposeInsideSchemaOneRegionEnvelope() throws Exception {
    var origin =
        net.firedevops.firemud.entitymanagement.v1.PlayerCreatedActorOrigin.newBuilder()
            .setTargetNamespace(NAMESPACE)
            .setCreationOperationUuid(OPERATION_UUID)
            .setMutationDigest("6".repeat(64))
            .setTerminalUuid(ASSIGNMENT_UUID)
            .setTerminalSha256("7".repeat(64))
            .build();
    var created =
        request().toBuilder()
            .setSchemaVersion(2)
            .clearAssignmentUuid()
            .clearAssignmentIntentDigest()
            .setPlayerCreatedOrigin(origin)
            .build();
    var applied =
        appliedResponse(created).toBuilder()
            .setSchemaVersion(2)
            .setPlayerCreatedOrigin(origin)
            .build();
    var region = regionResponse(created).toBuilder().setPlacementResult(applied).build();
    var stub = mockStub();
    when(stub.placeInitialPlayer(created)).thenReturn(applied);
    when(stub.readInitialPlayerLocation(created)).thenReturn(applied);
    when(stub.readInitialPlayerLocationRegion(created)).thenReturn(region);
    var client = clientWithStub(stub);
    assertThat(client.placeInitialPlayer(created)).isEqualTo(applied);
    assertThat(client.readInitialPlayerLocation(created)).isEqualTo(applied);
    assertThat(client.readInitialPlayerLocationRegion(created)).isEqualTo(region);
    assertThat(region.getSchemaVersion()).isOne();
    assertThat(region.getPlacementResult().getSchemaVersion()).isEqualTo(2);
    var changed =
        applied.toBuilder()
            .setPlayerCreatedOrigin(origin.toBuilder().setMutationDigest("8".repeat(64)))
            .build();
    for (var invalid :
        List.of(
            changed,
            applied.toBuilder().setAssignmentUuid(ASSIGNMENT_UUID).build(),
            applied.toBuilder().setSchemaVersion(1).build())) {
      when(stub.placeInitialPlayer(created)).thenReturn(invalid);
      when(stub.readInitialPlayerLocation(created)).thenReturn(invalid);
      when(stub.readInitialPlayerLocationRegion(created))
          .thenReturn(region.toBuilder().setPlacementResult(invalid).build());
      assertThatThrownBy(() -> client.placeInitialPlayer(created))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> client.readInitialPlayerLocation(created))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(created))
          .isInstanceOf(IllegalStateException.class);
    }
    var mixed = created.toBuilder().setAssignmentUuid(ASSIGNMENT_UUID).build();
    assertThatThrownBy(() -> client.placeInitialPlayer(mixed))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> client.readInitialPlayerLocation(mixed))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(mixed))
        .isInstanceOf(IllegalArgumentException.class);
    verify(stub, never()).placeInitialPlayer(mixed);
    verify(stub, never()).readInitialPlayerLocation(mixed);
    verify(stub, never()).readInitialPlayerLocationRegion(mixed);
  }

  @Test
  void fixturePlacementRequiresExactSealedPurposeAndFixtureRegionEnvelope() throws Exception {
    var base = request();
    var seal =
        PreseededActorAssignmentFixturePolicySeal.newBuilder()
            .setOperationUuid(OPERATION_UUID)
            .setEvidenceDigest("sha256:" + base.getExpectedTarget().getFrozenPolicyDigest())
            .build();
    var target =
        base.getExpectedTarget().toBuilder()
            .clearPublishedReleaseBundleRef()
            .setFixturePolicySeal(seal)
            .build();
    var fixture = base.toBuilder().setSchemaVersion(3).setExpectedTarget(target).build();
    var placement =
        appliedResponse(fixture).toBuilder().setSchemaVersion(3).setFixturePolicySeal(seal).build();
    var lifecycleRequest =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            1,
            WorldCanonicalInstanceLifecycleEvidence.initialLocationReadRequestId(
                UUID.fromString(OPERATION_UUID)),
            NAMESPACE,
            UUID.fromString(target.getCanonicalTenantUuid()),
            target.getWorldSlug(),
            UUID.fromString(target.getGameInstanceId()),
            UUID.fromString(target.getPlayableStateNamespaceUuid()),
            "SHARED",
            true,
            seal.getOperationUuid(),
            UUID.fromString(target.getCanonicalVersionUuid()),
            "sha256:" + "1".repeat(64),
            "sha256:" + "2".repeat(64),
            seal.getEvidenceDigest());
    var lifecycle =
        new WorldRunOwnedFixtureLifecycleEvidence(
            lifecycleRequest,
            seal.getEvidenceDigest(),
            "sha256:" + "5".repeat(64),
            "ACTIVE",
            fixture.getActiveLifecycleEpoch(),
            4);
    var authoredEnvelope = regionResponse(fixture);
    var region =
        authoredEnvelope.toBuilder()
            .setSchemaVersion(2)
            .setPlacementResult(placement)
            .clearLifecycle()
            .setFixtureLifecycleEvidence(ByteString.copyFrom(lifecycle.canonicalBytes()))
            .build();
    var stub = mockStub();
    var client = clientWithStub(stub);
    when(stub.placeInitialPlayer(fixture)).thenReturn(placement);
    when(stub.readInitialPlayerLocation(fixture)).thenReturn(placement);
    when(stub.readInitialPlayerLocationRegion(fixture)).thenReturn(region);

    assertThat(client.placeInitialPlayer(fixture)).isEqualTo(placement);
    assertThat(client.readInitialPlayerLocation(fixture)).isEqualTo(placement);
    assertThat(client.readInitialPlayerLocationRegion(fixture)).isEqualTo(region);

    var conflict =
        conflictResponse(fixture).toBuilder()
            .setSchemaVersion(3)
            .setFixturePolicySeal(seal)
            .build();
    when(stub.placeInitialPlayer(fixture)).thenReturn(conflict);
    when(stub.readInitialPlayerLocation(fixture)).thenReturn(conflict);
    assertThat(client.placeInitialPlayer(fixture)).isEqualTo(conflict);
    assertThat(client.readInitialPlayerLocation(fixture)).isEqualTo(conflict);
    for (var invalid :
        List.of(
            conflict.toBuilder().clearFixturePolicySeal().build(),
            conflict.toBuilder()
                .setFixturePolicySeal(seal.toBuilder().setOperationUuid(ASSIGNMENT_UUID))
                .build(),
            conflict.toBuilder().setSchemaVersion(1).build(),
            conflict.toBuilder().setStartLocation(placement.getStartLocation()).build())) {
      when(stub.placeInitialPlayer(fixture)).thenReturn(invalid);
      when(stub.readInitialPlayerLocation(fixture)).thenReturn(invalid);
      assertThatThrownBy(() -> client.placeInitialPlayer(fixture))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> client.readInitialPlayerLocation(fixture))
          .isInstanceOf(IllegalStateException.class);
    }

    var changedSeal =
        placement.toBuilder()
            .setFixturePolicySeal(seal.toBuilder().setOperationUuid(ASSIGNMENT_UUID))
            .build();
    when(stub.placeInitialPlayer(fixture)).thenReturn(changedSeal);
    assertThatThrownBy(() -> client.placeInitialPlayer(fixture))
        .isInstanceOf(IllegalStateException.class);
    for (var invalid :
        List.of(
            region.toBuilder().setLifecycle(authoredEnvelope.getLifecycle()).build(),
            region.toBuilder().clearFixtureLifecycleEvidence().build(),
            region.toBuilder().setSchemaVersion(1).build(),
            region.toBuilder().setPlacementResult(changedSeal).build())) {
      when(stub.readInitialPlayerLocationRegion(fixture)).thenReturn(invalid);
      assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(fixture))
          .isInstanceOf(IllegalStateException.class);
    }
    var mixed =
        fixture.toBuilder()
            .setExpectedTarget(target.toBuilder().setPublishedReleaseBundleRef("published/test/v1"))
            .build();
    assertThatThrownBy(() -> client.placeInitialPlayer(mixed))
        .isInstanceOf(IllegalArgumentException.class);
    verify(stub, never()).placeInitialPlayer(mixed);
  }

  @Test
  void returnsOnlyCheckedAppliedAndConflictResponsesForBothMethods() throws Exception {
    var request = request();
    var stub = mockStub();
    var applied = appliedResponse(request);
    when(stub.placeInitialPlayer(request)).thenReturn(applied);
    when(stub.readInitialPlayerLocation(request)).thenReturn(applied);
    var region = regionResponse(request);
    when(stub.readInitialPlayerLocationRegion(request)).thenReturn(region);
    var client = clientWithStub(stub);

    assertThat(client.placeInitialPlayer(request)).isEqualTo(applied);
    assertThat(client.readInitialPlayerLocation(request)).isEqualTo(applied);
    assertThat(client.readInitialPlayerLocationRegion(request)).isEqualTo(region);
    verify(stub).withDeadlineAfter(20L, TimeUnit.SECONDS);
    verify(stub, times(2)).withDeadline(any());
    verify(stub).withMaxInboundMessageSize(8 * 1024);
    verify(stub).withMaxOutboundMessageSize(16 * 1024);

    var conflict = conflictResponse(request);
    when(stub.placeInitialPlayer(request)).thenReturn(conflict);
    assertThat(client.placeInitialPlayer(request)).isEqualTo(conflict);
  }

  @Test
  void rejectsRegionResultWithChangedPlacementTargetOrLifecycleFence() throws Exception {
    var request = request();
    var stub = mockStub();
    var client = clientWithStub(stub);

    when(stub.readInitialPlayerLocationRegion(request))
        .thenReturn(
            regionResponse(request).toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder().setRealmSlug("other-realm"))
                .build());
    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("echo of the selected target");

    when(stub.readInitialPlayerLocationRegion(request))
        .thenReturn(
            regionResponse(request).toBuilder()
                .setLifecycle(
                    regionResponse(request).getLifecycle().toBuilder().setLifecycleEpoch(13L))
                .build());
    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("incomplete or stale");
  }

  // A longer caller deadline (60 s) cannot extend the RPC past the client's 20-second cap, and a
  // shorter one (5 s) is kept exactly. 0 means no caller deadline.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(longs = {0L, 60L, 5L})
  void regionReadAppliesTheEffectiveDeadlineOnTheActualCall(long callerDeadlineSeconds)
      throws Exception {
    var request = request();
    var region = regionResponse(request);
    var channel = mock(ManagedChannel.class);
    @SuppressWarnings("unchecked")
    ClientCall<CanonicalInitialPlayerLocationRequest, CanonicalInitialPlayerLocationRegionResponse>
        call = mock(ClientCall.class);
    var ssl = mock(javax.net.ssl.SSLSession.class);
    var certificate = mock(X509Certificate.class);
    when(ssl.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[] {certificate});
    when(certificate.getSubjectAlternativeNames())
        .thenReturn(List.of(List.of(6, EXPECTED_WORLD_PEER)));
    when(call.getAttributes())
        .thenReturn(
            Attributes.newBuilder().set(io.grpc.Grpc.TRANSPORT_ATTR_SSL_SESSION, ssl).build());
    doAnswer(
            invocation -> {
              ClientCall.Listener<CanonicalInitialPlayerLocationRegionResponse> listener =
                  invocation.getArgument(0);
              listener.onMessage(region);
              listener.onClose(Status.OK, new Metadata());
              return null;
            })
        .when(call)
        .start(any(), any());
    var method =
        CanonicalInitialPlayerLocationServiceGrpc.getReadInitialPlayerLocationRegionMethod();
    when(channel.newCall(org.mockito.ArgumentMatchers.eq(method), any())).thenReturn(call);
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean())).thenReturn(channel);
    var client = newClient();
    client.init();

    Deadline callerDeadline =
        callerDeadlineSeconds == 0L
            ? null
            : Deadline.after(callerDeadlineSeconds, TimeUnit.SECONDS);
    Deadline earliest = Deadline.after(20L, TimeUnit.SECONDS);
    assertThat(client.readInitialPlayerLocationRegion(request, callerDeadline)).isEqualTo(region);
    Deadline latest = Deadline.after(20L, TimeUnit.SECONDS);

    var optionsCaptor = org.mockito.ArgumentCaptor.forClass(CallOptions.class);
    verify(channel).newCall(org.mockito.ArgumentMatchers.eq(method), optionsCaptor.capture());
    var actual = optionsCaptor.getValue().getDeadline();
    assertThat(actual).isNotNull();
    if (callerDeadlineSeconds > 0L && callerDeadlineSeconds < 20L) {
      assertThat(actual.compareTo(callerDeadline)).isZero();
      return;
    }
    assertThat(actual.compareTo(earliest)).isGreaterThanOrEqualTo(0);
    assertThat(actual.compareTo(latest)).isLessThanOrEqualTo(0);
  }

  @Test
  void currentLocationRetainsSelectedChannelAcrossReloadBeforeRpc() throws Exception {
    var original = mock(ManagedChannel.class);
    var replacement = mock(ManagedChannel.class);
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean()))
        .thenReturn(original, replacement);
    var request = request();
    var response =
        net.firedevops.firemud.worldmanagement.v1.CanonicalCurrentPlacedPlayerLocationResponse
            .newBuilder()
            .setSchemaVersion(1)
            .setPlacementOperationUuid(request.getPlacementOperationUuid())
            .setCharacterUuid(request.getCharacterUuid())
            .setLifecycleEpoch(request.getActiveLifecycleEpoch())
            .setLocationVersion(1L)
            .setRoomInstance(
                net.firedevops.firemud.shared.v1.RoomInstanceRef.newBuilder()
                    .setTenantId(request.getExpectedTarget().getCanonicalTenantUuid())
                    .setGameInstanceId(request.getExpectedTarget().getGameInstanceId())
                    .setRoomInstanceId("R-9183"))
            .setOperationalRegionUuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
            .build();
    var selected = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var stub = mockStub();
    when(stub.withDeadlineAfter(20L, TimeUnit.SECONDS))
        .thenAnswer(invocation -> {
          selected.countDown();
          assertThat(resume.await(5L, TimeUnit.SECONDS)).isTrue();
          return stub;
        });
    when(stub.readCurrentPlacedPlayerLocation(request)).thenReturn(response);
    var client = clientWithStub(stub);
    try (var executor = Executors.newSingleThreadExecutor()) {
      var pending = executor.submit(() -> client.readCurrentPlacedPlayerLocation(request));
      try {
        assertThat(selected.await(5L, TimeUnit.SECONDS)).isTrue();
        ReflectionTestUtils.invokeMethod(client, "reloadChannel");
        verify(original, never()).shutdown();
      } finally {
        resume.countDown();
      }
      assertThat(pending.get(5L, TimeUnit.SECONDS)).isEqualTo(response);
    }
    verify(original).shutdown();
    verify(replacement, never()).shutdown();
    verify(stub).withMaxInboundMessageSize(8 * 1024);
    verify(stub).withMaxOutboundMessageSize(16 * 1024);
    verify(stub).readCurrentPlacedPlayerLocation(request);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "true, 5", "true, 60", "true, -1",
    "false, 5", "false, 60", "false, -1"
  })
  void placementAndReadApplyTheEffectiveDeadlineOnTheActualCall(
      boolean place, long callerDeadlineSeconds) throws Exception {
    var request = request();
    var applied = appliedResponse(request);
    var channel = mock(ManagedChannel.class);
    @SuppressWarnings("unchecked")
    ClientCall<CanonicalInitialPlayerLocationRequest, CanonicalInitialPlayerLocationResponse> call =
        mock(ClientCall.class);
    var ssl = mock(javax.net.ssl.SSLSession.class);
    var certificate = mock(X509Certificate.class);
    when(ssl.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[] {certificate});
    when(certificate.getSubjectAlternativeNames())
        .thenReturn(List.of(List.of(6, EXPECTED_WORLD_PEER)));
    when(call.getAttributes())
        .thenReturn(
            Attributes.newBuilder().set(io.grpc.Grpc.TRANSPORT_ATTR_SSL_SESSION, ssl).build());
    doAnswer(
            invocation -> {
              ClientCall.Listener<CanonicalInitialPlayerLocationResponse> listener =
                  invocation.getArgument(0);
              listener.onMessage(applied);
              listener.onClose(Status.OK, new Metadata());
              return null;
            })
        .when(call)
        .start(any(), any());
    var method =
        place
            ? CanonicalInitialPlayerLocationServiceGrpc.getPlaceInitialPlayerMethod()
            : CanonicalInitialPlayerLocationServiceGrpc.getReadInitialPlayerLocationMethod();
    when(channel.newCall(org.mockito.ArgumentMatchers.eq(method), any())).thenReturn(call);
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean())).thenReturn(channel);
    var client = newClient();
    client.init();

    Deadline callerDeadline = Deadline.after(callerDeadlineSeconds, TimeUnit.SECONDS);
    if (callerDeadlineSeconds < 0L) {
      assertThatThrownBy(
              () -> {
                if (place) {
                  client.placeInitialPlayer(request, callerDeadline);
                } else {
                  client.readInitialPlayerLocation(request, callerDeadline);
                }
              })
          .isInstanceOfSatisfying(
              StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      verify(channel, never()).newCall(any(), any());
      return;
    }
    Deadline earliest = Deadline.after(20L, TimeUnit.SECONDS);
    var result =
        place
            ? client.placeInitialPlayer(request, callerDeadline)
            : client.readInitialPlayerLocation(request, callerDeadline);
    Deadline latest = Deadline.after(20L, TimeUnit.SECONDS);
    assertThat(result).isEqualTo(applied);

    var optionsCaptor = org.mockito.ArgumentCaptor.forClass(CallOptions.class);
    verify(channel).newCall(org.mockito.ArgumentMatchers.eq(method), optionsCaptor.capture());
    var actual = optionsCaptor.getValue().getDeadline();
    assertThat(actual).isNotNull();
    if (callerDeadlineSeconds < 20L) {
      assertThat(actual.compareTo(callerDeadline)).isZero();
    } else {
      assertThat(actual.compareTo(earliest)).isGreaterThanOrEqualTo(0);
      assertThat(actual.compareTo(latest)).isLessThanOrEqualTo(0);
    }
  }

  @Test
  void deadlineBoundPlacementAndItsReadDoNotWaitForStalledTlsReload() throws Exception {
    var request = request();
    var applied = appliedResponse(request);
    var stub = mockStub();
    when(stub.placeInitialPlayer(request)).thenReturn(applied);
    when(stub.readInitialPlayerLocation(request)).thenReturn(applied);
    var client = clientWithStub(stub);

    try (var executor = Executors.newSingleThreadExecutor()) {
      synchronized (client) {
        var placed =
            executor.submit(
                () -> client.placeInitialPlayer(request, Deadline.after(5L, TimeUnit.SECONDS)));
        assertThat(placed.get(5L, TimeUnit.SECONDS)).isEqualTo(applied);
        var read =
            executor.submit(() ->
                client.readInitialPlayerLocation(request, Deadline.after(5L, TimeUnit.SECONDS)));
        assertThat(read.get(5L, TimeUnit.SECONDS)).isEqualTo(applied);
      }
    }
  }

  @Test
  void deadlineBoundRegionReadDoesNotWaitForStalledTlsReload() throws Exception {
    var request = request();
    var stub = mockStub();
    var region = regionResponse(request);
    var deadlineApplied = new CountDownLatch(1);
    var deadlineStub = mockStub();
    when(stub.withDeadline(any(Deadline.class)))
        .thenAnswer(invocation -> {
          deadlineApplied.countDown();
          return deadlineStub;
        });
    when(deadlineStub.readInitialPlayerLocationRegion(request)).thenReturn(region);
    var client = clientWithStub(stub);
    Deadline callerDeadline = Deadline.after(100L, TimeUnit.MILLISECONDS);

    try (var executor = Executors.newSingleThreadExecutor()) {
      // TLS reload owns this monitor while it builds and publishes a replacement channel.
      synchronized (client) {
        var result =
            executor.submit(() -> client.readInitialPlayerLocationRegion(request, callerDeadline));

        assertThat(deadlineApplied.await(1L, TimeUnit.SECONDS)).isTrue();
        assertThat(result.get(1L, TimeUnit.SECONDS)).isEqualTo(region);
      }
    }
    verify(stub).withDeadline(callerDeadline);
    verify(deadlineStub).readInitialPlayerLocationRegion(request);
  }

  @Test
  void rejectsRegionResultAttributedToAnotherWorkloadNamespace() throws Exception {
    var request = request();
    var stub = mockStub();
    when(stub.readInitialPlayerLocationRegion(request))
        .thenReturn(regionResponse(request, "other-workload-namespace"));
    var client = clientWithStub(stub);

    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("canonical placement target");
  }

  @Test
  void rejectsLifecycleReadRequestNotBoundToThePlacementOperation() throws Exception {
    var request = request();
    var stub = mockStub();
    when(stub.readInitialPlayerLocationRegion(request))
        .thenReturn(
            regionResponse(
                request,
                NAMESPACE,
                java.util.UUID.fromString("99999999-9999-4999-8999-999999999999")));
    var client = clientWithStub(stub);

    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("canonical placement target");
  }

  @Test
  void rejectsRegionResultWithSubstitutedActorRoomKeyOrMalformedPlacementDigest() throws Exception {
    var request = request();
    var stub = mockStub();
    var client = clientWithStub(stub);

    when(stub.readInitialPlayerLocationRegion(request))
        .thenReturn(
            regionResponse(request).toBuilder()
                .setPlacementResult(
                    appliedResponse(request).toBuilder()
                        .setCharacterUuid("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"))
                .build());
    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("operation, scope, or assignment");

    when(stub.readInitialPlayerLocationRegion(request))
        .thenReturn(
            regionResponse(request).toBuilder()
                .setPlacementResult(
                    appliedResponse(request).toBuilder().setResultDigest("bad-digest"))
                .build());
    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("result_digest is not prefixed");

    when(stub.readInitialPlayerLocationRegion(request))
        .thenReturn(
            regionResponse(request).toBuilder()
                .setPlacementResult(
                    appliedResponse(request).toBuilder().setRequestDigest("bad-digest"))
                .build());
    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("request_digest is not prefixed");
  }

  @Test
  void acceptsTheRegionOfTheRoomThatThePlayerHasMovedTo() throws Exception {
    var request = request();
    var stub = mockStub();
    var client = clientWithStub(stub);
    var moved = regionResponse(request).toBuilder().setObservedRuntimeRoomKey(9183L).build();
    when(stub.readInitialPlayerLocationRegion(request)).thenReturn(moved);

    assertThat(client.readInitialPlayerLocationRegion(request)).isEqualTo(moved);
  }

  @Test
  void rejectsOpenMalformedOrUnsupportedRequestsBeforeEveryRpc() throws Exception {
    var request = request();
    var stub = mockStub();
    var client = clientWithStub(stub);
    var unknown =
        UnknownFieldSet.newBuilder()
            .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1L).build())
            .build();
    var malformed =
        List.of(
            request.toBuilder().setSchemaVersion(2).build(),
            request.toBuilder().setUnknownFields(unknown).build(),
            request.toBuilder().clearExpectedTarget().build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder().setUnknownFields(unknown))
                .build(),
            request.toBuilder().setPlacementOperationUuid("not-a-uuid").build(),
            request.toBuilder()
                .setCanonicalAccountUuid("00000000-0000-0000-0000-000000000000")
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder()
                        .setGameInstanceId("opaque-instance:preserved"))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder()
                        .setGameInstanceId("00000000-0000-0000-0000-000000000000"))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder()
                        .setGameInstanceId("AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder()
                        .setPublishedReleaseBundleRef("r".repeat(1025)))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder()
                        .setPublishedReleaseBundleRef("r".repeat(1024)))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder()
                        .setPublishedReleaseBundleRef("r".repeat(129)))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder()
                        .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder().setPlayableStateScopeValue(99))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder().setCanonicalVersionUuid("bad"))
                .build(),
            request.toBuilder()
                .setExpectedTarget(request.getExpectedTarget().toBuilder().setCatalogRevision(0L))
                .build(),
            request.toBuilder()
                .setExpectedTarget(
                    request.getExpectedTarget().toBuilder().setFrozenPolicyDigest("A".repeat(64)))
                .build(),
            request.toBuilder().setAssignmentIntentDigest("A".repeat(64)).build(),
            request.toBuilder().setInitialAdmissionRequestId(" ").build(),
            request.toBuilder()
                .setInitialAdmissionRequestDigest("sha256:" + REQUEST_DIGEST)
                .build(),
            request.toBuilder().setTerminalProofDigest(REQUEST_DIGEST).build(),
            request.toBuilder().setActiveLifecycleEpoch(0L).build(),
            request.toBuilder().setCommittedPointerVersion(0L).build(),
            request.toBuilder().setCommittedPointerVersion(2L).build(),
            request.toBuilder().setAuditEventId(0L).build());

    for (var candidate : malformed) {
      assertThatThrownBy(() -> client.placeInitialPlayer(candidate))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> client.readInitialPlayerLocation(candidate))
          .isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(candidate))
          .isInstanceOf(IllegalArgumentException.class);
    }
    verify(stub, never()).placeInitialPlayer(any());
    verify(stub, never()).readInitialPlayerLocation(any());
    verify(stub, never()).readInitialPlayerLocationRegion(any());
  }

  @Test
  void acceptsCanonicalInstanceUuidAndReleaseReferencesAt128Characters() throws Exception {
    var stub = mockStub();
    var client = clientWithStub(stub);
    var candidate =
        request().toBuilder()
            .setExpectedTarget(
                request().getExpectedTarget().toBuilder()
                    .setPublishedReleaseBundleRef("r".repeat(128)))
            .build();
    when(stub.placeInitialPlayer(candidate)).thenReturn(appliedResponse(candidate));

    assertThat(client.placeInitialPlayer(candidate)).isEqualTo(appliedResponse(candidate));
    verify(stub).placeInitialPlayer(candidate);
  }

  @Test
  void rejectsMismatchedIdentityScopeAssignmentAndMalformedResponses() throws Exception {
    var request = request();
    var stub = mockStub();
    var client = clientWithStub(stub);
    var unknown =
        UnknownFieldSet.newBuilder()
            .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1L).build())
            .build();
    var applied = appliedResponse(request);
    var malformed =
        List.of(
            applied.toBuilder().setSchemaVersion(2).build(),
            applied.toBuilder().setUnknownFields(unknown).build(),
            applied.toBuilder().setPlacementOperationUuid(ASSIGNMENT_UUID).build(),
            applied.toBuilder().setCanonicalAccountUuid(ASSIGNMENT_UUID).build(),
            applied.toBuilder().setCharacterUuid(ASSIGNMENT_UUID).build(),
            applied.toBuilder().setAssignmentUuid(CHARACTER_UUID).build(),
            applied.toBuilder().setAssignmentIntentDigest("f".repeat(64)).build(),
            applied.toBuilder().setRequestDigest("d".repeat(64)).build(),
            applied.toBuilder().setResultDigest("SHA256:" + "e".repeat(64)).build(),
            applied.toBuilder().clearStartLocation().build(),
            applied.toBuilder().setConflictCode("CONFLICT").build(),
            applied.toBuilder()
                .setStartLocation(applied.getStartLocation().toBuilder().setUnknownFields(unknown))
                .build(),
            applied.toBuilder()
                .setStartLocation(
                    applied.getStartLocation().toBuilder()
                        .setCanonicalTenantUuid("88888888-8888-4888-8888-888888888888"))
                .build(),
            applied.toBuilder()
                .setStartLocation(
                    applied.getStartLocation().toBuilder().setCanonicalVersionUuid("bad"))
                .build(),
            applied.toBuilder()
                .setStartLocation(applied.getStartLocation().toBuilder().setRoomTemplateUuid("bad"))
                .build(),
            applied.toBuilder().setPrivateRuntimeRoomKey("0").build(),
            applied.toBuilder().setPrivateRuntimeRoomKey("01").build(),
            applied.toBuilder().setPrivateRuntimeRoomKey("9223372036854775808").build(),
            conflictResponse(request).toBuilder().clearConflictCode().build(),
            conflictResponse(request).toBuilder()
                .setStartLocation(applied.getStartLocation())
                .build(),
            conflictResponse(request).toBuilder().setPrivateRuntimeRoomKey("7").build(),
            applied.toBuilder().setOutcomeValue(99).build());

    for (var response : malformed) {
      when(stub.placeInitialPlayer(request)).thenReturn(response);
      assertThatThrownBy(() -> client.placeInitialPlayer(request))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("World initial player location response is invalid");
    }

    var notFound = new StatusRuntimeException(Status.NOT_FOUND.withDescription("not retained"));
    when(stub.readInitialPlayerLocation(request)).thenThrow(notFound);
    assertThatThrownBy(() -> client.readInitialPlayerLocation(request)).isSameAs(notFound);
    var unavailable = new StatusRuntimeException(Status.UNAVAILABLE.withDescription("offline"));
    when(stub.placeInitialPlayer(request)).thenThrow(unavailable);
    assertThatThrownBy(() -> client.placeInitialPlayer(request)).isSameAs(unavailable);
  }

  @Test
  void refusesAmbientSqlDuringInitializationAndEveryRpcAndRejectsUseAfterClose() throws Exception {
    var request = request();
    var initClient = newClient();
    TransactionSynchronizationManager.initSynchronization();
    try {
      assertThatThrownBy(initClient::init).isInstanceOf(IllegalStateException.class);
    } finally {
      TransactionSynchronizationManager.clear();
    }
    verify(channels, never()).buildChannel(anyString(), anyInt(), any(), anyBoolean());

    var stub = mockStub();
    when(stub.placeInitialPlayer(request)).thenReturn(appliedResponse(request));
    when(stub.readInitialPlayerLocation(request)).thenReturn(appliedResponse(request));
    var client = clientWithStub(stub);
    for (boolean synchronizationOnly : List.of(true, false)) {
      if (synchronizationOnly) {
        TransactionSynchronizationManager.initSynchronization();
      } else {
        TransactionSynchronizationManager.setActualTransactionActive(true);
      }
      try {
        assertThatThrownBy(() -> client.placeInitialPlayer(request))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client.readInitialPlayerLocation(request))
            .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
            .isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.clear();
      }
    }
    verify(stub, never()).placeInitialPlayer(any());
    verify(stub, never()).readInitialPlayerLocation(any());
    verify(stub, never()).readInitialPlayerLocationRegion(any());

    client.close();
    assertThatThrownBy(() -> client.placeInitialPlayer(request))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> client.readInitialPlayerLocation(request))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> client.readInitialPlayerLocationRegion(request))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void actualStubPinsWorldPeerAndCarriesCompressionDeadlineAndClientIdentity() throws Exception {
    var request = request();
    var channel = mock(ManagedChannel.class);
    @SuppressWarnings("unchecked")
    ClientCall<CanonicalInitialPlayerLocationRequest, CanonicalInitialPlayerLocationResponse> call =
        mock(ClientCall.class);
    var ssl = mock(javax.net.ssl.SSLSession.class);
    var certificate = mock(X509Certificate.class);
    when(ssl.getPeerCertificates()).thenReturn(new java.security.cert.Certificate[] {certificate});
    when(certificate.getSubjectAlternativeNames())
        .thenReturn(List.of(List.of(6, "spiffe://firemud/ns/foreign/sa/world-management-service")));
    when(call.getAttributes())
        .thenReturn(
            Attributes.newBuilder().set(io.grpc.Grpc.TRANSPORT_ATTR_SSL_SESSION, ssl).build());
    doAnswer(
            invocation -> {
              ClientCall.Listener<CanonicalInitialPlayerLocationResponse> listener =
                  invocation.getArgument(0);
              listener.onMessage(appliedResponse(request));
              listener.onClose(Status.OK, new Metadata());
              return null;
            })
        .when(call)
        .start(any(), any());
    when(channel
            .<CanonicalInitialPlayerLocationRequest, CanonicalInitialPlayerLocationResponse>newCall(
                any(), any()))
        .thenReturn(call);
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean())).thenReturn(channel);
    var client = newClient();
    client.init();

    Deadline earliest = Deadline.after(20L, TimeUnit.SECONDS);
    assertThatThrownBy(() -> client.placeInitialPlayer(request))
        .isInstanceOfSatisfying(
            StatusRuntimeException.class,
            failure ->
                assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED));
    Deadline latest = Deadline.after(20L, TimeUnit.SECONDS);

    var optionsCaptor = org.mockito.ArgumentCaptor.forClass(CallOptions.class);
    verify(channel).newCall(any(), optionsCaptor.capture());
    var options = optionsCaptor.getValue();
    assertThat(options.getCompressor()).isEqualTo("gzip");
    assertThat(options.getDeadline()).isNotNull();
    assertThat(options.getDeadline().compareTo(earliest)).isGreaterThanOrEqualTo(0);
    assertThat(options.getDeadline().compareTo(latest)).isLessThanOrEqualTo(0);
    assertThat(options.getCredentials()).isInstanceOf(GrpcServerPeerIdentityCallCredentials.class);
    Field peerField = options.getCredentials().getClass().getDeclaredField("expectedPeerUri");
    peerField.setAccessible(true);
    assertThat(peerField.get(options.getCredentials())).isEqualTo(EXPECTED_WORLD_PEER);
    client.close();
    verify(channel).shutdown();
  }

  @Test
  void constructorRejectsPlaintextMissingTlsAndInvalidNamespace() {
    var plaintext = tls.copy();
    plaintext.setPlaintext(true);
    assertThatThrownBy(() ->
            new CanonicalInitialPlayerLocationClient(
                new ServiceEndpointsProperties(), plaintext, channels, NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class);

    var classpath = tls.copy();
    classpath.setCertChain("classpath:client.crt");
    assertThatThrownBy(() ->
            new CanonicalInitialPlayerLocationClient(
                new ServiceEndpointsProperties(), classpath, channels, NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class);

    var missing = tls.copy();
    missing.setCaCert(directory.resolve("missing-ca.crt").toString());
    assertThatThrownBy(() ->
            new CanonicalInitialPlayerLocationClient(
                new ServiceEndpointsProperties(), missing, channels, NAMESPACE))
        .isInstanceOf(IllegalArgumentException.class);

    assertThatThrownBy(() ->
            new CanonicalInitialPlayerLocationClient(
                new ServiceEndpointsProperties(), tls, channels, "bad/namespace"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private CanonicalInitialPlayerLocationClient clientWithStub(
      CanonicalInitialPlayerLocationServiceGrpc.CanonicalInitialPlayerLocationServiceBlockingStub
          stub)
      throws Exception {
    var client = newClient();
    client.init();
    ReflectionTestUtils.setField(client, "stub", stub);
    return client;
  }

  private CanonicalInitialPlayerLocationClient newClient() {
    var client =
        new CanonicalInitialPlayerLocationClient(
            new ServiceEndpointsProperties(), tls, channels, NAMESPACE);
    clients.add(client);
    return client;
  }

  private static CanonicalInitialPlayerLocationServiceGrpc
          .CanonicalInitialPlayerLocationServiceBlockingStub
      mockStub() {
    var stub =
        mock(
            CanonicalInitialPlayerLocationServiceGrpc
                .CanonicalInitialPlayerLocationServiceBlockingStub.class);
    when(stub.withDeadlineAfter(20L, TimeUnit.SECONDS)).thenReturn(stub);
    when(stub.withDeadline(any(Deadline.class))).thenReturn(stub);
    when(stub.withMaxInboundMessageSize(8 * 1024)).thenReturn(stub);
    when(stub.withMaxOutboundMessageSize(16 * 1024)).thenReturn(stub);
    return stub;
  }

  private static CanonicalInitialPlayerLocationRequest request() {
    return CanonicalInitialPlayerLocationRequest.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(OPERATION_UUID)
        .setExpectedTarget(
            PreseededActorAssignmentExpectedTarget.newBuilder()
                .setCanonicalTenantUuid("55555555-5555-4555-8555-555555555555")
                .setRealmUuid("66666666-6666-4666-8666-666666666666")
                .setWorldSlug("outer-reach")
                .setRealmSlug("green-march")
                .setGameInstanceId("99999999-9999-4999-8999-999999999999")
                .setCatalogRevision(7L)
                .setCanonicalVersionUuid("77777777-7777-4777-8777-777777777777")
                .setFrozenPolicyDigest("8".repeat(64))
                .setPlayableStateNamespaceUuid("88888888-8888-4888-8888-888888888888")
                .setPublishedReleaseBundleRef("release:bounded/v1")
                .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED))
        .setCanonicalAccountUuid(ACCOUNT_UUID)
        .setCharacterUuid(CHARACTER_UUID)
        .setAssignmentUuid(ASSIGNMENT_UUID)
        .setAssignmentIntentDigest(INTENT_DIGEST)
        .setInitialAdmissionHoldUuid("99999999-9999-4999-8999-999999999999")
        .setInitialAdmissionHoldFence("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        .setInitialAdmissionRequestId("initial-admission-attempt-7")
        .setInitialAdmissionRequestDigest(REQUEST_DIGEST)
        .setActiveLifecycleEpoch(12L)
        .setTerminalProofDigest(TERMINAL_PROOF_DIGEST)
        .setCommittedPointerVersion(1L)
        .setAuditEventId(101L)
        .build();
  }

  private static CanonicalInitialPlayerLocationResponse appliedResponse(
      CanonicalInitialPlayerLocationRequest request) {
    return CanonicalInitialPlayerLocationResponse.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(request.getPlacementOperationUuid())
        .setRequestDigest(WORLD_REQUEST_DIGEST)
        .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
        .setCharacterUuid(request.getCharacterUuid())
        .setAssignmentUuid(request.getAssignmentUuid())
        .setAssignmentIntentDigest(request.getAssignmentIntentDigest())
        .setResultDigest(WORLD_RESULT_DIGEST)
        .setOutcome(
            CanonicalInitialPlayerLocationOutcome.CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_APPLIED)
        .setStartLocation(
            net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRoom
                .newBuilder()
                .setCanonicalTenantUuid(request.getExpectedTarget().getCanonicalTenantUuid())
                .setCanonicalVersionUuid(request.getExpectedTarget().getCanonicalVersionUuid())
                .setRoomTemplateUuid("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"))
        .setPrivateRuntimeRoomKey("9182")
        .build();
  }

  private static CanonicalInitialPlayerLocationResponse conflictResponse(
      CanonicalInitialPlayerLocationRequest request) {
    return CanonicalInitialPlayerLocationResponse.newBuilder()
        .setSchemaVersion(1)
        .setPlacementOperationUuid(request.getPlacementOperationUuid())
        .setRequestDigest(WORLD_REQUEST_DIGEST)
        .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
        .setCharacterUuid(request.getCharacterUuid())
        .setAssignmentUuid(request.getAssignmentUuid())
        .setAssignmentIntentDigest(request.getAssignmentIntentDigest())
        .setResultDigest(WORLD_RESULT_DIGEST)
        .setOutcome(
            CanonicalInitialPlayerLocationOutcome
                .CANONICAL_INITIAL_PLAYER_LOCATION_OUTCOME_CONFLICT)
        .setConflictCode("CHARACTER_ALREADY_PLACED")
        .build();
  }

  private static CanonicalInitialPlayerLocationRegionResponse regionResponse(
      CanonicalInitialPlayerLocationRequest request) {
    return regionResponse(
        request,
        NAMESPACE,
        WorldCanonicalInstanceLifecycleEvidence.initialLocationReadRequestId(
            java.util.UUID.fromString(request.getPlacementOperationUuid())));
  }

  private static CanonicalInitialPlayerLocationRegionResponse regionResponse(
      CanonicalInitialPlayerLocationRequest request, String lifecycleTargetNamespace) {
    return regionResponse(
        request,
        lifecycleTargetNamespace,
        WorldCanonicalInstanceLifecycleEvidence.initialLocationReadRequestId(
            java.util.UUID.fromString(request.getPlacementOperationUuid())));
  }

  private static CanonicalInitialPlayerLocationRegionResponse regionResponse(
      CanonicalInitialPlayerLocationRequest request,
      String lifecycleTargetNamespace,
      java.util.UUID lifecycleReadRequestId) {
    var target = request.getExpectedTarget();
    var lifecycleRequest =
        new WorldCanonicalInstanceLifecycleEvidence.Request(
            WorldCanonicalInstanceLifecycleEvidence.Request.SCHEMA_VERSION,
            lifecycleReadRequestId,
            lifecycleTargetNamespace,
            java.util.UUID.fromString(target.getCanonicalTenantUuid()),
            target.getWorldSlug(),
            java.util.UUID.fromString(target.getGameInstanceId()),
            java.util.UUID.fromString(target.getPlayableStateNamespaceUuid()),
            "SHARED",
            true,
            "control-plane-request-12",
            java.util.UUID.fromString(target.getCanonicalVersionUuid()),
            "sha256:" + "1".repeat(64),
            "sha256:" + "2".repeat(64),
            "sha256:" + "3".repeat(64));
    var lifecycle =
        CanonicalInitialPlayerLocationLifecycleConsequence.newBuilder()
            .setCanonicalRequestBytes(
                com.google.protobuf.ByteString.copyFrom(lifecycleRequest.canonicalBytes()))
            .setLifecycleStatus("ACTIVE")
            .setLifecycleEpoch(request.getActiveLifecycleEpoch())
            .setRowVersion(4L)
            .setCaptureUuid("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
            .setGraphSha256("4".repeat(64))
            .setPreparationInputDigest("sha256:" + "5".repeat(64))
            .build();
    return CanonicalInitialPlayerLocationRegionResponse.newBuilder()
        .setSchemaVersion(1)
        .setPlacementResult(appliedResponse(request))
        .setExpectedTarget(target)
        .setCanonicalRegionInstanceUuid("cccccccc-cccc-4ccc-8ccc-cccccccccccc")
        .setOperationalRegionUuid("dddddddd-dddd-4ddd-8ddd-dddddddddddd")
        .setPrivateWorldInstanceKey(6L)
        .setObservedRuntimeRoomKey(9182L)
        .setLifecycle(lifecycle)
        .build();
  }
}
