package net.firedevops.firemud.gamesession.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.UnknownFieldSet;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.entitymanagement.v1.CanonicalGameplayRosterActorKind;
import net.firedevops.firemud.entitymanagement.v1.CanonicalPreseededActorAssignmentServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.PlayableStateScope;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentCorePayload;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentExpectedTarget;
import net.firedevops.firemud.entitymanagement.v1.PreseededActorAssignmentFixturePolicySeal;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadPreseededActorRuntimeReferenceResponse;
import net.firedevops.firemud.gamesession.OperationDeadline;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Controlled response validation only; no mTLS, persistence or production authority claim. */
class CanonicalPreseededActorRuntimeReferenceClientTest {
  private static final String NAMESPACE = "game-session-test";
  private static final String CHARACTER_UUID = "22222222-2222-4222-8222-222222222222";
  private static final String INTENT_DIGEST = "a".repeat(64);
  @TempDir Path directory;

  @Test
  void privateReferenceConstructionAndActualRpcHaveFiniteDeadlineAndBounds() throws Exception {
    for (var constructor :
        CanonicalPreseededActorRuntimeReferenceClient.RuntimeActorReference.class
            .getDeclaredConstructors()) {
      assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue();
    }
    var stub = stub();
    when(stub.readPreseededActorRuntimeReference(request()))
        .thenReturn(assignedResponse(request()));
    try (var client = client(stub)) {
      Deadline deadlineIfCreatedBeforeCall = Deadline.after(20, TimeUnit.SECONDS);
      var ref = client.read(request());
      Deadline deadlineIfCreatedAfterCall = Deadline.after(20, TimeUnit.SECONDS);
      assertThat(ref.runtimeEntityId().value()).isEqualTo(7301);
      assertThat(ref.characterUuid().toString()).isEqualTo(CHARACTER_UUID);
      assertThat(ref.workloadNamespace()).isEqualTo(NAMESPACE);
      assertThat(ref.playableStateNamespaceId().toString())
          .isEqualTo(request().getExpectedTarget().getPlayableStateNamespaceUuid());
      var deadline = org.mockito.ArgumentCaptor.forClass(Deadline.class);
      verify(stub).withDeadline(deadline.capture());
      assertThat(deadline.getValue().isBefore(deadlineIfCreatedBeforeCall)).isFalse();
      assertThat(deadlineIfCreatedAfterCall.isBefore(deadline.getValue())).isFalse();
      verify(stub).withMaxInboundMessageSize(8192);
      verify(stub).withMaxOutboundMessageSize(8192);
      verify(stub).readPreseededActorRuntimeReference(request());
      verify(stub, never()).readPreseededActorAssignmentReceipt(any());
    }
  }

  @Test
  void suppliedDeadlineBoundsReadAndExpiredDeadlineRefusesBeforeNetwork() throws Exception {
    var channel = mock(ManagedChannel.class);
    var wireRequest = request();
    var method = stubSuccessfulUnaryCall(channel, wireRequest);
    try (var client =
        client(CanonicalPreseededActorAssignmentServiceGrpc.newBlockingStub(channel))) {
      assertThatThrownBy(() -> client.read(wireRequest, Deadline.after(0, TimeUnit.NANOSECONDS)))
          .isInstanceOfSatisfying(
              io.grpc.StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      verify(channel, never()).newCall(any(), any());
      Deadline callerDeadline = Deadline.after(5, TimeUnit.SECONDS);
      assertThat(client.read(wireRequest, callerDeadline).runtimeEntityId().value())
          .isEqualTo(7301);
      var options = org.mockito.ArgumentCaptor.forClass(CallOptions.class);
      verify(channel).newCall(org.mockito.ArgumentMatchers.eq(method), options.capture());
      assertThat(options.getValue().getDeadline()).isEqualTo(callerDeadline);
    }
  }

  @Test
  void serviceDeadlineCapsLongerNativeCallerDeadline() throws Exception {
    var channel = mock(ManagedChannel.class);
    var wireRequest = request();
    var method = stubSuccessfulUnaryCall(channel, wireRequest);
    Deadline callerDeadline = Deadline.after(30, TimeUnit.SECONDS);
    try (var client =
        client(CanonicalPreseededActorAssignmentServiceGrpc.newBlockingStub(channel))) {
      Deadline deadlineIfCreatedBeforeCall = Deadline.after(20, TimeUnit.SECONDS);
      assertThat(client.read(wireRequest, callerDeadline).runtimeEntityId().value())
          .isEqualTo(7301);
      Deadline deadlineIfCreatedAfterCall = Deadline.after(20, TimeUnit.SECONDS);
      var options = org.mockito.ArgumentCaptor.forClass(CallOptions.class);
      verify(channel).newCall(org.mockito.ArgumentMatchers.eq(method), options.capture());
      var selected = java.util.Objects.requireNonNull(options.getValue().getDeadline());
      assertThat(selected.isBefore(deadlineIfCreatedBeforeCall)).isFalse();
      assertThat(deadlineIfCreatedAfterCall.isBefore(selected)).isFalse();
    }
  }

  @Test
  void exactResponseIsRefusedWhenTheSelectedRpcDeadlineExpires() throws Exception {
    var request = request();
    var elapsed = new AtomicLong();
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return elapsed.get();
          }
        };
    var original = Deadline.after(60, TimeUnit.SECONDS, ticker);
    var effective = Deadline.after(20, TimeUnit.SECONDS, ticker);
    var stub = stub();
    when(stub.readPreseededActorRuntimeReference(request))
        .thenAnswer(ignored -> {
          elapsed.set(TimeUnit.SECONDS.toNanos(20));
          return assignedResponse(request);
        });
    try (var client = client(stub);
        var cap = mockStatic(OperationDeadline.class)) {
      cap.when(() -> OperationDeadline.capGrpcDeadline(original, 20, TimeUnit.SECONDS))
          .thenReturn(effective);
      assertThatThrownBy(() -> client.read(request, original))
          .isInstanceOfSatisfying(
              io.grpc.StatusRuntimeException.class,
              failure ->
                  assertThat(failure.getStatus().getCode())
                      .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      assertThat(original.isExpired()).isFalse();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void customCallerTickerBoundsTransportAndIsCheckedAfterAnExactReply(boolean expireAfterReply)
      throws Exception {
    var channel = mock(ManagedChannel.class);
    var wireRequest = request();
    var elapsed = new AtomicLong();
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return elapsed.get();
          }
        };
    var budgetMillis = 500L;
    var method =
        stubSuccessfulUnaryCall(
            channel,
            wireRequest,
            () -> {
              if (expireAfterReply) elapsed.set(TimeUnit.MILLISECONDS.toNanos(budgetMillis + 1));
            });
    var callerDeadline = Deadline.after(budgetMillis, TimeUnit.MILLISECONDS, ticker);
    try (var client =
        client(CanonicalPreseededActorAssignmentServiceGrpc.newBlockingStub(channel))) {
      if (expireAfterReply) {
        assertThatThrownBy(() -> client.read(wireRequest, callerDeadline))
            .isInstanceOfSatisfying(
                io.grpc.StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode())
                        .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      } else {
        assertThat(client.read(wireRequest, callerDeadline).runtimeEntityId().value())
            .isEqualTo(7301);
      }
      var options = org.mockito.ArgumentCaptor.forClass(CallOptions.class);
      verify(channel).newCall(org.mockito.ArgumentMatchers.eq(method), options.capture());
      var selected = options.getValue().getDeadline();
      assertThat(Deadline.after(budgetMillis, TimeUnit.MILLISECONDS).isBefore(selected)).isFalse();
    }
  }

  @Test
  void syntheticAmbientDeadlineIsRefusedBeforeCallButSystemAmbientDeadlineIsRetained()
      throws Exception {
    var channel = mock(ManagedChannel.class);
    var request = request();
    var method = stubSuccessfulUnaryCall(channel, request);
    var ticker =
        new Deadline.Ticker() {
          @Override
          public long nanoTime() {
            return 0;
          }
        };
    try (var client =
            client(CanonicalPreseededActorAssignmentServiceGrpc.newBlockingStub(channel));
        var scheduler = Executors.newSingleThreadScheduledExecutor()) {
      try (var caller =
          Context.current().withDeadline(Deadline.after(5, TimeUnit.SECONDS, ticker), scheduler)) {
        assertThatThrownBy(() -> caller.call(() -> client.read(request)))
            .isInstanceOfSatisfying(
                io.grpc.StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode())
                        .isEqualTo(Status.Code.DEADLINE_EXCEEDED));
      }
      verify(channel, never()).newCall(any(), any());
      try (var caller = Context.current().withDeadlineAfter(5, TimeUnit.SECONDS, scheduler)) {
        assertThat(caller.call(() -> client.read(request)).runtimeEntityId().value())
            .isEqualTo(7301);
        var options = org.mockito.ArgumentCaptor.forClass(CallOptions.class);
        verify(channel).newCall(org.mockito.ArgumentMatchers.eq(method), options.capture());
        assertThat(options.getValue().getDeadline()).isSameAs(caller.getDeadline());
      }
    }
  }

  private static io.grpc.MethodDescriptor<
          ReadPreseededActorRuntimeReferenceRequest, ReadPreseededActorRuntimeReferenceResponse>
      stubSuccessfulUnaryCall(
          ManagedChannel channel, ReadPreseededActorRuntimeReferenceRequest wireRequest) {
    return stubSuccessfulUnaryCall(channel, wireRequest, () -> {});
  }

  private static io.grpc.MethodDescriptor<
          ReadPreseededActorRuntimeReferenceRequest, ReadPreseededActorRuntimeReferenceResponse>
      stubSuccessfulUnaryCall(
          ManagedChannel channel,
          ReadPreseededActorRuntimeReferenceRequest wireRequest,
          Runnable afterSuccessfulClose) {
    var response = assignedResponse(wireRequest);
    var method =
        CanonicalPreseededActorAssignmentServiceGrpc.getReadPreseededActorRuntimeReferenceMethod();
    when(channel.newCall(org.mockito.ArgumentMatchers.eq(method), any(CallOptions.class)))
        .thenAnswer(ignored ->
            new ClientCall<
                ReadPreseededActorRuntimeReferenceRequest,
                ReadPreseededActorRuntimeReferenceResponse>() {
              private Listener<ReadPreseededActorRuntimeReferenceResponse> listener;

              @Override
              public void start(
                  Listener<ReadPreseededActorRuntimeReferenceResponse> listener, Metadata headers) {
                this.listener = listener;
              }

              @Override
              public void request(int messages) {}

              @Override
              public void cancel(String message, Throwable cause) {}

              @Override
              public void halfClose() {
                listener.onMessage(response);
                listener.onClose(Status.OK, new Metadata());
                afterSuccessfulClose.run();
              }

              @Override
              public void sendMessage(ReadPreseededActorRuntimeReferenceRequest message) {
                assertThat(message).isEqualTo(wireRequest);
              }
            });
    return method;
  }

  @Test
  void rejectsChangedTupleDigestGenerationOpenCoreAndUnboundedResponses() throws Exception {
    var base = assignedResponse(request());
    var unknown =
        UnknownFieldSet.newBuilder()
            .addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build())
            .build();
    var malformed =
        List.of(
            base.toBuilder().setSchemaVersion(2).build(),
            base.toBuilder().setUnknownFields(unknown).build(),
            base.toBuilder().setAssignmentUuid("99999999-9999-4999-8999-999999999999").build(),
            base.toBuilder()
                .setCanonicalAccountUuid("99999999-9999-4999-8999-999999999999")
                .build(),
            base.toBuilder().setCharacterUuid("99999999-9999-4999-8999-999999999999").build(),
            base.toBuilder().setIntentDigest("d".repeat(64)).build(),
            base.toBuilder()
                .setExpectedTarget(
                    base.getExpectedTarget().toBuilder().setGameInstanceId("replacement-instance"))
                .build(),
            base.toBuilder()
                .setExpectedTarget(
                    base.getExpectedTarget().toBuilder()
                        .setPlayableStateNamespaceUuid("99999999-9999-4999-8999-999999999999"))
                .build(),
            base.toBuilder()
                .setExpectedTarget(base.getExpectedTarget().toBuilder().setUnknownFields(unknown))
                .build(),
            base.toBuilder().setRuntimeEntityId(0).build(),
            base.toBuilder().setRuntimeEntityId(-1).build(),
            base.toBuilder().setProjectionGeneration(0).build(),
            base.toBuilder().setProjectionFence(0).build(),
            base.toBuilder().setPublishedOwnerProofDigest("sha256:" + "b".repeat(64)).build(),
            base.toBuilder()
                .setFixtureGameSessionOwnerProofDigest("sha256:" + "c".repeat(64))
                .build(),
            base.toBuilder().clearCorePayload().build(),
            base.toBuilder()
                .setCorePayload(base.getCorePayload().toBuilder().setUnknownFields(unknown))
                .build(),
            base.toBuilder()
                .setCorePayload(base.getCorePayload().toBuilder().setActorKindValue(999))
                .build(),
            base.toBuilder()
                .setCorePayload(base.getCorePayload().toBuilder().setDisplayName("x".repeat(9000)))
                .build());
    var stub = stub();
    try (var client = client(stub)) {
      for (var response : malformed) {
        when(stub.readPreseededActorRuntimeReference(request())).thenReturn(response);
        assertThatThrownBy(() -> client.read(request())).isInstanceOf(IllegalStateException.class);
      }
    }
  }

  @Test
  void sealedFixtureTargetUsesSchemaTwoAndOnlyItsFixtureProof() throws Exception {
    var published = request();
    var sealed =
        published.toBuilder()
            .setSchemaVersion(2)
            .setExpectedTarget(
                published.getExpectedTarget().toBuilder()
                    .clearPublishedReleaseBundleRef()
                    .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_SHARED)
                    .setFixturePolicySeal(
                        PreseededActorAssignmentFixturePolicySeal.newBuilder()
                            .setOperationUuid("88888888-8888-4888-8888-888888888888")
                            .setEvidenceDigest("sha256:" + "b".repeat(64))))
            .build();
    var exact =
        assignedResponse(sealed).toBuilder()
            .setSchemaVersion(2)
            .clearPublishedOwnerProofDigest()
            .setFixtureGameSessionOwnerProofDigest("sha256:" + "c".repeat(64))
            .build();
    var world =
        CanonicalInitialPlayerLocationRequest.newBuilder()
            .setSchemaVersion(3)
            .setAssignmentUuid(sealed.getAssignmentUuid())
            .setAssignmentIntentDigest(sealed.getIntentDigest())
            .setCanonicalAccountUuid(sealed.getCanonicalAccountUuid())
            .setCharacterUuid(sealed.getCharacterUuid())
            .setExpectedTarget(sealed.getExpectedTarget())
            .build();
    var stub = stub();
    try (var client = client(stub)) {
      when(stub.readPreseededActorRuntimeReference(sealed)).thenReturn(exact);
      var reference = client.read(sealed);
      assertThat(reference.matchesWorldRequest(world)).isTrue();
      assertThat(reference.matchesWorldRequest(world.toBuilder().setSchemaVersion(1).build()))
          .isFalse();
      for (var malformed :
          List.of(
              exact.toBuilder().setSchemaVersion(1).build(),
              exact.toBuilder().setPublishedOwnerProofDigest("c".repeat(64)).build(),
              exact.toBuilder().clearFixtureGameSessionOwnerProofDigest().build(),
              exact.toBuilder().setFixtureGameSessionOwnerProofDigest("c".repeat(64)).build())) {
        when(stub.readPreseededActorRuntimeReference(sealed)).thenReturn(malformed);
        assertThatThrownBy(() -> client.read(sealed)).isInstanceOf(IllegalStateException.class);
      }
      for (var target :
          List.of(
              sealed.getExpectedTarget().toBuilder().setPublishedReleaseBundleRef("release"),
              sealed.getExpectedTarget().toBuilder()
                  .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED),
              sealed.getExpectedTarget().toBuilder().setFrozenPolicyDigest("d".repeat(64)))) {
        assertThatThrownBy(() -> client.read(sealed.toBuilder().setExpectedTarget(target).build()))
            .isInstanceOf(IllegalArgumentException.class);
      }
      assertThatThrownBy(() -> client.read(sealed.toBuilder().setSchemaVersion(1).build()))
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void rejectsInvalidSelectorsAndAmbientSqlBeforeActualRead() throws Exception {
    var stub = stub();
    try (var client = client(stub)) {
      for (var invalid :
          List.of(
              request().toBuilder().setSchemaVersion(2).build(),
              request().toBuilder().clearExpectedTarget().build(),
              request().toBuilder()
                  .setCharacterUuid("00000000-0000-0000-0000-000000000000")
                  .build(),
              request().toBuilder().setIntentDigest("no").build(),
              request().toBuilder()
                  .setExpectedTarget(
                      request().getExpectedTarget().toBuilder().setGameInstanceId("x".repeat(9000)))
                  .build())) {
        assertThatThrownBy(() -> client.read(invalid)).isInstanceOf(IllegalArgumentException.class);
      }
      TransactionSynchronizationManager.setActualTransactionActive(true);
      try {
        assertThatThrownBy(() -> client.read(request())).isInstanceOf(IllegalStateException.class);
      } finally {
        TransactionSynchronizationManager.clear();
      }
      verify(stub, never()).readPreseededActorRuntimeReference(any());
    }
  }

  private CanonicalPreseededActorRuntimeReferenceClient client(
      CanonicalPreseededActorAssignmentServiceGrpc
              .CanonicalPreseededActorAssignmentServiceBlockingStub
          stub)
      throws Exception {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain(Files.writeString(directory.resolve("client.crt"), "test-cert").toString());
    tls.setPrivateKey(Files.writeString(directory.resolve("client.key"), "test-key").toString());
    tls.setCaCert(Files.writeString(directory.resolve("ca.crt"), "test-ca").toString());
    var channels = mock(GrpcChannelFactory.class);
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean()))
        .thenReturn(mock(ManagedChannel.class));
    var client =
        new CanonicalPreseededActorRuntimeReferenceClient(
            new ServiceEndpointsProperties(), tls, channels, NAMESPACE);
    client.init();
    ReflectionTestUtils.setField(client, "stub", stub);
    return client;
  }

  private static CanonicalPreseededActorAssignmentServiceGrpc
          .CanonicalPreseededActorAssignmentServiceBlockingStub
      stub() {
    var stub =
        mock(
            CanonicalPreseededActorAssignmentServiceGrpc
                .CanonicalPreseededActorAssignmentServiceBlockingStub.class);
    when(stub.withDeadline(any(Deadline.class))).thenReturn(stub);
    when(stub.withMaxInboundMessageSize(8192)).thenReturn(stub);
    when(stub.withMaxOutboundMessageSize(8192)).thenReturn(stub);
    return stub;
  }

  private static ReadPreseededActorRuntimeReferenceRequest request() {
    return ReadPreseededActorRuntimeReferenceRequest.newBuilder()
        .setSchemaVersion(1)
        .setAssignmentUuid("11111111-1111-4111-8111-111111111111")
        .setCanonicalAccountUuid("33333333-3333-4333-8333-333333333333")
        .setExpectedTarget(
            PreseededActorAssignmentExpectedTarget.newBuilder()
                .setCanonicalTenantUuid("44444444-4444-4444-8444-444444444444")
                .setRealmUuid("55555555-5555-4555-8555-555555555555")
                .setWorldSlug("outer-reach")
                .setRealmSlug("green-march")
                .setGameInstanceId("opaque-instance:preserved")
                .setCatalogRevision(7L)
                .setCanonicalVersionUuid("66666666-6666-4666-8666-666666666666")
                .setFrozenPolicyDigest("b".repeat(64))
                .setPlayableStateNamespaceUuid("77777777-7777-4777-8777-777777777777")
                .setPublishedReleaseBundleRef("release:bounded/v1")
                .setPlayableStateScope(PlayableStateScope.PLAYABLE_STATE_SCOPE_ISOLATED))
        .setCharacterUuid(CHARACTER_UUID)
        .setIntentDigest(INTENT_DIGEST)
        .build();
  }

  private static ReadPreseededActorRuntimeReferenceResponse assignedResponse(
      ReadPreseededActorRuntimeReferenceRequest request) {
    return ReadPreseededActorRuntimeReferenceResponse.newBuilder()
        .setSchemaVersion(1)
        .setAssignmentUuid(request.getAssignmentUuid())
        .setCanonicalAccountUuid(request.getCanonicalAccountUuid())
        .setCharacterUuid(request.getCharacterUuid())
        .setIntentDigest(request.getIntentDigest())
        .setExpectedTarget(request.getExpectedTarget())
        .setPublishedOwnerProofDigest("c".repeat(64))
        .setRuntimeEntityId(7301L)
        .setProjectionGeneration(1)
        .setProjectionFence(1)
        .setCorePayload(
            PreseededActorAssignmentCorePayload.newBuilder()
                .setActorKind(CanonicalGameplayRosterActorKind.CANONICAL_ROSTER_ACTOR_KIND_PLAYER)
                .setDisplayName("Pilot One"))
        .build();
  }
}
