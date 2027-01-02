package net.firedevops.firemud.gamesession.client;

import io.grpc.ManagedChannel;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.AbstractReloadingBlockingGrpcClient;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.SetUpWorldItemsRequest;

/** Asks Entity to place a new world's things. Repeating the same request changes nothing. */
public final class WorldItemSetupClient
    extends AbstractReloadingBlockingGrpcClient<
        RegionItemsServiceGrpc.RegionItemsServiceBlockingStub> {
  private static final long CALL_DEADLINE_SECONDS = 10;

  private final String peer;

  public WorldItemSetupClient(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory channels,
      String namespace) {
    super(endpoints, requireMtls(tls), channels, WorldItemSetupClient.class);
    if (!GrpcPeerIdentity.isValidNamespace(namespace)) {
      throw new IllegalArgumentException("Game Session workload namespace must be one DNS label");
    }
    peer = "spiffe://firemud/ns/" + namespace + "/sa/entity-management-service";
  }

  public void init() throws SSLException, IOException {
    initReloadingClient();
  }

  public void setUp(SetUpWorldItemsRequest request) {
    var stub = stub();
    if (stub == null) throw new IllegalStateException("Entity item setup client is not started");
    stub.withDeadlineAfter(CALL_DEADLINE_SECONDS, TimeUnit.SECONDS).setUpWorldItems(request);
  }

  @Override
  protected String configuredTarget(ServiceEndpointsProperties endpoints) {
    return endpoints.getEntityManagementService();
  }

  @Override
  protected String defaultTarget() {
    return "entity-management-service:6565";
  }

  @Override
  protected RegionItemsServiceGrpc.RegionItemsServiceBlockingStub buildStub(
      ManagedChannel channel) {
    return RegionItemsServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer));
  }

  private static CommonGrpcClientProperties requireMtls(CommonGrpcClientProperties tls) {
    if (tls == null || tls.isPlaintext()) {
      throw new IllegalArgumentException("Entity item setup requires workload mTLS");
    }
    return tls;
  }
}
