package net.firedevops.firemud.gamesession.region;

import io.grpc.Deadline;
import io.grpc.ManagedChannel;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLException;
import net.firedevops.firemud.common.command.MovePlanChecks;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchRequest;
import net.firedevops.firemud.entitymanagement.v1.ApplyItemBatchResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceGrpc;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionRequest;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceSettleRegionResponse;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchRequest;
import net.firedevops.firemud.worldmanagement.v1.ApplyMoveBatchResponse;
import net.firedevops.firemud.worldmanagement.v1.RegionMovesServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionRequest;
import net.firedevops.firemud.worldmanagement.v1.SettleRegionResponse;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Only the scheduler retries. A settle never waits for a stream on the busy Apply channel. */
final class RegionGrpcCalls implements RegionCalls, AutoCloseable {
  private final List<ManagedChannel> channels = new ArrayList<>();
  private final RegionPlanningServiceGrpc.RegionPlanningServiceBlockingStub logic;
  private final RegionMovesServiceGrpc.RegionMovesServiceBlockingStub world;
  private final RegionMovesServiceGrpc.RegionMovesServiceBlockingStub recovery;

  private final RegionItemsServiceGrpc.RegionItemsServiceBlockingStub entity;
  private final RegionItemsServiceGrpc.RegionItemsServiceBlockingStub itemRecovery;

  RegionGrpcCalls(
      ServiceEndpointsProperties endpoints,
      CommonGrpcClientProperties tls,
      GrpcChannelFactory factory,
      String namespace)
      throws SSLException {
    if (tls.isPlaintext()) throw new IllegalArgumentException("Regional RPCs require mTLS");
    String prefix = "spiffe://firemud/ns/" + namespace + "/sa/";
    try {
      RegionPlanningServiceGrpc.getPlanMovesMethod();
      RegionMovesServiceGrpc.getApplyMoveBatchMethod();
      var peer = prefix + "game-logic-service";
      logic =
          RegionPlanningServiceGrpc.newBlockingStub(
                  open(factory, tls, endpoints.getGameLogicService()))
              .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
              .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer));
      entity = items(open(factory, tls, endpoints.getEntityManagementService()), prefix);
      itemRecovery = items(open(factory, tls, endpoints.getEntityManagementService()), prefix);
      world = moves(open(factory, tls, endpoints.getWorldManagementService()), prefix);
      recovery = moves(open(factory, tls, endpoints.getWorldManagementService()), prefix);
      MovePlanChecks.prepareCodecs(RegionBatch::prepareMemberJson);
    } catch (SSLException | RuntimeException failure) {
      close();
      throw failure;
    }
  }

  private ManagedChannel open(
      GrpcChannelFactory factory, CommonGrpcClientProperties tls, String target)
      throws SSLException {
    var channel = factory.buildNonRetryingChannel(target, 6565, tls, false);
    channels.add(channel);
    channel.getState(true); // Start mTLS without sending a synthetic turn.
    return channel;
  }

  private static RegionMovesServiceGrpc.RegionMovesServiceBlockingStub moves(
      ManagedChannel channel, String prefix) {
    var peer = prefix + "world-management-service";
    return RegionMovesServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer));
  }

  private static RegionItemsServiceGrpc.RegionItemsServiceBlockingStub items(
      ManagedChannel channel, String prefix) {
    var peer = prefix + "entity-management-service";
    return RegionItemsServiceGrpc.newBlockingStub(channel)
        .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer));
  }

  @Override
  public ApplyItemBatchResponse applyItems(
      ApplyItemBatchRequest request, Deadline deadline, boolean recovering) {
    check();
    return (recovering ? itemRecovery : entity).withDeadline(deadline).applyItemBatch(request);
  }

  @Override
  public RegionItemsServiceSettleRegionResponse settleItems(
      RegionItemsServiceSettleRegionRequest request, Deadline deadline) {
    check();
    return itemRecovery.withDeadline(deadline).settleRegion(request);
  }

  private static void check() {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException("Regional RPC inside transaction");
    }
  }

  @Override
  public PlanMovesResponse plan(PlanMovesRequest request, Deadline deadline) {
    check();
    return logic.withDeadline(deadline).planMoves(request);
  }

  @Override
  public ApplyMoveBatchResponse apply(
      ApplyMoveBatchRequest request, Deadline deadline, boolean recovering) {
    check();
    return (recovering ? recovery : world).withDeadline(deadline).applyMoveBatch(request);
  }

  @Override
  public SettleRegionResponse settle(SettleRegionRequest request, Deadline deadline) {
    check();
    return recovery.withDeadline(deadline).settleRegion(request);
  }

  @Override
  public void close() {
    channels.forEach(ManagedChannel::shutdownNow);
  }
}
