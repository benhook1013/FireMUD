package net.firedevops.firemud.gamelogic.region;

import io.grpc.Channel;
import io.grpc.Deadline;
import io.grpc.Status;
import io.grpc.stub.AbstractStub;
import java.util.Iterator;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadCarriedResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadItemFactsResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionItemsServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesRequest;
import net.firedevops.firemud.worldmanagement.v1.ReadMoveRoutesResponse;
import net.firedevops.firemud.worldmanagement.v1.RegionMovesServiceGrpc;

record PlanningReads(
    BiFunction<ReadMoveRoutesRequest, Deadline, Future<ReadMoveRoutesResponse>> routes,
    BiFunction<ReadItemFactsRequest, Deadline, Iterator<ReadItemFactsResponse>> items,
    BiFunction<ReadCarriedRequest, Deadline, Future<ReadCarriedResponse>> carried) {

  static PlanningReads connect(Channel world, Channel entity, String namespace) {
    var prefix = "spiffe://firemud/ns/" + namespace + "/sa/";
    RegionMovesServiceGrpc.getReadMoveRoutesMethod();
    var moves =
        pin(RegionMovesServiceGrpc.newFutureStub(world), prefix + "world-management-service");
    var things =
        pin(RegionItemsServiceGrpc.newFutureStub(entity), prefix + "entity-management-service");
    var facts =
        pin(RegionItemsServiceGrpc.newBlockingStub(entity), prefix + "entity-management-service");
    return new PlanningReads(
        (query, limit) -> moves.withDeadline(limit).readMoveRoutes(query),
        (query, limit) -> facts.withDeadline(limit).readItemFacts(query),
        (query, limit) -> things.withDeadline(limit).readCarried(query));
  }

  private static <T extends AbstractStub<T>> T pin(T stub, String peer) {
    if (stub.getChannel() instanceof io.grpc.ManagedChannel channel) channel.getState(true);
    return stub.withCallCredentials(new GrpcServerPeerIdentityCallCredentials(peer))
        .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(peer));
  }

  static <T> T await(Future<T> future, Deadline deadline) {
    try {
      return future.get(deadline.timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.NANOSECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw Status.CANCELLED.asRuntimeException();
    } catch (TimeoutException expired) {
      throw Status.DEADLINE_EXCEEDED.asRuntimeException();
    } catch (CancellationException cancelled) {
      throw Status.CANCELLED.asRuntimeException();
    } catch (ExecutionException unavailable) {
      throw Status.fromThrowable(unavailable.getCause()).getCode().toStatus().asRuntimeException();
    } finally {
      future.cancel(true);
    }
  }
}
