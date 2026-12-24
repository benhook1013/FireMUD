package net.firedevops.firemud.worldmanagement.client;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.FileBackedGrpcMtlsPolicy;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatchReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatchReadServiceGrpc.CanonicalMovementDispatchReadServiceBlockingStub;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** World asks the current Game Session workload to revalidate its pending move before writing. */
public final class CanonicalMovementDispatchClient
    extends AbstractReloadingBlockingGrpcClient<CanonicalMovementDispatchReadServiceBlockingStub> {
  private final String expectedPeer;

  public CanonicalMovementDispatchClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tlsProperties,
      GrpcChannelFactory channels,
      String namespace) {
    super(
        endpoints,
        FileBackedGrpcMtlsPolicy.require(
            tlsProperties,
            "Canonical movement dispatch",
            "Canonical movement dispatch requires file-backed workload mTLS",
            "Canonical movement dispatch requires workload mTLS"),
        channels,
        CanonicalMovementDispatchClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Expected a canonical workload namespace");
    }
    expectedPeer = "spiffe://firemud/ns/" + namespace + "/sa/game-session-service";
  }

  public void init() throws SSLException, IOException {
    initOnce("Movement dispatch client was closed", "Movement dispatch client has no stub");
  }

  public void requirePendingDispatch(CanonicalMovementDispatch request) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Movement dispatch requires no ambient World transaction");
    }
    var response =
        withPublishedInitializedStub(
            "Game Session movement authority is unavailable",
            stub ->
                stub.withDeadlineAfter(5, TimeUnit.SECONDS)
                    .withMaxOutboundMessageSize(2048)
                    .withMaxInboundMessageSize(1024)
                    .verifyPendingMovementDispatch(request));
    if (!response.getUnknownFields().asMap().isEmpty()) {
      throw new IllegalStateException("Unexpected movement dispatch response");
    }
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getGameSessionService();
  }

  @Override
  protected String defaultTarget() {
    return "game-session-service:6565";
  }

  @Override
  protected CanonicalMovementDispatchReadServiceBlockingStub buildStub(ManagedChannel channel) {
    return CanonicalMovementDispatchReadServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(expectedPeer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(expectedPeer));
  }
}
