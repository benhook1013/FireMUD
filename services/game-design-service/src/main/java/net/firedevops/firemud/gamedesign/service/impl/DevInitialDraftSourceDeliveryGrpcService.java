package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.util.Objects;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryRequest;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryResponse;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryServiceGrpc;

/** Separate explicitly configured private operation; no mutation of original Draft ownership. */
final class DevInitialDraftSourceDeliveryGrpcService
    extends DevInitialDraftSourceDeliveryServiceGrpc.DevInitialDraftSourceDeliveryServiceImplBase {
  @FunctionalInterface
  interface Delivery {
    WorldAuthoredVersionIdentityEvidence.Result deliver(DevInitialDraftCreationReceipt original)
        throws IOException;
  }

  private final Delivery delivery;

  DevInitialDraftSourceDeliveryGrpcService(Delivery delivery) {
    this.delivery = Objects.requireNonNull(delivery);
  }

  @Override
  public void deliverInitialDraftSource(
      DevInitialDraftSourceDeliveryRequest request,
      StreamObserver<DevInitialDraftSourceDeliveryResponse> observer) {
    var peer = GrpcPeerIdentity.current();
    if (peer == null
        || !"spiffe://firemud/ns/playable-dev/sa/account-service".equals(peer.uri())
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null) {
      observer.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    final DevInitialDraftCreationReceipt original;
    try {
      original = DevInitialDraftSourceDeliveryGrpcCodec.fromRequest(request);
    } catch (IllegalArgumentException malformed) {
      observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
      return;
    }
    try {
      var result = delivery.deliver(original);
      observer.onNext(DevInitialDraftSourceDeliveryGrpcCodec.response(original, result));
      observer.onCompleted();
    } catch (StatusRuntimeException failure) {
      observer.onError(Status.fromCode(failure.getStatus().getCode()).asRuntimeException());
    } catch (IllegalArgumentException | IllegalStateException unavailable) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Exact settled original source delivery unavailable")
              .asRuntimeException());
    } catch (IOException | RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
    }
  }
}
