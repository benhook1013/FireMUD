package net.firedevops.firemud.accountservice.service.session;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import java.net.InetSocketAddress;
import java.security.cert.X509Certificate;
import java.util.Set;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.common.account.auth.AccountControlUiAuthenticationGrpcCodec.SourceContext;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Dedicated non-workload operator identity; never impersonates or mints a Gateway context. */
final class AccountDevOperatorInvocation implements ServerInterceptor {
  static final String URI =
      "spiffe://firemud/ns/playable-dev/sa/playable-dev-installation-operator";
  private static final Context.Key<Call> VERIFIED =
      Context.key("account-dev-operator-verified-tls");
  private static final Metadata.Key<String> AUTH =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private final Set<String> methods;

  AccountDevOperatorInvocation(Set<String> methods) {
    this.methods = Set.copyOf(methods);
    if (this.methods.isEmpty()) throw unavailable();
  }

  /** Only the TLS interceptor can construct a verified call. */
  private record Call(SourceContext source) {}

  static SourceContext requireCurrent() {
    Call call = VERIFIED.get();
    if (call == null
        || GrpcPeerIdentity.current() != null
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null
        || TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) throw unavailable();
    return call.source();
  }

  static boolean exactOperator(X509Certificate leaf) {
    if (leaf == null) return false;
    try {
      var names = leaf.getSubjectAlternativeNames();
      if (names == null) return false;
      int uriCount = 0;
      for (var name : names) {
        if (name.isEmpty() || !Integer.valueOf(6).equals(name.get(0))) continue;
        if (name.size() != 2 || !URI.equals(name.get(1))) return false;
        uriCount++;
      }
      return uriCount == 1;
    } catch (java.security.cert.CertificateParsingException | RuntimeException denied) {
      return false;
    }
  }

  private static boolean exactOperator(SSLSession session) {
    if (session == null) return false;
    try {
      var peer = session.getPeerCertificates();
      return peer != null
          && peer.length > 0
          && peer[0] instanceof X509Certificate leaf
          && exactOperator(leaf);
    } catch (javax.net.ssl.SSLPeerUnverifiedException | RuntimeException denied) {
      return false;
    }
  }

  @Override
  public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
      ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
    if (!methods.contains(call.getMethodDescriptor().getFullMethodName())
        || headers.containsKey(AUTH)
        || !exactOperator(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION))
        || !(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)
            instanceof InetSocketAddress remote)
        || remote.getAddress() == null
        || GrpcPeerIdentity.current() != null
        || SessionContext.hasAuthenticatedCallerContext()
        || SessionContext.isInternalService()
        || SessionContext.getServiceName() != null
        || SessionContext.getServiceInstanceId() != null
        || TransactionSynchronizationManager.isActualTransactionActive()
        || TransactionSynchronizationManager.isSynchronizationActive()) {
      call.close(
          Status.PERMISSION_DENIED.withDescription("Exact dedicated operator mTLS required"),
          new Metadata());
      return new ServerCall.Listener<>() {};
    }
    final SourceContext source;
    try {
      // Use the actual dedicated connection address for existing Account abuse admission.
      // No request-selected client address, forwarded header or impersonated Gateway.
      source = new SourceContext(remote.getAddress().getHostAddress());
    } catch (RuntimeException invalid) {
      call.close(Status.PERMISSION_DENIED, new Metadata());
      return new ServerCall.Listener<>() {};
    }
    return Contexts.interceptCall(
        Context.current().withValue(VERIFIED, new Call(source)), call, headers, next);
  }

  private static IllegalStateException unavailable() {
    return new IllegalStateException("Exact dedicated developer operator mTLS context required");
  }
}
