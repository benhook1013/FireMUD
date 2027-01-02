package net.firedevops.firemud.gamesession.client;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.HealthValue;
import net.firedevops.firemud.entitymanagement.v1.ReadRegionHealthRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionHealthServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.RegionHealthServiceGrpc.RegionHealthServiceBlockingStub;
import net.firedevops.firemud.gamesession.v1.RegionOwner;
import net.firedevops.firemud.shared.v1.PlayerExecutionContext;

/** Reads health from the private Entity listener for the current admitted region owner. */
public final class RegionHealthClient
    extends AbstractReloadingBlockingGrpcClient<RegionHealthServiceBlockingStub> {
  private static final String PEER =
      "spiffe://firemud/ns/playable-dev/sa/entity-management-service";
  private static final String UNAVAILABLE = "Regional health is unavailable";
  private final Semaphore readers = new Semaphore(64);

  public RegionHealthClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "Regional health"),
        channels,
        RegionHealthClient.class);
  }

  public void init() throws IOException {
    initOnce("Regional health client is closed", UNAVAILABLE);
  }

  public HealthValue read(
      PlayerExecutionContext player, Supplier<RegionOwner> owner, Deadline deadline) {
    if (!readers.tryAcquire()) throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
    try {
      return read(
          ReadRegionHealthRequest.newBuilder().setOwner(owner.get()).setPlayer(player).build(),
          deadline);
    } finally {
      readers.release();
    }
  }

  private HealthValue read(ReadRegionHealthRequest request, Deadline deadline) {
    requireNoAmbientSql("Regional health requires no ambient transaction");
    var response =
        withPublishedInitializedStub(
            UNAVAILABLE, stub -> stub.withDeadline(deadline).readRegionHealth(request));
    var actor = response.getActor();
    var player = request.getPlayer();
    var value = response.getValue();
    if (!response.getUnknownFields().asMap().isEmpty()
        || !actor.getUnknownFields().asMap().isEmpty()
        || !value.getUnknownFields().asMap().isEmpty()
        || !response.getOwner().equals(request.getOwner())
        || !actor.getNamespaceId().equals(player.getPlayableStateNamespaceId())
        || !actor.getActorId().equals(player.getCharacterId())
        || value.getMaximum() <= 0
        || value.getCurrent() < 0
        || value.getCurrent() > value.getMaximum()
        || value.getRevision() < 0) {
      throw Status.FAILED_PRECONDITION.asRuntimeException();
    }
    return value;
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getEntityManagementService();
  }

  @Override
  protected String defaultTarget() {
    throw new IllegalStateException("Regional health requires the private Entity address");
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  @Override
  protected RegionHealthServiceBlockingStub buildStub(ManagedChannel channel) {
    return RegionHealthServiceGrpc.newBlockingStub(channel)
        .withMaxOutboundMessageSize(32 * 1024)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(PEER))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(PEER));
  }
}
