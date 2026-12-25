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
import net.firedevops.firemud.common.authoring.DevInitialDraftOutcome;
import net.firedevops.firemud.common.authoring.DevOperatorAction;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcRequest;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationRpcResponse;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftCreationServiceGrpc.DevInitialDraftCreationServiceImplBase;
import net.firedevops.firemud.gamedesign.v1.DevInitialDraftOutcomeRpcResponse;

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

  @Override
  public void resolveExpiredInitialDraft(
      DevInitialDraftCreationRpcRequest request,
      StreamObserver<DevInitialDraftOutcomeRpcResponse> observer) {
    respond(
        request,
        observer,
        decoded -> {
          var outcome = owner.resolveExpired(decoded.original());
          requireSettled(outcome);
          return DevInitialDraftCreationGrpcCodec.outcomeResponse(decoded, outcome);
        });
  }

  @Override
  public void readInitialDraftOutcome(
      DevInitialDraftCreationRpcRequest request,
      StreamObserver<DevInitialDraftOutcomeRpcResponse> observer) {
    respond(
        request,
        observer,
        decoded ->
            DevInitialDraftCreationGrpcCodec.outcomeResponse(
                decoded, owner.readOutcome(decoded.original()).orElseThrow(NotFound::new)));
  }

  private void handle(
      DevInitialDraftCreationRpcRequest request,
      StreamObserver<DevInitialDraftCreationRpcResponse> observer,
      boolean readOnly) {
    respond(
        request,
        observer,
        decoded -> {
          var receipt =
              readOnly
                  ? owner.readCommitted(decoded.original()).orElseThrow(NotFound::new)
                  : owner.create(decoded.original());
          var response = DevInitialDraftCreationGrpcCodec.response(decoded, receipt);
          if (!readOnly) requireSettled(new DevInitialDraftOutcome.Created(receipt));
          return response;
        });
  }

  /**
   * The local owner transaction is already committed (or this is an exact historical replay).
   * Account must independently authenticate and read this exact result on the separate read-only
   * method before releasing source custody.
   */
  private void requireSettled(DevInitialDraftOutcome actual) {
    var action = actual.request().action();
    var settled = accountSettlement.apply(action);
    if (settled == null
        || settled.outcome() != actual.outcome()
        || !action.equals(settled.grant().action())
        || !actual.originalGrantDigest().equals(settled.grant().digest())
        || !actual.digest().equals(settled.receiptDigest())) {
      throw new IllegalStateException("Exact initial Draft Account settlement required");
    }
  }

  private static final class NotFound extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private <T> void respond(
      DevInitialDraftCreationRpcRequest request,
      StreamObserver<T> observer,
      Function<DevInitialDraftCreationGrpcCodec.RpcRequest, T> operation) {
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
    final T response;
    try {
      response = operation.apply(decoded);
    } catch (NotFound absent) {
      observer.onError(
          Status.NOT_FOUND
              .withDescription("Exact committed initial Draft receipt unavailable")
              .asRuntimeException());
      return;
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
                  .equals(method)
              || DevInitialDraftCreationServiceGrpc.getResolveExpiredInitialDraftMethod()
                  .getFullMethodName()
                  .equals(method)
              || DevInitialDraftCreationServiceGrpc.getReadInitialDraftOutcomeMethod()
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
