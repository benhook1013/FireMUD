package net.firedevops.firemud.common.world;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.worldmanagement.v1.ReadCurrentFirstWalkIssuerCohortRequest;
import net.firedevops.firemud.worldmanagement.v1.WorldFirstWalkIssuerCohortReadServiceGrpc;

/** Reads the issuer cohort of World's current first-walk registration in {@code playable-dev}. */
public final class GrpcFirstWalkIssuerCohortSourceClient
    extends AbstractReloadingBlockingGrpcClient<
        WorldFirstWalkIssuerCohortReadServiceGrpc
            .WorldFirstWalkIssuerCohortReadServiceBlockingStub> {
  private static final String WORLD =
      "spiffe://firemud/ns/playable-dev/sa/world-management-service";
  private static final String UNAVAILABLE = "First-walk issuer cohort source unavailable";

  public GrpcFirstWalkIssuerCohortSourceClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels) {
    super(
        endpoints,
        requireFileBackedMtls(tls, "First-walk issuer cohort source"),
        channels,
        GrpcFirstWalkIssuerCohortSourceClient.class);
  }

  public void init() throws SSLException, IOException {
    initOnce("First-walk issuer cohort source is closed", UNAVAILABLE);
  }

  public FirstWalkIssuerCohortSourceCodec.Result read(
      FirstWalkIssuerCohortSourceCodec.Request request) {
    return read(request, Deadline.after(5, TimeUnit.SECONDS));
  }

  /** Refuses unless exactly {@code request.identity()} is still current. */
  public FirstWalkIssuerCohortSourceCodec.Result read(
      FirstWalkIssuerCohortSourceCodec.Request request, Deadline deadline) {
    return call(FirstWalkIssuerCohortSourceCodec.toRequest(request), deadline);
  }

  /**
   * Asks which registration is current, for launch before any instance exists. The answer's {@code
   * request().identity()} is the registration to pin in every later read.
   */
  public FirstWalkIssuerCohortSourceCodec.Result readCurrent(
      UUID correlationId, Deadline deadline) {
    return call(FirstWalkIssuerCohortSourceCodec.toCurrentRequest(correlationId), deadline);
  }

  private FirstWalkIssuerCohortSourceCodec.Result call(
      ReadCurrentFirstWalkIssuerCohortRequest wire, Deadline deadline) {
    requireNoAmbientSql("First-walk issuer cohort source requires no ambient transaction");
    return FirstWalkIssuerCohortSourceCodec.fromResponse(
        wire,
        withPublishedInitializedStub(
            UNAVAILABLE,
            stub ->
                stub.withDeadline(Deadline.after(5, TimeUnit.SECONDS).minimum(deadline))
                    .readCurrentFirstWalkIssuerCohort(wire)));
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getWorldManagementService();
  }

  /** There is no public fallback: the private World listener must be configured. */
  @Override
  protected String defaultTarget() {
    throw new IllegalStateException(
        "First-walk issuer cohort source requires the private World listener address");
  }

  @Override
  protected WorldFirstWalkIssuerCohortReadServiceGrpc
          .WorldFirstWalkIssuerCohortReadServiceBlockingStub
      buildStub(ManagedChannel channel) {
    return WorldFirstWalkIssuerCohortReadServiceGrpc.newBlockingStub(channel)
        .withMaxInboundMessageSize(FirstWalkIssuerCohortSourceCodec.MAX_RESPONSE_WIRE_BYTES)
        .withMaxOutboundMessageSize(FirstWalkIssuerCohortSourceCodec.MAX_REQUEST_WIRE_BYTES)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(WORLD))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(WORLD));
  }
}
