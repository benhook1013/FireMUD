package net.firedevops.firemud.accountservice.service.impl;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import java.util.Set;
import net.firedevops.firemud.account.v1.AccountServiceGrpc;
import org.springframework.stereotype.Component;

/** Applies the composed capacity receiver's guard only to the capacity methods. */
@Component("accountSharedTenantCapacityInterceptor")
final class AccountSharedTenantCapacityInterceptor implements ServerInterceptor {
  private static final Set<String> CAPACITY_METHODS =
      Set.of(
          AccountServiceGrpc.getCommitTenantCapacityAdmissionMethod().getFullMethodName(),
          AccountServiceGrpc.getReadTenantCapacityAdmissionOutcomeMethod().getFullMethodName(),
          AccountServiceGrpc.getReadTenantCapacityAdmissionReservationMethod().getFullMethodName(),
          AccountServiceGrpc.getRetireFinalizedTenantCapacityMethod().getFullMethodName());

  private final AccountGrpcService account;

  AccountSharedTenantCapacityInterceptor(AccountGrpcService account) {
    this.account = account;
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    if (!CAPACITY_METHODS.contains(call.getMethodDescriptor().getFullMethodName())) {
      return next.startCall(call, headers);
    }
    var delegate = account.tenantCapacityDelegate();
    if (delegate == null) {
      call.close(AccountGrpcService.tenantCapacityNotComposed(), new Metadata());
      return new ServerCall.Listener<>() {};
    }
    return delegate.workloadInterceptor().interceptCall(call, headers, next);
  }
}
