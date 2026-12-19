package unit.net.firedevops.firemud.common.runtimecatalog;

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
import java.util.Map;
import java.util.Set;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.common.runtimecatalog.RunOwnedRuntimeCatalogTransport;
import net.firedevops.firemud.common.security.JwtUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class RunOwnedRuntimeCatalogTransportTest {
  private static final String CATALOG = "firemud.OwnerCatalog/Read";
  private static final String PUBLIC = "firemud.World/Ping";
  private static final String PRIVATE = "firemud.World/Update";
  private static final String INTAKE = "firemud.Automation/RetainSelectedSource";

  @Mock JwtUtil jwt;
  @Mock ServerCall<String, String> call;
  @Mock ServerCallHandler<String, String> handler;
  @Mock MethodDescriptor<String, String> descriptor;

  @Test
  void exactGameSessionTlsIdentityReachesOnlyTheCatalogMethodWithoutJwt() throws Exception {
    method(CATALOG);
    workload("dev", "game-session-service");
    Metadata headers = new Metadata();
    when(handler.startCall(any(), same(headers))).thenReturn(new ServerCall.Listener<>() {});

    fixture().interceptCall(call, headers, handler);

    verify(handler).startCall(any(), same(headers));
    verifyNoInteractions(jwt);
  }

  @Test
  void catalogRequiresATlsWorkload() {
    method(CATALOG);
    when(call.getAttributes()).thenReturn(Attributes.EMPTY);

    fixture().interceptCall(call, new Metadata(), handler);

    refused(Status.Code.UNAUTHENTICATED);
  }

  @Test
  void validTlsWithTheWrongNamespaceCannotReadTheCatalog() throws Exception {
    method(CATALOG);
    workload("other", "game-session-service");

    fixture().interceptCall(call, new Metadata(), handler);

    refused(Status.Code.PERMISSION_DENIED);
  }

  @Test
  void catalogRejectsPropagatedCredentialsBeforeAnyAuthenticationLookup() {
    method(CATALOG);
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer token");

    fixture().interceptCall(call, headers, handler);

    refused(Status.Code.PERMISSION_DENIED);
  }

  @Test
  void catalogAuthenticationDoesNotChangeOrdinaryPrivateMethods() {
    method(PRIVATE);

    fixture().interceptCall(call, new Metadata(), handler);

    refused(Status.Code.UNAUTHENTICATED);
  }

  @Test
  void ordinaryPublicMethodsRetainTheirExistingAuthenticationPolicy() {
    method(PUBLIC);
    Metadata headers = new Metadata();
    when(handler.startCall(any(), same(headers))).thenReturn(new ServerCall.Listener<>() {});

    fixture().interceptCall(call, headers, handler);

    verify(handler).startCall(any(), same(headers));
    verifyNoInteractions(jwt);
  }

  @Test
  void exactFixtureGameDesignPeerCanRetainTheSelectedSource() throws Exception {
    method(INTAKE);
    workload("dev", "game-design-service");
    Metadata headers = new Metadata();
    when(handler.startCall(any(), same(headers))).thenReturn(new ServerCall.Listener<>() {});

    fixtureWithIntake().interceptCall(call, headers, handler);

    verify(handler).startCall(any(), same(headers));
    verifyNoInteractions(jwt);
  }

  @Test
  void accountCannotUseGameDesignOnlyIntake() throws Exception {
    method(INTAKE);
    workload("dev", "account-service");

    fixtureWithIntake().interceptCall(call, new Metadata(), handler);

    refused(Status.Code.PERMISSION_DENIED);
  }

  @Test
  void fixtureIntakeRejectsPropagatedCallerAuthorization() {
    method(INTAKE);
    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer token");

    fixtureWithIntake().interceptCall(call, headers, handler);

    refused(Status.Code.PERMISSION_DENIED);
  }

  @Test
  void constructionRejectsAReceiverOutsideTheFixtureNamespace() {
    assertThatThrownBy(() -> new RunOwnedRuntimeCatalogTransport(jwt, Set.of(), CATALOG, "prod"))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(jwt);
  }

  private RunOwnedRuntimeCatalogTransport fixture() {
    return new RunOwnedRuntimeCatalogTransport(jwt, Set.of(PUBLIC), CATALOG, "dev");
  }

  private RunOwnedRuntimeCatalogTransport fixtureWithIntake() {
    return new RunOwnedRuntimeCatalogTransport(
        jwt, Set.of(PUBLIC), CATALOG, "dev", Map.of(INTAKE, "game-design-service"));
  }

  private void method(String method) {
    when(call.getMethodDescriptor()).thenReturn(descriptor);
    when(descriptor.getFullMethodName()).thenReturn(method);
  }

  private void workload(String namespace, String service) throws Exception {
    X509Certificate certificate = mock(X509Certificate.class);
    String uri = "spiffe://firemud/ns/" + namespace + "/sa/" + service;
    when(certificate.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, uri)));
    SSLSession session = mock(SSLSession.class);
    when(session.getPeerCertificates()).thenReturn(new Certificate[] {certificate});
    when(call.getAttributes())
        .thenReturn(Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session).build());
  }

  private void refused(Status.Code code) {
    verify(call).close(argThat(status -> status.getCode() == code), any());
    verifyNoInteractions(jwt, handler);
  }
}
