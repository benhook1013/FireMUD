package net.firedevops.firemud.worldmanagement.tenant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerMethodDefinition;
import io.grpc.Status;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.tenant.WorldAuthoredSourceIntakeGrpcCodec;
import net.firedevops.firemud.worldmanagement.v1.ReadAuthoredWorldSourceIntakeByIdRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadAuthoredWorldSourceIntakeByIdResponse;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetRequest;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetResponse;
import net.firedevops.firemud.worldmanagement.v1.WorldAuthoredSourceIntakeServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc;
import org.junit.jupiter.api.Test;

class WorldMountedAuthoringTargetTest {
  @Test
  @SuppressWarnings("unchecked")
  void exactPeerAndFullFixedTargetRequiredWithoutOwnerStorage() {
    UUID tenant = UUID.randomUUID(), version = UUID.randomUUID();
    var target = new WorldPlayableDevAuthoringManualFactory.Target(tenant, version, 7L);
    var request =
        VerifyMountedAuthoringTargetRequest.newBuilder()
            .setSchemaVersion(1)
            .setTargetNamespace("playable-dev")
            .setCanonicalTenantId(tenant.toString())
            .setWorldSlug("two-room")
            .setCanonicalVersionId(version.toString())
            .setGameDesignVersionId(7L)
            .setReadRequestId(UUID.randomUUID().toString())
            .build();
    var descriptor = WorldMountedAuthoringTargetServiceGrpc.getVerifyMountedAuthoringTargetMethod();
    var definition =
        (ServerMethodDefinition<
                VerifyMountedAuthoringTargetRequest, VerifyMountedAuthoringTargetResponse>)
            WorldPlayableDevAuthoringRegistration.mountedTarget(target, "two-room")
                .bindService()
                .getMethod(descriptor.getFullMethodName());
    var goodPeer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/game-design-service")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, goodPeer)
        .run(() -> {
          for (var changed :
              List.of(
                  request.toBuilder().setCanonicalVersionId(UUID.randomUUID().toString()).build(),
                  request.toBuilder().setGameDesignVersionId(8L).build(),
                  request.toBuilder().setWorldSlug("other-room").build(),
                  request.toBuilder().setCanonicalTenantId(UUID.randomUUID().toString()).build())) {
            var call =
                (ServerCall<
                        VerifyMountedAuthoringTargetRequest, VerifyMountedAuthoringTargetResponse>)
                    mock(ServerCall.class);
            when(call.getMethodDescriptor()).thenReturn(descriptor);
            var listener = definition.getServerCallHandler().startCall(call, new Metadata());
            listener.onMessage(changed);
            listener.onHalfClose();
            verify(call).close(eq(Status.PERMISSION_DENIED), any(Metadata.class));
            verify(call, never()).sendMessage(any());
          }
          var call =
              (ServerCall<
                      VerifyMountedAuthoringTargetRequest, VerifyMountedAuthoringTargetResponse>)
                  mock(ServerCall.class);
          when(call.getMethodDescriptor()).thenReturn(descriptor);
          var listener = definition.getServerCallHandler().startCall(call, new Metadata());
          listener.onMessage(request);
          listener.onHalfClose();
          verify(call)
              .sendMessage(
                  VerifyMountedAuthoringTargetResponse.newBuilder().setRequest(request).build());
        });
    var wrongPeer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/account-service")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, wrongPeer)
        .run(() -> {
          var call =
              (ServerCall<
                      VerifyMountedAuthoringTargetRequest, VerifyMountedAuthoringTargetResponse>)
                  mock(ServerCall.class);
          when(call.getMethodDescriptor()).thenReturn(descriptor);
          definition.getServerCallHandler().startCall(call, new Metadata());
          verify(call).close(eq(Status.PERMISSION_DENIED), any(Metadata.class));
          verify(call, never()).sendMessage(any());
        });
  }

  @Test
  @SuppressWarnings("unchecked")
  void sourceReadPredicateDistinguishesUnavailableStorageFromTargetMismatch() {
    UUID tenant = UUID.randomUUID(), version = UUID.randomUUID(), intake = UUID.randomUUID();
    var target = new WorldPlayableDevAuthoringManualFactory.Target(tenant, version, 7L);
    var sources = mock(WorldAuthoredSourceIntakeRepository.class);
    var request =
        WorldAuthoredSourceIntakeGrpcCodec.toReadByIdRequest(
            new WorldAuthoredSourceIntakeGrpcCodec.ByIdReadRequest(
                1, "playable-dev", UUID.randomUUID(), intake, tenant));
    var delegate =
        mock(WorldAuthoredSourceIntakeServiceGrpc.WorldAuthoredSourceIntakeServiceImplBase.class);
    // Bind a real generated service definition; the delegated handler must not
    // run when the predicate cannot establish its exact retained target.
    var receiver =
        new WorldAuthoredSourceIntakeServiceGrpc.WorldAuthoredSourceIntakeServiceImplBase() {
          @Override
          public void readAuthoredWorldSourceIntakeById(
              ReadAuthoredWorldSourceIntakeByIdRequest input,
              io.grpc.stub.StreamObserver<ReadAuthoredWorldSourceIntakeByIdResponse> observer) {
            delegate.readAuthoredWorldSourceIntakeById(input, observer);
          }
        };
    var descriptor =
        WorldAuthoredSourceIntakeServiceGrpc.getReadAuthoredWorldSourceIntakeByIdMethod();
    var definition =
        (ServerMethodDefinition<
                ReadAuthoredWorldSourceIntakeByIdRequest,
                ReadAuthoredWorldSourceIntakeByIdResponse>)
            WorldPlayableDevAuthoringManualFactory.scoped(
                    receiver,
                    Set.of("game-design-service"),
                    raw ->
                        raw instanceof ReadAuthoredWorldSourceIntakeByIdRequest r
                            && WorldPlayableDevAuthoringRegistration.matchesSourceReadById(
                                r, target, "two-room", sources))
                .bindService()
                .getMethod(descriptor.getFullMethodName());
    var peer =
        GrpcPeerIdentity.parseUri("spiffe://firemud/ns/playable-dev/sa/game-design-service")
            .orElseThrow();
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> {
          var wrongWorld = mock(WorldAuthoredSourceIntakeReceipt.class);
          when(wrongWorld.canonicalTenantId()).thenReturn(tenant);
          when(wrongWorld.worldSlug()).thenReturn("other-room");
          var wrongTenant = mock(WorldAuthoredSourceIntakeReceipt.class);
          when(wrongTenant.canonicalTenantId()).thenReturn(UUID.randomUUID());
          when(wrongTenant.worldSlug()).thenReturn("two-room");
          var matching = mock(WorldAuthoredSourceIntakeReceipt.class);
          when(matching.canonicalTenantId()).thenReturn(tenant);
          when(matching.worldSlug()).thenReturn("two-room");
          when(sources.read("playable-dev", intake))
              .thenThrow(
                  new org.jooq.exception.DataAccessException(
                      "connection failed", new SQLException("offline", "08006")))
              .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("offline"))
              .thenReturn(
                  Optional.empty(),
                  Optional.of(wrongWorld),
                  Optional.of(wrongTenant),
                  Optional.of(matching));
          for (var expected :
              List.of(
                  Status.UNAVAILABLE,
                  Status.UNAVAILABLE,
                  Status.PERMISSION_DENIED,
                  Status.PERMISSION_DENIED,
                  Status.PERMISSION_DENIED)) {
            var call =
                (ServerCall<
                        ReadAuthoredWorldSourceIntakeByIdRequest,
                        ReadAuthoredWorldSourceIntakeByIdResponse>)
                    mock(ServerCall.class);
            when(call.getMethodDescriptor()).thenReturn(descriptor);
            var listener = definition.getServerCallHandler().startCall(call, new Metadata());
            listener.onMessage(request);
            listener.onHalfClose();
            verify(call).close(eq(expected), any(Metadata.class));
            verify(call, never()).sendMessage(any());
          }
          verify(delegate, never()).readAuthoredWorldSourceIntakeById(any(), any());
          var call =
              (ServerCall<
                      ReadAuthoredWorldSourceIntakeByIdRequest,
                      ReadAuthoredWorldSourceIntakeByIdResponse>)
                  mock(ServerCall.class);
          when(call.getMethodDescriptor()).thenReturn(descriptor);
          var listener = definition.getServerCallHandler().startCall(call, new Metadata());
          listener.onMessage(request);
          listener.onHalfClose();
        });
    verify(delegate).readAuthoredWorldSourceIntakeById(eq(request), any());
  }
}
