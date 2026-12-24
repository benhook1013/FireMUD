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
import net.firedevops.firemud.entitymanagement.v1.OrdinaryLookEntityServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryLookEntityServiceGrpc.OrdinaryLookEntityServiceBlockingStub;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadOrdinaryLookGroundResponse;

/** Reads Entity's part of an ordinary LOOK from its private first-walk listener. */
public final class OrdinaryLookEntityClient
    extends AbstractReloadingBlockingGrpcClient<OrdinaryLookEntityServiceBlockingStub> {
  private static final String PEER =
      "spiffe://firemud/ns/playable-dev/sa/entity-management-service";
  private static final String UNAVAILABLE = "Ordinary LOOK Entity read is unavailable";
  private static final int MAX_REQUEST_BYTES = 32 * 1024;
  private static final int MAX_RESPONSE_BYTES = 32 * 1024;

  public OrdinaryLookEntityClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "Ordinary LOOK Entity read"),
        channels,
        OrdinaryLookEntityClient.class);
  }

  public void init() throws IOException {
    initOnce("Ordinary LOOK Entity client is closed", UNAVAILABLE);
  }

  /** One read of at most two seconds within the caller's own deadline. No retry. */
  public ReadOrdinaryLookGroundResponse read(
      ReadOrdinaryLookGroundRequest request, Deadline deadline) {
    requireNoAmbientSql("Ordinary LOOK requires no ambient transaction");
    return withPublishedInitializedStub(
        UNAVAILABLE,
        stub ->
            stub.withDeadline(Deadline.after(2, TimeUnit.SECONDS).minimum(deadline))
                .readOrdinaryLookGround(request));
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getEntityManagementService();
  }

  @Override
  protected String defaultTarget() {
    throw new IllegalStateException("Ordinary LOOK requires the private Entity listener address");
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  @Override
  protected OrdinaryLookEntityServiceBlockingStub buildStub(ManagedChannel channel) {
    return OrdinaryLookEntityServiceGrpc.newBlockingStub(channel)
        .withMaxOutboundMessageSize(MAX_REQUEST_BYTES)
        .withMaxInboundMessageSize(MAX_RESPONSE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER));
  }
}
