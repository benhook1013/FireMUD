package net.firedevops.firemud.worldmanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class WorldLifecycleGrpcAuthenticationConfigurationTest {
  private static final Metadata.Key<String> AUTH =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  static Stream<String> mutations() {
    return Stream.of(
        WorldManagementServiceGrpc.getPrepareWorldInstanceMethod().getFullMethodName(),
        WorldManagementServiceGrpc.getActivatePreparedWorldInstanceMethod().getFullMethodName(),
        WorldManagementServiceGrpc.getFailPreparedWorldInstanceMethod().getFullMethodName(),
        WorldManagementServiceGrpc.getTerminateWorldInstanceMethod().getFullMethodName());
  }

  @ParameterizedTest
  @MethodSource("mutations")
  void exactWorkloadWithoutBearerPassesToOwnerGate(String method) throws Exception {
    var attempt = new Attempt(method, "dev", "game-session-service");
    Metadata headers = new Metadata();
    when(attempt.handler.startCall(any(), same(headers)))
        .thenReturn(new ServerCall.Listener<>() {});
    attempt.run(headers);
    verify(attempt.handler).startCall(any(), same(headers));
    verifyNoInteractions(attempt.jwt);
  }

  @ParameterizedTest
  @MethodSource("mutations")
  void anyAuthorizationMetadataRefusedBeforeOwnerCall(String method) throws Exception {
    for (String value : List.of("", "Bearer token", "not-a-bearer")) {
      var attempt = new Attempt(method, "dev", "game-session-service");
      Metadata headers = new Metadata();
      headers.put(AUTH, value);
      attempt.run(headers);
      attempt.refused(Status.Code.PERMISSION_DENIED);
    }
  }

  @ParameterizedTest
  @MethodSource("mutations")
  void wrongOrMissingWorkloadRefusedBeforeOwnerCall(String method) throws Exception {
    for (String[] identity :
        List.of(
            new String[] {"other", "game-session-service"},
            new String[] {"dev", "account-service"})) {
      var attempt = new Attempt(method, identity[0], identity[1]);
      attempt.run(new Metadata());
      attempt.refused(Status.Code.PERMISSION_DENIED);
    }
    var plaintext = new Attempt(method, null, null);
    plaintext.run(new Metadata());
    plaintext.refused(Status.Code.UNAUTHENTICATED);
  }

  @Test
  void fourDescriptorsAreNotOrdinaryPublicMethodsAndOtherPrivateCallsStillRequireBearer()
      throws Exception {
    Set<String> methods = Set.copyOf(mutations().toList());
    assertThat(WorldLifecycleGrpcAuthenticationConfiguration.LIFECYCLE_METHODS)
        .containsExactlyInAnyOrderElementsOf(methods);
    assertThatThrownBy(() ->
            WorldLifecycleGrpcAuthenticationConfiguration.ordinaryTransport(
                mock(JwtUtil.class), methods, "dev"))
        .isInstanceOf(IllegalArgumentException.class);
    var attempt =
        new Attempt(
            WorldManagementServiceGrpc.getGetWorldInstanceLifecycleMethod().getFullMethodName(),
            "dev",
            "game-session-service");
    attempt.run(new Metadata());
    attempt.refused(Status.Code.UNAUTHENTICATED);
  }

  private static final class Attempt {
    final JwtUtil jwt = mock(JwtUtil.class);

    @SuppressWarnings("unchecked")
    final ServerCall<String, String> call = mock(ServerCall.class);

    @SuppressWarnings("unchecked")
    final ServerCallHandler<String, String> handler = mock(ServerCallHandler.class);

    final AuthTokenInterceptor interceptor =
        WorldLifecycleGrpcAuthenticationConfiguration.ordinaryTransport(jwt, Set.of(), "dev");

    Attempt(String method, String namespace, String service) throws Exception {
      @SuppressWarnings("unchecked")
      MethodDescriptor<String, String> descriptor = mock(MethodDescriptor.class);
      when(call.getMethodDescriptor()).thenReturn(descriptor);
      when(descriptor.getFullMethodName()).thenReturn(method);
      if (namespace == null) {
        when(call.getAttributes()).thenReturn(Attributes.EMPTY);
      } else {
        X509Certificate certificate = mock(X509Certificate.class);
        String uri = "spiffe://firemud/ns/" + namespace + "/sa/" + service;
        when(certificate.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, uri)));
        SSLSession session = mock(SSLSession.class);
        when(session.getPeerCertificates()).thenReturn(new Certificate[] {certificate});
        when(call.getAttributes())
            .thenReturn(
                Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session).build());
      }
    }

    void run(Metadata headers) {
      interceptor.interceptCall(call, headers, handler);
    }

    void refused(Status.Code code) {
      verify(call).close(argThat(status -> status.getCode() == code), any());
      verifyNoInteractions(jwt, handler);
    }
  }
}
