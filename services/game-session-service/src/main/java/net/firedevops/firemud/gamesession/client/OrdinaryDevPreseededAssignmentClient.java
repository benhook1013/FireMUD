package net.firedevops.firemud.gamesession.client;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.OrdinaryDevPreseededAssignmentWire;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorRequest;
import net.firedevops.firemud.entitymanagement.v1.AssignPreseededActorResponse;
import net.firedevops.firemud.entitymanagement.v1.OrdinaryDevPreseededActorAssignmentServiceGrpc;

/**
 * Asks the pinned {@code playable-dev} Entity to apply one assignment that Account already
 * authorized. One bounded call without a retry; repeating the same request is safe.
 */
public final class OrdinaryDevPreseededAssignmentClient
    extends AbstractReloadingBlockingGrpcClient<
        OrdinaryDevPreseededActorAssignmentServiceGrpc
            .OrdinaryDevPreseededActorAssignmentServiceBlockingStub> {
  private static final String ENTITY =
      "spiffe://firemud/ns/" + DevOperatorAction.NAMESPACE + "/sa/entity-management-service";
  private static final String UNAVAILABLE = "Ordinary Entity assignment is unavailable";

  // Entity makes several bounded owner reads and Account settles before this call returns.
  private static final long CALL_DEADLINE_SECONDS = 45L;

  public OrdinaryDevPreseededAssignmentClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "Ordinary Entity assignment"),
        channels,
        OrdinaryDevPreseededAssignmentClient.class);
  }

  public void init() throws IOException {
    requireNoAmbientSql("Ordinary Entity assignment requires no ambient SQL");
    initOnce("Ordinary Entity assignment client is closed", UNAVAILABLE);
  }

  public AssignPreseededActorResponse assign(AssignPreseededActorRequest request) {
    requireNoAmbientSql("Ordinary Entity assignment requires no ambient SQL");
    OrdinaryDevPreseededAssignmentWire.canonicalIntent(request);
    var response =
        withPublishedInitializedStub(
            UNAVAILABLE,
            stub ->
                stub.withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .assignPreseededActor(request));
    CanonicalPreseededActorAssignmentClient.requireResponse(request, response);
    return response;
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getEntityManagementService();
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  /** There is no public fallback: the private Entity listener must be configured. */
  @Override
  protected String defaultTarget() {
    throw new IllegalStateException(
        "Ordinary Entity assignment requires the private Entity listener address");
  }

  @Override
  protected OrdinaryDevPreseededActorAssignmentServiceGrpc
          .OrdinaryDevPreseededActorAssignmentServiceBlockingStub
      buildStub(ManagedChannel channel) {
    return OrdinaryDevPreseededActorAssignmentServiceGrpc.newBlockingStub(channel)
        .withMaxInboundMessageSize(OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES)
        .withMaxOutboundMessageSize(OrdinaryDevPreseededAssignmentWire.MAX_WIRE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(ENTITY))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(ENTITY));
  }
}
