package net.firedevops.firemud.gamelogic.client;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.worldmanagement.v1.OrdinaryLookWorldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.OrdinaryLookWorldServiceGrpc.OrdinaryLookWorldServiceBlockingStub;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomResponse;

/** Reads the admitted player's current room from World's private first-walk listener. */
public final class OrdinaryLookWorldClient
    extends AbstractReloadingBlockingGrpcClient<OrdinaryLookWorldServiceBlockingStub> {
  private static final String PEER = "spiffe://firemud/ns/playable-dev/sa/world-management-service";
  private static final String UNAVAILABLE = "Ordinary LOOK World read is unavailable";
  private static final int MAX_REQUEST_BYTES = 32 * 1024;
  private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

  public OrdinaryLookWorldClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "Ordinary LOOK World read"),
        channels,
        OrdinaryLookWorldClient.class);
  }

  public void init() throws IOException {
    initOnce("Ordinary LOOK World client is closed", UNAVAILABLE);
  }

  /** One read of at most two seconds within the caller's own deadline. No retry. */
  public ReadOrdinaryLookRoomResponse read(ReadOrdinaryLookRoomRequest request, Deadline deadline) {
    requireNoAmbientSql("Ordinary LOOK requires no ambient transaction");
    return withPublishedInitializedStub(
        UNAVAILABLE,
        stub ->
            stub.withDeadline(Deadline.after(2, TimeUnit.SECONDS).minimum(deadline))
                .readOrdinaryLookRoom(request));
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getWorldManagementService();
  }

  @Override
  protected String defaultTarget() {
    throw new IllegalStateException("Ordinary LOOK requires the private World listener address");
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  @Override
  protected OrdinaryLookWorldServiceBlockingStub buildStub(ManagedChannel channel) {
    return OrdinaryLookWorldServiceGrpc.newBlockingStub(channel)
        .withMaxOutboundMessageSize(MAX_REQUEST_BYTES)
        .withMaxInboundMessageSize(MAX_RESPONSE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER));
  }
}
