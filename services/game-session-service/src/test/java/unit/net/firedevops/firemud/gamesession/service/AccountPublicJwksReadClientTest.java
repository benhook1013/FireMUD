package net.firedevops.firemud.gamesession.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.grpc.ConnectivityState;
import io.grpc.Context;
import io.grpc.ManagedChannel;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.firedevops.firemud.common.config.ServiceEndpointsProperties;
import net.firedevops.firemud.common.grpc.CommonGrpcClientProperties;
import net.firedevops.firemud.common.grpc.GrpcChannelFactory;
import net.firedevops.firemud.common.security.AccountPublicJwksCache.SourceUnavailableException;
import org.junit.jupiter.api.Test;

class AccountPublicJwksReadClientTest {
  @Test
  void inboundDeadlineBoundsAStillConnectingChannel() throws Exception {
    var channel = waitingChannel();
    var reader = reader(channel);
    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () -> {
          try (var scheduler = Executors.newSingleThreadScheduledExecutor();
              var caller = Context.ROOT.withDeadlineAfter(150, TimeUnit.MILLISECONDS, scheduler)) {
            caller.run(() ->
                assertThatThrownBy(reader::readCurrent)
                    .isInstanceOf(SourceUnavailableException.class));
          }
        });
    verify(channel).getState(true);
    verify(channel, never()).newCall(any(), any());
    verify(channel).shutdownNow();
  }

  @Test
  void callerCancellationWakesAStillConnectingChannelWithoutADedicatedDeadline() throws Exception {
    var channel = waitingChannel();
    var reader = reader(channel);
    try (var caller = Context.ROOT.withCancellation()) {
      doAnswer(
              invocation -> {
                caller.cancel(null);
                return null;
              })
          .when(channel)
          .notifyWhenStateChanged(eq(ConnectivityState.CONNECTING), any());
      assertTimeoutPreemptively(
          Duration.ofSeconds(2),
          () ->
              caller.run(() ->
                  assertThatThrownBy(reader::readCurrent)
                      .isInstanceOf(SourceUnavailableException.class)));
    }
    verify(channel, never()).newCall(any(), any());
    verify(channel).shutdownNow();
  }

  private static ManagedChannel waitingChannel() {
    var channel = mock(ManagedChannel.class);
    when(channel.getState(anyBoolean())).thenReturn(ConnectivityState.CONNECTING);
    return channel;
  }

  private static AccountPublicJwksReadClient reader(ManagedChannel channel) throws Exception {
    var endpoints = new ServiceEndpointsProperties();
    endpoints.setAccountService("account");
    var tls = new CommonGrpcClientProperties();
    tls.setPlaintext(false);
    tls.setCertChain("certificate");
    tls.setPrivateKey("private-key");
    tls.setCaCert("authority");
    var channels = mock(GrpcChannelFactory.class);
    when(channels.buildChannel(anyString(), anyInt(), any(), anyBoolean())).thenReturn(channel);
    return new AccountPublicJwksReadClient(endpoints, tls, channels, "test");
  }
}
