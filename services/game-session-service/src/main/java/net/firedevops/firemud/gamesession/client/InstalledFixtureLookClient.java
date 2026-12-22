package net.firedevops.firemud.gamesession.client;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleEvidence;
import net.firedevops.firemud.common.world.WorldCanonicalInstanceLifecycleGrpcCodec;
import net.firedevops.firemud.gamelogic.v1.ResolveRunOwnedFixtureLookRequest;
import net.firedevops.firemud.gamelogic.v1.RunOwnedFixtureLookServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.RunOwnedFixtureLookServiceGrpc.RunOwnedFixtureLookServiceBlockingStub;
import net.firedevops.firemud.gamesession.command.text.LookTextRenderer;
import net.firedevops.firemud.gamesession.presentation.PlayerOutput;
import net.firedevops.firemud.shared.v1.RoomInstanceRef;
import net.firedevops.firemud.worldmanagement.v1.CanonicalInitialPlayerLocationRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadRunOwnedFixtureLookRoomRequest;

/** Explicit mTLS LOOK client for the admitted socket in the disposable installed Kind run. */
public final class InstalledFixtureLookClient
    extends AbstractReloadingBlockingGrpcClient<RunOwnedFixtureLookServiceBlockingStub> {
  private static final String NAMESPACE = "dev";
  private static final String PEER_URI = "spiffe://firemud/ns/dev/sa/game-logic-service";
  private static final String UNAVAILABLE = "Installed fixture LOOK client is unavailable";
  private static final long MAX_DEADLINE_SECONDS = 5L;

  private final LookTextRenderer renderer;

  public InstalledFixtureLookClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channelFactory,
      LookTextRenderer renderer) {
    super(
        endpoints,
        requireFileBackedMtls(tlsProperties, "Installed fixture LOOK"),
        channelFactory,
        InstalledFixtureLookClient.class);
    this.renderer = Objects.requireNonNull(renderer, "renderer");
  }

  public void init() throws IOException {
    initOnce("Installed fixture LOOK client is closed", UNAVAILABLE);
  }

  /** Reads and renders the exact admitted placement with the remaining socket deadline. */
  public PlayerOutput look(
      WorldCanonicalInstanceLifecycleEvidence.Request lifecycle,
      CanonicalInitialPlayerLocationRequest actorPlacement,
      String roomInstanceKey,
      String preferredLocale,
      Deadline socketDeadline) {
    requireNoAmbientSql("Installed fixture LOOK requires no ambient owner transaction");
    if (!NAMESPACE.equals(lifecycle.targetNamespace())
        || !roomInstanceKey.matches("R-[1-9][0-9]{0,18}")) {
      throw new IllegalArgumentException("Installed fixture LOOK requires the exact dev room");
    }
    var room =
        RoomInstanceRef.newBuilder()
            .setTenantId(lifecycle.canonicalTenantId().toString())
            .setGameInstanceId(lifecycle.canonicalGameInstanceId().toString())
            .setRoomInstanceId(roomInstanceKey)
            .build();
    var request =
        ResolveRunOwnedFixtureLookRequest.newBuilder()
            .setRoom(
                ReadRunOwnedFixtureLookRoomRequest.newBuilder()
                    .setLifecycle(WorldCanonicalInstanceLifecycleGrpcCodec.toRequest(lifecycle))
                    .setActorPlacement(actorPlacement)
                    .setExpectedRoomInstanceKey(roomInstanceKey)
                    .setPreferredLocale(preferredLocale))
            .build();
    Deadline deadline =
        socketDeadline.minimum(Deadline.after(MAX_DEADLINE_SECONDS, TimeUnit.SECONDS));
    var response =
        withPublishedInitializedStub(
            UNAVAILABLE, stub -> stub.withDeadline(deadline).resolveRunOwnedFixtureLook(request));

    var look = response.getLook();
    String scopeMarker =
        room.getTenantId() + ":" + room.getGameInstanceId() + ":" + room.getRoomInstanceId();
    if (!response.hasLook()
        || !response.getUnknownFields().asMap().isEmpty()
        || !look.getUnknownFields().asMap().isEmpty()
        || look.hasError()
        || !room.equals(look.getRoomInstance())
        || !scopeMarker.equals(look.getWorldSnapshotId())
        || !scopeMarker.equals(look.getEntitySnapshotId())
        || !scopeMarker.equals(look.getLookSnapshotId())
        || look.getEntitiesCount() != 0
        || look.getRoomName().isBlank()) {
      throw new IllegalStateException("Game Logic returned an invalid installed fixture LOOK");
    }
    return renderer.toPlayerOutput(look);
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getGameLogicService();
  }

  @Override
  protected String defaultTarget() {
    return "game-logic-service:6565";
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  @Override
  protected RunOwnedFixtureLookServiceBlockingStub buildStub(ManagedChannel channel) {
    return RunOwnedFixtureLookServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER_URI))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER_URI))
        .withCompression("gzip");
  }
}
