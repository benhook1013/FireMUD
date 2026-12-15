package net.firedevops.firemud.worldmanagement.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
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
