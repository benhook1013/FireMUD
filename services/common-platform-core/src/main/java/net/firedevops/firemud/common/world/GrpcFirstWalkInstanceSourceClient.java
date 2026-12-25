package net.firedevops.firemud.common.world;

import io.grpc.Deadline;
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
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkInstanceReadServiceGrpc;

/**
 * Reads first-walk currentness of one exact instance from World, pinned to {@code playable-dev}.
 */
public final class GrpcFirstWalkInstanceSourceClient
    extends AbstractReloadingBlockingGrpcClient<
        WorldFirstWalkInstanceReadServiceGrpc.WorldFirstWalkInstanceReadServiceBlockingStub> {
  private static final String WORLD =
      "spiffe://firemud/ns/playable-dev/sa/world-management-service";
  private static final String UNAVAILABLE = "First-walk instance source unavailable";

  public GrpcFirstWalkInstanceSourceClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "First-walk instance source"),
        channels,
        GrpcFirstWalkInstanceSourceClient.class);
  }

  public void init() throws SSLException, IOException {
    initOnce("First-walk instance source is closed", UNAVAILABLE);
  }

  public FirstWalkInstanceSourceCodec.Result read(
      WorldCanonicalInstanceLifecycleEvidence.Request request) {
    return read(request, Deadline.after(5, TimeUnit.SECONDS));
  }

  /** One fresh read, bounded by five seconds and the caller's own deadline. No retry. */
  public FirstWalkInstanceSourceCodec.Result read(
      WorldCanonicalInstanceLifecycleEvidence.Request request, Deadline deadline) {
    requireNoAmbientSql("First-walk instance source requires no ambient transaction");
    var wire = FirstWalkInstanceSourceCodec.toRequest(request);
    return FirstWalkInstanceSourceCodec.fromResponse(
        request,
        withPublishedInitializedStub(
            UNAVAILABLE,
            stub ->
                stub.withDeadline(Deadline.after(5, TimeUnit.SECONDS).minimum(deadline))
                    .readCurrentFirstWalkInstance(wire)));
  }

  @Override
  protected boolean channelRetriesEnabled() {
    return false;
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getWorldManagementService();
  }

  /** There is no public fallback: the private World listener must be configured. */
  @Override
  protected String defaultTarget() {
    throw new IllegalStateException(
        "First-walk instance source requires the private World listener address");
  }

  @Override
  protected WorldFirstWalkInstanceReadServiceGrpc.WorldFirstWalkInstanceReadServiceBlockingStub
      buildStub(ManagedChannel channel) {
    return WorldFirstWalkInstanceReadServiceGrpc.newBlockingStub(channel)
        .withMaxInboundMessageSize(FirstWalkInstanceSourceCodec.MAX_RESPONSE_WIRE_BYTES)
        .withMaxOutboundMessageSize(FirstWalkInstanceSourceCodec.MAX_REQUEST_WIRE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(WORLD))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(WORLD));
  }
}
