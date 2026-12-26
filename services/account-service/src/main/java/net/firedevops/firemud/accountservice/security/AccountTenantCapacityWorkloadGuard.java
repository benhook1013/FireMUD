package net.firedevops.firemud.accountservice.security;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.util.Objects;
import java.util.Set;
import net.firedevops.firemud.account.v1.AccountServiceGrpc;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmission.Owner;
import net.firedevops.firemud.common.account.capacity.TenantCapacityAdmissionGrpcCodec.Failure;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;

/** Sole producer of the receiver's private exact-method TLS caller assertion. */
public final class AccountTenantCapacityWorkloadGuard implements ServerInterceptor {
  private final Context.Key<String> caller = Context.key("tenant-capacity-authenticated-peer");
  private final Context.Key<String> admissionOutcomeReader =
      Context.key("tenant-capacity-denial-reader");
  private final Context.Key<String> admissionReservationReader =
      Context.key("tenant-capacity-reservation-reader");
  private final Context.Key<String> finalizedCapacityRetirer =
      Context.key("tenant-capacity-finalized-retirer");
  private final String gameSession;
  private final Set<String> allowed;

  public AccountTenantCapacityWorkloadGuard(String namespace) {
    if (!GrpcPeerIdentity.isValidNamespace(namespace))
      throw new IllegalArgumentException("Namespace required");
    gameSession = TenantCapacityAdmission.expectedWorkload(namespace, Owner.GAME_SESSION);
    allowed =
        Set.of(
            gameSession,
            TenantCapacityAdmission.expectedWorkload(namespace, Owner.WORLD_MANAGEMENT));
  }

  public String requireAuthenticatedCaller() {
    String value = caller.get();
    if (!allowed.contains(value == null ? "" : value) || ambient())
      throw Status.UNAUTHENTICATED.asRuntimeException();
    return value;
  }

  public String requireAdmissionOutcomeReader() {
    String value = admissionOutcomeReader.get();
    if (!gameSession.equals(value) || ambient()) throw Status.UNAUTHENTICATED.asRuntimeException();
    return value;
  }

  public String requireAdmissionReservationReader() {
    String value = admissionReservationReader.get();
    if (!gameSession.equals(value) || ambient()) throw Status.UNAUTHENTICATED.asRuntimeException();
    return value;
  }

  public String requireFinalizedCapacityRetirer() {
    String value = finalizedCapacityRetirer.get();
    if (!gameSession.equals(value) || ambient()) throw Status.UNAUTHENTICATED.asRuntimeException();
    return value;
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    var peer =
        GrpcPeerIdentity.fromSslSession(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
    if (peer.isEmpty()) return deny(call, Failure.AUTH_UNAVAILABLE);
    if (ambient()) return deny(call, Failure.PERMISSION_DENIED);
    String method = call.getMethodDescriptor().getFullMethodName();
    String workload = peer.orElseThrow().uri();
    if (AccountServiceGrpc.getCommitTenantCapacityAdmissionMethod()
            .getFullMethodName()
            .equals(method)
        && allowed.contains(workload)) {
      return Contexts.interceptCall(
          Context.current().withValue(caller, workload), call, headers, next);
    }
    if (AccountServiceGrpc.getReadTenantCapacityAdmissionOutcomeMethod()
            .getFullMethodName()
            .equals(method)
        && gameSession.equals(workload)) {
      return Contexts.interceptCall(
          Context.current().withValue(admissionOutcomeReader, workload), call, headers, next);
    }
    if (AccountServiceGrpc.getReadTenantCapacityAdmissionReservationMethod()
            .getFullMethodName()
            .equals(method)
        && gameSession.equals(workload)) {
      return Contexts.interceptCall(
          Context.current().withValue(admissionReservationReader, workload), call, headers, next);
    }
    if (AccountServiceGrpc.getRetireFinalizedTenantCapacityMethod()
            .getFullMethodName()
            .equals(method)
        && gameSession.equals(workload)) {
      return Contexts.interceptCall(
          Context.current().withValue(finalizedCapacityRetirer, workload), call, headers, next);
    }
    return deny(call, Failure.PERMISSION_DENIED);
  }

  private static boolean ambient() {
    return SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null;
  }

  private static <ReqT, RespT> ServerCall.Listener<ReqT> deny(
      ServerCall<ReqT, RespT> call, Failure failure) {
    // Close with the bounded capacity detail; the RPC is never dispatched.
    var denied = failure.toStatusException();
    call.close(denied.getStatus(), Objects.requireNonNull(denied.getTrailers()));
    return new ServerCall.Listener<>() {};
  }
}
