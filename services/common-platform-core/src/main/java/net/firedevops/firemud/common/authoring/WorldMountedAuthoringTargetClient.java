package net.firedevops.firemud.common.authoring;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.worldmanagement.v1.WorldMountedAuthoringTargetServiceGrpc;

/** Explicit file-backed mTLS read of the actual fixed ordinary-dev World authoring listener. */
public final class WorldMountedAuthoringTargetClient
    extends AbstractReloadingBlockingGrpcClient<
        WorldMountedAuthoringTargetServiceGrpc.WorldMountedAuthoringTargetServiceBlockingStub> {
  private static final String PEER = "spiffe://firemud/ns/playable-dev/sa/world-management-service";

  public WorldMountedAuthoringTargetClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "World mounted authoring target"),
        channels,
        WorldMountedAuthoringTargetClient.class);
  }

  public void init() throws SSLException, IOException {
    initOnce("World mounted target client closed", "World mounted target client unavailable");
  }

  public void verify(DevInitialDraftCreationReceipt original) {
    requireNoAmbientSql("World mounted target read must be independent");
    var request = DevInitialDraftSourceDeliveryGrpcCodec.mountedRequest(original);
    var response =
        withPublishedInitializedStub(
            "World mounted target client unavailable",
            stub ->
                stub.withDeadlineAfter(5, TimeUnit.SECONDS).verifyMountedAuthoringTarget(request));
    DevInitialDraftSourceDeliveryGrpcCodec.verifyMountedResponse(request, response);
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getWorldManagementService();
  }

  @Override
  protected String defaultTarget() {
    return "world-management-service:6565";
  }

  @Override
  protected WorldMountedAuthoringTargetServiceGrpc.WorldMountedAuthoringTargetServiceBlockingStub
      buildStub(ManagedChannel channel) {
    return WorldMountedAuthoringTargetServiceGrpc.newBlockingStub(channel)
        .withMaxInboundMessageSize(DevInitialDraftSourceDeliveryGrpcCodec.MAX_MOUNT_WIRE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER));
  }
}
