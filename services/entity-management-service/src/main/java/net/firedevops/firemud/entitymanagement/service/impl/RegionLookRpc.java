package net.firedevops.firemud.entitymanagement.service.impl;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.function.Function;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionLookServiceGrpc;

/** Bound only by the private first-walk listener with its exact method grant. */
public final class RegionLookRpc extends RegionLookServiceGrpc.RegionLookServiceImplBase {
  private final Function<String, GrpcPeerIdentity> requireCaller;
  private final RegionLookEntities entities;

  public RegionLookRpc(
      Function<String, GrpcPeerIdentity> requireCaller, RegionLookEntities entities) {
    this.requireCaller = Objects.requireNonNull(requireCaller);
    this.entities = Objects.requireNonNull(entities);
  }

  @Override
  public void readLookEntities(
      ReadLookEntitiesRequest request, StreamObserver<ReadLookEntitiesResponse> observer) {
    ReadLookEntitiesResponse response;
    try {
      var peer =
          requireCaller.apply(
              RegionLookServiceGrpc.getReadLookEntitiesMethod().getFullMethodName());
      var refusal =
          GrpcWorkloadOnlyGuard.refusal(peer, "game-logic-service", FirstWalkWorkload.NAMESPACE);
      if (refusal.isPresent()) throw refusal.get().asRuntimeException();
      if (!peer.equals(GrpcPeerIdentity.current()))
        throw Status.PERMISSION_DENIED.asRuntimeException();
      response = entities.read(request);
    } catch (StatusRuntimeException failure) {
      observer.onError(Status.fromCode(failure.getStatus().getCode()).asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }
}
