package net.firedevops.firemud.worldmanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.common.config.CommonSecurityAutoConfiguration;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.smoke.RunOwnedInitialAdmissionFixtureWireCodec;
import net.firedevops.firemud.worldmanagement.v1.WorldManagementServiceGrpc;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RunOwnedFixtureLifecycleAuthenticationConfigurationTest {
  private static final Metadata.Key<String> AUTHORIZATION =
      Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
  private static final String FIXTURE_PEER =
      RunOwnedInitialAdmissionFixtureWireCodec.GAME_SESSION_URI_SAN;

  private final AuthTokenInterceptor interceptor =
      new RunOwnedFixtureLifecycleAuthenticationConfiguration.FixtureLifecycleInterceptor(
          mock(JwtUtil.class),
          Set.of(WorldManagementServiceGrpc.getPingMethod().getFullMethodName()));

  @Test
  void onlyExplicitFixtureModeReplacesTheDefaultJwtInterceptor() {
    var runner =
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CommonSecurityAutoConfiguration.class))
            .withUserConfiguration(RunOwnedFixtureLifecycleAuthenticationConfiguration.class)
            .withBean("jwtUtil", JwtUtil.class, () -> mock(JwtUtil.class));
    runner.run(context -> {
      assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
      assertThat(context.getBean(AuthTokenInterceptor.class))
          .isExactlyInstanceOf(AuthTokenInterceptor.class);
    });
    runner
        .withPropertyValues("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true")
        .run(context -> {
          assertThat(context).hasSingleBean(AuthTokenInterceptor.class);
          assertThat(context).hasBean("runOwnedFixtureLifecycleAuthentication");
        });
    runner
        .withPropertyValues(
            "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true",
            "firemud.auth.grpc.interceptor-enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(AuthTokenInterceptor.class));
  }

  @Test
  void onlyExactFixtureWorkloadWithoutAuthorizationReachesTheTwoLifecycleHandlers()
      throws Exception {
    assertIngress(
        WorldManagementServiceGrpc.getPrepareWorldInstanceMethod(), FIXTURE_PEER, null, null);
    assertIngress(
        WorldManagementServiceGrpc.getActivatePreparedWorldInstanceMethod(),
        FIXTURE_PEER,
        null,
        null);
    assertIngress(
        WorldManagementServiceGrpc.getPrepareWorldInstanceMethod(),
        null,
        null,
        Status.Code.PERMISSION_DENIED);
    assertIngress(
        WorldManagementServiceGrpc.getActivatePreparedWorldInstanceMethod(),
        "spiffe://firemud/ns/other/sa/game-session-service",
        null,
        Status.Code.PERMISSION_DENIED);
    assertIngress(
        WorldManagementServiceGrpc.getPrepareWorldInstanceMethod(),
        FIXTURE_PEER,
        "Bearer token",
        Status.Code.PERMISSION_DENIED);
  }

  @Test
  void unrelatedMethodsKeepTheirOrdinaryIngressPolicy() throws Exception {
    assertIngress(
        WorldManagementServiceGrpc.getFailPreparedWorldInstanceMethod(),
        FIXTURE_PEER,
        null,
        Status.Code.UNAUTHENTICATED);
    assertIngress(WorldManagementServiceGrpc.getPingMethod(), null, null, null);
  }

  private <RequestT, ResponseT> void assertIngress(
      MethodDescriptor<RequestT, ResponseT> method,
      String tlsUri,
      String authorization,
      Status.Code rejection)
      throws Exception {
    @SuppressWarnings("unchecked")
    ServerCall<RequestT, ResponseT> call = mock(ServerCall.class);
    @SuppressWarnings("unchecked")
    ServerCallHandler<RequestT, ResponseT> next = mock(ServerCallHandler.class);
    when(call.getMethodDescriptor()).thenReturn(method);
    Attributes.Builder attributes = Attributes.newBuilder();
    if (tlsUri != null) {
      var leaf = mock(X509Certificate.class);
      when(leaf.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, tlsUri)));
      var session = mock(SSLSession.class);
      when(session.getPeerCertificates()).thenReturn(new Certificate[] {leaf});
      attributes.set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session);
    }
    when(call.getAttributes()).thenReturn(attributes.build());
    when(next.startCall(any(), any())).thenReturn(new ServerCall.Listener<>() {});
    var metadata = new Metadata();
    if (authorization != null) {
      metadata.put(AUTHORIZATION, authorization);
    }

    interceptor.interceptCall(call, metadata, next);

    if (rejection == null) {
      verify(next).startCall(any(), any());
      return;
    }
    var status = ArgumentCaptor.forClass(Status.class);
    verify(call).close(status.capture(), any());
    assertThat(status.getValue().getCode()).isEqualTo(rejection);
    verifyNoInteractions(next);
  }
}
