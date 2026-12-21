package net.firedevops.firemud.worldmanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import net.firedevops.firemud.worldmanagement.v1.RunOwnedFixtureLookWorldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInitialAdmissionHoldServiceGrpc;
import net.firedevops.firemud.worldmanagement.v1.WorldCanonicalInstanceLifecycleReadServiceGrpc;
import org.junit.jupiter.api.Test;

class RunOwnedFixtureLifecycleTokenlessInterceptorTest {
  @Test
  void ordinaryTokenlessLifecycleAndStarterRoomCallsReachTheWorkloadHandlers() {
    assertPassesWithoutCallerCredentials(
        WorldCanonicalInstanceLifecycleReadServiceGrpc
            .getReadWorldCanonicalInstanceLifecycleMethod());
    assertPassesWithoutCallerCredentials(
        WorldCanonicalInstanceLifecycleReadServiceGrpc.getReadRunOwnedFixtureStartRoomMethod());
  }

  @Test
  void ordinaryTokenlessFixtureLookReachesTheWorkloadHandler() {
    assertPassesWithoutCallerCredentials(
        RunOwnedFixtureLookWorldServiceGrpc.getReadRunOwnedFixtureLookRoomMethod());
  }

  @Test
  void callerAuthorizationDeniesLifecycleReadBeforeTheWorkloadHandler() {
    assertRejectsCallerCredentials(
        WorldCanonicalInstanceLifecycleReadServiceGrpc
            .getReadWorldCanonicalInstanceLifecycleMethod());
  }

  @Test
  void callerAuthorizationDeniesStarterRoomReadBeforeTheWorkloadHandler() {
    assertRejectsCallerCredentials(
        WorldCanonicalInstanceLifecycleReadServiceGrpc.getReadRunOwnedFixtureStartRoomMethod());
  }

  @Test
  void callerAuthorizationDeniesFixtureLookBeforeTheWorkloadHandler() {
    assertRejectsCallerCredentials(
        RunOwnedFixtureLookWorldServiceGrpc.getReadRunOwnedFixtureLookRoomMethod());
  }

  @Test
  void tokenlessHoldRpcsRejectCallerMetadataAndStillAcceptWorkloadOnlyCalls() {
    assertRejectsCallerCredentials(
        WorldCanonicalInitialAdmissionHoldServiceGrpc
            .getAcquireCanonicalInitialAdmissionHoldMethod());
    assertRejectsCallerCredentials(
        WorldCanonicalInitialAdmissionHoldServiceGrpc
            .getReadCanonicalInitialAdmissionHoldIdentityMethod());
    assertRejectsCallerCredentials(
        WorldCanonicalInitialAdmissionHoldServiceGrpc
            .getReadCanonicalInitialAdmissionHoldStateMethod());
    assertPassesWithoutCallerCredentials(
        WorldCanonicalInitialAdmissionHoldServiceGrpc
            .getAcquireCanonicalInitialAdmissionHoldMethod());
    assertPassesWithoutCallerCredentials(
        WorldCanonicalInitialAdmissionHoldServiceGrpc
            .getReadCanonicalInitialAdmissionHoldIdentityMethod());
    assertPassesWithoutCallerCredentials(
        WorldCanonicalInitialAdmissionHoldServiceGrpc
            .getReadCanonicalInitialAdmissionHoldStateMethod());
  }

  @SuppressWarnings("unchecked") // Mockito cannot receive a parameterized class literal.
  private static <ReqT, RespT> void assertRejectsCallerCredentials(
      MethodDescriptor<ReqT, RespT> method) {
    ServerCall<ReqT, RespT> call = mock(ServerCall.class);
    ServerCallHandler<ReqT, RespT> downstream = mock(ServerCallHandler.class);
    when(call.getMethodDescriptor()).thenReturn(method);
    var headers = new Metadata();
    headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "dummy");
    var interceptor =
        new RunOwnedFixtureInitialAdmissionHoldConfiguration()
            .lifecycleReadWorkloadOnlyInterceptor();

    interceptor.interceptCall(call, headers, downstream);

    verify(call).close(argThat(status -> status.getCode() == Status.Code.PERMISSION_DENIED), any());
    verifyNoInteractions(downstream);
  }

  @SuppressWarnings("unchecked") // Mockito cannot receive a parameterized class literal.
  private static <ReqT, RespT> void assertPassesWithoutCallerCredentials(
      MethodDescriptor<ReqT, RespT> method) {
    ServerCall<ReqT, RespT> call = mock(ServerCall.class);
    when(call.getMethodDescriptor()).thenReturn(method);
    var headers = new Metadata();
    var workloadHandlerListener = new ServerCall.Listener<ReqT>() {};
    var interceptor =
        new RunOwnedFixtureInitialAdmissionHoldConfiguration()
            .lifecycleReadWorkloadOnlyInterceptor();

    var returned =
        interceptor.interceptCall(
            call,
            headers,
            (passedCall, passedHeaders) -> {
              assertThat(passedCall).isSameAs(call);
              assertThat(passedHeaders).isSameAs(headers);
              return workloadHandlerListener;
            });

    assertThat(returned).isSameAs(workloadHandlerListener);
    verifyNoMoreInteractions(org.mockito.Mockito.ignoreStubs(call));
  }
}
