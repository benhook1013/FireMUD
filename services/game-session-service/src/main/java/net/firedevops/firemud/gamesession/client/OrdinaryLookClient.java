package net.firedevops.firemud.gamesession.client;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamelogic.v1.LookResult;
import net.firedevops.firemud.gamelogic.v1.OrdinaryLookServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.OrdinaryLookServiceGrpc.OrdinaryLookServiceBlockingStub;
import net.firedevops.firemud.gamelogic.v1.ResolveOrdinaryLookRequest;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadOrdinaryLookRoomRequest;

/** Asks Game Logic's private first-walk listener what one admitted player sees. */
public class OrdinaryLookClient
    extends AbstractReloadingBlockingGrpcClient<OrdinaryLookServiceBlockingStub> {
  private static final String PEER = "spiffe://firemud/ns/playable-dev/sa/game-logic-service";
  private static final String UNAVAILABLE = "Ordinary LOOK is unavailable";

  public OrdinaryLookClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints, requireFileBackedMtls(tls, "Ordinary LOOK"), channels, OrdinaryLookClient.class);
  }

  public void init() throws IOException {
    initOnce("Ordinary LOOK client is closed", UNAVAILABLE);
  }

  /** One read of at most five seconds within the socket's own deadline. No retry. */
  public LookResult look(
      CanonicalInitialPlayerLocationRequest placement,
      UUID operationalRegion,
      String preferredLocale,
      Deadline socketDeadline) {
    requireNoAmbientSql("Ordinary LOOK requires no ambient transaction");
    var target = placement.getExpectedTarget();
    if (placement.getSchemaVersion() != 1
        || target.hasFixturePolicySeal()
        || placement.hasPlayerCreatedOrigin()) {
      throw new IllegalStateException("Ordinary LOOK requires a published assigned character");
    }
    var request =
        ResolveOrdinaryLookRequest.newBuilder()
            .setRoom(
                ReadOrdinaryLookRoomRequest.newBuilder()
                    .setSchemaVersion(1)
                    .setPlacement(placement)
                    .setOperationalRegionUuid(operationalRegion.toString())
                    .setPreferredLocale(preferredLocale))
            .build();
    var deadline = socketDeadline.minimum(Deadline.after(5, TimeUnit.SECONDS));
    var response =
        withPublishedInitializedStub(
            UNAVAILABLE, stub -> stub.withDeadline(deadline).resolveOrdinaryLook(request));
    var look = response.getLook();
    var room = look.getRoomInstance();
    String marker =
        target.getCanonicalTenantUuid()
            + ":"
            + target.getGameInstanceId()
            + ":"
            + room.getRoomInstanceId();
    if (!response.hasLook()
        || !response.getUnknownFields().asMap().isEmpty()
        || !look.getUnknownFields().asMap().isEmpty()
        || look.hasError()
        || !target.getCanonicalTenantUuid().equals(room.getTenantId())
        || !target.getGameInstanceId().equals(room.getGameInstanceId())
        || !room.getRoomInstanceId().matches("R-[1-9][0-9]{0,18}")
        || !marker.equals(look.getWorldSnapshotId())
        || !marker.equals(look.getEntitySnapshotId())
        || !marker.equals(look.getLookSnapshotId())
        || look.getRoomName().isBlank()) {
      throw new IllegalStateException("Game Logic returned an invalid ordinary LOOK");
    }
    return look;
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getGameLogicService();
  }

  @Override
  protected String defaultTarget() {
    throw new IllegalStateException("Ordinary LOOK requires the private Game Logic address");
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  @Override
  protected OrdinaryLookServiceBlockingStub buildStub(ManagedChannel channel) {
    return OrdinaryLookServiceGrpc.newBlockingStub(channel)
        .withMaxOutboundMessageSize(32 * 1024)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER));
  }
}
