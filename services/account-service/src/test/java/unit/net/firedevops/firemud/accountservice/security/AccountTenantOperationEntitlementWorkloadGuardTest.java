package net.firedevops.firemud.accountservice.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.Attributes;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.account.v1.AccountServiceGrpc;
import net.firedevops.firemud.account.v1.AccountTenantOperationEntitlementReadServiceGrpc;
import net.firedevops.firemud.account.v1.ReadTenantOperationEntitlementRequest;
import net.firedevops.firemud.account.v1.ReadTenantOperationEntitlementResponse;
import net.firedevops.firemud.accountservice.service.AccountTenantOperationEntitlementOwner;
import net.firedevops.firemud.accountservice.service.impl.AccountTenantOperationEntitlementGrpcService;
import net.firedevops.firemud.common.account.authority.RuntimeTenantOperationEntitlementEvidence;
import net.firedevops.firemud.common.account.authority.RuntimeTenantOperationEntitlementGrpcCodec;
import net.firedevops.firemud.common.account.capacity.CapacityAdmissionTestFixture;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AccountTenantOperationEntitlementWorkloadGuardTest {
  private final AccountTenantOperationEntitlementGrpcService receiver =
      new AccountTenantOperationEntitlementGrpcService(
          mock(AccountTenantOperationEntitlementOwner.class), "firemud");

  @AfterEach
  void clear() {
    SessionContext.clear();
  }

  @Test
  @SuppressWarnings({"unchecked", "rawtypes"})
  void worldAssertionReachesTheOwnerOnlyDuringListenerDelivery() throws Exception {
    var owner = mock(AccountTenantOperationEntitlementOwner.class);
    var service = new AccountTenantOperationEntitlementGrpcService(owner, "prod");
    var request =
        new RuntimeTenantOperationEntitlementGrpcCodec.Request(
            "prod",
            CapacityAdmissionTestFixture.TENANT,
            CapacityAdmissionTestFixture.REQUEST,
            RuntimeTenantOperationEntitlementGrpcCodec.SourceKind.PAID_HOSTING);
    var source =
        new AccountTenantOperationEntitlementOwner.Request(
            request.tenantId(),
            request.requestId(),
            "spiffe://firemud/ns/prod/sa/world-management-service");
    var evidence =
        RuntimeTenantOperationEntitlementEvidence.parseCanonical(
            CapacityAdmissionTestFixture.worldRequest(1L).evidence().canonicalBytes());
    when(owner.evaluatePaid(source)).thenReturn(evidence);
    var method =
        AccountTenantOperationEntitlementReadServiceGrpc.getReadTenantOperationEntitlementMethod();
    ServerCall call = mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(method);
    var ssl = tls("prod", "world-management-service");
    when(call.getAttributes())
        .thenReturn(Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, ssl).build());

    var listener =
        service
            .bindPrivate()
            .getMethod(method.getFullMethodName())
            .getServerCallHandler()
            .startCall(call, new Metadata());
    listener.onMessage(RuntimeTenantOperationEntitlementGrpcCodec.toRequest(request));
    listener.onHalfClose();

    verify(owner).evaluatePaid(source);
    verify(call)
        .sendMessage(RuntimeTenantOperationEntitlementGrpcCodec.toResponse(request, evidence));
    verify(call).close(org.mockito.ArgumentMatchers.eq(Status.OK), any(Metadata.class));
    assertDirectCallDenied(service);
  }

  @Test
  void onlyExactTlsWorldAndMethodCanInstallPrivateAssertion() throws Exception {
    var method =
        AccountTenantOperationEntitlementReadServiceGrpc.getReadTenantOperationEntitlementMethod();
    assertThat(invoke(method, tls("firemud", "world-management-service"))).isNull();
    assertDirectCallDenied(receiver);
    assertThat(invoke(method, tls("other", "world-management-service")).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(invoke(method, tls("firemud", "account-service")).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(
            invoke(
                    AccountServiceGrpc.getGetProfileMethod(),
                    tls("firemud", "world-management-service"))
                .getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
  }

  @Test
  void arbitraryPeerContextAndSessionClaimsNeverAuthenticate() throws Exception {
    var method =
        AccountTenantOperationEntitlementReadServiceGrpc.getReadTenantOperationEntitlementMethod();
    Context.current()
        .withValue(
            GrpcPeerIdentity.CONTEXT_KEY,
            GrpcPeerIdentity.parseUri("spiffe://firemud/ns/firemud/sa/world-management-service")
                .orElseThrow())
        .run(() -> {
          assertThat(invoke(method, null).getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
          assertDirectCallDenied(receiver);
        });
    for (boolean internal : List.of(true, false)) {
      if (internal)
        SessionContext.setContext(
            null, List.of(), Map.of(), true, "world-management-service", "instance");
      else SessionContext.setContext("caller", List.of(), Map.of());
      assertThat(invoke(method, tls("firemud", "world-management-service")).getCode())
          .isEqualTo(Status.Code.PERMISSION_DENIED);
      SessionContext.clear();
    }
  }

  @SuppressWarnings("unchecked")
  private static void assertDirectCallDenied(AccountTenantOperationEntitlementGrpcService service) {
    StreamObserver<ReadTenantOperationEntitlementResponse> observer = mock(StreamObserver.class);
    service.readTenantOperationEntitlement(
        ReadTenantOperationEntitlementRequest.getDefaultInstance(), observer);
    var failure = ArgumentCaptor.forClass(Throwable.class);
    verify(observer).onError(failure.capture());
    assertThat(Status.fromThrowable(failure.getValue()).getCode())
        .isEqualTo(Status.Code.UNAUTHENTICATED);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private Status invoke(MethodDescriptor method, SSLSession ssl) {
    ServerCall call = mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(method);
    when(call.getAttributes())
        .thenReturn(
            ssl == null
                ? Attributes.EMPTY
                : Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, ssl).build());
    var handler =
        receiver
            .bindPrivate()
            .getMethod(
                AccountTenantOperationEntitlementReadServiceGrpc
                    .getReadTenantOperationEntitlementMethod()
                    .getFullMethodName())
            .getServerCallHandler();
    handler.startCall(call, new Metadata());
    var captured = ArgumentCaptor.forClass(Status.class);
    verify(call, org.mockito.Mockito.atMostOnce()).close(captured.capture(), any(Metadata.class));
    if (captured.getAllValues().isEmpty()) verify(call).request(anyInt());
    return captured.getAllValues().isEmpty() ? null : captured.getValue();
  }

  private static SSLSession tls(String namespace, String service) throws Exception {
    var leaf = mock(X509Certificate.class);
    when(leaf.getSubjectAlternativeNames())
        .thenReturn(List.of(List.of(6, "spiffe://firemud/ns/" + namespace + "/sa/" + service)));
    var ssl = mock(SSLSession.class);
    when(ssl.getPeerCertificates()).thenReturn(new Certificate[] {leaf});
    return ssl;
  }
}
