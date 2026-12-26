package net.firedevops.firemud.accountservice.service.impl;

import com.google.protobuf.Any;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsServerCredentials;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.TrustManagerFactory;
import net.firedevops.firemud.account.v1.AccountTenantOperationEntitlementReadServiceGrpc;
import net.firedevops.firemud.account.v1.ReadTenantOperationEntitlementRequest;
import net.firedevops.firemud.account.v1.ReadTenantOperationEntitlementResponse;
import net.firedevops.firemud.accountservice.service.AccountHostingSubscriptionLifecycleService;
import net.firedevops.firemud.accountservice.service.AccountTenantOperationEntitlementOwner;
import net.firedevops.firemud.accountservice.service.DemoTenantEntitlementException;
import net.firedevops.firemud.common.account.authority.RuntimeTenantOperationEntitlementGrpcCodec;
import net.firedevops.firemud.common.grpc.BoundedGrpcServerFactory;
import net.firedevops.firemud.common.grpc.GrpcRequestBytePolicy;
import net.firedevops.firemud.common.security.PrivateMethodAccess;
import net.firedevops.firemud.shared.v1.ErrorDetail;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Unregistered Account owner receiver. No component annotation, capacity commit, or player gate.
 */
public final class AccountTenantOperationEntitlementGrpcService
    extends AccountTenantOperationEntitlementReadServiceGrpc
        .AccountTenantOperationEntitlementReadServiceImplBase {
  private static final String READ =
      AccountTenantOperationEntitlementReadServiceGrpc.getReadTenantOperationEntitlementMethod()
          .getFullMethodName();

  private final AccountTenantOperationEntitlementOwner owner;
  private final String namespace;
  private final PrivateMethodAccess access;

  public AccountTenantOperationEntitlementGrpcService(
      AccountTenantOperationEntitlementOwner owner, String namespace) {
    this.owner = Objects.requireNonNull(owner);
    this.access =
        new PrivateMethodAccess(
            Map.of(
                PrivateMethodAccess.workload(namespace, "world-management-service"), Set.of(READ)));
    this.namespace = namespace;
  }

  /**
   * Explicit private composition, requiring real client certificates. Returns an unstarted server.
   */
  public Server createUnregisteredServer(
      String address, KeyManagerFactory keys, TrustManagerFactory trust) {
    var factory =
        new BoundedGrpcServerFactory(
            Objects.requireNonNull(address),
            List.of(),
            Objects.requireNonNull(keys),
            Objects.requireNonNull(trust),
            TlsServerCredentials.ClientAuth.REQUIRE,
            GrpcRequestBytePolicy.ordinary(),
            RuntimeTenantOperationEntitlementGrpcCodec.MAX_REQUEST_WIRE_BYTES);
    factory.addService(bindPrivate());
    return factory.createServer();
  }

  public ServerServiceDefinition bindPrivate() {
    return access.bind(bindService());
  }

  @Override
  public void readTenantOperationEntitlement(
      ReadTenantOperationEntitlementRequest wire,
      StreamObserver<ReadTenantOperationEntitlementResponse> observer) {
    Objects.requireNonNull(observer);
    final String authenticatedCaller;
    try {
      authenticatedCaller = access.requireCaller(READ).uri();
    } catch (StatusRuntimeException denied) {
      observer.onError(denied);
      return;
    }
    if (TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      fail(observer, Status.FAILED_PRECONDITION);
      return;
    }
    final RuntimeTenantOperationEntitlementGrpcCodec.Request request;
    if (wire == null) {
      fail(observer, Status.INVALID_ARGUMENT);
      return;
    }
    try {
      request = RuntimeTenantOperationEntitlementGrpcCodec.parseRequest(wire);
    } catch (IllegalArgumentException invalid) {
      fail(observer, Status.INVALID_ARGUMENT);
      return;
    }
    if (!namespace.equals(request.targetNamespace())) {
      fail(observer, Status.PERMISSION_DENIED);
      return;
    }
    final ReadTenantOperationEntitlementResponse response;
    try {
      var sourceRequest =
          new AccountTenantOperationEntitlementOwner.Request(
              request.tenantId(), request.requestId(), authenticatedCaller);
      var evidence =
          switch (request.sourceKind()) {
            case PAID_HOSTING -> owner.evaluatePaid(sourceRequest);
            case NON_PAID_DEMO -> owner.evaluateDemo(sourceRequest);
          };
      response = RuntimeTenantOperationEntitlementGrpcCodec.toResponse(request, evidence);
    } catch (AccountTenantOperationEntitlementOwner.SourceUnavailableException
        | AccountHostingSubscriptionLifecycleService.EntitlementUnavailableException
        | DemoTenantEntitlementException
        | org.jooq.exception.DataAccessException
        | org.springframework.dao.DataAccessException
        | org.springframework.transaction.TransactionException unavailableSource) {
      fail(observer, Status.UNAVAILABLE);
      return;
    } catch (RuntimeException internalFailure) {
      // Configuration mismatches and unexpected construction/codec failures are not retryable
      // source outages. Never disclose exception messages or internal identifiers.
      fail(observer, Status.INTERNAL);
      return;
    }
    try {
      observer.onNext(response);
    } catch (RuntimeException callbackFailure) {
      fail(observer, Status.INTERNAL);
      return;
    }
    observer.onCompleted();
  }

  private static void fail(StreamObserver<?> observer, Status status) {
    String message = "Tenant-operation entitlement evidence is unavailable";
    observer.onError(
        StatusProto.toStatusRuntimeException(
            com.google.rpc.Status.newBuilder()
                .setCode(status.getCode().value())
                .setMessage(message)
                .addDetails(
                    Any.pack(
                        ErrorDetail.newBuilder()
                            .setCode(status.getCode().name())
                            .setMessage(message)
                            .build()))
                .build()));
  }
}
