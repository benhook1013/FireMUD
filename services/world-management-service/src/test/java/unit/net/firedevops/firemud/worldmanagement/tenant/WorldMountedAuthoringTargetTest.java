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
import java.util.List;
import java.util.UUID;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetRequest;
import net.firedevops.firemud.worldmanagement.v1.VerifyMountedAuthoringTargetResponse;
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
}
