package net.firedevops.firemud.gamelogic.region;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.gamelogic.v1.PlanMovesRequest;
import net.firedevops.firemud.gamelogic.v1.PlanMovesResponse;
import net.firedevops.firemud.gamelogic.v1.RegionPlanningServiceGrpc;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveInventoryResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLookResponse;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksRequest;
import net.firedevops.firemud.gamelogic.v1.ResolveRegionLooksResponse;

/** Bind once on the private mTLS listener with its exact-method requireCaller function. */
public final class RegionPlanningRpc
    extends RegionPlanningServiceGrpc.RegionPlanningServiceImplBase {
  public interface RegionLook {
    ResolveRegionLookResponse resolve(ResolveRegionLookRequest request);

    ResolveRegionLooksResponse resolveAll(ResolveRegionLooksRequest request);
  }

  private final String namespace;
  private final Function<String, GrpcPeerIdentity> requireCaller;
  private final MovePlanner planner;
  private final RegionLook look;

  public RegionPlanningRpc(
      String namespace,
      Function<String, GrpcPeerIdentity> requireCaller,
      MovePlanner planner,
      RegionLook look) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Invalid namespace");
    this.namespace = namespace;
    this.requireCaller = Objects.requireNonNull(requireCaller);
    this.planner = Objects.requireNonNull(planner);
    this.look = Objects.requireNonNull(look);
  }

  @Override
  public void planMoves(PlanMovesRequest request, StreamObserver<PlanMovesResponse> observer) {
    serve(
        RegionPlanningServiceGrpc.getPlanMovesMethod().getFullMethodName(),
        () -> planner.plan(request),
        observer);
  }

  @Override
  public void resolveInventory(
      ResolveInventoryRequest request, StreamObserver<ResolveInventoryResponse> observer) {
    serve(
        RegionPlanningServiceGrpc.getResolveInventoryMethod().getFullMethodName(),
        () -> planner.inventory(request),
        observer);
  }

  @Override
  public void resolveRegionLook(
      ResolveRegionLookRequest request, StreamObserver<ResolveRegionLookResponse> observer) {
    serve(
        RegionPlanningServiceGrpc.getResolveRegionLookMethod().getFullMethodName(),
        () -> look.resolve(request),
        observer);
  }

  @Override
  public void resolveRegionLooks(
      ResolveRegionLooksRequest request, StreamObserver<ResolveRegionLooksResponse> observer) {
    serve(
        RegionPlanningServiceGrpc.getResolveRegionLooksMethod().getFullMethodName(),
        () -> look.resolveAll(request),
        observer);
  }

  private <T> void serve(String method, Supplier<T> execute, StreamObserver<T> observer) {
    T result;
    try {
      var peer = requireCaller.apply(method);
      var refusal = GrpcWorkloadOnlyGuard.refusal(peer, "game-session-service", namespace);
      if (refusal.isPresent()) throw refusal.get().asRuntimeException();
      if (!peer.equals(GrpcPeerIdentity.current()))
        throw Status.PERMISSION_DENIED.asRuntimeException();
      result = execute.get();
    } catch (StatusRuntimeException failure) {
      observer.onError(RegionPlanningFailure.local(failure.getStatus().getCode()));
      return;
    } catch (RuntimeException failure) {
      observer.onError(RegionPlanningFailure.local(Status.Code.INTERNAL));
      return;
    }
    observer.onNext(result);
    observer.onCompleted();
  }
}
