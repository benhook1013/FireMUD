package net.firedevops.firemud.entitymanagement.service.impl;

import com.google.protobuf.Any;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import net.firedevops.firemud.common.firstwalk.FirstWalkWorkload;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.GrpcWorkloadOnlyGuard;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookContentsResponse;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesRequest;
import net.firedevops.firemud.entitymanagement.v1.ReadLookEntitiesResponse;
import net.firedevops.firemud.entitymanagement.v1.RegionLookServiceGrpc;
import net.firedevops.firemud.shared.v1.ErrorDetail;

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
    serve(
        RegionLookServiceGrpc.getReadLookEntitiesMethod(), () -> entities.read(request), observer);
  }

  @Override
  public void readLookContents(
      ReadLookContentsRequest request, StreamObserver<ReadLookContentsResponse> observer) {
    serve(
        RegionLookServiceGrpc.getReadLookContentsMethod(),
        () -> entities.readAll(request),
        observer);
  }

  private <T> void serve(
      MethodDescriptor<?, T> method, Supplier<T> read, StreamObserver<T> observer) {
    T response;
    try {
      var peer = requireCaller.apply(method.getFullMethodName());
      var refusal =
          GrpcWorkloadOnlyGuard.refusal(peer, "game-logic-service", FirstWalkWorkload.NAMESPACE);
      if (refusal.isPresent()) throw refusal.get().asRuntimeException();
      if (!peer.equals(GrpcPeerIdentity.current()))
        throw Status.PERMISSION_DENIED.asRuntimeException();
      response = read.get();
    } catch (StatusRuntimeException rejected) {
      observer.onError(failure(rejected.getStatus().getCode()));
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(failure(Status.Code.UNAVAILABLE));
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  // Rebuild the detail locally. A dependency's description and trailers can contain player data.
  private static StatusRuntimeException failure(Status.Code code) {
    String message = "Entity regional request failed";
    return StatusProto.toStatusRuntimeException(
        com.google.rpc.Status.newBuilder()
            .setCode(code.value())
            .setMessage(message)
            .addDetails(
                Any.pack(ErrorDetail.newBuilder().setCode(code.name()).setMessage(message).build()))
            .build());
  }
}
