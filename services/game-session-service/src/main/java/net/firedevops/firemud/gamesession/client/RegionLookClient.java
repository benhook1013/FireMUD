package net.firedevops.firemud.gamesession.client;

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
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc.RegionPlanningServiceBlockingStub;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;

/** Asks Game Logic's private first-walk listener what one admitted player sees. */
public class RegionLookClient
    extends AbstractReloadingBlockingGrpcClient<RegionPlanningServiceBlockingStub> {
  private static final String PEER = "spiffe://firemud/ns/playable-dev/sa/game-logic-service";
  private static final String UNAVAILABLE = "Regional LOOK is unavailable";

  public RegionLookClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(endpoints, requireFileBackedMtls(tls, "Regional LOOK"), channels, RegionLookClient.class);
  }

  public void init() throws IOException {
    initOnce("Regional LOOK client is closed", UNAVAILABLE);
  }

  /** One Game Logic call covering both read attempts and any room correction. */
  public ResolveRegionLookResponse look(ResolveRegionLookRequest request, Deadline socketDeadline) {
    requireNoAmbientSql("Regional LOOK requires no ambient transaction");
    var deadline = socketDeadline.minimum(Deadline.after(2, TimeUnit.SECONDS));
    return withPublishedInitializedStub(
        UNAVAILABLE, stub -> stub.withDeadline(deadline).resolveRegionLook(request));
  }

  public ResolveInventoryResponse inventory(ResolveInventoryRequest request, Deadline deadline) {
    requireNoAmbientSql("Regional inventory requires no ambient transaction");
    return withPublishedInitializedStub(
        UNAVAILABLE, stub -> stub.withDeadline(deadline).resolveInventory(request));
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getGameLogicService();
  }

  @Override
  protected String defaultTarget() {
    throw new IllegalStateException("Regional LOOK requires the private Game Logic address");
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  @Override
  protected RegionPlanningServiceBlockingStub buildStub(ManagedChannel channel) {
    return RegionPlanningServiceGrpc.newBlockingStub(channel)
        .withMaxOutboundMessageSize(32 * 1024)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER));
  }
}
