package net.firedevops.firemud.accountservice.service.session;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationReceipt;
import net.firedevops.firemud.common.authoring.DevInitialDraftSourceDeliveryGrpcCodec;
import net.firedevops.firemud.common.authoring.WorldAuthoredVersionIdentityEvidence;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityCallCredentials;
import net.firedevops.firemud.common.grpc.GrpcServerPeerIdentityClientInterceptor;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftSourceDeliveryServiceGrpc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Separate exact private GDS delivery call after current actor and actual Account settlement. */
final class AccountDevInitialDraftSourceDeliveryClient {
  private static final String GDS = "spiffe://firemud/ns/playable-dev/sa/game-design-service";
  private final DevInitialDraftSourceDeliveryServiceGrpc
          .DevInitialDraftSourceDeliveryServiceBlockingStub
      stub;

  AccountDevInitialDraftSourceDeliveryClient(ManagedChannel channel) {
    stub =
        DevInitialDraftSourceDeliveryServiceGrpc.newBlockingStub(Objects.requireNonNull(channel))
            .withCallCredentials(new GrpcServerPeerIdentityCallCredentials(GDS))
            .withInterceptors(new GrpcServerPeerIdentityClientInterceptor(GDS))
            .withMaxInboundMessageSize(
                DevInitialDraftSourceDeliveryGrpcCodec.MAX_RESPONSE_WIRE_BYTES)
            .withMaxOutboundMessageSize(
                DevInitialDraftSourceDeliveryGrpcCodec.MAX_REQUEST_WIRE_BYTES);
  }

  WorldAuthoredVersionIdentityEvidence.Result deliver(DevInitialDraftCreationReceipt actual) {
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      throw new IllegalStateException(
          "Initial Draft source delivery requires no ambient Account transaction");
    }
    try {
      var response =
          stub.withDeadlineAfter(30, TimeUnit.SECONDS)
              .deliverInitialDraftSource(DevInitialDraftSourceDeliveryGrpcCodec.request(actual));
      return DevInitialDraftSourceDeliveryGrpcCodec.verifyResponse(actual, response);
    } catch (StatusRuntimeException failure) {
      // Do not expose downstream details or infer a negative outcome from a lost response.
      throw Status.fromCode(failure.getStatus().getCode())
          .withDescription("Exact original initial Draft source delivery unavailable")
          .asRuntimeException();
    }
  }
}
