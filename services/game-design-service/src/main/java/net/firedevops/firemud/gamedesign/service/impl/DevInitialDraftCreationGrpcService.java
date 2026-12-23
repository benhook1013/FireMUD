package net.firedevops.firemud.gamedesign.service.impl;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.function.Function;
import net.firedevops.firemud.common.authoring.DevInitialDraftCreationGrpcCodec;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcRequest;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcResponse;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc.DevInitialDraftCreationServiceImplBase;

/** Unregistered private initial-Draft mutation/readback; no bearer or public caller envelope. */
public final class DevInitialDraftCreationGrpcService
    extends DevInitialDraftCreationServiceImplBase {
  private final DevInitialDraftCreationService owner;
  private final Function<DevOperatorAction, DevOperatorCustody> accountSettlement;
  private static final String ACCOUNT_PEER = "spiffe://firemud/ns/playable-dev/sa/account-service";

  DevInitialDraftCreationGrpcService(
      boolean enabled,
      String namespace,
      DevInitialDraftCreationService owner,
      Function<DevOperatorAction, DevOperatorCustody> accountSettlement) {
    if (!enabled || !"playable-dev".equals(namespace)) {
      throw new IllegalArgumentException("Explicit dedicated dev initial Draft receiver required");
    }
    this.owner = Objects.requireNonNull(owner);
    this.accountSettlement = Objects.requireNonNull(accountSettlement);
  }

  @Override
  public void createInitialDraft(
      DevInitialDraftCreationRpcRequest request,
      StreamObserver<DevInitialDraftCreationRpcResponse> observer) {
    handle(request, observer, false);
  }

  @Override
  public void readInitialDraftReceipt(
      DevInitialDraftCreationRpcRequest request,
      StreamObserver<DevInitialDraftCreationRpcResponse> observer) {
    handle(request, observer, true);
  }

  private void handle(
      DevInitialDraftCreationRpcRequest request,
      StreamObserver<DevInitialDraftCreationRpcResponse> observer,
      boolean readOnly) {
    if (!allowed()) {
      observer.onError(
          Status.PERMISSION_DENIED
              .withDescription("Exact same-namespace Account workload required")
              .asRuntimeException());
      return;
    }
    final DevInitialDraftCreationGrpcCodec.RpcRequest decoded;
    try {
      decoded = DevInitialDraftCreationGrpcCodec.fromRequest(request);
    } catch (IllegalArgumentException invalid) {
      observer.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Exact bounded initial Draft request required")
              .asRuntimeException());
      return;
    }
    final DevInitialDraftCreationRpcResponse response;
    try {
      var receipt =
          readOnly
              ? owner.readCommitted(decoded.original())
              : java.util.Optional.of(owner.create(decoded.original()));
      if (receipt.isEmpty()) {
        observer.onError(
            Status.NOT_FOUND
                .withDescription("Exact committed initial Draft receipt unavailable")
                .asRuntimeException());
        return;
      }
      var actual = receipt.orElseThrow();
      response = DevInitialDraftCreationGrpcCodec.response(decoded, actual);
      if (!readOnly) {
        // The local owner transaction is already committed (or this is exact historical
        // replay). Account must independently authenticate/read this exact target receipt
        // on its separate read-only method before releasing source custody.
        var action = decoded.original().action();
        var settled = accountSettlement.apply(action);
        if (settled == null
            || settled.outcome() != DevOperatorCustody.Outcome.COMMITTED
            || !action.equals(settled.grant().action())
            || !actual.originalGrantDigest().equals(settled.grant().digest())
            || !actual.digest().equals(settled.receiptDigest())) {
          throw new IllegalStateException(
              "Exact committed initial Draft Account settlement required");
        }
      }
    } catch (StatusRuntimeException refused) {
      // Do not propagate downstream details or turn uncertain Account/transport outcomes into
      // abort.
      var code = refused.getStatus().getCode();
      var safe =
          switch (code) {
            case PERMISSION_DENIED, UNAUTHENTICATED -> Status.PERMISSION_DENIED;
            case FAILED_PRECONDITION, INVALID_ARGUMENT -> Status.FAILED_PRECONDITION;
            case DEADLINE_EXCEEDED -> Status.DEADLINE_EXCEEDED;
            default -> Status.UNAVAILABLE;
          };
      observer.onError(
          safe.withDescription("Initial Draft owner operation unavailable").asRuntimeException());
      return;
    } catch (IllegalStateException | IllegalArgumentException conflict) {
      observer.onError(
          Status.FAILED_PRECONDITION
              .withDescription("Initial Draft original or current authority differs")
              .asRuntimeException());
      return;
    } catch (RuntimeException unavailable) {
      observer.onError(
          Status.UNAVAILABLE
              .withDescription("Initial Draft owner readback unavailable")
              .asRuntimeException());
      return;
    }
    observer.onNext(response);
    observer.onCompleted();
  }

  private static boolean allowed() {
    var peer = GrpcPeerIdentity.current();
    return peer != null
        && ACCOUNT_PEER.equals(peer.uri())
        && !SessionContext.hasAuthenticatedCallerContext()
        && !SessionContext.isInternalService()
        && SessionContext.getServiceName() == null
        && SessionContext.getServiceInstanceId() == null;
  }

  /** Exact private descriptor/header exclusion before the request is unmarshalled. */
  static final class WorkloadGuard implements ServerInterceptor {
    private static final Metadata.Key<String> AUTH =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      String method = call.getMethodDescriptor().getFullMethodName();
      boolean exact =
          DevInitialDraftCreationServiceGrpc.getCreateInitialDraftMethod()
                  .getFullMethodName()
                  .equals(method)
              || DevInitialDraftCreationServiceGrpc.getReadInitialDraftReceiptMethod()
                  .getFullMethodName()
                  .equals(method);
      if (!exact || headers.containsKey(AUTH) || !allowed()) {
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return next.startCall(call, headers);
    }
  }
}
