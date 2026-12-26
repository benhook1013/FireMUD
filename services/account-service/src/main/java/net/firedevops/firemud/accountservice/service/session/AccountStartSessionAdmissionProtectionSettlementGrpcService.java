package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import net.firedevops.firemud.account.v1.AccountStartSessionAdmissionProtectionSettlementServiceGrpc;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionAdmissionProtectionRequest;
import net.firedevops.firemud.account.v1.SettleOriginalStartSessionAdmissionProtectionResponse;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionSettlementGrpcCodec;
import net.firedevops.firemud.common.account.startsession.AccountStartSessionAdmissionProtectionSettlementInput;

/** Standalone unregistered receiver; Account reads the terminal from Game Session itself. */
public final class AccountStartSessionAdmissionProtectionSettlementGrpcService
    extends AccountStartSessionAdmissionProtectionSettlementServiceGrpc
        .AccountStartSessionAdmissionProtectionSettlementServiceImplBase {
  private final AccountStartSessionAdmissionProtectionSettlementService owner;
  private final AccountStartSessionAdmissionProtectionWorkloadGuard guard;
  private final String namespace;

  public AccountStartSessionAdmissionProtectionSettlementGrpcService(
      AccountStartSessionAdmissionProtectionSettlementService owner, String namespace) {
    this.owner = Objects.requireNonNull(owner, "Admission protection settlement owner required");
    this.guard = new AccountStartSessionAdmissionProtectionWorkloadGuard(namespace);
    this.namespace = namespace;
  }

  @Override
  public void settleOriginalStartSessionAdmissionProtection(
      SettleOriginalStartSessionAdmissionProtectionRequest request,
      StreamObserver<SettleOriginalStartSessionAdmissionProtectionResponse> observer) {
    SettleOriginalStartSessionAdmissionProtectionResponse response;
    try {
      guard.requireGameSessionCaller();
      AccountStartSessionAdmissionProtectionSettlementInput input;
      try {
        input =
            AccountStartSessionAdmissionProtectionSettlementGrpcCodec.fromRequest(
                request, namespace);
      } catch (RuntimeException malformed) {
        observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());
        return;
      }
      response =
          AccountStartSessionAdmissionProtectionSettlementGrpcCodec.toResponse(
              input, owner.settle(input.accountProtectionId(), input.accountProtectionFence()));
    } catch (StatusRuntimeException failure) {
      // A missing or pending terminal stays a hold; only the bounded code crosses the boundary.
      observer.onError(failure.getStatus().getCode().toStatus().asRuntimeException());
      return;
    } catch (IllegalArgumentException invalidEvidence) {
      observer.onError(Status.FAILED_PRECONDITION.asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(Status.UNAVAILABLE.asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }
}
