package net.firedevops.firemud.common.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class GrpcReconnectsTest {
  @Test
  void persistentBackoffResetsRepeatedlyAndShutdownStopsScheduling() {
    var channel = mock(ManagedChannel.class);
    var state = new AtomicReference<>(ConnectivityState.TRANSIENT_FAILURE);
    when(channel.getState(false)).thenAnswer(ignored -> state.get());
    var scheduled = new ArrayDeque<Runnable>();

    assertThat(GrpcReconnects.capWait(channel, scheduled::addLast)).isSameAs(channel);
    for (int round = 0; round < 3; round++) {
      assertThat(scheduled).hasSize(1);
      scheduled.removeFirst().run();
    }
    verify(channel, times(3)).resetConnectBackoff();

    state.set(ConnectivityState.SHUTDOWN);
    assertThat(scheduled).hasSize(1);
    scheduled.removeFirst().run();
    assertThat(scheduled).isEmpty();
    verify(channel, times(3)).resetConnectBackoff();
  }

  @Test
  void publicBackoffCapSchedulesAReset() throws Exception {
    var channel = mock(ManagedChannel.class);
    var state = new AtomicReference<>(ConnectivityState.TRANSIENT_FAILURE);
    when(channel.getState(false)).thenAnswer(ignored -> state.get());
    var reset = new CountDownLatch(1);
    doAnswer(
            ignored -> {
              state.set(ConnectivityState.SHUTDOWN);
              reset.countDown();
              return null;
            })
        .when(channel)
        .resetConnectBackoff();
    try {
      assertThat(GrpcReconnects.capWait(channel)).isSameAs(channel);
      assertThat(
              reset.await(
                  GrpcReconnects.MAX_WAIT.plusSeconds(2).toMillis(), TimeUnit.MILLISECONDS))
          .isTrue();
      verify(channel).resetConnectBackoff();
    } finally {
      state.set(ConnectivityState.SHUTDOWN);
    }
  }

  @Test
  void aChannelReconnectsSoonAfterALongOutage() throws Exception {
    int port;
    try (var free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = free.getLocalPort();
    }
    var channel =
        GrpcReconnects.capWait(
            ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build());
    try {
      channel.getState(true);
      // Long enough for gRPC's own waits of about 1, 1.6, 2.6 and 4 seconds.
      await()
          .pollDelay(Duration.ofSeconds(8))
          .atMost(Duration.ofSeconds(10))
          .until(() -> channel.getState(false) == ConnectivityState.TRANSIENT_FAILURE);
      var server =
          NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", port)).build().start();
      try {
        await()
            .atMost(GrpcReconnects.MAX_WAIT.plusSeconds(1))
            .until(() -> channel.getState(false) == ConnectivityState.READY);
      } finally {
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    } finally {
      channel.shutdownNow();
      assertThat(channel.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }
}
