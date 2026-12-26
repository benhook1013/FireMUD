package net.firedevops.firemud.accountservice.service.session;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import java.net.InetSocketAddress;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSession;

/** Runs work inside the real operator interceptor. Only the TLS session is a controlled input. */
final class DevOperatorInvocationFixture {
  static final String ADDRESS = "192.0.2.7";
  private static final String METHOD = "test.Operator/Run";

  private DevOperatorInvocationFixture() {}

  static <T> T asOperator(Callable<T> work) {
    try {
      var certificate = mock(X509Certificate.class);
      when(certificate.getSubjectAlternativeNames())
          .thenReturn(List.<List<?>>of(List.of(6, AccountDevOperatorInvocation.URI)));
      var session = mock(SSLSession.class);
      when(session.getPeerCertificates()).thenReturn(new Certificate[] {certificate});
      @SuppressWarnings("unchecked")
      MethodDescriptor.Marshaller<Object> marshaller = mock(MethodDescriptor.Marshaller.class);
      @SuppressWarnings("unchecked")
      ServerCall<Object, Object> call = mock(ServerCall.class);
      when(call.getMethodDescriptor())
          .thenReturn(
              MethodDescriptor.newBuilder(marshaller, marshaller)
                  .setType(MethodDescriptor.MethodType.UNARY)
                  .setFullMethodName(METHOD)
                  .build());
      when(call.getAttributes())
          .thenReturn(
              Attributes.newBuilder()
                  .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session)
                  .set(Grpc.TRANSPORT_ATTR_REMOTE_ADDR, new InetSocketAddress(ADDRESS, 12345))
                  .build());
      var result = new AtomicReference<T>();
      var failure = new AtomicReference<Exception>();
      var entered = new java.util.concurrent.atomic.AtomicBoolean();
      new AccountDevOperatorInvocation(Set.of(METHOD))
          .interceptCall(
              call,
              new Metadata(),
              (ignored, headers) -> {
                entered.set(true);
                try {
                  result.set(work.call());
                } catch (Exception thrown) {
                  failure.set(thrown);
                }
                return new ServerCall.Listener<>() {};
              });
      if (!entered.get()) throw new AssertionError("Operator interceptor refused the call");
      if (failure.get() instanceof RuntimeException runtime) throw runtime;
      if (failure.get() != null) throw new IllegalStateException(failure.get());
      return result.get();
    } catch (java.security.cert.CertificateParsingException
        | javax.net.ssl.SSLPeerUnverifiedException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
