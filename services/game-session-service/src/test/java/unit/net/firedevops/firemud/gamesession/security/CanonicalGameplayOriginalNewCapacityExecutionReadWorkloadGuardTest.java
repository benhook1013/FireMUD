package net.firedevops.firemud.gamesession.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;

import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.firedevops.firemud.common.grpc.GrpcPeerIdentity;
import net.firedevops.firemud.common.security.SessionContext;
import net.firedevops.firemud.gamesession.v1.OriginalNewCapacityExecutionReadServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

/** Controlled identity/context fixtures for the manually composed workload guard. */
class CanonicalGameplayOriginalNewCapacityExecutionReadWorkloadGuardTest {
  private static final String NAMESPACE = "game-session-capacity-read-test";
  private final CanonicalGameplayOriginalNewCapacityExecutionReadWorkloadGuard guard =
      new CanonicalGameplayOriginalNewCapacityExecutionReadWorkloadGuard(NAMESPACE);

  @AfterEach
  void clearSessionContext() {
    SessionContext.clear();
  }

  @Test
  void acceptsOnlyTheExactSameNamespaceAccountMethod() {
    var method =
        OriginalNewCapacityExecutionReadServiceGrpc.getReadOriginalNewCapacityExecutionMethod();
    Invocation accepted = invoke(method, peer(NAMESPACE, "account-service"));
    assertThat(accepted.nextStarts()).isEqualTo(1);
    assertThat(accepted.status()).isNull();

    Invocation wrongNamespace = invoke(method, peer("other-namespace", "account-service"));
    assertDenied(wrongNamespace, Status.Code.PERMISSION_DENIED);

    MethodDescriptor<?, ?> wrongMethod =
        method.toBuilder()
            .setFullMethodName(
                "game_session.v1.GameSessionControlPlaneService/ReadOriginalNewCapacityExecution")
            .build();
    assertDenied(
        invoke(wrongMethod, peer(NAMESPACE, "account-service")), Status.Code.PERMISSION_DENIED);
  }

  @Test
  void historicalFinalUsesTheSameExactAccountWorkloadBoundary() {
    var method =
        OriginalNewCapacityExecutionReadServiceGrpc
            .getReadHistoricalOriginalNewCapacityFinalMethod();
    Invocation accepted = invoke(method, peer(NAMESPACE, "account-service"));
    assertThat(accepted.nextStarts()).isEqualTo(1);
    assertThat(accepted.status()).isNull();
    assertDenied(invoke(method, null), Status.Code.UNAUTHENTICATED);
    assertDenied(
        invoke(method, peer("other-namespace", "account-service")), Status.Code.PERMISSION_DENIED);
    assertDenied(
        invoke(method, peer(NAMESPACE, "world-management-service")), Status.Code.PERMISSION_DENIED);
  }

  @ParameterizedTest
  @MethodSource("readMethods")
  void refusesMissingForeignAndPlayerOrSyntheticCallerContexts(MethodDescriptor<?, ?> method) {
    assertDenied(invoke(method, null), Status.Code.UNAUTHENTICATED);
    assertDenied(
        invoke(method, peer(NAMESPACE, "world-management-service")), Status.Code.PERMISSION_DENIED);

    SessionContext.setContext("account-1", List.of(), Map.of());
    assertDenied(invoke(method, peer(NAMESPACE, "account-service")), Status.Code.PERMISSION_DENIED);
    SessionContext.clear();
    SessionContext.setContext(null, List.of(), Map.of(), true, "account-service", "instance");
    assertDenied(invoke(method, peer(NAMESPACE, "account-service")), Status.Code.PERMISSION_DENIED);
  }

  @ParameterizedTest
  @MethodSource("readMethods")
  void refusesForwardedAuthorizationMetadataFromAnOtherwiseValidAccountPeer(
      MethodDescriptor<?, ?> method) {
    for (String authorization : List.of("Bearer player-token", "")) {
      Metadata headers = new Metadata();
      headers.put(
          Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), authorization);
      assertDenied(
          invokeTyped(method, peer(NAMESPACE, "account-service"), headers),
          Status.Code.PERMISSION_DENIED);
    }
  }

  static Stream<MethodDescriptor<?, ?>> readMethods() {
    return Stream.of(
        OriginalNewCapacityExecutionReadServiceGrpc.getReadOriginalNewCapacityExecutionMethod(),
        OriginalNewCapacityExecutionReadServiceGrpc
            .getReadHistoricalOriginalNewCapacityFinalMethod());
  }

  private static void assertDenied(Invocation invocation, Status.Code code) {
    assertThat(invocation.nextStarts()).isZero();
    assertThat(invocation.status().getCode()).isEqualTo(code);
  }

  private Invocation invoke(MethodDescriptor<?, ?> method, GrpcPeerIdentity peer) {
    return invokeTyped(method, peer, new Metadata());
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private Invocation invokeTyped(MethodDescriptor method, GrpcPeerIdentity peer, Metadata headers) {
    ServerCall call = mock(ServerCall.class);
    org.mockito.Mockito.when(call.getMethodDescriptor()).thenReturn(method);
    AtomicInteger starts = new AtomicInteger();
    ServerCallHandler next =
        (ignoredCall, ignoredHeaders) -> {
          starts.incrementAndGet();
          return new ServerCall.Listener() {};
        };
    Context.current()
        .withValue(GrpcPeerIdentity.CONTEXT_KEY, peer)
        .run(() -> guard.interceptCall(call, headers, next));
    ArgumentCaptor<Status> status = ArgumentCaptor.forClass(Status.class);
    org.mockito.Mockito.verify(call, org.mockito.Mockito.atMostOnce())
        .close(status.capture(), any(Metadata.class));
    return new Invocation(starts.get(), status.getAllValues().isEmpty() ? null : status.getValue());
  }

  private static GrpcPeerIdentity peer(String namespace, String service) {
    return GrpcPeerIdentity.parseUri("spiffe://firemud/ns/" + namespace + "/sa/" + service)
        .orElseThrow();
  }

  private record Invocation(int nextStarts, Status status) {}
}
