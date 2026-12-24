package net.firedevops.firemud.worldmanagement.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.Empty;
import io.grpc.ManagedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatch;
import net.firedevops.firemud.gamesession.v1.CanonicalMovementDispatchReadServiceGrpc.CanonicalMovementDispatchReadServiceBlockingStub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

class CanonicalMovementDispatchClientTest {
  @TempDir Path directory;

  @Test
  void selectedDispatchVerificationRetainsChannelUntilRpcCompletesAcrossReload() throws Exception {
    var tls = new CommonGrpcClientProperties();
    tls.setCertChain(Files.writeString(directory.resolve("client.crt"), "test-cert").toString());
    tls.setPrivateKey(Files.writeString(directory.resolve("client.key"), "test-key").toString());
    tls.setCaCert(Files.writeString(directory.resolve("ca.crt"), "test-ca").toString());
    var channels = mock(GrpcChannelFactory.class);
    var original = mock(ManagedChannel.class);
    var replacement = mock(ManagedChannel.class);
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean()))
        .thenReturn(original, replacement);
    var stub = mock(CanonicalMovementDispatchReadServiceBlockingStub.class);
    var selected = new CountDownLatch(1);
    var resume = new CountDownLatch(1);
    var request = CanonicalMovementDispatch.newBuilder().setSchemaVersion(1).build();
    when(stub.withDeadlineAfter(5L, TimeUnit.SECONDS))
        .thenAnswer(invocation -> {
          selected.countDown();
          assertThat(resume.await(5L, TimeUnit.SECONDS)).isTrue();
          return stub;
        });
    when(stub.withMaxOutboundMessageSize(2048)).thenReturn(stub);
    when(stub.withMaxInboundMessageSize(1024)).thenReturn(stub);
    when(stub.verifyPendingMovementDispatch(request)).thenReturn(Empty.getDefaultInstance());

    try (var client =
            new CanonicalMovementDispatchClient(
                new ServiceEndpointsProperties(), tls, channels, "world-test");
        var executor = Executors.newSingleThreadExecutor()) {
      client.init();
      ReflectionTestUtils.setField(client, "stub", stub);
      var pending = executor.submit(() -> client.requirePendingDispatch(request));
      try {
        assertThat(selected.await(5L, TimeUnit.SECONDS)).isTrue();
        ReflectionTestUtils.invokeMethod(client, "reloadChannel");
        verify(original, never()).shutdown();
      } finally {
        resume.countDown();
      }
      pending.get(5L, TimeUnit.SECONDS);
      verify(original).shutdown();
      verify(replacement, never()).shutdown();
      verify(stub).withMaxOutboundMessageSize(2048);
      verify(stub).withMaxInboundMessageSize(1024);
      verify(stub).verifyPendingMovementDispatch(request);
    }
  }
}
