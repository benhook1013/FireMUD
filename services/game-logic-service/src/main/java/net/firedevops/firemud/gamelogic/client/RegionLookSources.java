package net.firedevops.firemud.gamelogic.client;

import io.grpc.ManagedChannel;
import io.grpc.stub.AbstractStub;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcReconnects;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.RegionLookServiceGrpc;
import net.firedevops.firemud.gamelogic.service.LookAggregationService;
import net.firedevops.firemud.gamelogic.service.RegionLookResolver;
import net.firedevops.firemud.worldmanagement.v1.RegionMovesServiceGrpc;

/** Dedicated private channels. The resolver owns the only retry and the common deadline. */
public final class RegionLookSources implements AutoCloseable {
  private final List<ManagedChannel> channels = new ArrayList<>(2);
  private final RegionMovesServiceGrpc.RegionMovesServiceFutureStub world;
  private final RegionLookServiceGrpc.RegionLookServiceFutureStub entity;

  public RegionLookSources(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory factory)
      throws SSLException {
    if (tls.isPlaintext()) throw new IllegalArgumentException("Regional LOOK requires mTLS");
    try {
      world =
          pin(
              RegionMovesServiceGrpc.newFutureStub(
                  open(factory, tls, endpoints.getWorldManagementService())),
              "world-management-service");
      entity =
          pin(
              RegionLookServiceGrpc.newFutureStub(
                  open(factory, tls, endpoints.getEntityManagementService())),
              "entity-management-service");
    } catch (RuntimeException | SSLException failure) {
      close();
      throw failure;
    }
  }

  public RegionLookResolver resolver(LookAggregationService projection) {
    return new RegionLookResolver(
        (request, deadline) -> world.withDeadline(deadline).readLookRoom(request),
        (request, deadline) -> entity.withDeadline(deadline).readLookEntities(request),
        projection);
  }

  private ManagedChannel open(
      GrpcChannelFactory factory, CommonGrpcClientProperties tls, String target)
      throws SSLException {
    if (target == null || target.isBlank())
      throw new IllegalArgumentException("Missing private LOOK endpoint");
    var channel = factory.buildNonRetryingChannel(target, 6565, tls, false);
    channels.add(channel);
    return GrpcReconnects.capWait(channel);
  }

  private static <T extends AbstractStub<T>> T pin(T stub, String service) {
    String peer = "spiffe://firemud/ns/" + FirstWalkWorkload.NAMESPACE + "/sa/" + service;
    return stub.withMaxOutboundMessageSize(32 * 1024)
        .withMaxInboundMessageSize(4 * 1024 * 1024)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer));
  }

  @Override
  public void close() {
    channels.forEach(ManagedChannel::shutdownNow);
  }
}
