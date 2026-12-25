package net.firedevops.firemud.gamesession.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Attributes;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.FinalResult;
import net.firedevops.firemud.common.gamesession.CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.Selector;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentityInterceptor;
import net.firedevops.firemud.common.security.AuthTokenInterceptor;
import net.firedevops.firemud.common.security.JwtUtil;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayBindingInventoryConflictException;
import net.firedevops.firemud.gamesession.repository.CanonicalGameplayOriginalNewFinalAdmissionReadRepository;
import net.firedevops.firemud.gamesession.security.CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard;
import net.firedevops.firemud.gamesession.v1.OriginalNewFinalAdmissionReadServiceGrpc;
import net.firedevops.firemud.gamesession.v1.ReadOriginalNewFinalAdmissionRequest;
import net.firedevops.firemud.gamesession.v1.ReadOriginalNewFinalAdmissionResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

/**
 * Controlled invalid requests prove the caller is authenticated before request parsing or reads.
 */
class CanonicalGameplayOriginalNewFinalAdmissionReadGrpcServiceTest {
  private static final String NAMESPACE = "game-session-final-read-test";

  @AfterEach
  void clearSessionContext() {
    SessionContext.clear();
  }

  @Test
  void missingPeerIsRejectedBeforeNullRequestParsingOrRepositoryRead() {
    CanonicalGameplayOriginalNewFinalAdmissionReadRepository repository = mock();
    var service = service(repository);
    StreamObserver<ReadOriginalNewFinalAdmissionResponse> observer = mock();

    service.readOriginalNewFinalAdmission(null, observer);

    ArgumentCaptor<Throwable> failure = ArgumentCaptor.forClass(Throwable.class);
    verify(observer).onError(failure.capture());
    assertThat(Status.fromThrowable(failure.getValue()).getCode())
        .isEqualTo(Status.Code.UNAUTHENTICATED);
    verifyNoInteractions(repository);
  }

  @Test
  void playerContextIsRejectedBeforeRequestParsingOrRepositoryRead() {
    CanonicalGameplayOriginalNewFinalAdmissionReadRepository repository = mock();
    var service = service(repository);
    StreamObserver<ReadOriginalNewFinalAdmissionResponse> observer = mock();
    SessionContext.setContext("player-1", List.of(), Map.of());
    GrpcPeerIdentity account = peer(NAMESPACE);

    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, account)
        .run(() -> service.readOriginalNewFinalAdmission(null, observer));

    ArgumentCaptor<Throwable> failure = ArgumentCaptor.forClass(Throwable.class);
    verify(observer).onError(failure.capture());
    assertThat(Status.fromThrowable(failure.getValue()).getCode())
        .isEqualTo(Status.Code.PERMISSION_DENIED);
    verifyNoInteractions(repository);
  }

  @Test
  void configuredJwtBypassStillRequiresExactAccountTlsPeerBeforeOwnerRead() throws Exception {
    var selector = selector();
    var request = CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.toRequest(selector);
    var guard = new CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard(NAMESPACE);
    var auth = configuredAuthInterceptor();
    var identity = new GrpcPeerIdentityInterceptor();

    for (PeerCase denied :
        List.of(
            new PeerCase(null, Status.Code.UNAUTHENTICATED),
            new PeerCase(
                "spiffe://firemud/ns/" + NAMESPACE + "/sa/world-management-service",
                Status.Code.PERMISSION_DENIED),
            new PeerCase(
                "spiffe://firemud/ns/other-namespace/sa/account-service",
                Status.Code.PERMISSION_DENIED))) {
      CanonicalGameplayOriginalNewFinalAdmissionReadRepository repository = mock();
      var receiver = service(repository);
      var call = serverCall(denied.uri());

      invokeThroughChain(auth, identity, guard, call, receiver, request);

      ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
      verify(call).close(status.capture(), any(Metadata.class));
      assertThat(status.getValue().getCode()).isEqualTo(denied.status());
      verify(call, never()).sendMessage(any(ReadOriginalNewFinalAdmissionResponse.class));
      verifyNoInteractions(repository);
    }

    CanonicalGameplayOriginalNewFinalAdmissionReadRepository repository = mock();
    var receiver = service(repository);
    var result = new FinalResult(selector, 1_000L, 61_000L, 60_000L, "b".repeat(64));
    when(repository.readActualOriginalFinalAdmission(selector, NAMESPACE)).thenReturn(result);
    var call = serverCall("spiffe://firemud/ns/" + NAMESPACE + "/sa/account-service");

    invokeThroughChain(auth, identity, guard, call, receiver, request);

    ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
    verify(call).close(status.capture(), any(Metadata.class));
    assertThat(status.getValue().getCode()).isEqualTo(Status.Code.OK);
    ArgumentCaptor<ReadOriginalNewFinalAdmissionResponse> response =
        ArgumentCaptor.forClass(ReadOriginalNewFinalAdmissionResponse.class);
    verify(call).sendMessage(response.capture());
    assertThat(
            CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.fromResponse(
                selector, response.getValue()))
        .isEqualTo(result);
    verify(repository).readActualOriginalFinalAdmission(selector, NAMESPACE);
  }

  @SuppressWarnings("unchecked")
  private static void invokeThroughChain(
      AuthTokenInterceptor auth,
      GrpcPeerIdentityInterceptor identity,
      CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard guard,
      ServerCall<ReadOriginalNewFinalAdmissionRequest, ReadOriginalNewFinalAdmissionResponse> call,
      CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService receiver,
      ReadOriginalNewFinalAdmissionRequest request) {
    // Match the actual installed service definition and its exact generated
    // unary handler; apply the configured global JWT interceptor around it.
    var definition = ServerInterceptors.interceptForward(receiver, identity, guard);
    var method = definition.getMethod(call.getMethodDescriptor().getFullMethodName());
    assertThat(method).isNotNull();
    var handler =
        (ServerCallHandler<
                ReadOriginalNewFinalAdmissionRequest, ReadOriginalNewFinalAdmissionResponse>)
            method.getServerCallHandler();
    var listener = auth.interceptCall(call, new Metadata(), handler);
    listener.onMessage(request);
    listener.onHalfClose();
  }

  private static AuthTokenInterceptor configuredAuthInterceptor() {
    var yaml = new YamlPropertiesFactoryBean();
    yaml.setResources(new FileSystemResource(Path.of("src/main/resources/application.yml")));
    Properties properties = yaml.getObject();
    assertThat(properties).isNotNull();
    Set<String> publicMethods =
        Set.copyOf(
            properties.stringPropertyNames().stream()
                .filter(name -> name.startsWith("firemud.auth.grpc.public-methods["))
                .map(properties::getProperty)
                .toList());
    assertThat(publicMethods)
        .contains(
            OriginalNewFinalAdmissionReadServiceGrpc.getReadOriginalNewFinalAdmissionMethod()
                .getFullMethodName())
        .doesNotContain("game_session.v1.*");
    return new AuthTokenInterceptor(
        new JwtUtil("testsecretkeytestsecretkeytest1234", 60_000L), publicMethods);
  }

  private static ServerCall<
          ReadOriginalNewFinalAdmissionRequest, ReadOriginalNewFinalAdmissionResponse>
      serverCall(String peerUri) throws Exception {
    SSLSession tls = mock();
    if (peerUri == null) {
      when(tls.getPeerCertificates())
          .thenThrow(new SSLPeerUnverifiedException("No peer certificate"));
    } else {
      X509Certificate certificate = mock();
      when(certificate.getSubjectAlternativeNames()).thenReturn(List.of(List.of(6, peerUri)));
      when(tls.getPeerCertificates()).thenReturn(new Certificate[] {certificate});
    }
    ServerCall<ReadOriginalNewFinalAdmissionRequest, ReadOriginalNewFinalAdmissionResponse> call =
        mock();
    when(call.getMethodDescriptor())
        .thenReturn(
            OriginalNewFinalAdmissionReadServiceGrpc.getReadOriginalNewFinalAdmissionMethod());
    when(call.getAttributes())
        .thenReturn(Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, tls).build());
    return call;
  }

  private record PeerCase(String uri, Status.Code status) {}

  @Test
  void unobservableAdmissionClockProducesRetryableUnavailable() {
    assertRepositoryFailureStatus(
        new IllegalStateException(
            "Current clock cannot observe the finalized original admission instant"),
        Status.Code.UNAVAILABLE);
  }

  @Test
  void expiredContinuityRemainsFailedPrecondition() {
    assertRepositoryFailureStatus(
        new CanonicalGameplayBindingInventoryConflictException(
            "Finalized original admission is outside its retained current time bounds"),
        Status.Code.FAILED_PRECONDITION);
  }

  private static void assertRepositoryFailureStatus(
      RuntimeException repositoryFailure, Status.Code expectedStatus) {
    CanonicalGameplayOriginalNewFinalAdmissionReadRepository repository = mock();
    var service = service(repository);
    StreamObserver<ReadOriginalNewFinalAdmissionResponse> observer = mock();
    var selector = selector();
    when(repository.readActualOriginalFinalAdmission(selector, NAMESPACE))
        .thenThrow(repositoryFailure);
    var request = CanonicalGameplayOriginalNewFinalAdmissionReadGrpcCodec.toRequest(selector);

    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer(NAMESPACE))
        .run(() -> service.readOriginalNewFinalAdmission(request, observer));

    ArgumentCaptor<Throwable> failure = ArgumentCaptor.forClass(Throwable.class);
    verify(observer).onError(failure.capture());
    assertThat(Status.fromThrowable(failure.getValue()).getCode()).isEqualTo(expectedStatus);
    verify(repository).readActualOriginalFinalAdmission(selector, NAMESPACE);
  }

  private static Selector selector() {
    String hash = "a".repeat(64);
    return new Selector(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        1L,
        hash,
        hash,
        1L,
        1L,
        hash,
        hash,
        hash,
        hash);
  }

  private static CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService service(
      CanonicalGameplayOriginalNewFinalAdmissionReadRepository repository) {
    return new CanonicalGameplayOriginalNewFinalAdmissionReadGrpcService(
        repository,
        new CanonicalGameplayOriginalNewFinalAdmissionReadWorkloadGuard(NAMESPACE),
        NAMESPACE);
  }

  private static GrpcPeerIdentity peer(String namespace) {
    return GrpcPeerIdentity.parseUri("spiffe://firemud/ns/" + namespace + "/sa/account-service")
        .orElseThrow();
  }
}
