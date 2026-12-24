package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.util.Objects;
import java.util.UUID;
import net.firedevops.firemud.account.v1.DevOperatorCustodyRequest;
import net.firedevops.firemud.account.v1.DevOperatorCustodyResponse;
import net.firedevops.firemud.account.v1.DevOperatorCustodyServiceGrpc;
import net.firedevops.firemud.account.v1.FirstWalkLaunchAuthorizationServiceGrpc;
import net.firedevops.firemud.accountservice.hostedterms.AccountHostedTermsService;
import net.firedevops.firemud.common.authoring.DevOperatorAction.Kind;
import net.firedevops.firemud.common.authoring.DevOperatorCustody;
import net.firedevops.firemud.common.authoring.DevOperatorCustodyGrpcCodec;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;

/** Unregistered, closed target-specific receiver; never accepts a creator bearer. */
final class AccountDevOperatorCustodyGrpcService
    extends DevOperatorCustodyServiceGrpc.DevOperatorCustodyServiceImplBase {
  private final AccountDevOperatorAuthority owner;
  private final AccountHostedTermsService terms;

  AccountDevOperatorCustodyGrpcService(
      AccountDevOperatorAuthority owner, AccountHostedTermsService terms) {
    this.owner = Objects.requireNonNull(owner);
    this.terms = Objects.requireNonNull(terms);
  }

  enum Operation {
    READ,
    CURRENT,
    SETTLE
  }

  @Override
  public void readDraft(
      DevOperatorCustodyRequest req, StreamObserver<DevOperatorCustodyResponse> out) {
    call(Kind.CREATE_DRAFT, Operation.READ, req, out);
  }

  @Override
  public void currentDraft(
      DevOperatorCustodyRequest req, StreamObserver<DevOperatorCustodyResponse> out) {
    call(Kind.CREATE_DRAFT, Operation.CURRENT, req, out);
  }

  @Override
  public void settleDraft(
      DevOperatorCustodyRequest req, StreamObserver<DevOperatorCustodyResponse> out) {
    call(Kind.CREATE_DRAFT, Operation.SETTLE, req, out);
  }

  @Override
  public void readPreseeded(
      DevOperatorCustodyRequest req, StreamObserver<DevOperatorCustodyResponse> out) {
    call(Kind.ASSIGN_PRESEEDED, Operation.READ, req, out);
  }

  @Override
  public void currentPreseeded(
      DevOperatorCustodyRequest req, StreamObserver<DevOperatorCustodyResponse> out) {
    call(Kind.ASSIGN_PRESEEDED, Operation.CURRENT, req, out);
  }

  @Override
  public void settlePreseeded(
      DevOperatorCustodyRequest req, StreamObserver<DevOperatorCustodyResponse> out) {
    call(Kind.ASSIGN_PRESEEDED, Operation.SETTLE, req, out);
  }

  private void call(
      Kind kind,
      Operation operation,
      DevOperatorCustodyRequest req,
      StreamObserver<DevOperatorCustodyResponse> out) {
    if (!allowed(kind)) {
      out.onError(Status.PERMISSION_DENIED.asRuntimeException());
      return;
    }
    final net.firedevops.firemud.common.authoring.DevOperatorAction action;
    try {
      action = DevOperatorCustodyGrpcCodec.validateRequest(req, kind, operation == Operation.READ);
    } catch (RuntimeException invalid) {
      out.onError(
          Status.INVALID_ARGUMENT
              .withDescription("Invalid developer operator request")
              .asRuntimeException());
      return;
    }
    try {
      var result =
          switch (operation) {
            case READ ->
                owner.readCustody(
                    kind, UUID.fromString(req.getTargetOperationId()), req.getRequestDigest());
            case CURRENT ->
                new DevOperatorCustody(
                    owner.requireCurrent(action, terms.captureCurrentEnvironmentBoundary()),
                    DevOperatorCustody.Outcome.HELD,
                    null);
            case SETTLE -> owner.settle(action);
          };
      out.onNext(DevOperatorCustodyGrpcCodec.response(req, result));
      out.onCompleted();
    } catch (RuntimeException unavailable) {
      // Never expose retained source material or remote errors in status. Hold is unchanged.
      out.onError(
          Status.UNAVAILABLE
              .withDescription("Exact developer operator custody unavailable")
              .asRuntimeException());
    }
  }

  static boolean allowed(Kind kind) {
    var peer = GrpcPeerIdentity.current();
    return peer != null
        && kind != null
        && ("spiffe://firemud/ns/playable-dev/sa/" + kind.targetService()).equals(peer.uri())
        && !SessionContext.hasAuthenticatedCallerContext()
        && !SessionContext.isInternalService()
        && SessionContext.getServiceName() == null
        && SessionContext.getServiceInstanceId() == null;
  }

  /** Closed descriptor gate applied before request unmarshalling. */
  static final class WorkloadGuard implements ServerInterceptor {
    private static final Metadata.Key<String> AUTH =
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    static Kind kind(String name) {
      if (DevOperatorCustodyServiceGrpc.getReadDraftMethod().getFullMethodName().equals(name)
          || DevOperatorCustodyServiceGrpc.getCurrentDraftMethod().getFullMethodName().equals(name)
          || DevOperatorCustodyServiceGrpc.getSettleDraftMethod()
              .getFullMethodName()
              .equals(name)) {
        return Kind.CREATE_DRAFT;
      }
      if (DevOperatorCustodyServiceGrpc.getReadPreseededMethod().getFullMethodName().equals(name)
          || DevOperatorCustodyServiceGrpc.getCurrentPreseededMethod()
              .getFullMethodName()
              .equals(name)
          || DevOperatorCustodyServiceGrpc.getSettlePreseededMethod()
              .getFullMethodName()
              .equals(name)) {
        return Kind.ASSIGN_PRESEEDED;
      }
      if (FirstWalkLaunchAuthorizationServiceGrpc.getAuthorizeFirstWalkLaunchMethod()
              .getFullMethodName()
              .equals(name)
          || FirstWalkLaunchAuthorizationServiceGrpc.getSettleFirstWalkLaunchMethod()
              .getFullMethodName()
              .equals(name)) {
        return Kind.LAUNCH_FIRST_WALK;
      }
      return null;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      if (headers.containsKey(AUTH)
          || !allowed(kind(call.getMethodDescriptor().getFullMethodName()))) {
        call.close(Status.PERMISSION_DENIED, new Metadata());
        return new ServerCall.Listener<>() {};
      }
      return next.startCall(call, headers);
    }
  }
}
